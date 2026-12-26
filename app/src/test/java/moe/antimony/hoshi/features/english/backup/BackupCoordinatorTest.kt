package moe.antimony.hoshi.features.english.backup

import android.net.BackupTestUri
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import moe.antimony.hoshi.R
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

    @Before
    @After
    fun clearDiagnostics() {
        diagnostics.drain()
    }

    private inner class Fixture(scope: TestScope) {
        private val io = StandardTestDispatcher(scope.testScheduler, "backup IO")
        val calls = mutableListOf<String>()
        var onStep: suspend (String) -> Unit = {}
        var ttuCount = 1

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
            readBooks = { step("restoreBooks", it) },
            readDictionaries = { step("restoreDictionaries", it) },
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
        start: BackupSettingsViewModel.(Uri) -> Boolean,
    ) = runTest {
        val f = Fixture(this)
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
    }

    @Test fun exportBooks() = checkSuccess(
        BackupOperation.Exporting, R.string.backup_books_saved,
        listOf("exportBooks"), BackupSettingsViewModel::exportBooks,
    )

    @Test fun exportDictionaries() = checkSuccess(
        BackupOperation.Exporting, R.string.backup_dictionaries_saved,
        listOf("exportDictionaries"), BackupSettingsViewModel::exportDictionaries,
    )

    @Test fun exportTtu() = checkSuccess(
        BackupOperation.ExportingTtu, R.string.backup_ttu_saved,
        listOf("exportTtu"), BackupSettingsViewModel::exportTtuBookData,
    )

    @Test fun restoreBooks() = checkSuccess(
        BackupOperation.Restoring, R.string.backup_books_restored,
        listOf("validateHoshi", "stop", "restoreBooks", "reset", "start"), BackupSettingsViewModel::restoreBooks,
    )

    @Test fun restoreDictionaries() = checkSuccess(
        BackupOperation.Restoring, R.string.backup_dictionaries_restored,
        listOf("validateHoshi", "restoreDictionaries", "rebuild"), BackupSettingsViewModel::restoreDictionaries,
    )

    @Test fun restoreTtu() = checkSuccess(
        BackupOperation.ImportingTtu, R.string.backup_ttu_restored,
        listOf("validateTtu", "restoreTtu"), BackupSettingsViewModel::restoreTtuBookData,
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

    private fun checkBooksFailure(at: String, expected: List<String>) = runTest {
        val f = Fixture(this)
        val failure = IOException("failed at $at", IllegalStateException("nested cause"))
        f.onStep = { if (it == at) throw failure }
        f.model.restoreBooks(uri)
        runCurrent()
        assertEquals(expected, f.calls)
        f.assertFailure(booksFailure, failure, "failed at $at\nnested cause")
    }

    @Test fun validationFailureLeavesSyncUntouched() =
        checkBooksFailure("validateHoshi", listOf("validateHoshi"))

    @Test fun stopMayAlreadyHaveStoppedTheManager() =
        checkBooksFailure("stop", listOf("validateHoshi", "stop", "disable", "start"))

    @Test fun restoreFailurePreservesNestedCauseAndSkipsReset() =
        checkBooksFailure("restoreBooks", listOf("validateHoshi", "stop", "restoreBooks", "disable", "start"))

    @Test fun resetFailureDisablesThenRestarts() =
        checkBooksFailure("reset", listOf("validateHoshi", "stop", "restoreBooks", "reset", "disable", "start"))

    @Test fun restartFailureReplacesSuccessWithoutDisablingSync() =
        checkBooksFailure("start", listOf("validateHoshi", "stop", "restoreBooks", "reset", "start"))

    @Test fun cleanupFailuresAreRecordedSeparatelyAndDoNotReplaceTheRestoreFailure() = runTest {
        val f = Fixture(this)
        val failures = listOf("restoreBooks", "disable", "start").associateWith { IOException(it) }
        f.onStep = { step -> failures[step]?.let { throw it } }
        f.model.restoreBooks(uri)
        runCurrent()
        assertEquals(listOf("validateHoshi", "stop", "restoreBooks", "disable", "start"), f.calls)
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
        assertEquals(listOf("validateHoshi", "stop", "restoreBooks", "disable", "start"), f.calls)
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
        assertEquals(listOf("validateHoshi", "stop", "disable", "start"), f.calls)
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
        assertEquals(listOf("validateHoshi", "stop", "restoreBooks", "reset", "start"), f.calls)
        val result = replacement.uiState.value
        assertFalse(result.isBusy)
        assertEquals(UiText.Resource(R.string.backup_books_restored), result.snackbarMessage?.text)
        replacement.consumeSnackbar(requireNotNull(result.snackbarMessage).id)
        assertEquals(BackupUiState(), BackupSettingsViewModel(f.coordinator).uiState.value)
    }

    @Test fun retryClearsOldFailureAndStaleConsumptionCannotDismissLaterSuccess() = runTest {
        val f = Fixture(this)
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
        fun fail(resource: Int, start: BackupSettingsViewModel.(Uri) -> Boolean) {
            val failure = IOException("document unavailable")
            f.onStep = { if (!it.startsWith("validate")) throw failure }
            assertTrue(f.model.start(uri))
            runCurrent()
            f.assertFailure(resource, failure)
        }
        fail(R.string.backup_books_save_failed, BackupSettingsViewModel::exportBooks)
        fail(R.string.backup_dictionaries_save_failed, BackupSettingsViewModel::exportDictionaries)
        fail(R.string.backup_ttu_save_failed, BackupSettingsViewModel::exportTtuBookData)
        fail(R.string.backup_dictionaries_restore_failed, BackupSettingsViewModel::restoreDictionaries)
        fail(R.string.backup_ttu_restore_failed, BackupSettingsViewModel::restoreTtuBookData)
        assertFalse("rebuild" in f.calls)
    }
}
