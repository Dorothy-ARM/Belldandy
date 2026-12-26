package moe.antimony.hoshi.features.english.backup

import android.net.BackupTestUri
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.dictionary.DictionaryMutationCoordinator
import moe.antimony.hoshi.features.dictionary.DictionaryMutationOperation
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.ui.ErrorDiagnosticEvents
import moe.antimony.hoshi.ui.UiText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackupCoordinatorTest {
    private val uri = BackupTestUri
    private val diagnostics = ErrorDiagnosticEvents.buffer
    private val booksFailure = R.string.backup_books_restore_failed
    private lateinit var tempCacheDir: File

    @Before
    fun setUp() {
        diagnostics.drain()
        tempCacheDir = Files.createTempDirectory("backup-coordinator-test").toFile()
    }

    @After
    fun tearDown() {
        diagnostics.drain()
        tempCacheDir.deleteRecursively()
    }

    private fun zipBytes(vararg entries: Pair<String, ByteArray>, comments: Map<String, String> = emptyMap()): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name).apply {
                    comments[name]?.let { comment = it }
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun validBooksArchive(): ByteArray = zipBytes(
        "book-a/metadata.json" to """{"id":"book-a"}""".toByteArray(),
        "shelves.json" to "[]".toByteArray(),
    )

    private fun validDictionariesArchive(): ByteArray = zipBytes(
        "config.json" to "{}".toByteArray(),
        "Term/JMdict/index.json" to """{"title":"JMdict"}""".toByteArray(),
    )

    private fun validTtuArchive(): ByteArray = zipBytes(
        "Book/bookdata_1.zip" to byteArrayOf(1, 2, 3),
        "Book/progress_1.json" to "{}".toByteArray(),
    )

    private inner class Fixture(scope: TestScope) {
        private val io = StandardTestDispatcher(scope.testScheduler, "backup IO")
        val calls = mutableListOf<String>()
        var onStep: suspend (String) -> Unit = {}
        var ttuCount = 1
        var archiveBytesProvider: () -> ByteArray = { validBooksArchive() }
        val lifecycleGate = BackupSyncLifecycleGate { LifecycleRegistry.createUnsafe(it) }
        val dictionaryMutations = DictionaryMutationCoordinator()

        private suspend fun step(name: String, document: Uri = uri) {
            assertSame(uri, document)
            calls += name
            onStep(name)
        }

        private suspend fun checkIo() {
            assertSame(io, currentCoroutineContext()[ContinuationInterceptor])
        }

        val coordinator = BackupCoordinator(
            scope = scope,
            ioDispatcher = io,
            validate = { document, type ->
                checkIo()
                when (type) {
                    ImportFileType.HoshiBackup -> step("validateHoshi", document)
                    ImportFileType.TtuBookDataBackup -> step("validateTtu", document)
                    else -> error("Unexpected import type")
                }
            },
            writeBooks = { step("exportBooks", it) },
            writeDictionaries = { step("exportDictionaries", it) },
            writeTtu = { step("exportTtu", it) },
            cacheDir = tempCacheDir,
            openArchive = { document ->
                assertSame(uri, document)
                ByteArrayInputStream(archiveBytesProvider())
            },
            readBooks = { file ->
                assertTrue(file.isFile)
                step("restoreBooks")
            },
            readDictionaries = { file ->
                assertTrue(file.isFile)
                step("restoreDictionaries")
            },
            lifecycleGate = lifecycleGate,
            cancelBackgroundSync = { step("cancelBackgroundSync") },
            stopReaders = { step("stopReaders") },
            stopPlayback = { step("stopPlayback") },
            stopTranscriptions = { step("stopTranscriptions") },
            dictionaryMutationCoordinator = dictionaryMutations,
            invalidateDictionarySettings = { step("invalidateDictionarySettings") },
            readTtu = {
                step("restoreTtu", it)
                ttuCount
            },
            stopSync = { step("stop") },
            resetSyncConnection = { step("reset") },
            disableSync = { step("disable") },
            startSync = { step("start") },
            rebuildDictionaries = {
                checkIo()
                step("rebuild")
            },
        )
        val model = BackupSettingsViewModel(coordinator)
        val state get() = model.uiState.value

        fun assertFailure(resource: Int, failure: Throwable, details: String = failure.message!!) {
            val summary = UiText.Resource(resource)
            assertEquals(BackupUiState(error = UiText.Joined(listOf(summary, UiText.Literal(details)))), state)
            val event = diagnostics.drain().single()
            assertEquals(summary, event.operation)
            // Coroutine stack recovery can copy an IOException at a withContext boundary.
            val recorded = requireNotNull(event.error)
            assertEquals(failure.javaClass, recorded.javaClass)
            assertTrue(generateSequence(recorded) { it.cause }.any { it === failure })
        }
    }

    private fun checkSuccess(
        operation: BackupOperation,
        message: Int,
        steps: List<String>,
        archive: ByteArray = validBooksArchive(),
        start: BackupSettingsViewModel.(Uri) -> Boolean,
    ) = runTest {
        val f = Fixture(this)
        f.archiveBytesProvider = { archive }
        assertEquals(BackupUiState(), f.state)
        assertTrue(f.model.start(uri))
        assertEquals(BackupUiState(activeOperation = operation), f.state)
        assertTrue(f.state.isBusy)
        assertTrue(f.calls.isEmpty())
        runCurrent()
        assertEquals(steps, f.calls)
        val snackbar = requireNotNull(f.state.snackbarMessage)
        assertEquals(UiText.Resource(message), snackbar.text)
        assertEquals(BackupUiState(snackbarMessage = snackbar), f.state)
        f.model.consumeSnackbar(snackbar.id + 1)
        assertSame(snackbar, f.state.snackbarMessage)
        f.model.consumeSnackbar(snackbar.id)
        assertEquals(BackupUiState(), f.state)
        assertTrue(diagnostics.drain().isEmpty())
        assertTrue("Staged temp archive must be cleaned up", tempCacheDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun exportBooks() = checkSuccess(
        BackupOperation.Exporting, R.string.backup_books_saved,
        listOf("exportBooks"), start = BackupSettingsViewModel::exportBooks,
    )

    @Test fun exportDictionaries() = checkSuccess(
        BackupOperation.Exporting, R.string.backup_dictionaries_saved,
        listOf("exportDictionaries"), start = BackupSettingsViewModel::exportDictionaries,
    )

    @Test fun exportTtu() = checkSuccess(
        BackupOperation.ExportingTtu, R.string.backup_ttu_saved,
        listOf("exportTtu"), start = BackupSettingsViewModel::exportTtuBookData,
    )

    @Test fun restoreBooks() = checkSuccess(
        BackupOperation.Restoring, R.string.backup_books_restored,
        listOf(
            "validateHoshi", "cancelBackgroundSync", "stop",
            "stopReaders", "stopPlayback", "stopTranscriptions",
            "restoreBooks", "reset", "start",
        ),
        archive = validBooksArchive(),
        start = BackupSettingsViewModel::restoreBooks,
    )

    @Test fun restoreDictionaries() = checkSuccess(
        BackupOperation.Restoring, R.string.backup_dictionaries_restored,
        listOf("validateHoshi", "restoreDictionaries", "invalidateDictionarySettings", "rebuild"),
        archive = validDictionariesArchive(),
        start = BackupSettingsViewModel::restoreDictionaries,
    )

    @Test fun restoreTtu() = checkSuccess(
        BackupOperation.ImportingTtu, R.string.backup_ttu_restored,
        listOf("validateTtu", "restoreTtu"), start = BackupSettingsViewModel::restoreTtuBookData,
    )

    @Test fun wrongFileUsesTypeSpecificReasonAndNeverTouchesSyncOrData() = runTest {
        val f = Fixture(this)
        val hoshi = ImportFileType.HoshiBackup.unsupportedFileError("wrong.txt")
        val ttu = ImportFileType.TtuBookDataBackup.unsupportedFileError("wrong.txt")
        f.onStep = { throw hoshi }
        f.model.restoreBooks(uri)
        runCurrent()
        f.assertFailure(R.string.import_select_hoshi_backup, hoshi)
        f.model.dismissError()
        assertEquals(BackupUiState(), f.state)
        val dictionaryError = ImportFileType.HoshiBackup.unsupportedFileError("wrong.txt")
        f.onStep = { if (it == "validateTtu") throw ttu else throw dictionaryError }
        f.model.restoreDictionaries(uri)
        runCurrent()
        f.assertFailure(R.string.import_select_hoshi_backup, dictionaryError)
        f.model.restoreTtuBookData(uri)
        runCurrent()
        f.assertFailure(R.string.import_select_ttu_bookdata_backup, ttu)
        assertEquals(listOf("validateHoshi", "validateHoshi", "validateTtu"), f.calls)
    }

    @Test fun restoreBooksRejectsDictionaryTtuEmptyAndCorruptArchivesBeforeTouchingSync() = runTest {
        val f = Fixture(this)
        val cases = listOf(
            validDictionariesArchive() to R.string.backup_books_wrong_archive,
            validTtuArchive() to R.string.backup_books_wrong_archive,
            zipBytes() to R.string.backup_archive_empty,
            zipBytes("random/readme.txt" to "hello".toByteArray()) to R.string.backup_books_wrong_archive,
        )
        for ((bytes, expectedSummary) in cases) {
            f.calls.clear()
            f.archiveBytesProvider = { bytes }
            assertTrue(f.model.restoreBooks(uri))
            runCurrent()
            assertEquals(listOf("validateHoshi"), f.calls)
            assertFalse(f.coordinator.isRestoringBooks.value)
            val joined = f.state.error as UiText.Joined
            assertEquals(UiText.Resource(expectedSummary), joined.parts.first())
            assertEquals(1, diagnostics.drain().size)
            assertTrue(tempCacheDir.listFiles().orEmpty().isEmpty())
        }

        // Corrupted ZIP payload with intact central directory is rejected before stopping sync.
        val rawPayload = """{"id":"book-a"}""".toByteArray()
        val storedOutput = ByteArrayOutputStream()
        ZipOutputStream(storedOutput).use { zip ->
            val crc = java.util.zip.CRC32().apply { update(rawPayload) }.value
            val entry = ZipEntry("book-a/metadata.json").apply {
                method = ZipEntry.STORED
                size = rawPayload.size.toLong()
                compressedSize = rawPayload.size.toLong()
                this.crc = crc
            }
            zip.putNextEntry(entry)
            zip.write(rawPayload)
            zip.closeEntry()
        }
        val corrupted = storedOutput.toByteArray()
        val payloadIndex = corrupted.indexOf('{'.code.toByte())
        assertTrue(payloadIndex >= 0)
        corrupted[payloadIndex] = 'X'.code.toByte()
        f.calls.clear()
        f.archiveBytesProvider = { corrupted }
        assertTrue(f.model.restoreBooks(uri))
        runCurrent()
        assertEquals(listOf("validateHoshi"), f.calls)
        val corruptError = f.state.error as UiText.Joined
        assertEquals(UiText.Resource(booksFailure), corruptError.parts.first())
        assertEquals(1, diagnostics.drain().size)
        assertTrue(tempCacheDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun restoreBooksAcceptsBookFolderNamedLikeDictionaryType() = runTest {
        val f = Fixture(this)
        f.archiveBytesProvider = {
            zipBytes(
                "Kanji/metadata.json" to """{"id":"kanji-book"}""".toByteArray(),
                "Kanji/Kanji.epub" to byteArrayOf(1, 2, 3),
                "Kanji/Sasayaki/sasayaki_audio.m4b" to byteArrayOf(4, 5),
            )
        }
        assertTrue(f.model.restoreBooks(uri))
        runCurrent()
        assertTrue("restoreBooks" in f.calls)
        assertEquals(UiText.Resource(R.string.backup_books_restored), f.state.snackbarMessage?.text)
        assertTrue(diagnostics.drain().isEmpty())
    }

    @Test fun restoreDictionariesRejectsBooksTtuAndEmptyArchivesBeforeTakingMutationLock() = runTest {
        val f = Fixture(this)
        val cases = listOf(
            validBooksArchive() to R.string.backup_dictionaries_wrong_archive,
            validTtuArchive() to R.string.backup_dictionaries_wrong_archive,
            zipBytes() to R.string.backup_archive_empty,
        )
        for ((bytes, expectedSummary) in cases) {
            f.calls.clear()
            f.archiveBytesProvider = { bytes }
            assertTrue(f.model.restoreDictionaries(uri))
            runCurrent()
            assertEquals(listOf("validateHoshi"), f.calls)
            assertEquals(0L, f.dictionaryMutations.state.value.completedChangeVersion)
            val joined = f.state.error as UiText.Joined
            assertEquals(UiText.Resource(expectedSummary), joined.parts.first())
            assertEquals(1, diagnostics.drain().size)
            assertTrue(tempCacheDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun restoreBooksQuiescesRegisteredReaderHostAndPublishesRestoringState() = runTest {
        val f = Fixture(this)
        var restoringDuringBooksRead = false
        val reg = f.coordinator.registerReaderHost { f.calls += "closeReaderHost" }
        try {
            f.onStep = { step ->
                if (step == "restoreBooks") {
                    restoringDuringBooksRead = f.coordinator.isRestoringBooks.value
                }
            }
            assertFalse(f.coordinator.isRestoringBooks.value)
            assertTrue(f.model.restoreBooks(uri))
            runCurrent()
            assertTrue(restoringDuringBooksRead)
            assertFalse(f.coordinator.isRestoringBooks.value)
            assertEquals(
                listOf(
                    "validateHoshi", "cancelBackgroundSync", "stop",
                    "stopReaders", "closeReaderHost", "stopPlayback", "stopTranscriptions",
                    "restoreBooks", "reset", "start",
                ),
                f.calls,
            )
        } finally {
            reg.close()
        }
    }

    @Test fun lifecycleGateFreezesBackgroundForegroundTransitionsDuringBooksRestore() {
        val sourceOwner = object : LifecycleOwner {
            override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        }
        val gate = BackupSyncLifecycleGate { LifecycleRegistry.createUnsafe(it) }
        val seenEvents = mutableListOf<Lifecycle.Event>()
        gate.lifecycle.addObserver(LifecycleEventObserver { _, event -> seenEvents += event })
        gate.attach(sourceOwner.lifecycle)

        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        seenEvents.clear()

        gate.enterBooksRestore()
        assertTrue(gate.isRestoringBooks.value)
        // Background -> foreground mid-restore must stay completely hidden from Drive sync.
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertTrue(seenEvents.isEmpty())
        assertEquals(Lifecycle.State.RESUMED, gate.lifecycle.currentState)

        // If the app is still in background when restore ends, exit replays transition to CREATED.
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        sourceOwner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertTrue(seenEvents.isEmpty())

        gate.exitBooksRestore()
        assertFalse(gate.isRestoringBooks.value)
        assertEquals(Lifecycle.State.CREATED, gate.lifecycle.currentState)
        assertEquals(listOf(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP), seenEvents)
    }

    @Test fun dictionaryBackupAndRestoreSerializeWithDictionaryMutationCoordinatorAndBumpVersion() = runTest {
        val f = Fixture(this)
        f.archiveBytesProvider = { validDictionariesArchive() }
        val holdUpdate = CompletableDeferred<Unit>()
        val updateEntered = CompletableDeferred<Unit>()
        val updateJob = launch {
            f.dictionaryMutations.runExclusiveQueued(DictionaryMutationOperation.AutoUpdate) {
                updateEntered.complete(Unit)
                holdUpdate.await()
            }
        }
        runCurrent()
        assertTrue(updateEntered.isCompleted)

        assertTrue(f.model.restoreDictionaries(uri))
        runCurrent()
        assertEquals(listOf("validateHoshi"), f.calls)
        assertTrue(f.state.isBusy)

        holdUpdate.complete(Unit)
        runCurrent()
        updateJob.join()

        assertEquals(
            listOf("validateHoshi", "restoreDictionaries", "invalidateDictionarySettings", "rebuild"),
            f.calls,
        )
        assertEquals(1L, f.dictionaryMutations.state.value.completedChangeVersion)
        assertFalse(f.state.isBusy)
    }

    @Test fun snackbarConsumptionPreservesMessageOnlyAcrossConfigurationChanges() = runTest {
        var consumed = 0
        showBackupSnackbar(show = {}, changingConfigurations = { false }, consume = { consumed++ })
        assertEquals(1, consumed)

        // Navigation exit cancels snackbar with changingConfigurations = false -> must consume.
        consumed = 0
        val navJob = launch {
            showBackupSnackbar(show = { awaitCancellation() }, changingConfigurations = { false }, consume = { consumed++ })
        }
        runCurrent()
        navJob.cancel()
        runCurrent()
        assertEquals(1, consumed)

        // Rotation/locale change cancels snackbar with changingConfigurations = true -> must retain.
        consumed = 0
        val rotateJob = launch {
            showBackupSnackbar(show = { awaitCancellation() }, changingConfigurations = { true }, consume = { consumed++ })
        }
        runCurrent()
        rotateJob.cancel()
        runCurrent()
        assertEquals(0, consumed)
    }

    private fun checkBooksFailure(at: String, expected: List<String>) = runTest {
        val f = Fixture(this)
        val failure = IOException("failed at $at", IllegalStateException("nested cause"))
        f.onStep = { if (it == at) throw failure }
        f.model.restoreBooks(uri)
        runCurrent()
        assertEquals(expected, f.calls)
        assertFalse(f.coordinator.isRestoringBooks.value)
        f.assertFailure(booksFailure, failure, "failed at $at\nnested cause")
    }

    @Test fun validationFailureLeavesSyncUntouched() =
        checkBooksFailure("validateHoshi", listOf("validateHoshi"))

    @Test fun stopMayAlreadyHaveStoppedTheManager() =
        checkBooksFailure("stop", listOf("validateHoshi", "cancelBackgroundSync", "stop", "disable", "start"))

    @Test fun restoreFailurePreservesNestedCauseAndSkipsReset() =
        checkBooksFailure(
            "restoreBooks",
            listOf(
                "validateHoshi", "cancelBackgroundSync", "stop",
                "stopReaders", "stopPlayback", "stopTranscriptions",
                "restoreBooks", "disable", "start",
            ),
        )

    @Test fun resetFailureDisablesThenRestarts() =
        checkBooksFailure(
            "reset",
            listOf(
                "validateHoshi", "cancelBackgroundSync", "stop",
                "stopReaders", "stopPlayback", "stopTranscriptions",
                "restoreBooks", "reset", "disable", "start",
            ),
        )

    @Test fun restartFailureReplacesSuccessWithoutDisablingSync() =
        checkBooksFailure(
            "start",
            listOf(
                "validateHoshi", "cancelBackgroundSync", "stop",
                "stopReaders", "stopPlayback", "stopTranscriptions",
                "restoreBooks", "reset", "start",
            ),
        )

    @Test fun cleanupFailuresAreRecordedSeparatelyAndDoNotReplaceTheRestoreFailure() = runTest {
        val f = Fixture(this)
        val failures = listOf("restoreBooks", "disable", "start").associateWith { IOException(it) }
        f.onStep = { step -> failures[step]?.let { throw it } }
        f.model.restoreBooks(uri)
        runCurrent()
        assertEquals(
            listOf(
                "validateHoshi", "cancelBackgroundSync", "stop",
                "stopReaders", "stopPlayback", "stopTranscriptions",
                "restoreBooks", "disable", "start",
            ),
            f.calls,
        )
        val summary = UiText.Resource(booksFailure)
        assertEquals(BackupUiState(error = UiText.Joined(listOf(summary, UiText.Literal("restoreBooks")))), f.state)
        val events = diagnostics.drain()
        assertEquals(3, events.size)
        assertTrue(events.all { it.operation == summary })
        assertEquals(failures.values.toSet(), events.map { it.error }.toSet())
    }

    @Test fun cancellationBeforeDispatchReleasesReservationWithoutSideEffects() = runTest {
        val f = Fixture(this)
        val parent = coroutineContext.job
        val children = parent.children.toSet()
        f.model.restoreBooks(uri)
        val task = parent.children.single { it !in children }
        task.cancel()
        runCurrent()
        assertTrue(task.isCancelled)
        assertEquals(BackupUiState(), f.state)
        assertTrue(f.calls.isEmpty())
        assertTrue(diagnostics.drain().isEmpty())
    }

    @Test fun externalCancellationWaitsForBothCleanupStepsAndReleasesReservation() = runTest {
        val f = Fixture(this)
        lateinit var task: Job
        val release = CompletableDeferred<Unit>()
        f.onStep = {
            when (it) {
                "restoreBooks" -> {
                    task = currentCoroutineContext().job
                    awaitCancellation()
                }
                "disable" -> release.await()
                "start" -> yield()
            }
        }
        f.model.restoreBooks(uri)
        runCurrent()
        val cancellation = CancellationException("cancel backup")
        var completion: Throwable? = null
        task.invokeOnCompletion { completion = it }
        task.cancel(cancellation)
        runCurrent()
        assertEquals("disable", f.calls.last())
        assertTrue(f.state.isBusy)
        assertFalse(f.model.exportBooks(uri))
        release.complete(Unit)
        runCurrent()
        assertSame(cancellation, completion)
        assertEquals(
            listOf(
                "validateHoshi", "cancelBackgroundSync", "stop",
                "stopReaders", "stopPlayback", "stopTranscriptions",
                "restoreBooks", "disable", "start",
            ),
            f.calls,
        )
        assertFalse(f.coordinator.isRestoringBooks.value)
        assertEquals(BackupUiState(), f.state)
        assertTrue(diagnostics.drain().isEmpty())
    }

    @Test fun thrownCancellationPropagatesEvenWhenRestartFails() = runTest {
        val f = Fixture(this)
        val cancellation = CancellationException("interrupted")
        val restartFailure = IOException("restart")
        var completion: Throwable? = null
        f.onStep = {
            when (it) {
                "stop" -> {
                    currentCoroutineContext().job.invokeOnCompletion { cause -> completion = cause }
                    throw cancellation
                }
                "start" -> throw restartFailure
            }
        }
        f.model.restoreBooks(uri)
        runCurrent()
        assertSame(cancellation, completion)
        assertEquals(listOf("validateHoshi", "cancelBackgroundSync", "stop", "disable", "start"), f.calls)
        assertEquals(BackupUiState(), f.state)
        assertSame(restartFailure, diagnostics.drain().single().error)
    }

    @Test fun cancellationDuringRestartDoesNotTurnRestartFailureIntoUiError() = runTest {
        val f = Fixture(this)
        val failure = IOException("restart")
        lateinit var task: Job
        val release = CompletableDeferred<Unit>()
        f.onStep = {
            if (it == "reset") task = currentCoroutineContext().job
            if (it == "start") {
                release.await()
                throw failure
            }
        }
        f.model.restoreBooks(uri)
        runCurrent()
        task.cancel()
        release.complete(Unit)
        runCurrent()
        assertTrue(task.isCancelled)
        assertEquals(BackupUiState(), f.state)
        assertSame(failure, diagnostics.drain().single().error)
    }

    @Test fun clearedViewModelDoesNotOwnTheTaskAndRecreatedOneSharesStateAndExclusion() = runTest {
        val f = Fixture(this)
        val store = ViewModelStore().apply { put("backup", f.model) }
        val release = CompletableDeferred<Unit>()
        f.onStep = { if (it == "restoreBooks") release.await() }
        assertTrue(f.model.restoreBooks(uri))
        val busy = BackupUiState(activeOperation = BackupOperation.Restoring)
        assertFalse(f.model.restoreBooks(uri))
        assertFalse(f.model.exportDictionaries(uri))
        assertEquals(busy, f.state)
        runCurrent()
        store.clear()
        val replacement = BackupSettingsViewModel(f.coordinator)
        assertSame(f.coordinator.state, replacement.uiState)
        assertEquals(busy, replacement.uiState.value)
        assertFalse(replacement.restoreTtuBookData(uri))
        assertEquals(busy, replacement.uiState.value)
        release.complete(Unit)
        runCurrent()
        assertEquals(
            listOf(
                "validateHoshi", "cancelBackgroundSync", "stop",
                "stopReaders", "stopPlayback", "stopTranscriptions",
                "restoreBooks", "reset", "start",
            ),
            f.calls,
        )
        val result = replacement.uiState.value
        assertFalse(result.isBusy)
        assertEquals(UiText.Resource(R.string.backup_books_restored), result.snackbarMessage?.text)
        replacement.consumeSnackbar(requireNotNull(result.snackbarMessage).id)
        assertEquals(BackupUiState(), BackupSettingsViewModel(f.coordinator).uiState.value)
    }

    @Test fun retryClearsOldFailureAndStaleConsumptionCannotDismissLaterSuccess() = runTest {
        val f = Fixture(this)
        f.archiveBytesProvider = { validDictionariesArchive() }
        val failure = IOException("lookup")
        f.onStep = { if (it == "rebuild") throw failure }
        f.model.restoreDictionaries(uri)
        runCurrent()
        f.assertFailure(R.string.backup_dictionaries_restore_failed, failure)
        val replacement = BackupSettingsViewModel(f.coordinator)
        assertEquals(f.state, replacement.uiState.value)
        f.onStep = {}
        assertTrue(replacement.restoreDictionaries(uri))
        assertEquals(BackupUiState(activeOperation = BackupOperation.Restoring), f.state)
        runCurrent()
        val previous = requireNotNull(f.state.snackbarMessage)
        assertTrue(replacement.restoreDictionaries(uri))
        assertEquals(BackupUiState(activeOperation = BackupOperation.Restoring), f.state)
        runCurrent()
        val latest = requireNotNull(f.state.snackbarMessage)
        assertNotEquals(previous.id, latest.id)
        replacement.consumeSnackbar(previous.id)
        assertSame(latest, f.state.snackbarMessage)
    }

    @Test fun nonPositiveTtuCountHasNoInventedException() = runTest {
        val f = Fixture(this)
        for (count in listOf(0, -1)) {
            f.ttuCount = count
            f.model.restoreTtuBookData(uri)
            runCurrent()
            assertEquals(BackupUiState(error = UiText.Resource(R.string.backup_ttu_restore_failed)), f.state)
            assertTrue(diagnostics.drain().isEmpty())
        }
    }

    @Test fun repositoryFailuresKeepEachOperationSummaryAndOriginalException() = runTest {
        val f = Fixture(this)
        fun fail(resource: Int, archive: ByteArray = validBooksArchive(), start: BackupSettingsViewModel.(Uri) -> Boolean) {
            f.archiveBytesProvider = { archive }
            val failure = IOException("document unavailable")
            f.onStep = { if (!it.startsWith("validate")) throw failure }
            assertTrue(f.model.start(uri))
            runCurrent()
            f.assertFailure(resource, failure)
        }
        fail(R.string.backup_books_save_failed, start = BackupSettingsViewModel::exportBooks)
        fail(R.string.backup_dictionaries_save_failed, start = BackupSettingsViewModel::exportDictionaries)
        fail(R.string.backup_ttu_save_failed, start = BackupSettingsViewModel::exportTtuBookData)
        fail(R.string.backup_dictionaries_restore_failed, archive = validDictionariesArchive(), start = BackupSettingsViewModel::restoreDictionaries)
        fail(R.string.backup_ttu_restore_failed, start = BackupSettingsViewModel::restoreTtuBookData)
        assertFalse("rebuild" in f.calls)
    }
}
