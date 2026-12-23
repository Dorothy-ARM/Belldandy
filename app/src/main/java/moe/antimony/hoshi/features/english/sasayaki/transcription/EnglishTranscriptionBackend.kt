package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.io.File
import java.io.IOException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.DefaultDispatcher
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.transcription.AndroidSasayakiAudioDecoder
import moe.antimony.hoshi.features.sasayaki.transcription.AudioSamples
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

@Singleton
internal class EnglishZipformerTranscriptionBackend @Inject constructor(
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

        val safeFromSample = fromSample.coerceAtLeast(0L)
        val fromSeconds = (safeFromSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE).coerceAtMost(totalDuration)
        val intraOpThreads = threadsForPreset(preset)

        val engine = try {
            OnnxEnglishZipformerEngine.open(
                encoderFile = File(modelDir, manifest.encoderFile),
                decoderFile = File(modelDir, manifest.decoderFile),
                joinerFile = File(modelDir, manifest.joinerFile),
                tokensFile = File(modelDir, manifest.tokensFile),
                intraOpThreads = intraOpThreads,
                contextSize = manifest.contextSize,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
        } catch (error: LinkageError) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
        }

        try {
            val vadScorer = EnglishEnergyVadScorer(initialNoiseFloorDb = initialVadNoiseFloorDb)
            val vad = EnglishVadSegmenter(vadScorer)
            var lastSample = safeFromSample
            var decodedAnySamples = false
            var lastSilenceProgressSample = safeFromSample

            coroutineScope {
                val context = currentCoroutineContext()
                val chunks = Channel<AudioSamples>(capacity = 16)
                val decoding = launch(ioDispatcher) {
                    try {
                        decoder.decode(source, fromSeconds) { samples ->
                            chunks.send(samples)
                        }
                        chunks.close()
                    } catch (cancelled: CancellationException) {
                        chunks.close(cancelled)
                        throw cancelled
                    } catch (error: Exception) {
                        val failure = error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.AudioSource)
                        chunks.close(failure)
                        throw failure
                    }
                }
                try {
                    for (chunk in chunks) {
                        context.ensureActive()
                        if (chunk.samples.isEmpty()) continue
                        decodedAnySamples = true
                        val speechSegments = vad.feed(EnglishPcmChunk(chunk.startSample, chunk.samples))
                        lastSample = chunk.startSample + chunk.samples.size

                        if (speechSegments.isNotEmpty()) {
                            val transcribed = ArrayList<EnglishTranscribedSegment>(speechSegments.size)
                            for (speech in speechSegments) {
                                context.ensureActive()
                                val decoded = try {
                                    engine.decode(speech) { context.ensureActive() }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
                                }
                                transcribed.add(EnglishTranscribedSegment.fromDecoded(speech, decoded))
                            }
                            val resumeSample = vad.inProgressSpeechStartSample ?: lastSample
                            val throughSec = (resumeSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE).coerceAtMost(totalDuration)
                            lastSilenceProgressSample = resumeSample
                            onBatch(EnglishTranscriptionBatch(transcribed, resumeSample, throughSec, vadScorer.lastNoiseFloorDb))
                        } else if (vad.inProgressSpeechStartSample == null &&
                            lastSample - lastSilenceProgressSample >= SILENCE_PROGRESS_STEP_SAMPLES
                        ) {
                            lastSilenceProgressSample = lastSample
                            val throughSec = (lastSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE).coerceAtMost(totalDuration)
                            onBatch(EnglishTranscriptionBatch(emptyList(), lastSample, throughSec, vadScorer.lastNoiseFloorDb))
                        }
                    }

                    // Ensure producer finished cleanly without swallowing errors.
                    decoding.join()
                    context.ensureActive()

                    val tailSegments = vad.flush()
                    val tailTranscribed = ArrayList<EnglishTranscribedSegment>(tailSegments.size)
                    for (speech in tailSegments) {
                        context.ensureActive()
                        val decoded = try {
                            engine.decode(speech) { context.ensureActive() }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Recognition)
                        }
                        tailTranscribed.add(EnglishTranscribedSegment.fromDecoded(speech, decoded))
                    }

                    val decodedEndSeconds = lastSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE
                    val missingSeconds = totalDuration - decodedEndSeconds
                    val maxAllowedShortfall = (totalDuration * 0.02).coerceIn(15.0, 60.0)
                    if ((!decodedAnySamples && fromSeconds + 3.0 < totalDuration) ||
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

                    onBatch(EnglishTranscriptionBatch(tailTranscribed, lastSample, totalDuration, vadScorer.lastNoiseFloorDb))
                } finally {
                    decoding.cancel()
                    chunks.cancel()
                }
            }
        } finally {
            engine.close()
        }
    }

    companion object {
        private const val SILENCE_PROGRESS_STEP_SAMPLES = 5L * TRANSCRIPTION_SAMPLE_RATE

        internal fun threadsForPreset(preset: SasayakiTranscriptionPreset): Int = when (preset) {
            SasayakiTranscriptionPreset.Light -> 1
            SasayakiTranscriptionPreset.Balanced -> 2
            SasayakiTranscriptionPreset.Fast -> 4
        }
    }
}
