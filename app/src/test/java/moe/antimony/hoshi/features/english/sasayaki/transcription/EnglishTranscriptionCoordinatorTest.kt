package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.BookWorkRegistry
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionClock
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EnglishTranscriptionCoordinatorTest {
    @Test
    fun blocksStartWhileJapaneseIsRunningAndSupportsDownloadConsentAndBackupRestore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-coord-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val japaneseRunning = AtomicBoolean(true)
            val savedMatches = ArrayList<SasayakiMatchData>()
            val existingSrtMatch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "External SRT", 0, 0, 11)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val repo = FakeEnglishRepo(store, currentMatch = existingSrtMatch, savedMatches = savedMatches)
            val backend = FakeEnglishBackend(requireDownloadBytes = 66_000_000L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { japaneseRunning.get() },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            // Cross-language mutual exclusion: cannot start while Japanese transcription runs.
            assertFalse(coordinator.start(bookRoot, "file:///book.m4b", SasayakiTranscriptionPreset.Balanced))

            // Once Japanese finishes, English starts and pauses at AwaitingDownload.
            japaneseRunning.set(false)
            assertTrue(coordinator.start(bookRoot, "file:///book.m4b", SasayakiTranscriptionPreset.Balanced))
            appScope.advanceUntilIdle()
            assertEquals(SasayakiTranscriptionStage.AwaitingDownload, coordinator.state.value.stage)
            assertEquals(66_000_000L, coordinator.state.value.downloadBytes)

            coordinator.confirmDownload(bookRoot)
            appScope.advanceUntilIdle()

            val done = coordinator.state.first { !it.running }
            assertEquals(SasayakiTranscriptionStage.Idle, done.stage)
            assertTrue(done.hasTranscript)
            assertNotNull(done.match)
            assertEquals(SasayakiMatchSource.Transcription, done.match!!.source)
            assertEquals(listOf("file:///book.m4b"), repo.finalSources)
            assertEquals(1, savedMatches.size)
            assertTrue(repo.hasRestorablePreviousSubtitles(bookRoot))

            // Previous external SRT backup was automatically saved atomically and can be restored.
            val restored = coordinator.restorePreviousMatch(bookRoot)
            assertEquals(existingSrtMatch, restored)
            assertEquals(2, savedMatches.size)
            assertEquals(existingSrtMatch, savedMatches.last())
            assertFalse(repo.hasRestorablePreviousSubtitles(bookRoot))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cancellingDownloadPreservesEarlierCheckpointWithoutResettingLog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-dl-cancel-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val priorSeg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2_000L,
                rawStartMs = 100L,
                rawEndMs = 1_800L,
                tokens = listOf(" Earlier", " audio", "."),
                tokenTimesMs = listOf(120L, 500L, 1_000L),
            )
            val initBytes = store.prepareLog(bookRoot, null)
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(priorSeg),
                previousCommittedBytes = initBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///old.m4b",
                    durationSeconds = 20.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                    epubFingerprint = "fp-1",
                ),
            )

            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store, currentMatch = null, savedMatches = savedMatches, fingerprint = "fp-1")
            val backend = FakeEnglishBackend(requireDownloadBytes = 66_000_000L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///new.m4b"))
            appScope.advanceUntilIdle()
            assertEquals(SasayakiTranscriptionStage.AwaitingDownload, coordinator.state.value.stage)

            coordinator.pause(bookRoot)
            appScope.advanceUntilIdle()

            assertEquals(0, repo.prepareLogCalls)
            val intact = store.load(bookRoot, expectedEpubFingerprint = "fp-1")
            assertNotNull("Prior checkpoint must remain intact when download is cancelled", intact)
            assertEquals("file:///old.m4b", intact!!.state.source)
            assertEquals(listOf(priorSeg), intact.segments)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun finalEmptyAlignmentRejectsStaleIncrementalMatchAndPreservesExistingMatch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-empty-final-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val savedMatches = ArrayList<SasayakiMatchData>()
            val existingSrtMatch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "Good SRT", 0, 0, 8)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val repo = FakeEnglishRepo(
                store = store,
                currentMatch = existingSrtMatch,
                savedMatches = savedMatches,
                alignFinalOverride = { SasayakiMatchData(emptyList(), unmatched = 1, source = SasayakiMatchSource.Transcription) },
            )
            val backend = FakeEnglishBackend(requireDownloadBytes = 0L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///wrong-book.m4b"))
            appScope.advanceUntilIdle()

            val done = coordinator.state.first { !it.running }
            assertEquals(SasayakiTranscriptionStage.Idle, done.stage)
            assertNull("Stale incremental match must be cleared when final alignment finds nothing", done.match)
            assertNotNull("Empty final alignment must surface a book-match error", done.error)
            assertTrue("Existing SRT match must not be overwritten by rejected run", savedMatches.isEmpty())
            assertEquals(existingSrtMatch, repo.currentMatchSnapshot)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun freshExternalSubtitlesRetireStaleBackupAndBlockRestore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-stale-backup-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val savedMatches = ArrayList<SasayakiMatchData>()
            val srtA = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "SRT A", 0, 0, 5)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val srtB = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "SRT B", 0, 0, 5)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val repo = FakeEnglishRepo(store, currentMatch = srtA, savedMatches = savedMatches)
            val backend = FakeEnglishBackend(requireDownloadBytes = 0L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()
            assertTrue(repo.hasRestorablePreviousSubtitles(bookRoot))

            // User imports a brand-new external subtitle file B.
            repo.saveMatch(bookRoot, srtB, "test-fp")
            assertFalse(repo.hasRestorablePreviousSubtitles(bookRoot))
            assertNull(coordinator.restorePreviousMatch(bookRoot))
            assertEquals(srtB, repo.currentMatchSnapshot)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun bookWorkRegistryDeleteCancelsTranscriptionSuppressesFinalWriteAndPreservesExistingBackupAndCheckpoint() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-del-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val priorSrt = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "Prior SRT", 0, 0, 9)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            store.savePreviousMatchBackup(bookRoot, priorSrt, epubFingerprint = "test-fp", replacedMatchSha256 = "sha-old")
            val savedMatches = ArrayList<SasayakiMatchData>()
            val workRegistry = BookWorkRegistry()
            val holdGate = CompletableDeferred<Unit>()
            val enteredBackend = CompletableDeferred<Unit>()
            val repo = FakeEnglishRepo(store, currentMatch = null, savedMatches = savedMatches)
            val backend = FakeEnglishBackend(
                requireDownloadBytes = 0L,
                entered = enteredBackend,
                hold = holdGate,
            )
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = workRegistry,
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()
            assertTrue(enteredBackend.isCompleted)

            // Trigger BookWorkRegistry.delete (also used for local EPUB removal, sync replacement, or aborted delete).
            workRegistry.delete(bookRoot) { }
            appScope.advanceUntilIdle()

            assertEquals(SasayakiTranscriptionStage.Idle, coordinator.state.value.stage)
            assertTrue("Cancelled work must not receive final match write", savedMatches.isEmpty())
            assertFalse(coordinator.state.value.hasTranscript)
            assertNull(coordinator.state.value.match)
            assertEquals("BookWorkRegistry cancel callback must not prematurely wipe book data", 0, repo.clearAllBookDataCalls)
            assertEquals(
                "Previous subtitle backup must survive non-permanent BookWorkRegistry.delete",
                priorSrt,
                store.loadPreviousMatchBackup(bookRoot, "test-fp"),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun orderedParallelPipelinePreservesSequenceOrderBoundsInFlightAndPropagatesFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val emitted = ArrayList<Int>()
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val maxObservedInFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val gateZero = CompletableDeferred<Unit>()

        val job = launch(dispatcher) {
            runOrderedParallelPipeline<Int, Int>(
                workerCount = 3,
                maxInFlight = 4,
                producerDispatcher = dispatcher,
                workerDispatcher = dispatcher,
                produce = { submit ->
                    for (i in 0 until 10) {
                        submit(i)
                    }
                },
                process = { value ->
                    val current = inFlight.incrementAndGet()
                    maxObservedInFlight.accumulateAndGet(current, ::maxOf)
                    try {
                        if (value == 0) gateZero.await()
                        value * 10
                    } finally {
                        inFlight.decrementAndGet()
                    }
                },
                onReadyBatch = { batch ->
                    emitted.addAll(batch)
                },
            )
        }

        // Let workers finish items 1..3 while item 0 is blocked; nothing may be emitted out-of-order,
        // and total acquired permits must never exceed maxInFlight=4.
        advanceUntilIdle()
        assertTrue("Items must not emit out of order before seq 0 finishes", emitted.isEmpty())
        assertTrue("In-flight workers must remain bounded by maxInFlight=4", maxObservedInFlight.get() <= 4)

        gateZero.complete(Unit)
        advanceUntilIdle()
        job.join()
        assertEquals((0 until 10).map { it * 10 }, emitted)

        // Verify worker failure aborts pipeline cleanly instead of hanging.
        var failed = false
        try {
            runOrderedParallelPipeline<Int, Int>(
                workerCount = 2,
                maxInFlight = 4,
                producerDispatcher = dispatcher,
                workerDispatcher = dispatcher,
                produce = { submit ->
                    for (i in 0 until 6) submit(i)
                },
                process = { value ->
                    if (value == 2) throw java.io.IOException("Simulated worker failure")
                    value
                },
                onReadyBatch = {},
            )
        } catch (_: java.io.IOException) {
            failed = true
        }
        assertTrue("Worker failure must propagate cleanly", failed)

        // Verify LinkageError in worker also propagates cleanly without hanging.
        var linkageFailed = false
        try {
            runOrderedParallelPipeline<Int, Int>(
                workerCount = 2,
                maxInFlight = 4,
                producerDispatcher = dispatcher,
                workerDispatcher = dispatcher,
                produce = { submit ->
                    for (i in 0 until 4) submit(i)
                },
                process = { value ->
                    if (value == 1) throw UnsatisfiedLinkError("Simulated JNI linkage failure")
                    value
                },
                onReadyBatch = {},
            )
        } catch (_: UnsatisfiedLinkError) {
            linkageFailed = true
        }
        assertTrue("Worker LinkageError must propagate cleanly", linkageFailed)
    }

    @Test
    fun prepareLogDoesNotDeletePreviousSegmentsBeforeFirstBatchCommits() {
        val tempDir = Files.createTempDirectory("en-asr-atomic-replace").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val seg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2_000L,
                rawStartMs = 100L,
                rawEndMs = 1_800L,
                tokens = listOf(" Original", " text", "."),
                tokenTimesMs = listOf(120L, 600L, 1_000L),
            )
            val initBytes = store.prepareLog(bookRoot, null)
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg),
                previousCommittedBytes = initBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "model-v1",
                    source = "file:///old.m4b",
                    durationSeconds = 30.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                ),
            )

            // Preparing a fresh replacement log must NOT destroy the prior segments before commitBatch succeeds.
            assertEquals(0L, store.prepareLog(bookRoot, null))
            val intact = store.load(bookRoot)
            assertNotNull("Prior checkpoint must remain readable if replacement aborts before commitBatch", intact)
            assertEquals(listOf(seg), intact!!.segments)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private class FakeEnglishBackend(
        private val requireDownloadBytes: Long,
        private val entered: CompletableDeferred<Unit>? = null,
        private val hold: CompletableDeferred<Unit>? = null,
        private val audioFingerprintProvider: () -> String? = { null },
    ) : EnglishTranscriptionBackend {
        override val modelId: String = "test-en-model"
        override val isAbiSupported: Boolean = true
        var transcribeCalls: Int = 0
            private set

        override suspend fun duration(source: String): Double = 20.0

        override suspend fun audioFingerprint(source: String): String? = audioFingerprintProvider()

        override suspend fun transcribe(
            source: String,
            fromSample: Long,
            preset: SasayakiTranscriptionPreset,
            initialVadNoiseFloorDb: Double?,
            onDownloadRequired: suspend (Long) -> Unit,
            onDownload: suspend (Double) -> Unit,
            onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
        ) {
            transcribeCalls += 1
            if (requireDownloadBytes > 0L) {
                onDownloadRequired(requireDownloadBytes)
                onDownload(0.5)
                onDownload(1.0)
            }
            entered?.complete(Unit)
            val seg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 3_000L,
                rawStartMs = 100L,
                rawEndMs = 2_800L,
                tokens = listOf(" Hello", " world", "."),
                tokenTimesMs = listOf(120L, 700L, 1_400L),
            )
            onBatch(EnglishTranscriptionBatch(listOf(seg), 48_000L, 3.0, vadNoiseFloorDb = -64.0))
            hold?.await()
            onBatch(EnglishTranscriptionBatch(emptyList(), 320_000L, 20.0, vadNoiseFloorDb = -64.0))
        }
    }

    private class FakeEnglishRepo(
        private val store: EnglishTranscriptStore,
        private var currentMatch: SasayakiMatchData?,
        private val savedMatches: MutableList<SasayakiMatchData>,
        private val fingerprint: String? = "test-fp",
        private val alignIncrementalOverride: (suspend (List<EnglishTranscribedSegment>) -> SasayakiMatchData)? = null,
        private val alignFinalOverride: (suspend (List<EnglishTranscribedSegment>) -> SasayakiMatchData)? = null,
        private val failCommitWhenComplete: Boolean = false,
        private val deleteModelResult: Boolean = true,
        private val modelBytes: Long = 0L,
    ) : EnglishTranscriptionRepository {
        val finalSources = mutableListOf<String?>()
        var prepareLogCalls: Int = 0
            private set
        var clearAllBookDataCalls: Int = 0
            private set
        val currentMatchSnapshot: SasayakiMatchData?
            get() = currentMatch

        override suspend fun bookFingerprint(root: File): String? = fingerprint
        override suspend fun loadState(root: File) = store.loadState(root, expectedEpubFingerprint = fingerprint)
        override suspend fun hasAnyTranscriptFiles(root: File): Boolean = store.hasAnyCheckpointFiles(root)
        override suspend fun loadTranscript(root: File) = store.loadStrict(root, expectedEpubFingerprint = fingerprint)
        override suspend fun loadCurrentMatch(root: File): SasayakiMatchData? = currentMatch
        override suspend fun prepareLog(root: File, existing: EnglishTranscriptCheckpointState?): Long {
            prepareLogCalls += 1
            return store.prepareLog(root, existing)
        }
        override suspend fun commitBatch(
            root: File,
            appendedSegments: List<EnglishTranscribedSegment>,
            previousCommittedBytes: Long,
            nextStateWithoutBytes: EnglishTranscriptCheckpointState,
        ): EnglishTranscriptCheckpointState {
            if (failCommitWhenComplete && nextStateWithoutBytes.complete) {
                throw IOException("Simulated final checkpoint disk error")
            }
            return store.commitBatch(root, appendedSegments, previousCommittedBytes, nextStateWithoutBytes)
        }
        override suspend fun clearTranscript(root: File) = store.clear(root)
        override suspend fun clearAllBookData(root: File) {
            clearAllBookDataCalls += 1
            store.clearAllBookData(root)
        }
        override suspend fun saveMatch(
            root: File,
            match: SasayakiMatchData,
            expectedEpubFingerprint: String,
            isFinalPass: Boolean,
        ): Boolean {
            if (expectedEpubFingerprint != fingerprint) return false
            val existing = currentMatch
            if (!isFinalPass && existing != null && existing.matches.isNotEmpty()) {
                return false
            }
            if (match.source == SasayakiMatchSource.Transcription &&
                existing != null &&
                existing.source == SasayakiMatchSource.Subtitles &&
                existing.matches.isNotEmpty()
            ) {
                store.savePreviousMatchBackup(root, existing, epubFingerprint = fingerprint)
            }
            currentMatch = match
            savedMatches.add(match)
            return true
        }
        override suspend fun hasRestorablePreviousSubtitles(root: File): Boolean {
            val backup = store.loadPreviousMatchBackup(root, expectedEpubFingerprint = fingerprint) ?: return false
            if (backup.matches.isEmpty()) return false
            val current = currentMatch
            if (current != null && current.source != SasayakiMatchSource.Transcription) {
                store.clearPreviousMatchBackup(root)
                return false
            }
            return current?.source == SasayakiMatchSource.Transcription
        }
        override suspend fun restorePreviousMatch(root: File): SasayakiMatchData? {
            val current = currentMatch
            if (current == null || current.source != SasayakiMatchSource.Transcription) {
                store.clearPreviousMatchBackup(root)
                return null
            }
            val backup = store.loadPreviousMatchBackup(root, expectedEpubFingerprint = fingerprint) ?: return null
            currentMatch = backup
            savedMatches.add(backup)
            store.clearPreviousMatchBackup(root)
            return backup
        }
        override suspend fun downloadedModelBytes(): Long = modelBytes
        override suspend fun deleteDownloadedModels(): Boolean = deleteModelResult
        override suspend fun openAlignment(root: File) = object : EnglishTranscriptionAlignmentSession {
            override suspend fun alignIncremental(segments: List<EnglishTranscribedSegment>) =
                alignIncrementalOverride?.invoke(segments) ?: buildMatch(segments)
            override suspend fun alignFinal(segments: List<EnglishTranscribedSegment>, audioSource: String?): SasayakiMatchData {
                finalSources.add(audioSource)
                return alignFinalOverride?.invoke(segments) ?: buildMatch(segments)
            }
            private fun buildMatch(segments: List<EnglishTranscribedSegment>) = SasayakiMatchData(
                matches = segments.mapIndexed { idx, s ->
                    SasayakiMatch("0-${idx * 10}", s.rawStartMs / 1000.0, s.rawEndMs / 1000.0, s.text.trim(), 0, idx * 10, 10)
                },
                unmatched = 0,
                source = SasayakiMatchSource.Transcription,
            )
        }
    }

    @Test
    fun finalAlignmentExceptionClearsStaleIncrementalMatchAndSkipsSave() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-final-throw-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val savedMatches = ArrayList<SasayakiMatchData>()
            val existingSrtMatch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "Existing SRT", 0, 0, 12)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val repo = FakeEnglishRepo(
                store = store,
                currentMatch = existingSrtMatch,
                savedMatches = savedMatches,
                alignFinalOverride = { throw IllegalStateException("Simulated EPUB parse error on final pass") },
            )
            val backend = FakeEnglishBackend(requireDownloadBytes = 0L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()

            val done = coordinator.state.first { !it.running }
            assertEquals(SasayakiTranscriptionStage.Idle, done.stage)
            assertNull("Stale incremental match must be cleared when final alignment throws", done.match)
            assertNotNull("Final alignment failure must surface an error", done.error)
            assertTrue("Stale incremental match must not overwrite disk on final alignment failure", savedMatches.isEmpty())
            assertEquals(existingSrtMatch, repo.currentMatchSnapshot)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rematchOnCompletedTranscriptSkipsRedundantCheckpointRewrite() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-rematch-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val seg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 3_000L,
                rawStartMs = 100L,
                rawEndMs = 2_800L,
                tokens = listOf(" Hello", " world", "."),
                tokenTimesMs = listOf(120L, 700L, 1_400L),
            )
            val initialBytes = store.prepareLog(bookRoot, null)
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg),
                previousCommittedBytes = initialBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///book.m4b",
                    durationSeconds = 20.0,
                    resumeSample = 320_000L,
                    throughSeconds = 20.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = true,
                    epubFingerprint = "test-fp",
                ),
            )
            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = savedMatches)
            val backend = FakeEnglishBackend(requireDownloadBytes = 0L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()

            val done = coordinator.state.first { !it.running }
            assertEquals(SasayakiTranscriptionStage.Idle, done.stage)
            assertNull(done.error)
            assertEquals(0, repo.prepareLogCalls)
            assertEquals(listOf("file:///book.m4b"), repo.finalSources)
            assertEquals(1, savedMatches.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deletionInterruptsFinalAlignmentInsideNonCancellableCleanup() = checkFinalCancellation(delete = true)

    @Test
    fun pauseInterruptsFinalAlignmentAndKeepsCompleteTranscript() = checkFinalCancellation(delete = false)

    private fun checkFinalCancellation(delete: Boolean) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val temp = Files.createTempDirectory("en-delete-final").toFile()
        try {
            val root = File(temp, "book").apply { mkdirs() }
            val registry = BookWorkRegistry()
            val writes = mutableListOf<SasayakiMatchData>()
            var stopped = false
            val repo = FakeEnglishRepo(EnglishTranscriptStore(File(temp, "log")), null, writes,
                alignFinalOverride = {
                    try { awaitCancellation() } finally { stopped = true }
                },
            )
            val coordinator = EnglishTranscriptionCoordinator(
                FakeEnglishBackend(0), repo, registry, { false }, this, dispatcher,
            )
            assertTrue(coordinator.start(root, "content://local/audio"))
            advanceUntilIdle()
            assertEquals(listOf("content://local/audio"), repo.finalSources)
            assertEquals(SasayakiTranscriptionStage.Aligning, coordinator.state.value.stage)
            if (delete) registry.delete(root) {} else coordinator.pause(root)
            advanceUntilIdle()
            assertTrue(stopped)
            assertTrue(writes.isEmpty())
            assertNull(coordinator.state.value.error)
            assertFalse(coordinator.state.value.running)
            assertEquals(0, repo.clearAllBookDataCalls)
            assertTrue("Committed checkpoint must not be destroyed by registry cancel", repo.loadTranscript(root)?.isComplete == true)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun finalCheckpointFailureClearsStaleIncrementalMatchAndSkipsSave() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-final-ckpt-fail-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val savedMatches = ArrayList<SasayakiMatchData>()
            val existingSrt = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "Existing SRT", 0, 0, 12)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val repo = FakeEnglishRepo(
                store = store,
                currentMatch = existingSrt,
                savedMatches = savedMatches,
                failCommitWhenComplete = true,
            )
            val backend = FakeEnglishBackend(requireDownloadBytes = 0L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()

            val done = coordinator.state.first { !it.running }
            assertEquals(SasayakiTranscriptionStage.Idle, done.stage)
            assertNull("Stale incremental match must be cleared when final checkpoint write throws", done.match)
            assertNotNull(done.error)
            assertTrue("Stale incremental match must not be written after checkpoint failure", savedMatches.isEmpty())
            assertEquals(existingSrt, repo.currentMatchSnapshot)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pausingIncompleteNewModelRunPreservesExistingCompletedMatchOnDisk() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-upgrade-pause-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val savedMatches = ArrayList<SasayakiMatchData>()
            val existingCompletedMatch = SasayakiMatchData(
                matches = listOf(
                    SasayakiMatch("0-0", 0.0, 2.0, "Completed prior transcription.", 0, 0, 29),
                ),
                unmatched = 0,
                source = SasayakiMatchSource.Transcription,
            )
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val repo = FakeEnglishRepo(store = store, currentMatch = existingCompletedMatch, savedMatches = savedMatches)
            val backend = FakeEnglishBackend(requireDownloadBytes = 0L, entered = entered, hold = hold)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()
            assertTrue(entered.isCompleted)

            // Pause mid-run before the new engine completes.
            coordinator.pause(bookRoot)
            appScope.advanceUntilIdle()

            val done = coordinator.state.first { !it.running }
            assertEquals(SasayakiTranscriptionStage.Idle, done.stage)
            assertTrue("Paused incomplete run must not overwrite existing completed match on disk", savedMatches.isEmpty())
            assertEquals(existingCompletedMatch, repo.currentMatchSnapshot)
            // Partial Verdandi checkpoint must still be saved for later resume.
            val ckpt = store.load(bookRoot, expectedEpubFingerprint = "test-fp")
            assertNotNull(ckpt)
            assertFalse(ckpt!!.isComplete)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pauseAfterIdleIsNoOpAndPersistsSilenceOnlyProgressOnResume() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-silence-pause-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val seg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2_000L,
                rawStartMs = 100L,
                rawEndMs = 1_800L,
                tokens = listOf(" Hello", "."),
                tokenTimesMs = listOf(120L, 600L),
            )
            // Seed an incomplete checkpoint at 2s.
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg),
                previousCommittedBytes = store.prepareLog(bookRoot, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///book.m4b",
                    durationSeconds = 120.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                    epubFingerprint = "test-fp",
                    vadNoiseFloorDb = -60.0,
                ),
            )
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val silenceBackend = object : EnglishTranscriptionBackend {
                override val modelId = "test-en-model"
                override val isAbiSupported = true
                override suspend fun duration(source: String) = 120.0
                override suspend fun transcribe(
                    source: String,
                    fromSample: Long,
                    preset: SasayakiTranscriptionPreset,
                    initialVadNoiseFloorDb: Double?,
                    onDownloadRequired: suspend (Long) -> Unit,
                    onDownload: suspend (Double) -> Unit,
                    onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
                ) {
                    // Emit silence-only progress (0 new segments) advancing resumeSample & noise floor.
                    onBatch(EnglishTranscriptionBatch(emptyList(), 640_000L, 40.0, vadNoiseFloorDb = -72.0))
                    entered.complete(Unit)
                    hold.await()
                }
            }
            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = savedMatches)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = silenceBackend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )

            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()
            assertTrue(entered.isCompleted)

            coordinator.pause(bookRoot)
            appScope.advanceUntilIdle()
            assertEquals(SasayakiTranscriptionStage.Idle, coordinator.state.value.stage)

            // Silence-only progress must be persisted to disk (M2).
            val resumed = store.load(bookRoot, expectedEpubFingerprint = "test-fp")
            assertNotNull(resumed)
            assertEquals(640_000L, resumed!!.resumeSample)
            assertEquals(40.0, resumed.throughSeconds, 1e-6)
            assertEquals(-72.0, resumed.state.vadNoiseFloorDb!!, 1e-6)

            // Calling pause() after task is already Idle must NEVER resurrect stage to Pausing (M1).
            coordinator.pause(bookRoot)
            assertEquals(SasayakiTranscriptionStage.Idle, coordinator.state.value.stage)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun bookDeletionInterruptsIncrementalAlignmentDuringPauseCleanup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val temp = Files.createTempDirectory("en-delete-pause-align").toFile()
        try {
            val root = File(temp, "book").apply { mkdirs() }
            val registry = BookWorkRegistry()
            val writes = mutableListOf<SasayakiMatchData>()
            val firstAlignDone = CompletableDeferred<Unit>()
            val secondBatchDelivered = CompletableDeferred<Unit>()
            val holdBackend = CompletableDeferred<Unit>()
            val cleanupAlignStarted = CompletableDeferred<Unit>()
            var alignCalls = 0
            var cleanupAlignCancelled = false
            val repo = FakeEnglishRepo(
                store = EnglishTranscriptStore(File(temp, "log")),
                currentMatch = null,
                savedMatches = writes,
                alignIncrementalOverride = { segs ->
                    alignCalls += 1
                    if (alignCalls == 1) {
                        firstAlignDone.complete(Unit)
                        SasayakiMatchData(
                            matches = listOf(SasayakiMatch("0-0", 0.0, 2.0, segs.first().text.trim(), 0, 0, 10)),
                            unmatched = 0,
                            source = SasayakiMatchSource.Transcription,
                        )
                    } else {
                        cleanupAlignStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cleanupAlignCancelled = true
                        }
                    }
                },
            )
            val twoBatchBackend = object : EnglishTranscriptionBackend {
                override val modelId = "test-en-model"
                override val isAbiSupported = true
                override suspend fun duration(source: String) = 30.0
                override suspend fun transcribe(
                    source: String,
                    fromSample: Long,
                    preset: SasayakiTranscriptionPreset,
                    initialVadNoiseFloorDb: Double?,
                    onDownloadRequired: suspend (Long) -> Unit,
                    onDownload: suspend (Double) -> Unit,
                    onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
                ) {
                    val seg1 = EnglishTranscribedSegment(0L, 2_000L, 100L, 1_800L, listOf(" First", "."), listOf(120L, 600L))
                    onBatch(EnglishTranscriptionBatch(listOf(seg1), 32_000L, 2.0))
                    firstAlignDone.await()
                    val seg2 = EnglishTranscribedSegment(3_000L, 5_000L, 3_100L, 4_800L, listOf(" Second", "."), listOf(3_200L, 4_000L))
                    onBatch(EnglishTranscriptionBatch(listOf(seg2), 80_000L, 5.0))
                    secondBatchDelivered.complete(Unit)
                    holdBackend.await()
                }
            }
            // Fixed clock keeps align throttle active after call #1 so call #2 ONLY runs during pause cleanup!
            val coordinator = EnglishTranscriptionCoordinator(
                backend = twoBatchBackend,
                repository = repo,
                workRegistry = registry,
                isJapaneseRunning = { false },
                scope = this,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            assertTrue(coordinator.start(root, "file:///book.m4b"))
            runCurrent()
            assertTrue(firstAlignDone.isCompleted)
            assertTrue(secondBatchDelivered.isCompleted)
            assertEquals(1, alignCalls)
            assertFalse("Cleanup alignment must not start before pause", cleanupAlignStarted.isCompleted)

            // Pause triggers NonCancellable cleanup (stage = Aligning) which invokes alignIncremental call #2.
            coordinator.pause(root)
            runCurrent()
            assertTrue(cleanupAlignStarted.isCompleted)
            assertEquals(SasayakiTranscriptionStage.Aligning, coordinator.state.value.stage)

            // Deleting the book while alignIncremental is suspended inside NonCancellable must interrupt it immediately (M3).
            registry.delete(root) {}
            advanceUntilIdle()
            assertTrue("Deletion must interrupt incremental alignment during pause cleanup", cleanupAlignCancelled)
            assertFalse(coordinator.state.value.running)
            assertTrue(writes.isEmpty())
            assertEquals(0, repo.clearAllBookDataCalls)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun matchStorageProtectsCorruptMatchAndRefusesToOverwriteNakuruBackup() = runTest {
        val tempDir = Files.createTempDirectory("en-asr-match-storage-test").toFile()
        try {
            val books = BookRepository(tempDir)
            val bookRoot = books.createBookDirectory("bilingual-book")
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val srt = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "External SRT", 0, 0, 12)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val englishMatch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0-0", 0.0, 2.0, "English Verdandi", 0, 0, 16)),
                unmatched = 0,
                source = SasayakiMatchSource.Transcription,
            )
            val englishRematch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0-0", 0.1, 2.1, "English Verdandi Rematch", 0, 0, 24)),
                unmatched = 0,
                source = SasayakiMatchSource.Transcription,
            )
            val nakuruMatch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0-0", 0.0, 2.0, "日本語ナクル文字起こし", 0, 0, 11)),
                unmatched = 0,
                source = SasayakiMatchSource.Transcription,
            )

            // 1. Seed external SRT, overwrite with English transcription -> backup created and restorable.
            books.saveSasayakiMatch(bookRoot, srt)
            assertTrue(EnglishTranscriptionMatchStorage.saveMatch(books, store, bookRoot, englishMatch, "fp-1", isFinalPass = true))
            assertTrue(EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(books, store, bookRoot, "fp-1"))

            // 2. Re-matching in English keeps the original SRT backup valid and re-binds its SHA to the new English match.
            assertTrue(EnglishTranscriptionMatchStorage.saveMatch(books, store, bookRoot, englishRematch, "fp-1", isFinalPass = true))
            assertTrue(EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(books, store, bookRoot, "fp-1"))

            // 3. Corrupt sasayaki_match.json must NEVER delete the valid backup and saveMatch must fail closed (H4).
            val matchFile = File(bookRoot, "sasayaki_match.json")
            val validJson = matchFile.readText(Charsets.UTF_8)
            matchFile.writeText("{ corrupt json", Charsets.UTF_8)
            assertFalse(EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(books, store, bookRoot, "fp-1"))
            assertNotNull("Corrupt match file must not erase the SRT backup", store.loadPreviousMatchBackup(bookRoot, "fp-1"))
            var saveThrew = false
            try {
                EnglishTranscriptionMatchStorage.saveMatch(books, store, bookRoot, englishMatch, "fp-1", isFinalPass = true)
            } catch (_: EnglishTranscriptionException) {
                saveThrew = true
            }
            assertTrue("saveMatch must throw Storage error instead of clobbering unreadable match", saveThrew)
            var restoreThrew = false
            try {
                EnglishTranscriptionMatchStorage.restorePreviousMatch(books, store, bookRoot, "fp-1")
            } catch (_: EnglishTranscriptionException) {
                restoreThrew = true
            }
            assertTrue("restorePreviousMatch must throw Storage error without deleting backup", restoreThrew)
            assertNotNull(store.loadPreviousMatchBackup(bookRoot, "fp-1"))

            // Restore valid JSON and verify backup is still alive!
            matchFile.writeText(validJson, Charsets.UTF_8)
            assertTrue(EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(books, store, bookRoot, "fp-1"))

            // 4. Japanese Nakuru replaces sasayaki_match.json -> English backup MUST fail closed and NEVER overwrite Nakuru (T1-#4).
            books.saveSasayakiMatch(bookRoot, nakuruMatch)
            assertFalse(EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(books, store, bookRoot, "fp-1"))
            assertNull(EnglishTranscriptionMatchStorage.restorePreviousMatch(books, store, bookRoot, "fp-1"))
            assertEquals(nakuruMatch, books.loadSasayakiMatch(bookRoot))

            // 5. Legacy un-hashed backup (replacedMatchSha256 == null) must fail closed on Nakuru WITHOUT deleting backup (#1).
            store.savePreviousMatchBackup(bookRoot, srt, epubFingerprint = "fp-1", replacedMatchSha256 = null)
            assertFalse(EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(books, store, bookRoot, "fp-1"))
            assertNull(EnglishTranscriptionMatchStorage.restorePreviousMatch(books, store, bookRoot, "fp-1"))
            assertEquals(nakuruMatch, books.loadSasayakiMatch(bookRoot))
            assertNotNull("Legacy backup file must be retained rather than deleted", store.loadPreviousMatchBackup(bookRoot, "fp-1"))

            // 6. Mid-transition crash during 2-phase rematch (pendingReplacedMatchSha256 == sha(englishRematch)) still restores cleanly (#2).
            books.saveSasayakiMatch(bookRoot, englishRematch)
            store.savePreviousMatchBackup(
                bookRoot = bookRoot,
                match = srt,
                epubFingerprint = "fp-1",
                replacedMatchSha256 = store.matchSha256(englishMatch),
                pendingReplacedMatchSha256 = store.matchSha256(englishRematch),
            )
            assertTrue(EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(books, store, bookRoot, "fp-1"))
            assertEquals(srt, EnglishTranscriptionMatchStorage.restorePreviousMatch(books, store, bookRoot, "fp-1"))
            assertEquals(srt, books.loadSasayakiMatch(bookRoot))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun viewModelRevertsReaderToPersistedMatchOrNullOnFinalFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("en-asr-vm-revert-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val existingSrt = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "Intact Disk SRT", 0, 0, 15)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            val savedMatches = ArrayList<SasayakiMatchData>()
            val holdBackend = CompletableDeferred<Unit>()
            val enteredBackend = CompletableDeferred<Unit>()
            val repo = FakeEnglishRepo(
                store = store,
                currentMatch = existingSrt,
                savedMatches = savedMatches,
                alignFinalOverride = { SasayakiMatchData(emptyList(), unmatched = 1, source = SasayakiMatchSource.Transcription) },
            )
            val backend = FakeEnglishBackend(0L, entered = enteredBackend, hold = holdBackend)
            val appScope = TestScope(dispatcher)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            val pushedMatches = ArrayList<SasayakiMatchData?>()
            val vm = EnglishTranscriptionViewModel(
                coordinator = coordinator,
                repository = repo,
                japaneseRunningFlow = MutableStateFlow(false),
                isJapaneseRunning = { false },
                coroutineScope = appScope,
            )
            vm.bind(bookRoot, "file:///book.m4b", SasayakiMatchSource.Subtitles) { pushedMatches.add(it) }
            appScope.advanceUntilIdle()

            // Start run -> incremental match is pushed to Reader while running.
            assertTrue("Expected canStart=true before start(), got ${vm.uiState.value}", vm.uiState.value.canStart)
            vm.start()
            appScope.advanceUntilIdle()
            assertTrue("Expected backend to start; vm=${vm.uiState.value} coord=${coordinator.state.value}", enteredBackend.isCompleted)
            assertEquals(1, pushedMatches.size)
            assertEquals(SasayakiMatchSource.Transcription, pushedMatches.last()?.source)

            // Release backend -> final alignment returns empty -> Reader reverts to existingSrt (M4).
            holdBackend.complete(Unit)
            appScope.advanceUntilIdle()
            assertEquals("Reader must revert to intact persisted SRT when final match is discarded", existingSrt, pushedMatches.last())

            // Now test a brand-new book with NO prior match on disk -> Reader must receive null to clear temporary cues (#4).
            val freshBookRoot = File(tempDir, "fresh-book").apply { mkdirs() }
            val holdFresh = CompletableDeferred<Unit>()
            val enteredFresh = CompletableDeferred<Unit>()
            val freshRepo = FakeEnglishRepo(
                store = store,
                currentMatch = null,
                savedMatches = ArrayList(),
                alignFinalOverride = { SasayakiMatchData(emptyList(), unmatched = 1, source = SasayakiMatchSource.Transcription) },
            )
            val freshCoord = EnglishTranscriptionCoordinator(
                backend = FakeEnglishBackend(0L, entered = enteredFresh, hold = holdFresh),
                repository = freshRepo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            val freshPushed = ArrayList<SasayakiMatchData?>()
            val freshVm = EnglishTranscriptionViewModel(
                coordinator = freshCoord,
                repository = freshRepo,
                japaneseRunningFlow = MutableStateFlow(false),
                isJapaneseRunning = { false },
                coroutineScope = appScope,
            )
            freshVm.bind(freshBookRoot, "file:///fresh.m4b", null) { freshPushed.add(it) }
            appScope.advanceUntilIdle()
            freshVm.start()
            appScope.advanceUntilIdle()
            assertTrue(enteredFresh.isCompleted)
            assertEquals(1, freshPushed.size)
            assertNotNull(freshPushed.last())

            holdFresh.complete(Unit)
            appScope.advanceUntilIdle()
            assertEquals(2, freshPushed.size)
            assertNull("Reader must receive null to clear discarded partial match when no prior match existed", freshPushed.last())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun viewModelSurfacesStorageErrorWhenModelDeletionFailsWithoutPriorError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("en-asr-vm-del-fail-test").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val repo = FakeEnglishRepo(
                store = store,
                currentMatch = null,
                savedMatches = ArrayList(),
                deleteModelResult = false,
                modelBytes = 10_000_000L,
            )
            val appScope = TestScope(dispatcher)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = FakeEnglishBackend(0L),
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            val vm = EnglishTranscriptionViewModel(
                coordinator = coordinator,
                repository = repo,
                japaneseRunningFlow = MutableStateFlow(false),
                isJapaneseRunning = { false },
                coroutineScope = appScope,
            )
            vm.bind(bookRoot, "file:///book.m4b", null) {}
            appScope.advanceUntilIdle()
            assertNull("Precondition: no prior error exists", vm.uiState.value.error)

            vm.requestDeleteModel()
            assertTrue(vm.uiState.value.showDeleteModelConfirmation)
            vm.confirmDeleteModel()
            appScope.advanceUntilIdle()

            assertNull("Coordinator itself has no error", coordinator.state.value.error)
            assertNotNull("Failed model deletion must surface a local storage error in UI state (L5)", vm.uiState.value.error)
            assertEquals(10_000_000L, vm.uiState.value.downloadedModelBytes)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resumesPastHeaderDurationWithoutClampingDecodeStartOffset() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-overshoot-resume").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val seg = EnglishTranscribedSegment(
                startMs = 101_000L,
                endMs = 104_500L,
                rawStartMs = 101_200L,
                rawEndMs = 104_200L,
                tokens = listOf(" Beyond", " header", "."),
                tokenTimesMs = listOf(101_300L, 102_500L, 104_000L),
            )
            val resumeAtSample = 1_672_000L // 104.5s > 100.0s container header
            assertEquals(104.5, EnglishZipformerTranscriptionBackend.decodeStartSeconds(resumeAtSample), 1e-6)
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg),
                previousCommittedBytes = store.prepareLog(bookRoot, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///vbr.mp3",
                    durationSeconds = 100.0,
                    resumeSample = resumeAtSample,
                    throughSeconds = 100.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                    epubFingerprint = "test-fp",
                ),
            )
            var observedFromSample = -1L
            val vbrBackend = object : EnglishTranscriptionBackend {
                override val modelId = "test-en-model"
                override val isAbiSupported = true
                override suspend fun duration(source: String) = 100.0
                override suspend fun transcribe(
                    source: String,
                    fromSample: Long,
                    preset: SasayakiTranscriptionPreset,
                    initialVadNoiseFloorDb: Double?,
                    onDownloadRequired: suspend (Long) -> Unit,
                    onDownload: suspend (Double) -> Unit,
                    onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
                ) {
                    observedFromSample = fromSample
                    val tailSeg = EnglishTranscribedSegment(
                        startMs = 105_000L,
                        endMs = 107_000L,
                        rawStartMs = 105_100L,
                        rawEndMs = 106_900L,
                        tokens = listOf(" Ending", "."),
                        tokenTimesMs = listOf(105_200L, 106_200L),
                    )
                    onBatch(EnglishTranscriptionBatch(listOf(tailSeg), 1_712_000L, 100.0))
                }
            }
            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = savedMatches)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = vbrBackend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            assertTrue(coordinator.start(bookRoot, "file:///vbr.mp3"))
            appScope.advanceUntilIdle()
            assertEquals(resumeAtSample, observedFromSample)
            val finalCkpt = store.load(bookRoot, expectedEpubFingerprint = "test-fp")
            assertNotNull(finalCkpt)
            assertTrue(finalCkpt!!.isComplete)
            assertEquals(2, finalCkpt.segments.size)
            assertEquals(107.0, finalCkpt.state.effectiveDurationSeconds!!, 1e-6)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun corruptCheckpointFailsClosedWithoutDestroyingExistingGenerationLogs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-corrupt-ckpt").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val seg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2_000L,
                rawStartMs = 100L,
                rawEndMs = 1_800L,
                tokens = listOf(" Saved", " hours", "."),
                tokenTimesMs = listOf(120L, 600L, 1_100L),
            )
            val committed = store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg),
                previousCommittedBytes = store.prepareLog(bookRoot, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///book.m4b",
                    durationSeconds = 20.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                    epubFingerprint = "test-fp",
                ),
            )
            val bookDir = store.bookDirectory(bookRoot)
            val logFile = File(bookDir, committed.logFileName)
            assertTrue(logFile.isFile)
            // Corrupt state.json so loadStrict throws rather than returning null.
            File(bookDir, "state.json").writeText("{corrupt-json", Charsets.UTF_8)

            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = savedMatches)
            val backend = FakeEnglishBackend(requireDownloadBytes = 0L)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()

            assertNotNull("Corrupt checkpoint must surface a storage error", coordinator.state.value.error)
            assertTrue("Existing generation log file must not be pruned on load failure", logFile.isFile)
            assertTrue(savedMatches.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun silenceOnlyAudioIsNotPersistedAsCompleteTranscript() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-silence-only").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = savedMatches)
            val silentBackend = object : EnglishTranscriptionBackend {
                override val modelId = "test-en-model"
                override val isAbiSupported = true
                override suspend fun duration(source: String) = 30.0
                override suspend fun transcribe(
                    source: String,
                    fromSample: Long,
                    preset: SasayakiTranscriptionPreset,
                    initialVadNoiseFloorDb: Double?,
                    onDownloadRequired: suspend (Long) -> Unit,
                    onDownload: suspend (Double) -> Unit,
                    onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
                ) {
                    onBatch(EnglishTranscriptionBatch(emptyList(), 160_000L, 10.0))
                    onBatch(EnglishTranscriptionBatch(emptyList(), 480_000L, 30.0))
                }
            }
            val coordinator = EnglishTranscriptionCoordinator(
                backend = silentBackend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            assertTrue(coordinator.start(bookRoot, "file:///silent.m4b"))
            appScope.advanceUntilIdle()

            assertNotNull("Silence-only audio must surface an error", coordinator.state.value.error)
            val state = store.loadState(bookRoot)
            assertTrue("Silence-only audio must never be marked complete", state == null || !state.complete)
            assertTrue(savedMatches.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun corruptBackupRefusesOverwritingExistingTranscriptionMatch() = runTest {
        val tempDir = Files.createTempDirectory("en-asr-backup-strict").toFile()
        try {
            val books = BookRepository(tempDir)
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val existingMatch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0-0", 0.0, 2.0, "Old match", 0, 0, 9)),
                unmatched = 0,
                source = SasayakiMatchSource.Transcription,
            )
            val nextMatch = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0-0", 0.0, 2.5, "New match", 0, 0, 9)),
                unmatched = 0,
                source = SasayakiMatchSource.Transcription,
            )
            books.saveSasayakiMatch(bookRoot, existingMatch)
            val backupDir = store.bookDirectory(bookRoot).apply { mkdirs() }
            File(backupDir, "previous-match.json").writeText("{unreadable-backup", Charsets.UTF_8)

            var failed = false
            try {
                EnglishTranscriptionMatchStorage.saveMatch(
                    books = books,
                    store = store,
                    root = bookRoot,
                    match = nextMatch,
                    epubFingerprint = "fp-1",
                    isFinalPass = true,
                )
            } catch (_: EnglishTranscriptionException) {
                failed = true
            }
            assertTrue("Unreadable existing backup must fail closed rather than desyncing ownership hash", failed)
            assertEquals(existingMatch, books.loadSasayakiMatch(bookRoot))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun viewModelCancelsStaleBookLoadWhenUnboundToNull() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-vm-unbind").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val releaseLoad = CompletableDeferred<Unit>()
            val loadEntered = CompletableDeferred<Unit>()
            val baseRepo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = ArrayList())
            val slowRepo = object : EnglishTranscriptionRepository by baseRepo {
                override suspend fun loadState(root: File): EnglishTranscriptCheckpointState? {
                    loadEntered.complete(Unit)
                    releaseLoad.await()
                    return EnglishTranscriptCheckpointState(
                        modelId = "test-en-model",
                        source = "file:///book.m4b",
                        durationSeconds = 20.0,
                        resumeSample = 32_000L,
                        throughSeconds = 2.0,
                        committedSegments = 1,
                        committedBytes = 100L,
                        complete = false,
                        epubFingerprint = "test-fp",
                    )
                }
            }
            val coordinator = EnglishTranscriptionCoordinator(
                backend = FakeEnglishBackend(0L),
                repository = slowRepo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            val vm = EnglishTranscriptionViewModel(
                coordinator = coordinator,
                repository = slowRepo,
                japaneseRunningFlow = MutableStateFlow(false),
                isJapaneseRunning = { false },
                coroutineScope = appScope,
            )
            vm.bind(bookRoot, "file:///book.m4b", null) {}
            appScope.runCurrent()
            assertTrue(loadEntered.isCompleted)

            // Unbind to null (e.g. switched to Japanese book) before slow load completes.
            vm.bind(null, null, null) {}
            releaseLoad.complete(Unit)
            appScope.advanceUntilIdle()

            assertFalse("Stale load for previous book must not mark hasTranscript after unbind", vm.uiState.value.hasTranscript)
            assertEquals(0.0, vm.uiState.value.through, 1e-6)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun silentReplacementRunPastCheckpointIntervalPreservesPriorTranscriptAndLog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-silent-replace").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val priorSeg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2_000L,
                rawStartMs = 100L,
                rawEndMs = 1_800L,
                tokens = listOf(" Valuable", " transcript", "."),
                tokenTimesMs = listOf(120L, 600L, 1_100L),
            )
            val priorState = store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(priorSeg),
                previousCommittedBytes = store.prepareLog(bookRoot, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///old.m4b",
                    durationSeconds = 30.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                    epubFingerprint = "test-fp",
                ),
            )
            val priorLogFile = File(store.bookDirectory(bookRoot), priorState.logFileName)
            assertTrue(priorLogFile.isFile)

            var nowNanos = 1_000_000_000L
            val silentNewSourceBackend = object : EnglishTranscriptionBackend {
                override val modelId = "test-en-model"
                override val isAbiSupported = true
                override suspend fun duration(source: String) = 60.0
                override suspend fun transcribe(
                    source: String,
                    fromSample: Long,
                    preset: SasayakiTranscriptionPreset,
                    initialVadNoiseFloorDb: Double?,
                    onDownloadRequired: suspend (Long) -> Unit,
                    onDownload: suspend (Double) -> Unit,
                    onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
                ) {
                    // Advance past the 15s checkpoint flush interval with only silence/blank tokens.
                    nowNanos += 20_000_000_000L
                    onBatch(EnglishTranscriptionBatch(emptyList(), 320_000L, 20.0))
                    nowNanos += 20_000_000_000L
                    val blankSeg = EnglishTranscribedSegment(
                        startMs = 20_000L,
                        endMs = 22_000L,
                        rawStartMs = 20_100L,
                        rawEndMs = 21_900L,
                        tokens = listOf("   "),
                        tokenTimesMs = listOf(20_200L),
                    )
                    onBatch(EnglishTranscriptionBatch(listOf(blankSeg), 960_000L, 60.0))
                }
            }
            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = savedMatches)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = silentNewSourceBackend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { nowNanos },
            )

            // Replace source with a silent file that runs past the 15s checkpoint interval.
            assertTrue(coordinator.start(bookRoot, "file:///silent-new.m4b"))
            appScope.advanceUntilIdle()

            assertNotNull("Silent replacement run must report an error", coordinator.state.value.error)
            assertTrue("Prior log file must remain intact", priorLogFile.isFile)
            val intact = store.loadStrict(bookRoot, expectedEpubFingerprint = "test-fp")
            assertNotNull("Prior checkpoint state must NOT be overwritten by silent replacement", intact)
            assertEquals("file:///old.m4b", intact!!.state.source)
            assertEquals(listOf(priorSeg), intact.segments)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun viewModelExposesClearForCorruptCheckpointAndCorruptBackupAndRecoversCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-vm-corrupt-clear").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val dir = store.bookDirectory(bookRoot).apply { mkdirs() }
            File(dir, "state.json").writeText("{corrupt-state", Charsets.UTF_8)
            File(dir, "previous-match.json").writeText("{corrupt-backup", Charsets.UTF_8)

            val savedMatches = ArrayList<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = savedMatches)
            val coordinator = EnglishTranscriptionCoordinator(
                backend = FakeEnglishBackend(0L),
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            val vm = EnglishTranscriptionViewModel(
                coordinator = coordinator,
                repository = repo,
                japaneseRunningFlow = MutableStateFlow(false),
                isJapaneseRunning = { false },
                coroutineScope = appScope,
            )

            vm.bind(bookRoot, "file:///book.m4b", null) {}
            appScope.advanceUntilIdle()

            // Even with corrupt state.json (loadState == null), ViewModel must surface Clear recovery!
            assertTrue("Corrupt checkpoint files must expose hasTranscript=true for Clear recovery", vm.uiState.value.hasTranscript)
            assertFalse(vm.uiState.value.transcriptMatchesSource)

            vm.requestClear()
            assertTrue(vm.uiState.value.showClearConfirmation)
            vm.confirmClear()
            appScope.advanceUntilIdle()

            assertFalse(vm.uiState.value.hasTranscript)
            assertFalse(File(dir, "state.json").exists())
            assertFalse(File(dir, "previous-match.json").exists())

            // After Clear, transcription succeeds normally!
            vm.start()
            appScope.advanceUntilIdle()
            assertNull(vm.uiState.value.error)
            assertEquals(1, savedMatches.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pruneOrphanedBookDataReclaimsDeletedBooksAndPreservesActiveBooksViaBooksChangedFlow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("en-asr-prune-orphans").toFile()
        try {
            val booksParent = File(tempDir, "Books").apply { mkdirs() }
            val activeBook = File(booksParent, "active-book").apply { mkdirs() }
            val activeLegacyBook = File(booksParent, "active-legacy-book").apply { mkdirs() }
            val deletedBook = File(booksParent, "deleted-book").apply { mkdirs() }
            val deletedLegacyBook = File(booksParent, "deleted-legacy-book").apply { mkdirs() }
            val transcriptsRoot = File(tempDir, "transcripts")
            val store = EnglishTranscriptStore(transcriptsRoot)
            val seg = EnglishTranscribedSegment(0L, 1_500L, 100L, 1_400L, listOf(" Hi", "."), listOf(120L, 800L))
            val srt = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 1.5, "Hi.", 0, 0, 3)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )

            // Active book with recorded bookRootPath.
            store.commitBatch(
                bookRoot = activeBook,
                appendedSegments = listOf(seg),
                previousCommittedBytes = store.prepareLog(activeBook, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///active.m4b",
                    durationSeconds = 10.0,
                    resumeSample = 24_000L,
                    throughSeconds = 1.5,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                ),
            )
            // Active legacy book (no bookRootPath in JSON).
            val activeLegacyDir = store.bookDirectory(activeLegacyBook).apply { mkdirs() }
            File(activeLegacyDir, "state.json").writeText(
                """{"schemaVersion":1,"modelId":"m","source":"s","durationSeconds":10.0,"resumeSample":0,"throughSeconds":0.0,"committedSegments":0,"committedBytes":0,"complete":false}""",
                Charsets.UTF_8,
            )
            // Deleted book with recorded bookRootPath.
            store.savePreviousMatchBackup(deletedBook, srt, epubFingerprint = "fp-del")
            // Deleted legacy book (no bookRootPath in JSON).
            val deletedLegacyDir = store.bookDirectory(deletedLegacyBook).apply { mkdirs() }
            File(deletedLegacyDir, "state.json").writeText(
                """{"schemaVersion":1,"modelId":"m","source":"s","durationSeconds":10.0,"resumeSample":0,"throughSeconds":0.0,"committedSegments":0,"committedBytes":0,"complete":false}""",
                Charsets.UTF_8,
            )

            val booksChanged = MutableStateFlow(0)
            val cleanup = EnglishTranscriptOrphanCleanup(
                transcriptsRoot = transcriptsRoot,
                booksDir = booksParent,
                booksChanged = booksChanged,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )
            cleanup.start()
            testScheduler.runCurrent()

            // Before deletion, all four transcript dirs stay intact.
            assertTrue(store.bookDirectory(activeBook).isDirectory)
            assertTrue(activeLegacyDir.isDirectory)
            assertTrue(store.bookDirectory(deletedBook).isDirectory)
            assertTrue(deletedLegacyDir.isDirectory)

            // Permanently delete books and trigger booksChanged (simulating BookRepository.deleteBook).
            assertTrue(deletedBook.delete())
            assertTrue(deletedLegacyBook.delete())
            booksChanged.value += 1
            testScheduler.runCurrent()

            assertTrue("Active book transcript must be preserved", store.bookDirectory(activeBook).isDirectory)
            assertTrue("Active legacy book transcript must be preserved", activeLegacyDir.isDirectory)
            assertFalse("Deleted book transcript directory must be reclaimed immediately", store.bookDirectory(deletedBook).exists())
            assertFalse("Deleted legacy book transcript directory must be reclaimed immediately", deletedLegacyDir.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun strictFingerprintIoErrorAbortsStartWithoutOverwritingCheckpointWithNullFingerprint() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = TestScope(dispatcher)
        val tempDir = Files.createTempDirectory("en-asr-strict-fp").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val priorSeg = EnglishTranscribedSegment(0L, 2_000L, 100L, 1_800L, listOf(" Keep", "."), listOf(120L, 800L))
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(priorSeg),
                previousCommittedBytes = store.prepareLog(bookRoot, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "file:///book.m4b",
                    durationSeconds = 20.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                    epubFingerprint = "fp-real",
                ),
            )
            val baseRepo = FakeEnglishRepo(store = store, currentMatch = null, savedMatches = ArrayList(), fingerprint = "fp-real")
            var commitCalls = 0
            val failingFpRepo = object : EnglishTranscriptionRepository by baseRepo {
                override suspend fun strictBookFingerprint(root: File): String? {
                    throw IOException("Transient metadata read error")
                }
                override suspend fun commitBatch(
                    root: File,
                    appendedSegments: List<EnglishTranscribedSegment>,
                    previousCommittedBytes: Long,
                    nextStateWithoutBytes: EnglishTranscriptCheckpointState,
                ): EnglishTranscriptCheckpointState {
                    commitCalls += 1
                    return baseRepo.commitBatch(root, appendedSegments, previousCommittedBytes, nextStateWithoutBytes)
                }
            }
            val coordinator = EnglishTranscriptionCoordinator(
                backend = FakeEnglishBackend(0L),
                repository = failingFpRepo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.advanceUntilIdle()

            assertNotNull("Strict fingerprint read error must surface Storage failure", coordinator.state.value.error)
            assertEquals("No checkpoint write may occur with a fallback null fingerprint", 0, commitCalls)
            assertEquals("fp-real", store.loadState(bookRoot)?.epubFingerprint)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun clearDoesNotDeleteBackupOnTransientIoReadFailure() {
        val tempDir = Files.createTempDirectory("en-asr-io-backup").toFile()
        try {
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val dir = store.bookDirectory(bookRoot).apply { mkdirs() }
            // Creating a directory named previous-match.json forces Files.readAllBytes to throw IOException
            // (not CorruptBackupException), simulating a transient non-corruption read failure cross-platform.
            val unreadableBackup = File(dir, "previous-match.json").apply { mkdirs() }
            assertFalse("Transient I/O error must not flag backup as permanently corrupt", store.hasAnyCheckpointFiles(bookRoot))
            store.clear(bookRoot)
            assertTrue("clear() must NOT delete previous-match.json when read failed with non-corruption IOException", unreadableBackup.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backupCancellationSuppressesLateMatchWriteAndBlocksStartWhileRestoring() = runTest {
        val tempDir = Files.createTempDirectory("en-asr-backup-quiesce").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val appScope = TestScope(dispatcher)
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val savedMatches = mutableListOf<SasayakiMatchData>()
            val repo = FakeEnglishRepo(store, currentMatch = null, savedMatches = savedMatches, fingerprint = "fp-old")
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            var restoring = true
            val coordinator = EnglishTranscriptionCoordinator(
                backend = FakeEnglishBackend(0L, entered = entered, hold = hold),
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
                restoringBooks = { restoring },
            )
            assertFalse("Start must be rejected while books restore is active", coordinator.start(bookRoot, "file:///book.m4b"))

            restoring = false
            assertTrue(coordinator.start(bookRoot, "file:///book.m4b"))
            appScope.runCurrent()
            entered.await()

            coordinator.cancelAndJoinForBackup()
            appScope.advanceUntilIdle()

            assertFalse(coordinator.state.value.running)
            assertTrue("Cancelled transcription must not overwrite restored library", savedMatches.isEmpty())
            assertFalse(repo.saveMatch(bookRoot, SasayakiMatchData(emptyList(), 0), expectedEpubFingerprint = "fp-replaced"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sampledAudioFingerprintDetectsReplacedContentAndInvalidatesStaleCheckpoint() = runTest {
        val tempDir = Files.createTempDirectory("en-asr-audio-fp").toFile()
        try {
            val fileA = File(tempDir, "a.bin").apply { writeBytes(ByteArray(200_000) { 1 }) }
            val fileB = File(tempDir, "b.bin").apply {
                val bytes = ByteArray(200_000) { 1 }
                bytes[100_000] = 2 // Middle content differs while length, head, and tail match.
                writeBytes(bytes)
            }
            val fpA = java.nio.channels.FileChannel.open(fileA.toPath()).use { sampledAudioFingerprint(it) }
            val fpB = java.nio.channels.FileChannel.open(fileB.toPath()).use { sampledAudioFingerprint(it) }
            assertNotNull(fpA)
            assertNotNull(fpB)
            assertTrue("Middle-byte difference must produce distinct audio fingerprints", fpA != fpB)

            // Same URI & duration but changed audioFingerprint must NOT skip re-transcription.
            val dispatcher = StandardTestDispatcher(testScheduler)
            val appScope = TestScope(dispatcher)
            val bookRoot = File(tempDir, "book").apply { mkdirs() }
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val seg = EnglishTranscribedSegment(0L, 1_000L, 0L, 1_000L, listOf(" Old"), listOf(100L))
            val prevBytes = store.prepareLog(bookRoot, null)
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg),
                previousCommittedBytes = prevBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "test-en-model",
                    source = "content://audio/same",
                    durationSeconds = 20.0,
                    resumeSample = 320_000L,
                    throughSeconds = 20.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = true,
                    epubFingerprint = "test-fp",
                    audioFingerprint = fpA,
                ),
            )
            var currentAudioFp: String? = fpB
            val backend = FakeEnglishBackend(0L, audioFingerprintProvider = { currentAudioFp })
            val repo = FakeEnglishRepo(store, currentMatch = null, savedMatches = mutableListOf(), fingerprint = "test-fp")
            val coordinator = EnglishTranscriptionCoordinator(
                backend = backend,
                repository = repo,
                workRegistry = BookWorkRegistry(),
                isJapaneseRunning = { false },
                scope = appScope,
                ioDispatcher = dispatcher,
                clock = SasayakiTranscriptionClock { 1_000_000_000L },
            )
            assertFalse(coordinator.matchesCurrentAudio(requireNotNull(store.loadState(bookRoot, "test-fp"))))
            assertTrue(coordinator.start(bookRoot, "content://audio/same"))
            appScope.advanceUntilIdle()
            assertEquals("Mismatched audio fingerprint must re-run transcription", 1, backend.transcribeCalls)
            assertEquals(fpB, store.loadState(bookRoot, "test-fp")?.audioFingerprint)

            // Legacy checkpoint without audioFingerprint stays compatible.
            val legacyState = requireNotNull(store.loadState(bookRoot, "test-fp")).copy(audioFingerprint = null)
            assertTrue(coordinator.matchesCurrentAudio(legacyState))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
