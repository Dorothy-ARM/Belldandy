package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.features.english.backup.BackupSyncLifecycleGate
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookWorkRegistry
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionClock
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionCoordinator
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionStage
import moe.antimony.hoshi.ui.UiText

internal enum class EnglishModelDeleteResult {
    Deleted,
    Busy,
    Failed,
}

internal data class EnglishTranscriptionTaskState(
    val root: File? = null,
    val stage: SasayakiTranscriptionStage = SasayakiTranscriptionStage.Idle,
    val through: Double = 0.0,
    val duration: Double = 0.0,
    val download: Double = 0.0,
    val downloadBytes: Long = 0L,
    val remainingSeconds: Double? = null,
    val hasTranscript: Boolean = false,
    val error: UiText? = null,
    val match: SasayakiMatchData? = null,
    val revision: Long = 0L,
    val completionRevision: Long = 0L,
    val taskId: Long = 0L,
) {
    val running: Boolean get() = stage != SasayakiTranscriptionStage.Idle
}

/**
 * Process-wide English audiobook transcription coordinator.
 *
 * Isolates English transcription completely from upstream Japanese `SasayakiTranscriptionCoordinator`
 * while coordinating cross-language mutual exclusion so both engines never run concurrently.
 */
@Singleton
internal class EnglishTranscriptionCoordinator internal constructor(
    private val backend: EnglishTranscriptionBackend,
    private val repository: EnglishTranscriptionRepository,
    private val workRegistry: BookWorkRegistry,
    private val isJapaneseRunning: () -> Boolean,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: SasayakiTranscriptionClock = SasayakiTranscriptionClock(System::nanoTime),
    private val restoringBooks: () -> Boolean = { false },
) {
    @Inject
    constructor(
        backend: EnglishTranscriptionBackend,
        repository: EnglishTranscriptionRepository,
        workRegistry: BookWorkRegistry,
        japaneseCoordinator: SasayakiTranscriptionCoordinator,
        lifecycleGate: BackupSyncLifecycleGate,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        clock: SasayakiTranscriptionClock,
    ) : this(
        backend = backend,
        repository = repository,
        workRegistry = workRegistry,
        isJapaneseRunning = { japaneseCoordinator.state.value.running },
        scope = scope,
        ioDispatcher = ioDispatcher,
        clock = clock,
        restoringBooks = { lifecycleGate.isRestoringBooks.value },
    )

    private data class ActiveTask(
        val id: Long,
        val root: File,
        val job: Job,
        val cancelForRemoval: suspend () -> Unit,
    )

    private val gate = Mutex()
    private val activeTask = AtomicReference<ActiveTask?>(null)
    private val nextTaskId = AtomicLong(0L)
    @Volatile private var downloadApproval: CompletableDeferred<Unit>? = null
    private val mutableState = MutableStateFlow(EnglishTranscriptionTaskState())
    val state = mutableState.asStateFlow()

    val isAbiSupported: Boolean get() = backend.isAbiSupported
    val modelId: String get() = backend.modelId

    suspend fun matchesCurrentAudio(state: EnglishTranscriptCheckpointState): Boolean =
        state.audioFingerprint == null || state.matchesAudio(backend.audioFingerprint(state.source))

    suspend fun cancelAndJoinForBackup() = gate.withLock {
        activeTask.get()?.cancelForRemoval?.invoke()
        mutableState.value = EnglishTranscriptionTaskState()
    }

    private val hasActiveTask: Boolean
        get() = activeTask.get()?.job?.isCompleted == false

    suspend fun start(
        root: File,
        source: String,
        preset: SasayakiTranscriptionPreset = SasayakiTranscriptionPreset.Balanced,
    ): Boolean = gate.withLock {
        if (restoringBooks() || hasActiveTask || isJapaneseRunning()) return false
        val taskId = nextTaskId.incrementAndGet()
        val deleted = AtomicBoolean(false)
        val deletionJob = Job()
        val entered = AtomicBoolean(false)
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            entered.set(true)
            run(root, source, deleted, deletionJob, preset)
        }
        // Deletion and restore suppress final writes, but leave the previous checkpoint intact.
        val cancelForRemoval: suspend () -> Unit = {
            deleted.set(true)
            deletionJob.cancel()
            job.cancelAndJoin()
        }
        val registration = try {
            workRegistry.register(root, cancelForRemoval)
        } catch (error: Exception) {
            deletionJob.cancel()
            job.cancel()
            mutableState.value = EnglishTranscriptionTaskState(
                root = root,
                error = reportEnglishTranscriptionFailure("start_registration", error, EnglishTranscriptionFailureKind.Unknown),
                revision = state.value.revision,
                completionRevision = state.value.completionRevision,
            )
            return false
        }
        val handle = ActiveTask(taskId, root, job, cancelForRemoval)
        activeTask.set(handle)
        mutableState.value = EnglishTranscriptionTaskState(
            root = root,
            stage = SasayakiTranscriptionStage.Preparing,
            revision = state.value.revision,
            completionRevision = state.value.completionRevision,
            taskId = taskId,
        )
        job.invokeOnCompletion {
            registration.close()
            deletionJob.cancel()
            val cleared = activeTask.compareAndSet(handle, null)
            if (!entered.get() && cleared) {
                mutableState.update { current ->
                    if (current.taskId == taskId && current.running) {
                        current.copy(stage = SasayakiTranscriptionStage.Idle)
                    } else {
                        current
                    }
                }
            }
        }
        job.start()
        true
    }

    fun pause(root: File) {
        var targetTaskId = 0L
        mutableState.update { current ->
            if (current.root == root && current.running) {
                targetTaskId = current.taskId
                current.copy(stage = SasayakiTranscriptionStage.Pausing)
            } else {
                targetTaskId = 0L
                current
            }
        }
        if (targetTaskId != 0L) {
            activeTask.get()?.takeIf { it.id == targetTaskId && it.root == root }?.job?.cancel()
        }
    }

    fun confirmDownload(root: File) {
        if (state.value.root == root && state.value.stage == SasayakiTranscriptionStage.AwaitingDownload) {
            downloadApproval?.complete(Unit)
        }
    }

    suspend fun clear(root: File): Boolean = gate.withLock {
        if (hasActiveTask) return false
        repository.clearTranscript(root)
        if (mutableState.value.root == root) {
            mutableState.update { it.copy(through = 0.0, duration = 0.0, hasTranscript = false, error = null) }
        }
        true
    }

    suspend fun restorePreviousMatch(root: File): SasayakiMatchData? = gate.withLock {
        if (hasActiveTask) return null
        repository.restorePreviousMatch(root)
    }

    suspend fun deleteDownloadedModels(): EnglishModelDeleteResult = gate.withLock {
        if (hasActiveTask) return EnglishModelDeleteResult.Busy
        if (repository.deleteDownloadedModels()) {
            EnglishModelDeleteResult.Deleted
        } else {
            EnglishModelDeleteResult.Failed
        }
    }

    private suspend fun run(
        root: File,
        source: String,
        deleted: AtomicBoolean,
        deletionJob: Job,
        preset: SasayakiTranscriptionPreset,
    ) = coroutineScope {
        var duration = 0.0
        var effectiveDuration = 0.0
        var through = 0.0
        var resumeSample = 0L
        var vadNoiseFloorDb: Double? = null
        var logFileName = EnglishTranscriptCheckpointState.DEFAULT_LOG_FILE
        var committedBytes = 0L
        var logPrepared = false
        var resumeBaseState: EnglishTranscriptCheckpointState? = null
        var lastCommittedResumeSample = -1L
        var lastCommittedThrough = -1.0
        var lastCommittedVadNoiseFloorDb: Double? = null
        var lastCommittedComplete: Boolean? = null
        var epubFingerprint: String? = null
        var audioFingerprint: String? = null
        var checkpointNeeded = false
        var hasSavedTranscript = false
        var hasRecognizedWord = false
        var completed = false

        val segments = ArrayList<EnglishTranscribedSegment>()
        val segmentsLock = Any()
        val uncommittedSegments = ArrayList<EnglishTranscribedSegment>()
        var result: SasayakiMatchData? = null
        var error: UiText? = null
        var failureStage = "audio_duration"
        var alignment: EnglishTranscriptionAlignmentSession? = null
        var alignedSegmentCount = -1
        val alignRequests = Channel<Unit>(Channel.CONFLATED)
        val taskJob = currentCoroutineContext()[Job]!!

        suspend fun align(snapshot: List<EnglishTranscribedSegment>, finalPass: Boolean) {
            if (finalPass) {
                // Never publish a stale partial incremental result if final full-book alignment fails.
                result = null
            }
            try {
                suspend fun session() = alignment ?: repository.openAlignment(root).also { alignment = it }
                // Final pass is interrupted by pause OR deletion; incremental pause-cleanup alignment
                // finishes across pause but is immediately interrupted if the book is deleted.
                val cancelScopeJob = if (finalPass) taskJob else deletionJob
                val matched = withContext(cancelScopeJob) {
                    if (deleted.get()) throw CancellationException()
                    if (finalPass) {
                        session().alignFinal(snapshot, audioSource = source)
                    } else {
                        session().alignIncremental(snapshot)
                    }
                }
                if (deleted.get()) return
                alignedSegmentCount = snapshot.size
                if (finalPass) {
                    if (matched.matches.isEmpty()) {
                        result = null
                        throw EnglishTranscriptionException(
                            EnglishTranscriptionFailureKind.BookMatch,
                            IOException("No matching passages were found in this book."),
                        )
                    }
                    result = matched
                    mutableState.update {
                        it.copy(
                            match = matched,
                            error = null,
                            revision = it.revision + if (it.match == matched) 0L else 1L,
                        )
                    }
                } else if (matched.matches.isNotEmpty()) {
                    result = matched
                    mutableState.update {
                        it.copy(
                            match = matched,
                            error = null,
                            revision = it.revision + if (it.match == matched) 0L else 1L,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                throw err.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.BookMatch)
            }
        }

        val matching = launch {
            var lastMatchAt: Long? = null
            for (ignored in alignRequests) {
                lastMatchAt?.let { previous ->
                    val waitMs = ((ALIGN_THROTTLE_NANOS - (clock.nowNanos() - previous)) / 1_000_000L).coerceAtLeast(0L)
                    if (waitMs > 0L) delay(waitMs)
                }
                // Drain any coalesced signal and take a single snapshot right when alignment runs.
                alignRequests.tryReceive()
                val snapshot = synchronized(segmentsLock) { segments.toList() }
                if (snapshot.isEmpty() || snapshot.size == alignedSegmentCount) continue
                lastMatchAt = clock.nowNanos()
                try {
                    align(snapshot, finalPass = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    alignment = null
                    mutableState.update {
                        it.copy(
                            error = reportEnglishTranscriptionFailure(
                                "book_matching",
                                err,
                                EnglishTranscriptionFailureKind.BookMatch,
                            ),
                        )
                    }
                }
            }
        }

        suspend fun persistCheckpoint(isComplete: Boolean) {
            if (!logPrepared) {
                committedBytes = repository.prepareLog(root, resumeBaseState)
                logPrepared = true
            }
            val boundedThrough = through.coerceIn(0.0, duration)
            val committed = repository.commitBatch(
                root = root,
                appendedSegments = uncommittedSegments.toList(),
                previousCommittedBytes = committedBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = backend.modelId,
                    source = source,
                    durationSeconds = duration,
                    resumeSample = resumeSample,
                    throughSeconds = boundedThrough,
                    committedSegments = segments.size,
                    committedBytes = 0L,
                    complete = isComplete,
                    epubFingerprint = epubFingerprint,
                    audioFingerprint = audioFingerprint,
                    vadNoiseFloorDb = vadNoiseFloorDb,
                    logFileName = logFileName,
                    effectiveDurationSeconds = effectiveDuration.takeIf { it > duration },
                ),
            )
            committedBytes = committed.committedBytes
            logFileName = committed.logFileName
            effectiveDuration = maxOf(effectiveDuration, committed.effectiveLimitSeconds)
            lastCommittedResumeSample = committed.resumeSample
            lastCommittedThrough = committed.throughSeconds
            lastCommittedVadNoiseFloorDb = committed.vadNoiseFloorDb
            lastCommittedComplete = committed.complete
            uncommittedSegments.clear()
        }

        try {
            duration = try {
                backend.duration(source).also { require(it.isFinite() && it > 0.0) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                throw err.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.AudioSource)
            }
            effectiveDuration = duration

            failureStage = "load_checkpoint"
            val strictFingerprint = try {
                repository.strictBookFingerprint(root)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                throw err.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
            }
            epubFingerprint = strictFingerprint
            audioFingerprint = backend.audioFingerprint(source)
            val saved = try {
                repository.loadTranscript(root, expectedEpubFingerprint = strictFingerprint)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                throw err.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
            }?.takeIf {
                it.state.modelId == backend.modelId &&
                    it.state.source == source &&
                    it.state.matchesAudio(audioFingerprint) &&
                    abs(it.durationSeconds - duration) < 0.05
            }

            if (saved != null) {
                if (audioFingerprint == null) audioFingerprint = saved.state.audioFingerprint
                through = saved.throughSeconds
                resumeSample = saved.resumeSample
                vadNoiseFloorDb = saved.state.vadNoiseFloorDb
                logFileName = saved.state.logFileName
                effectiveDuration = maxOf(duration, saved.state.effectiveLimitSeconds)
                lastCommittedResumeSample = saved.resumeSample
                lastCommittedThrough = saved.throughSeconds
                lastCommittedVadNoiseFloorDb = saved.state.vadNoiseFloorDb
                lastCommittedComplete = saved.isComplete
                synchronized(segmentsLock) { segments.addAll(saved.segments) }
                hasRecognizedWord = saved.segments.any { seg -> seg.tokens.any { it.isNotBlank() } }
                resumeBaseState = saved.state
                hasSavedTranscript = true
            } else {
                // Defer replacing generation logs until the first real batch commits, so cancelling
                // download or failing initialization never destroys an earlier book/audio checkpoint.
                resumeBaseState = null
            }

            val startPosition = through
            var firstBatchAt: Long? = null
            var lastPersist = clock.nowNanos()
            var lastProgressEmitAt = Long.MIN_VALUE
            var lastDownloadEmitAt = Long.MIN_VALUE
            var lastDownloadFraction = -1.0

            mutableState.update {
                it.copy(
                    stage = SasayakiTranscriptionStage.Preparing,
                    through = through,
                    duration = duration,
                    hasTranscript = hasSavedTranscript,
                )
            }

            if (saved?.isComplete != true) {
                failureStage = "transcription"
                backend.transcribe(
                    source = source,
                    fromSample = resumeSample,
                    preset = preset,
                    initialVadNoiseFloorDb = vadNoiseFloorDb,
                    onDownloadRequired = { bytes ->
                        val approval = CompletableDeferred<Unit>()
                        downloadApproval = approval
                        try {
                            currentCoroutineContext().ensureActive()
                            mutableState.update {
                                it.copy(
                                    stage = SasayakiTranscriptionStage.AwaitingDownload,
                                    downloadBytes = bytes,
                                )
                            }
                            approval.await()
                        } finally {
                            downloadApproval = null
                        }
                    },
                    onDownload = { fraction ->
                        currentCoroutineContext().ensureActive()
                        val clamped = fraction.coerceIn(0.0, 1.0)
                        val now = clock.nowNanos()
                        val stageChanged = (clamped >= 1.0) != (lastDownloadFraction >= 1.0) || lastDownloadFraction < 0.0
                        val shouldEmit = stageChanged ||
                            clamped - lastDownloadFraction >= 0.01 ||
                            now - lastDownloadEmitAt >= DOWNLOAD_UI_INTERVAL_NANOS
                        if (shouldEmit) {
                            lastDownloadEmitAt = now
                            lastDownloadFraction = clamped
                            mutableState.update {
                                it.copy(
                                    stage = if (clamped >= 1.0) {
                                        SasayakiTranscriptionStage.Preparing
                                    } else {
                                        SasayakiTranscriptionStage.Downloading
                                    },
                                    download = clamped,
                                )
                            }
                        }
                    },
                    onBatch = { batch ->
                        currentCoroutineContext().ensureActive()
                        if (batch.segments.isNotEmpty()) {
                            synchronized(segmentsLock) { segments.addAll(batch.segments) }
                            uncommittedSegments.addAll(batch.segments)
                            if (!hasRecognizedWord && batch.segments.any { seg -> seg.tokens.any { it.isNotBlank() } }) {
                                hasRecognizedWord = true
                            }
                            val maxSegSec = batch.segments.maxOf { seg ->
                                maxOf(
                                    seg.endMs,
                                    seg.tokenTimesMs.maxOrNull() ?: 0L,
                                    seg.tokenEndTimesMs?.maxOrNull() ?: 0L,
                                ) / 1000.0
                            }
                            effectiveDuration = maxOf(effectiveDuration, maxSegSec)
                        }
                        if (batch.resumeSample >= resumeSample) {
                            resumeSample = batch.resumeSample
                        }
                        batch.vadNoiseFloorDb?.takeIf(Double::isFinite)?.let { vadNoiseFloorDb = it }
                        through = batch.throughSeconds.coerceIn(through, duration)
                        // Never overwrite an earlier incompatible checkpoint before recognizing real speech.
                        val canPersistProgress = resumeBaseState != null || hasRecognizedWord
                        if (canPersistProgress) {
                            checkpointNeeded = true
                        }
                        val now = clock.nowNanos()
                        val isFirstBatch = firstBatchAt == null
                        if (isFirstBatch) firstBatchAt = now
                        val elapsed = (now - requireNotNull(firstBatchAt)) / 1e9
                        val processed = through - startPosition
                        val remaining = if (elapsed > 3.0 && processed > 15.0) {
                            (duration - through) * elapsed / processed
                        } else {
                            null
                        }
                        if (isFirstBatch ||
                            lastProgressEmitAt == Long.MIN_VALUE ||
                            now - lastProgressEmitAt >= TRANSCRIBE_UI_INTERVAL_NANOS ||
                            through >= duration
                        ) {
                            lastProgressEmitAt = now
                            mutableState.update {
                                it.copy(
                                    stage = SasayakiTranscriptionStage.Transcribing,
                                    through = through,
                                    duration = duration,
                                    remainingSeconds = remaining,
                                    hasTranscript = hasSavedTranscript || canPersistProgress,
                                )
                            }
                        }
                        if (batch.segments.isNotEmpty()) {
                            alignRequests.trySend(Unit)
                        }
                        if (canPersistProgress && now - lastPersist >= CHECKPOINT_INTERVAL_NANOS) {
                            try {
                                failureStage = "checkpoint_save"
                                persistCheckpoint(isComplete = false)
                                failureStage = "transcription"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                throw err.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
                            }
                            lastPersist = now
                        }
                    },
                )
                currentCoroutineContext().ensureActive()
                through = duration
            } else {
                through = duration
            }
            if (!hasRecognizedWord) {
                // Never mark an empty/silence-only transcription as complete, which would lock the
                // user into Realign against an empty transcript until manual Clear.
                completed = false
                checkpointNeeded = false
                throw EnglishTranscriptionException(
                    EnglishTranscriptionFailureKind.BookMatch,
                    IOException("No speech could be recognized in this audio."),
                )
            }
            checkpointNeeded = true
            completed = true
        } catch (_: CancellationException) {
            // Pause preserves all committed segments; resume continues from resumeSample.
        } catch (failure: EnglishTranscriptionException) {
            error = reportEnglishTranscriptionFailure(failureStage, failure, EnglishTranscriptionFailureKind.Unknown)
        } catch (failure: Exception) {
            error = reportEnglishTranscriptionFailure(failureStage, failure, EnglishTranscriptionFailureKind.Unknown)
        } finally {
            alignRequests.close()
            withContext(NonCancellable + ioDispatcher) {
                matching.cancelAndJoin()
                if (checkpointNeeded && !deleted.get()) {
                    if (completed) {
                        // Clear any earlier incremental match before finalizing checkpoint + final alignment
                        // so a storage failure during persistCheckpoint() can never publish stale partial results.
                        result = null
                    }
                    mutableState.update { it.copy(stage = SasayakiTranscriptionStage.Aligning) }
                    try {
                        val boundedThrough = through.coerceIn(0.0, duration)
                        val needsCheckpointWrite = uncommittedSegments.isNotEmpty() ||
                            resumeSample != lastCommittedResumeSample ||
                            boundedThrough != lastCommittedThrough ||
                            vadNoiseFloorDb != lastCommittedVadNoiseFloorDb ||
                            lastCommittedComplete != completed
                        if (needsCheckpointWrite) {
                            persistCheckpoint(isComplete = completed)
                        }
                        if (!deleted.get() && (completed || (segments.isNotEmpty() && alignedSegmentCount != segments.size))) {
                            align(segments, finalPass = completed)
                        }
                    } catch (_: CancellationException) {
                        result = null
                    } catch (failure: Exception) {
                        error = reportEnglishTranscriptionFailure(
                            "transcription_finalize",
                            failure,
                            EnglishTranscriptionFailureKind.Storage,
                        )
                    }
                }
                result?.takeUnless { deleted.get() }?.let { match ->
                    try {
                        val persisted = epubFingerprint != null && repository.saveMatch(
                            root, match, expectedEpubFingerprint = epubFingerprint, isFinalPass = completed,
                        )
                        if (!persisted) {
                            result = null
                        }
                    } catch (failure: Exception) {
                        result = null
                        error = reportEnglishTranscriptionFailure(
                            "transcription_match_save",
                            failure,
                            EnglishTranscriptionFailureKind.Storage,
                        )
                    }
                }
                mutableState.update {
                    it.copy(
                        stage = SasayakiTranscriptionStage.Idle,
                        through = through,
                        duration = duration,
                        remainingSeconds = null,
                        hasTranscript = (checkpointNeeded || hasSavedTranscript) && !deleted.get(),
                        error = error ?: it.error,
                        match = result.takeUnless { deleted.get() },
                        completionRevision = it.completionRevision + 1L,
                    )
                }
            }
        }
    }

    companion object {
        private const val ALIGN_THROTTLE_NANOS = 15_000_000_000L
        private const val CHECKPOINT_INTERVAL_NANOS = 15_000_000_000L
        private const val TRANSCRIBE_UI_INTERVAL_NANOS = 250_000_000L
        private const val DOWNLOAD_UI_INTERVAL_NANOS = 150_000_000L
    }
}
