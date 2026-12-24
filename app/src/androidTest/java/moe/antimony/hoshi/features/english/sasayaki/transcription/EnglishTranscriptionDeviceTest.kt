package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.transcription.AndroidSasayakiAudioDecoder
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiRuntimeRepository
import moe.antimony.hoshi.features.sasayaki.transcription.TRANSCRIPTION_SAMPLE_RATE
import moe.antimony.hoshi.features.sasayaki.transcription.transcriptionRuntimeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device Verdandi C++20 native engine verification tests.
 *
 * Uses only read-only reads of pre-installed model weights (never mutating user books/preferences).
 */
@RunWith(AndroidJUnit4::class)
class EnglishTranscriptionDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val arguments = InstrumentationRegistry.getArguments()

    @Test
    fun verdandiNativeLoadsCleanlyAndComputesKaldiFbankWithoutSigill() {
        val api = VerdandiNative.load()
        val isa = api.verdandi_isa_name()
        Log.i(TAG, "Verdandi active ISA on device: $isa (ABI=${Build.SUPPORTED_ABIS.firstOrNull()})")
        assertTrue("Unexpected Verdandi ISA: $isa", isa in setOf("arm64-i8mm", "arm64-dotprod", "arm64-neon", "scalar"))

        val pcm = FloatArray(16_000) { i -> (0.5 * sin(2.0 * PI * 1000.0 * i / 16_000.0)).toFloat() }
        val frames = api.verdandi_compute_fbank(pcm, pcm.size, null, 0)
        assertEquals(98, frames)
        val fbank = FloatArray(frames * 80)
        assertEquals(frames, api.verdandi_compute_fbank(pcm, pcm.size, fbank, frames))
        assertTrue("Fbank features must be finite", fbank.all { it.isFinite() })
        val midOffset = 49 * 80
        var maxBin = 0
        for (b in 1 until 80) {
            if (fbank[midOffset + b] > fbank[midOffset + maxBin]) maxBin = b
        }
        assertTrue("Expected 1 kHz peak in mel bin 25..42, got $maxBin", maxBin in 25..42)
    }

    @Test
    fun verdandiRealClipMatchesAcrossPresetsAndPauseResume() = runBlocking {
        val clipPath = arguments.getString("englishClip")
        assumeTrue("Pass -e englishClip /path/to/clip.wav to run real Verdandi device test", !clipPath.isNullOrBlank())
        val clipFile = File(clipPath!!)
        assertTrue("Missing englishClip: ${clipFile.absolutePath}", clipFile.isFile)

        val resources = EnglishTranscriptionResources(context, Dispatchers.IO)
        assertTrue("64-bit ABI required for English ASR", resources.isAbiSupported())
        val manifest = resources.loadManifest()
        val packFile = File(resources.modelDirectory(manifest), manifest.packFile)
        assumeTrue("Pre-installed Verdandi pack not present at ${packFile.absolutePath}", packFile.isFile)

        val runtimeCatalog = transcriptionRuntimeCatalog(context)
        val supportedAbis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        val abi = supportedAbis.first { it in runtimeCatalog }
        val runtimeDir = File(context.noBackupFilesDir, "SasayakiRuntime/$abi")
        val runtimeSpec = runtimeCatalog.getValue(abi).single()
        assumeTrue("Pre-installed audio runtime not present", File(runtimeDir, runtimeSpec.name).isFile)
        SasayakiRuntimeRepository(context, Dispatchers.IO).load(runtimeDir)

        val decoder = AndroidSasayakiAudioDecoder(context, Dispatchers.IO)
        val source = clipFile.toURI().toString()
        val duration = decoder.duration(source)
        assertTrue("Expected positive clip duration, got $duration", duration >= 5.0)

        val speechSegments = ArrayList<EnglishSpeechSegment>()
        val vadScorer = EnglishEnergyVadScorer()
        val vad = EnglishVadSegmenter(vadScorer, maxSegmentMs = EnglishZipformerTranscriptionBackend.MAX_VERDANDI_SEGMENT_MS)
        decoder.decode(source, 0.0) { chunk ->
            if (chunk.samples.isNotEmpty()) {
                speechSegments.addAll(vad.feed(EnglishPcmChunk(chunk.startSample, chunk.samples)))
            }
        }
        speechSegments.addAll(vad.flush())
        assertTrue("Expected at least 2 speech segments from clip, got ${speechSegments.size}", speechSegments.size >= 2)

        val cores = Runtime.getRuntime().availableProcessors()

        suspend fun runPreset(preset: SasayakiTranscriptionPreset): List<EnglishTranscribedSegment> {
            val cfg = EnglishZipformerTranscriptionBackend.parallelismForPreset(preset, cores)
            val engine = VerdandiEngine.open(
                packFile = packFile,
                frameShiftMs = manifest.frameShiftMs,
                timeOffsetMs = manifest.timeOffsetMs,
            )
            val results = ArrayList<EnglishTranscribedSegment>()
            var peakNativeHeapMb = 0L
            var peakTotalPssMb = 0
            val started = SystemClock.elapsedRealtime()
            try {
                runOrderedParallelPipeline<EnglishSpeechSegment, EnglishTranscribedSegment>(
                    workerCount = cfg.workerCount,
                    maxInFlight = (cfg.workerCount * 2).coerceAtLeast(2),
                    producerDispatcher = Dispatchers.IO,
                    workerDispatcher = Dispatchers.Default,
                    produce = { submit -> for (seg in speechSegments) submit(seg) },
                    process = { seg ->
                        val decoded = engine.decode(seg) {}
                        val heapMb = Debug.getNativeHeapAllocatedSize() / (1024 * 1024)
                        if (heapMb > peakNativeHeapMb) peakNativeHeapMb = heapMb
                        val memInfo = Debug.MemoryInfo()
                        Debug.getMemoryInfo(memInfo)
                        val pssMb = memInfo.totalPss / 1024
                        if (pssMb > peakTotalPssMb) peakTotalPssMb = pssMb
                        EnglishTranscribedSegment.fromDecoded(seg, decoded)
                    },
                    onReadyBatch = { ready -> results.addAll(ready) },
                )
            } finally {
                engine.close()
            }
            val elapsedMs = SystemClock.elapsedRealtime() - started
            val speedX = duration / (elapsedMs / 1000.0).coerceAtLeast(0.001)
            Log.i(
                TAG,
                "Verdandi isa=${VerdandiNative.load().verdandi_isa_name()} preset=${preset.name} " +
                    "workers=${cfg.workerCount} duration=${"%.2f".format(duration)}s elapsed=${elapsedMs}ms " +
                    "speed=${"%.2f".format(speedX)}x peakNativeHeapMB=$peakNativeHeapMb " +
                    "peakTotalPssMB=$peakTotalPssMb segments=${results.size}",
            )
            return results
        }

        val lightSegs = runPreset(SasayakiTranscriptionPreset.Light)
        val balancedSegs = runPreset(SasayakiTranscriptionPreset.Balanced)
        val fastSegs = runPreset(SasayakiTranscriptionPreset.Fast)

        val fullText = lightSegs.joinToString(" ") { it.text.trim() }.trim()
        Log.i(TAG, "Verdandi recognized (${fullText.length} chars): ${fullText.take(260)}")
        assertTrue("Expected substantial non-empty English recognition text, got: '$fullText'", fullText.length >= 80)
        assertEquals("Balanced preset must match Light preset exactly", lightSegs, balancedSegs)
        assertEquals("Fast preset must match Light preset exactly", lightSegs, fastSegs)

        // Verify mid-clip pause & resume using warm VAD noise floor on the real decoder + Verdandi engine.
        val pauseSample = speechSegments.first().endSample
        val resumedSegs = ArrayList<EnglishSpeechSegment>()
        val resumeVad = EnglishVadSegmenter(
            EnglishEnergyVadScorer(initialNoiseFloorDb = vadScorer.lastNoiseFloorDb),
            maxSegmentMs = EnglishZipformerTranscriptionBackend.MAX_VERDANDI_SEGMENT_MS,
        )
        decoder.decode(source, pauseSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE) { chunk ->
            if (chunk.samples.isNotEmpty()) {
                resumedSegs.addAll(resumeVad.feed(EnglishPcmChunk(chunk.startSample, chunk.samples)))
            }
        }
        resumedSegs.addAll(resumeVad.flush())
        assertTrue("Resumed decode must produce remaining speech segments", resumedSegs.isNotEmpty())

        val engine = VerdandiEngine.open(packFile, manifest.frameShiftMs, manifest.timeOffsetMs)
        try {
            val decodedResumed = resumedSegs.map { seg ->
                EnglishTranscribedSegment.fromDecoded(seg, engine.decode(seg) {})
            }
            val resumedText = decodedResumed.joinToString(" ") { it.text.trim() }.trim()
            assertTrue("Resumed recognition must produce non-empty English text", resumedText.length >= 40)
            assertTrue(
                "Resumed timestamps must not regress before pause boundary",
                decodedResumed.all { it.startMs >= (pauseSample * 1000L / TRANSCRIPTION_SAMPLE_RATE) - 500L },
            )
            // Verify post-encode cooperative cancellation fires cleanly after native inference returns.
            var calls = 0
            var cancelledAfterEncode = false
            try {
                engine.decode(resumedSegs.first()) {
                    calls += 1
                    if (calls >= 2) throw CancellationException("Test post-encode cancel")
                }
            } catch (_: CancellationException) {
                cancelledAfterEncode = true
            }
            assertTrue("Post-encode cancellation callback must abort cleanly", cancelledAfterEncode)
            assertEquals(2, calls)
        } finally {
            engine.close()
        }
    }

    companion object {
        private const val TAG = "VerdandiDeviceTest"
    }
}
