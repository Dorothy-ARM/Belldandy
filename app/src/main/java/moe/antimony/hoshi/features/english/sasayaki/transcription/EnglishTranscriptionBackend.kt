package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.content.ContentResolver
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import android.os.Process
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.DefaultDispatcher
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.transcription.AndroidSasayakiAudioDecoder
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiRuntimeRepository
import moe.antimony.hoshi.features.sasayaki.transcription.TRANSCRIPTION_SAMPLE_RATE
import moe.antimony.hoshi.features.sasayaki.transcription.prepareSasayakiResources

internal data class EnglishTranscriptionBatch(
    val segments: List<EnglishTranscribedSegment>,
    val resumeSample: Long,
    val throughSeconds: Double,
    val vadNoiseFloorDb: Double? = null,
)

internal interface EnglishTranscriptionBackend {
    val modelId: String
    val isAbiSupported: Boolean

    suspend fun duration(source: String): Double
    suspend fun audioFingerprint(source: String): String? = null

    suspend fun transcribe(
        source: String,
        fromSample: Long,
        preset: SasayakiTranscriptionPreset,
        initialVadNoiseFloorDb: Double? = null,
        onDownloadRequired: suspend (Long) -> Unit,
        onDownload: suspend (Double) -> Unit,
        onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
    )
}

internal data class EnglishParallelismConfig(
    val workerCount: Int,
    val intraOpThreads: Int,
)

/**
 * Bounded, strictly in-order parallel worker pipeline.
 *
 * Total in-flight + buffered-out-of-order items are strictly capped by [maxInFlight] via a
 * [Semaphore] acquired before enqueuing work and released only when items are emitted in exact
 * sequence order, preventing unbounded reorder buffer growth under skewed segment durations.
 */
internal suspend fun <I, O> runOrderedParallelPipeline(
    workerCount: Int,
    maxInFlight: Int,
    producerDispatcher: CoroutineDispatcher,
    workerDispatcher: CoroutineDispatcher,
    produce: suspend (submit: suspend (I) -> Unit) -> Unit,
    process: suspend (I) -> O,
    onReadyBatch: suspend (List<O>) -> Unit,
) = coroutineScope {
    val workers = workerCount.coerceAtLeast(1)
    val capacity = maxInFlight.coerceAtLeast(workers)
    val inFlightLimiter = Semaphore(capacity)
    val workQueue = Channel<Pair<Long, I>>(capacity = capacity)
    val completedQueue = Channel<Pair<Long, O>>(capacity = capacity)
    val parentContext = currentCoroutineContext()

    val producer = launch(producerDispatcher) {
        var nextSeq = 0L
        try {
            produce { item ->
                parentContext.ensureActive()
                inFlightLimiter.acquire()
                try {
                    workQueue.send(nextSeq++ to item)
                } catch (error: Throwable) {
                    inFlightLimiter.release()
                    throw error
                }
            }
            workQueue.close()
        } catch (cancelled: CancellationException) {
            workQueue.close(cancelled)
            throw cancelled
        } catch (error: Throwable) {
            workQueue.close(error)
            throw error
        }
    }

    val workerJobs = List(workers) {
        launch(workerDispatcher) {
            for ((seq, item) in workQueue) {
                currentCoroutineContext().ensureActive()
                val result = process(item)
                completedQueue.send(seq to result)
            }
        }
    }

    val closer = launch {
        workerJobs.forEach { it.join() }
        completedQueue.close()
    }

    try {
        var nextEmitSeq = 0L
        val reorderBuffer = HashMap<Long, O>()
        val ready = ArrayList<O>()
        for ((seq, output) in completedQueue) {
            parentContext.ensureActive()
            reorderBuffer[seq] = output
            ready.clear()
            while (true) {
                val next = reorderBuffer.remove(nextEmitSeq) ?: break
                nextEmitSeq += 1L
                ready.add(next)
            }
            if (ready.isNotEmpty()) {
                val emittedCount = ready.size
                onReadyBatch(ready.toList())
                repeat(emittedCount) { inFlightLimiter.release() }
            }
        }
        producer.join()
        closer.join()
        parentContext.ensureActive()
    } finally {
        producer.cancel()
        workerJobs.forEach { it.cancel() }
        closer.cancel()
        workQueue.cancel()
        completedQueue.cancel()
        withContext(NonCancellable) {
            producer.join()
            workerJobs.forEach { it.join() }
            closer.join()
        }
    }
}

internal fun sampledAudioFingerprint(channel: FileChannel): String? {
    val size = channel.size()
    if (size <= 0L) return null
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(size).array())
    val sampleSize = minOf(size, 64 * 1024L).toInt()
    val buffer = ByteBuffer.allocate(sampleSize)
    val offsets = listOf(0L, ((size - sampleSize) / 2L).coerceAtLeast(0L), size - sampleSize).distinct()
    for (offset in offsets) {
        buffer.clear()
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) <= 0) return null
        }
        digest.update(buffer.array())
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

@Singleton
internal class EnglishZipformerTranscriptionBackend @Inject constructor(
    private val resolver: ContentResolver,
    private val decoder: AndroidSasayakiAudioDecoder,
    private val resources: EnglishTranscriptionResources,
    private val runtime: SasayakiRuntimeRepository,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : EnglishTranscriptionBackend {
    override val modelId: String
        get() = EnglishTranscriptionResources.DEFAULT_MODEL_ID

    override val isAbiSupported: Boolean
        get() = resources.isAbiSupported()

    override suspend fun duration(source: String): Double = decoder.duration(source)

    override suspend fun audioFingerprint(source: String): String? = withContext(ioDispatcher) {
        try {
            val uri = source.toUri()
            val stream = when (uri.scheme) {
                "content" -> ParcelFileDescriptor.AutoCloseInputStream(
                    resolver.openFileDescriptor(uri, "r") ?: return@withContext null,
                )
                "file" -> FileInputStream(uri.path ?: return@withContext null)
                null -> FileInputStream(source)
                else -> return@withContext null
            }
            stream.use { sampledAudioFingerprint(it.channel) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A non-seekable provider can still support playback and transcription.
            null
        }
    }

    override suspend fun transcribe(
        source: String,
        fromSample: Long,
        preset: SasayakiTranscriptionPreset,
        initialVadNoiseFloorDb: Double?,
        onDownloadRequired: suspend (Long) -> Unit,
        onDownload: suspend (Double) -> Unit,
        onBatch: suspend (EnglishTranscriptionBatch) -> Unit,
    ) = withContext(defaultDispatcher) {
        if (!resources.isAbiSupported()) {
            throw EnglishTranscriptionException(
                EnglishTranscriptionFailureKind.UnsupportedAbi,
                IOException("English on-device transcription requires a 64-bit Android device."),
            )
        }
        val manifest = resources.loadManifest()
        val directories = try {
            prepareSasayakiResources(
                stores = listOf(resources.modelStore(manifest), runtime.store()),
                onDownloadRequired = onDownloadRequired,
                onProgress = onDownload,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.ModelResources)
        }

        val modelDir = directories[0]
        val audioRuntimeDir = directories[1]
        resources.pruneObsoleteModels(manifest)
        try {
            runtime.load(audioRuntimeDir)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.ModelResources)
        } catch (error: LinkageError) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.ModelResources)
        }

        currentCoroutineContext().ensureActive()
        val totalDuration = try {
            decoder.duration(source).also { require(it.isFinite() && it > 0.0) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.AudioSource)
        }

        val fromSeconds = decodeStartSeconds(fromSample)
        val safeFromSample = fromSample.coerceAtLeast(0L)
        val parallelism = parallelismForPreset(preset, Runtime.getRuntime().availableProcessors())

        val engine = try {
            VerdandiEngine.open(
                packFile = File(modelDir, manifest.packFile),
                frameShiftMs = manifest.frameShiftMs,
                timeOffsetMs = manifest.timeOffsetMs,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
        } catch (error: LinkageError) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
        }

        val workerPool = createBackgroundWorkerDispatcher(parallelism.workerCount)
        try {
            val vadScorer = EnglishEnergyVadScorer(initialNoiseFloorDb = initialVadNoiseFloorDb)
            val vad = EnglishVadSegmenter(vadScorer, maxSegmentMs = MAX_VERDANDI_SEGMENT_MS)
            var lastSample = safeFromSample
            var decodedAnySamples = false
            var lastSilenceProgressSample = safeFromSample
            val maxInFlight = (parallelism.workerCount * 2).coerceAtLeast(2)

            runOrderedParallelPipeline<PendingSpeechWork, CompletedSpeechWork>(
                workerCount = parallelism.workerCount,
                maxInFlight = maxInFlight,
                producerDispatcher = ioDispatcher,
                workerDispatcher = workerPool,
                produce = { submit ->
                    try {
                        decoder.decode(source, fromSeconds) { chunk ->
                            currentCoroutineContext().ensureActive()
                            if (chunk.samples.isEmpty()) return@decode
                            decodedAnySamples = true
                            val speechSegments = vad.feed(EnglishPcmChunk(chunk.startSample, chunk.samples))
                            lastSample = chunk.startSample + chunk.samples.size

                            if (speechSegments.isNotEmpty()) {
                                val floorDb = vadScorer.lastNoiseFloorDb
                                for (speech in speechSegments) {
                                    val throughSec = (speech.endSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE)
                                        .coerceAtMost(totalDuration)
                                    submit(
                                        PendingSpeechWork(
                                            speech = speech,
                                            resumeSample = speech.endSample,
                                            throughSeconds = throughSec,
                                            vadNoiseFloorDb = floorDb,
                                        ),
                                    )
                                }
                                lastSilenceProgressSample = vad.inProgressSpeechStartSample ?: lastSample
                            } else if (vad.inProgressSpeechStartSample == null &&
                                lastSample - lastSilenceProgressSample >= SILENCE_PROGRESS_STEP_SAMPLES
                            ) {
                                lastSilenceProgressSample = lastSample
                                val throughSec = (lastSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE)
                                    .coerceAtMost(totalDuration)
                                submit(
                                    PendingSpeechWork(
                                        speech = null,
                                        resumeSample = lastSample,
                                        throughSeconds = throughSec,
                                        vadNoiseFloorDb = vadScorer.lastNoiseFloorDb,
                                    ),
                                )
                            }
                        }

                        currentCoroutineContext().ensureActive()
                        val tailSegments = vad.flush()
                        val tailFloorDb = vadScorer.lastNoiseFloorDb
                        for (speech in tailSegments) {
                            val throughSec = (speech.endSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE)
                                .coerceAtMost(totalDuration)
                            submit(
                                PendingSpeechWork(
                                    speech = speech,
                                    resumeSample = speech.endSample,
                                    throughSeconds = throughSec,
                                    vadNoiseFloorDb = tailFloorDb,
                                ),
                            )
                        }

                        val decodedEndSeconds = lastSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE
                        val missingSeconds = totalDuration - decodedEndSeconds
                        val maxAllowedShortfall = maxAllowedDecodeShortfallSeconds(totalDuration)
                        val noAudioTolerance = minOf(3.0, totalDuration * 0.25)
                        if ((!decodedAnySamples && fromSeconds + noAudioTolerance < totalDuration) ||
                            missingSeconds > maxAllowedShortfall
                        ) {
                            throw EnglishTranscriptionException(
                                EnglishTranscriptionFailureKind.AudioSource,
                                IOException(
                                    "Audio ended unexpectedly early at ${String.format(Locale.US, "%.1f", decodedEndSeconds)}s " +
                                        "(expected ${String.format(Locale.US, "%.1f", totalDuration)}s).",
                                ),
                            )
                        }

                        submit(
                            PendingSpeechWork(
                                speech = null,
                                resumeSample = lastSample,
                                throughSeconds = totalDuration,
                                vadNoiseFloorDb = tailFloorDb,
                            ),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.AudioSource)
                    } catch (error: LinkageError) {
                        throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.AudioSource)
                    }
                },
                process = { work ->
                    val workerContext = currentCoroutineContext()
                    val segment = if (work.speech != null) {
                        val decoded = try {
                            engine.decode(work.speech) { workerContext.ensureActive() }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
                        } catch (error: LinkageError) {
                            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
                        }
                        EnglishTranscribedSegment.fromDecoded(work.speech, decoded)
                    } else {
                        null
                    }
                    CompletedSpeechWork(
                        segment = segment,
                        resumeSample = work.resumeSample,
                        throughSeconds = work.throughSeconds,
                        vadNoiseFloorDb = work.vadNoiseFloorDb,
                    )
                },
                onReadyBatch = { readyItems ->
                    val segments = readyItems.mapNotNull { it.segment }
                    val last = readyItems.last()
                    val latestFloor = readyItems.lastOrNull { it.vadNoiseFloorDb != null }?.vadNoiseFloorDb
                    onBatch(
                        EnglishTranscriptionBatch(
                            segments = segments,
                            resumeSample = last.resumeSample,
                            throughSeconds = last.throughSeconds,
                            vadNoiseFloorDb = latestFloor,
                        ),
                    )
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: LinkageError) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
        } finally {
            workerPool.close()
            engine.close()
        }
    }

    private data class PendingSpeechWork(
        val speech: EnglishSpeechSegment?,
        val resumeSample: Long,
        val throughSeconds: Double,
        val vadNoiseFloorDb: Double?,
    )

    private data class CompletedSpeechWork(
        val segment: EnglishTranscribedSegment?,
        val resumeSample: Long,
        val throughSeconds: Double,
        val vadNoiseFloorDb: Double?,
    )

    companion object {
        private const val SILENCE_PROGRESS_STEP_SAMPLES = 5L * TRANSCRIPTION_SAMPLE_RATE
        // Keep Zipformer2 Stage-0 O(T^2) attention compact (~9 MB/worker vs 16 MB at 20s).
        internal const val MAX_VERDANDI_SEGMENT_MS = 15_000

        /**
         * Creates a bounded daemon thread pool at Android background OS priority so heavy native
         * SIMD decoding never starves the UI thread, RenderThread, or shared `Dispatchers.Default`.
         */
        internal fun createBackgroundWorkerDispatcher(workerCount: Int): kotlinx.coroutines.ExecutorCoroutineDispatcher {
            val threads = workerCount.coerceAtLeast(1)
            val counter = AtomicInteger(0)
            val executor = Executors.newFixedThreadPool(threads) { runnable ->
                Thread(
                    {
                        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                        runnable.run()
                    },
                    "verdandi-worker-${counter.incrementAndGet()}",
                ).apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
            return executor.asCoroutineDispatcher()
        }

        internal fun threadsForPreset(preset: SasayakiTranscriptionPreset): Int =
            parallelismForPreset(preset, Runtime.getRuntime().availableProcessors()).intraOpThreads

        internal fun decodeStartSeconds(fromSample: Long): Double =
            fromSample.coerceAtLeast(0L).toDouble() / TRANSCRIPTION_SAMPLE_RATE

        internal fun maxAllowedDecodeShortfallSeconds(totalDuration: Double): Double {
            if (!totalDuration.isFinite() || totalDuration <= 0.0) return 0.0
            val longFileAllowance = (totalDuration * 0.02).coerceIn(15.0, 60.0)
            val shortFileAllowance = (totalDuration * 0.15).coerceAtLeast(minOf(1.5, totalDuration * 0.25))
            return minOf(longFileAllowance, shortFileAllowance)
        }

        internal fun parallelismForPreset(
            preset: SasayakiTranscriptionPreset,
            availableProcessors: Int,
        ): EnglishParallelismConfig {
            val cores = availableProcessors.coerceAtLeast(1)
            return when (preset) {
                SasayakiTranscriptionPreset.Light -> EnglishParallelismConfig(
                    workerCount = if (cores >= 4) 2 else 1,
                    intraOpThreads = 1,
                )
                SasayakiTranscriptionPreset.Balanced -> EnglishParallelismConfig(
                    workerCount = when {
                        cores >= 8 -> 4
                        cores >= 4 -> 3
                        cores >= 2 -> 2
                        else -> 1
                    },
                    intraOpThreads = 1,
                )
                SasayakiTranscriptionPreset.Fast -> EnglishParallelismConfig(
                    workerCount = when {
                        cores >= 8 -> 6
                        cores >= 4 -> 4
                        cores >= 2 -> 2
                        else -> 1
                    },
                    intraOpThreads = 1,
                )
            }
        }
    }
}
