package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishAsrCoreTest {
    @Test
    fun verdandiCtcDecoderCollapsesRepeatsAndTracksExactWordEndTimestamps() {
        val vocab = arrayOf(
            "<blk>", "<sos/eos>", "<unk>", "▁",
            "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m",
            "n", "o", "p", "q", "r", "s", "t", "u", "v", "w", "x", "y", "z", "'",
        )
        fun idOf(tok: String) = vocab.indexOf(tok).also { assertTrue("Missing $tok", it >= 0) }

        // Frame sequence (20 ms/frame, 30 ms offset):
        //   0: <blk>
        //   1: ▁
        //   2..3: h (repeated)
        //   4: e
        //   5: <blk>
        //   6: '
        //   7..8: s (repeated -> word " he's" spans frames 2..8 => start 70ms, end 210ms)
        //   9: <blk>
        //  10: ▁
        //  11: o
        //  12: z (word " oz" spans frames 11..12 => start 250ms, end 290ms)
        val seq = intArrayOf(
            idOf("<blk>"), idOf("▁"), idOf("h"), idOf("h"), idOf("e"), idOf("<blk>"),
            idOf("'"), idOf("s"), idOf("s"), idOf("<blk>"), idOf("▁"), idOf("o"), idOf("z"),
        )
        val logProbs = FloatArray(seq.size * vocab.size) { -12.0f }
        for (t in seq.indices) {
            logProbs[t * vocab.size + seq[t]] = -0.05f
        }

        val decoded = VerdandiEngine.decodeCtcLogProbsToWords(
            logProbs = logProbs,
            numFrames = seq.size,
            vocab = vocab,
            frameShiftMs = 20L,
            timeOffsetMs = 30L,
        )
        assertEquals(listOf(" he's", " oz"), decoded.tokens)
        assertEquals(" he's oz", decoded.text)
        assertEquals(70L, decoded.tokenOffsetsMs[0])
        assertEquals(250L, decoded.tokenOffsetsMs[1])
        assertNotNull(decoded.tokenEndOffsetsMs)
        assertEquals(210L, decoded.tokenEndOffsetsMs!![0])
        // Repeated ignored special tokens (<unk>) after a word must NOT extend word end time.
        val unkSeq = intArrayOf(
            idOf("▁"), idOf("o"), idOf("z"), idOf("<unk>"), idOf("<unk>"), idOf("<unk>"), idOf("▁"), idOf("a"),
        )
        val unkProbs = FloatArray(unkSeq.size * vocab.size) { -12.0f }
        for (t in unkSeq.indices) {
            unkProbs[t * vocab.size + unkSeq[t]] = -0.05f
        }
        val unkDecoded = VerdandiEngine.decodeCtcLogProbsToWords(
            logProbs = unkProbs,
            numFrames = unkSeq.size,
            vocab = vocab,
            frameShiftMs = 20L,
            timeOffsetMs = 30L,
        )
        assertEquals(listOf(" oz", " a"), unkDecoded.tokens)
        assertEquals(50L, unkDecoded.tokenOffsetsMs[0])
        assertEquals(90L, unkDecoded.tokenEndOffsetsMs!![0])
        assertEquals(170L, unkDecoded.tokenOffsetsMs[1])
    }

    @Test
    fun verdandiManifestAssetIsPinnedAndValid() {
        val candidates = listOf(
            File("src/main/assets/${EnglishTranscriptionResources.MANIFEST_ASSET}"),
            File("app/src/main/assets/${EnglishTranscriptionResources.MANIFEST_ASSET}"),
        )
        val manifestFile = candidates.firstOrNull(File::isFile)
        assertNotNull("Expected Verdandi manifest asset to exist", manifestFile)
        val manifest = Json { ignoreUnknownKeys = true }
            .decodeFromString<EnglishAsrModelManifest>(manifestFile!!.readText(Charsets.UTF_8))
        assertEquals(EnglishTranscriptionResources.DEFAULT_MODEL_ID, manifest.modelId)
        assertEquals("Apache-2.0", manifest.license)
        assertEquals(20L, manifest.frameShiftMs)
        assertEquals(30L, manifest.timeOffsetMs)
        assertEquals(1, manifest.files.size)
        val pack = manifest.files.single()
        assertEquals(manifest.packFile, pack.name)
        assertTrue(pack.url.startsWith("https://"))
        assertTrue(pack.bytes in 8_000_000L..16_000_000L)
        assertTrue(pack.sha256.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun energyVadSegmentsSpeechForceSplitsLongSpeechAndResumesDeterministically() {
        val sampleRate = EnglishAsrConstants.SAMPLE_RATE
        // 1s silence + 2s speech + 1s silence + 2s speech + 1s silence
        val audio = FloatArray(7 * sampleRate)
        fun fillSpeech(startSec: Int, endSec: Int, amp: Float = 0.25f) {
            for (i in startSec * sampleRate until endSec * sampleRate) {
                audio[i] = (amp * sin(2.0 * PI * 440.0 * i / sampleRate)).toFloat()
            }
        }
        fillSpeech(1, 3)
        fillSpeech(4, 6)

        val vad = EnglishVadSegmenter(EnglishEnergyVadScorer())
        val uninterrupted = ArrayList<EnglishSpeechSegment>()
        var pos = 0
        while (pos < audio.size) {
            val end = minOf(audio.size, pos + 4096)
            uninterrupted.addAll(vad.feed(EnglishPcmChunk(pos.toLong(), audio.copyOfRange(pos, end))))
            pos = end
        }
        uninterrupted.addAll(vad.flush())
        assertEquals(2, uninterrupted.size)
        assertTrue(uninterrupted[0].endSample <= uninterrupted[1].startSample)
        assertTrue(uninterrupted[0].rawStartMs in 950L..1100L)
        assertTrue(uninterrupted[0].rawEndMs in 2950L..3100L)
        assertTrue(uninterrupted[1].rawStartMs in 3950L..4100L)

        // Pause mid-way during the second utterance and resume from inProgressSpeechStartSample.
        val vad2 = EnglishVadSegmenter(EnglishEnergyVadScorer())
        val resumed = ArrayList<EnglishSpeechSegment>()
        val pauseAt = (4.5 * sampleRate).toInt()
        pos = 0
        while (pos < pauseAt) {
            val end = minOf(pauseAt, pos + 4096)
            resumed.addAll(vad2.feed(EnglishPcmChunk(pos.toLong(), audio.copyOfRange(pos, end))))
            pos = end
        }
        val checkpoint = vad2.inProgressSpeechStartSample
        assertNotNull(checkpoint)
        assertTrue(checkpoint!! >= uninterrupted[0].endSample)
        assertTrue(checkpoint < 4 * sampleRate)

        vad2.reset()
        pos = checkpoint.toInt()
        while (pos < audio.size) {
            val end = minOf(audio.size, pos + 4096)
            resumed.addAll(vad2.feed(EnglishPcmChunk(pos.toLong(), audio.copyOfRange(pos, end))))
            pos = end
        }
        resumed.addAll(vad2.flush())
        assertEquals(2, resumed.size)
        assertEquals(uninterrupted[1].rawStartMs, resumed[1].rawStartMs)
        assertEquals(uninterrupted[1].rawEndMs, resumed[1].rawEndMs)

        // Continuous 20s speech with a quiet dip at 12.5s must force-split near the dip under 15s cap.
        val longAudio = FloatArray(20 * sampleRate) { i ->
            val sec = i.toDouble() / sampleRate
            val amp = if (sec in 12.3..12.7) 0.02f else 0.3f
            (amp * sin(2.0 * PI * 300.0 * i / sampleRate)).toFloat()
        }
        val longVad = EnglishVadSegmenter(
            EnglishEnergyVadScorer(),
            maxSegmentMs = EnglishZipformerTranscriptionBackend.MAX_VERDANDI_SEGMENT_MS,
        )
        val splitSegs = ArrayList<EnglishSpeechSegment>()
        pos = 0
        while (pos < longAudio.size) {
            val end = minOf(longAudio.size, pos + 4096)
            splitSegs.addAll(longVad.feed(EnglishPcmChunk(pos.toLong(), longAudio.copyOfRange(pos, end))))
            pos = end
        }
        splitSegs.addAll(longVad.flush())
        assertTrue("Expected force split into >= 2 segments, got ${splitSegs.size}", splitSegs.size >= 2)
        assertTrue("Split should land near 12.5s dip, got ${splitSegs[0].rawEndMs}ms", splitSegs[0].rawEndMs in 11_500L..13_500L)
        assertEquals(splitSegs[0].endSample, splitSegs[1].startSample)
    }

    @Test
    fun energyVadSanitizesNonFinitePcmAndNoiseFloorSeed() {
        val scorer = EnglishEnergyVadScorer(initialNoiseFloorDb = Double.NaN)
        assertNull(scorer.lastNoiseFloorDb)

        val dirtyWindow = FloatArray(EnglishAsrConstants.VAD_WINDOW_SAMPLES) { i ->
            when {
                i % 7 == 0 -> Float.NaN
                i % 11 == 0 -> Float.POSITIVE_INFINITY
                i % 13 == 0 -> Float.NEGATIVE_INFINITY
                else -> 0.0f
            }
        }
        assertEquals(EnglishEnergyVadScorer.SILENCE_FLOOR_DB, EnglishEnergyVadScorer.windowDb(dirtyWindow), 1e-6)
        val probs = scorer.score(listOf(dirtyWindow))
        assertEquals(1, probs.size)
        assertTrue(probs[0].isFinite())
        assertTrue(scorer.lastNoiseFloorDb!!.isFinite())
        assertTrue(scorer.lastThresholdDb!!.isFinite())
    }

    @Test
    fun decodeShortfallThresholdRejectsEarlyTruncationOnShortAndLongAudio() {
        // Short 12s clip truncated at 1s (missing 11s) must exceed allowed shortfall (~1.8s).
        val short12 = EnglishZipformerTranscriptionBackend.maxAllowedDecodeShortfallSeconds(12.0)
        assertEquals(1.8, short12, 1e-6)
        assertTrue("11s shortfall on a 12s clip must be rejected", 11.0 > short12)

        // Very short 2s clip allows at most 0.5s shortfall.
        assertEquals(0.5, EnglishZipformerTranscriptionBackend.maxAllowedDecodeShortfallSeconds(2.0), 1e-6)

        // 60s clip allows 9.0s shortfall; 100s clip hits 15.0s; 1-hour book caps at 60.0s.
        assertEquals(9.0, EnglishZipformerTranscriptionBackend.maxAllowedDecodeShortfallSeconds(60.0), 1e-6)
        assertEquals(15.0, EnglishZipformerTranscriptionBackend.maxAllowedDecodeShortfallSeconds(100.0), 1e-6)
        assertEquals(15.0, EnglishZipformerTranscriptionBackend.maxAllowedDecodeShortfallSeconds(500.0), 1e-6)
        assertEquals(60.0, EnglishZipformerTranscriptionBackend.maxAllowedDecodeShortfallSeconds(3600.0), 1e-6)
    }

    @Test
    fun energyVadReportsNullInProgressWhenSilent() {
        val vad = EnglishVadSegmenter(EnglishEnergyVadScorer())
        val out = vad.feed(EnglishPcmChunk(0L, FloatArray(16_000)))
        assertTrue(out.isEmpty())
        assertNull(vad.inProgressSpeechStartSample)
    }

    @Test
    fun energyVadWarmStartsNoiseFloorWhenResumingIntoQuietSpeech() {
        val sampleRate = EnglishAsrConstants.SAMPLE_RATE
        // Continuous quiet speech (~-40 dBFS) with no leading silence, simulating a post-split resume.
        val quietSpeech = FloatArray(3 * sampleRate) { i ->
            (0.014 * sin(2.0 * PI * 350.0 * i / sampleRate)).toFloat()
        }

        val coldVad = EnglishVadSegmenter(EnglishEnergyVadScorer())
        val coldOut = ArrayList<EnglishSpeechSegment>()
        coldOut.addAll(coldVad.feed(EnglishPcmChunk(0L, quietSpeech)))
        coldOut.addAll(coldVad.flush())
        assertTrue("Cold scorer without silence baseline misses -40 dBFS continuous speech", coldOut.isEmpty())

        val warmScorer = EnglishEnergyVadScorer(initialNoiseFloorDb = -65.0)
        val warmVad = EnglishVadSegmenter(warmScorer)
        val warmOut = ArrayList<EnglishSpeechSegment>()
        warmOut.addAll(warmVad.feed(EnglishPcmChunk(0L, quietSpeech)))
        warmOut.addAll(warmVad.flush())
        assertEquals(1, warmOut.size)
        assertTrue("Warm-started VAD should capture quiet resumed speech", warmOut[0].rawEndMs - warmOut[0].rawStartMs >= 2_500L)
        assertNotNull(warmScorer.lastNoiseFloorDb)
    }

    @Test
    fun parallelismPresetsScaleSafelyAcrossDeviceCoreCounts() {
        val light8 = EnglishZipformerTranscriptionBackend.parallelismForPreset(
            SasayakiTranscriptionPreset.Light,
            availableProcessors = 8,
        )
        assertEquals(2, light8.workerCount)

        val balanced8 = EnglishZipformerTranscriptionBackend.parallelismForPreset(
            SasayakiTranscriptionPreset.Balanced,
            availableProcessors = 8,
        )
        assertEquals(4, balanced8.workerCount)

        val fast8 = EnglishZipformerTranscriptionBackend.parallelismForPreset(
            SasayakiTranscriptionPreset.Fast,
            availableProcessors = 8,
        )
        assertEquals(6, fast8.workerCount)

        val fast2 = EnglishZipformerTranscriptionBackend.parallelismForPreset(
            SasayakiTranscriptionPreset.Fast,
            availableProcessors = 2,
        )
        assertEquals(2, fast2.workerCount)
    }

    @Test
    fun energyVadQuickselectMatchesExactSortedPercentileAndContiguousScoring() {
        val random = java.util.Random(42L)
        for (size in listOf(1, 2, 7, 64, 937)) {
            val data = DoubleArray(size) {
                if (random.nextInt(5) == 0) EnglishEnergyVadScorer.SILENCE_FLOOR_DB
                else -90.0 + random.nextDouble() * 85.0
            }
            val sorted = data.sortedArray()
            for (k in listOf(0, size / 10, size / 2, size - 1)) {
                val copy = data.copyOf()
                assertEquals(sorted[k], EnglishEnergyVadScorer.nthElement(copy, 0, size - 1, k), 0.0)
            }
        }
        val sampleRate = EnglishAsrConstants.SAMPLE_RATE
        val pcm = FloatArray(sampleRate * 2) { i ->
            (0.18 * sin(2.0 * PI * 320.0 * i / sampleRate)).toFloat()
        }
        val scorerA = EnglishEnergyVadScorer()
        val scorerB = EnglishEnergyVadScorer()
        val windowSize = EnglishAsrConstants.VAD_WINDOW_SAMPLES
        val pending = pcm.copyOfRange(0, windowSize)
        val count = (pcm.size - windowSize) / windowSize
        val expected = scorerA.score(
            listOf(pending.copyOf()) + List(count) { idx ->
                val off = windowSize + idx * windowSize
                pcm.copyOfRange(off, off + windowSize)
            },
        )
        val actual = scorerB.scoreContiguous(pending, pcm, windowSize, windowSize, count)
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals(expected[i], actual[i], 1e-12)
        }
    }
}
