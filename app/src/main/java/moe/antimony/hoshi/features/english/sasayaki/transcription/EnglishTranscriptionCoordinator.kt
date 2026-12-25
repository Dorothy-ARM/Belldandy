package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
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
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookWorkRegistry
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionClock
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionCoordinator
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionStage
import moe.antimony.hoshi.ui.UiText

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
) {
    @Inject
    constructor(
        backend: EnglishTranscriptionBackend,
        repository: EnglishTranscriptionRepository,
        workRegistry: BookWorkRegistry,
        japaneseCoordinator: SasayakiTranscriptionCoordinator,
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
    )

    private val gate = Mutex()
    @Volatile private var task: Job? = null
    @Volatile private var downloadApproval: CompletableDeferred<Unit>? = null
    private val mutableState = MutableStateFlow(EnglishTranscriptionTaskState())
    val state = mutableState.asStateFlow()

    val isAbiSupported: Boolean get() = backend.isAbiSupported
    val modelId: String get() = backend.modelId

    suspend fun start(
        root: File,
        source: String,
        preset: SasayakiTranscriptionPreset = SasayakiTranscriptionPreset.Balanced,
    ): Boolean = gate.withLock {
        if (task?.isCompleted == false || isJapaneseRunning()) return false
        val deleted = AtomicBoolean(false)
        val entered = AtomicBoolean(false)
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            entered.set(true)
            run(root, source, deleted, preset)
        }
        val registration = try {
            workRegistry.register(root) {
                deleted.set(true)
                job.cancelAndJoin()
                runCatching { repository.clearAllBookData(root) }
            }
        } catch (error: Exception) {
            job.cancel()
            mutableState.value = EnglishTranscriptionTaskState(
                root = root,
                error = reportEnglishTranscriptionFailure("start_registration", error, EnglishTranscriptionFailureKind.Unknown),
                revision = state.value.revision,
                completionRevision = state.value.completionRevision,
            )
            return false
        }
        task = job
        mutableState.value = EnglishTranscriptionTaskState(
            root = root,
            stage = SasayakiTranscriptionStage.Preparing,
            revision = state.value.revision,
            completionRevision = state.value.completionRevision,
        )
        job.invokeOnCompletion {
            registration.close()
            if (!entered.get() && task === job) {
                mutableState.update { it.copy(stage = SasayakiTranscriptionStage.Idle) }
            }
        }
        job.start()
        true
    }

    fun pause(root: File) {
        if (mutableState.value.root != root || !mutableState.value.running) return
        mutableState.update { it.copy(stage = SasayakiTranscriptionStage.Pausing) }
        task?.cancel()
    }

    fun confirmDownload(root: File) {
        if (state.value.root == root && state.value.stage == SasayakiTranscriptionStage.AwaitingDownload) {
            downloadApproval?.complete(Unit)
        }
    }

    suspend fun clear(root: File): Boolean = gate.withLock {
        if (task?.isCompleted == false) return false
        repository.clearTranscript(root)
        if (mutableState.value.root == root) {
            mutableState.update { it.copy(through = 0.0, duration = 0.0, hasTranscript = false, error = null) }
        }
        true
    }

    suspend fun restorePreviousMatch(root: File): SasayakiMatchData? = gate.withLock {
        if (task?.isCompleted == false) return null
        repository.restorePreviousMatch(root)
    }

    suspend fun deleteDownloadedModels(): Boolean = gate.withLock {
        if (task?.isCompleted == false) return false
        repository.deleteDownloadedModels()
    }

    private suspend fun run(
        root: File,
        source: String,
        deleted: AtomicBoolean,
        preset: SasayakiTranscriptionPreset,
    ) = coroutineScope {
        var duration = 0.0
        var through = 0.0
        var resumeSample = 0L
        var vadNoiseFloorDb: Double? = null
        var committedBytes = 0L
        var logPrepared = false
        var resumeBaseState: EnglishTranscriptCheckpointState? = null
        var epubFingerprint: String? = null
        var checkpointNeeded = false
        var hasSavedTranscript = false
        var completed = false

        val segments = ArrayList<EnglishTranscribedSegment>()
        val uncommittedSegments = ArrayList<EnglishTranscribedSegment>()
        var result: SasayakiMatchData? = null
        var error: UiText? = null
        var failureStage = "audio_duration"
        var alignment: EnglishTranscriptionAlignmentSession? = null
        var alignedSegmentCount = -1
        val alignRequests = Channel<List<EnglishTranscribedSegment>>(Channel.CONFLATED)
        val taskJob = currentCoroutineContext()[Job]!!

        suspend fun align(snapshot: List<EnglishTranscribedSegment>, finalPass: Boolean) {
            if (finalPass) {
                // Never publish a stale partial incremental result if final full-book alignment fails.
                result = null
            }
            try {
                suspend fun session() = alignment ?: repository.openAlignment(root).also { alignment = it }
                val matched = if (finalPass) {
                    // Checkpoint writes are NonCancellable, but deletion must interrupt the acoustic pass.
                    withContext(taskJob) {
                        if (deleted.get()) throw CancellationException()
                        session().alignFinal(snapshot, audioSource = source)
                    }
                } else session().alignIncremental(snapshot)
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
            for (pending in alignRequests) {
                lastMatchAt?.let { previous ->
                    val waitMs = ((ALIGN_THROTTLE_NANOS - (clock.nowNanos() - previous)) / 1_000_000L).coerceAtLeast(0L)
                    if (waitMs > 0L) delay(waitMs)
                }
                val snapshot = alignRequests.tryReceive().getOrNull() ?: pending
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
            val committed = repository.commitBatch(
                root = root,
                appendedSegments = uncommittedSegments.toList(),
                previousCommittedBytes = committedBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = backend.modelId,
                    source = source,
                    durationSeconds = duration,
                    resumeSample = resumeSample,
                    throughSeconds = through.coerceIn(0.0, duration),
                    committedSegments = segments.size,
                    committedBytes = 0L,
                    complete = isComplete,
                    epubFingerprint = epubFingerprint,
                    vadNoiseFloorDb = vadNoiseFloorDb,
                ),
            )
            committedBytes = committed.committedBytes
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

            failureStage = "load_checkpoint"
            epubFingerprint = runCatching { repository.bookFingerprint(root) }.getOrNull()
            val saved = try {
                repository.loadTranscript(root)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                throw err.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
            }?.takeIf {
                it.state.modelId == backend.modelId &&
                    it.state.source == source &&
                    abs(it.durationSeconds - duration) < 0.05
            }

            if (saved != null) {
                through = saved.throughSeconds
                resumeSample = saved.resumeSample
                vadNoiseFloorDb = saved.state.vadNoiseFloorDb
                segments.addAll(saved.segments)
                resumeBaseState = saved.state
                hasSavedTranscript = true
            } else {
                // Defer resetting segments.jsonl until the first real batch commits, so cancelling
                // download or failing initialization never destroys an earlier book/audio checkpoint.
                resumeBaseState = null
            }

            val startPosition = through
            var firstBatchAt: Long? = null
            var lastPersist = clock.nowNanos()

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
                        mutableState.update {
                            it.copy(
                                stage = if (fraction >= 1.0) {
                                    SasayakiTranscriptionStage.Preparing
                                } else {
                                    SasayakiTranscriptionStage.Downloading
                                },
                                download = fraction.coerceIn(0.0, 1.0),
                            )
                        }
                    },
                    onBatch = { batch ->
                        currentCoroutineContext().ensureActive()
                        if (batch.segments.isNotEmpty()) {
                            segments.addAll(batch.segments)
                            uncommittedSegments.addAll(batch.segments)
                        }
                        if (batch.resumeSample >= resumeSample) {
                            resumeSample = batch.resumeSample
                        }
                        batch.vadNoiseFloorDb?.let { vadNoiseFloorDb = it }
                        through = batch.throughSeconds.coerceIn(through, duration)
                        checkpointNeeded = true
                        val now = clock.nowNanos()
                        if (firstBatchAt == null) firstBatchAt = now
                        val elapsed = (now - requireNotNull(firstBatchAt)) / 1e9
                        val processed = through - startPosition
                        val remaining = if (elapsed > 3.0 && processed > 15.0) {
                            (duration - through) * elapsed / processed
                        } else {
                            null
                        }
                        mutableState.update {
                            it.copy(
                                stage = SasayakiTranscriptionStage.Transcribing,
                                through = through,
                                duration = duration,
                                remainingSeconds = remaining,
                                hasTranscript = true,
                            )
                        }
                        if (batch.segments.isNotEmpty()) {
                            alignRequests.trySend(segments.toList())
                        }
                        if (now - lastPersist >= CHECKPOINT_INTERVAL_NANOS) {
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
                        val needsCheckpointWrite = uncommittedSegments.isNotEmpty() ||
                            resumeBaseState?.complete != completed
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
                        repository.saveMatch(root, match, isFinalPass = completed)
                    } catch (failure: Exception) {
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
    }
}
