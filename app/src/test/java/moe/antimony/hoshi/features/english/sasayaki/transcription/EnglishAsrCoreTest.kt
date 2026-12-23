package moe.antimony.hoshi.features.english.sasayaki.transcription

import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishAsrCoreTest {
    @Test
    fun fbankMatchesKaldiFrameCountsAndProducesFiniteFeatures() {
        assertEquals(0, EnglishKaldiFbank.frameCount(0))
        assertEquals(1, EnglishKaldiFbank.frameCount(160))
        assertEquals(100, EnglishKaldiFbank.frameCount(16_000))

        val silence = FloatArray(16_000)
        val silentFeats = EnglishKaldiFbank.compute(silence)
        assertEquals(100 * 80, silentFeats.size)
        val expectedFloor = ln(1.1920928955078125e-7).toFloat()
        assertEquals(expectedFloor, silentFeats[0], 1e-4f)

        // 1 kHz pure tone should concentrate energy near mid mel bins and stay strictly finite.
        val tone = FloatArray(16_000) { i -> (0.5 * sin(2.0 * PI * 1000.0 * i / 16_000.0)).toFloat() }
        val toneFeats = EnglishKaldiFbank.compute(tone)
        assertEquals(100 * 80, toneFeats.size)
        assertTrue(toneFeats.all { it.isFinite() })
        val midFrameOffset = 50 * 80
        var maxBin = 0
        for (b in 1 until 80) {
            if (toneFeats[midFrameOffset + b] > toneFeats[midFrameOffset + maxBin]) maxBin = b
        }
        assertTrue("Expected 1 kHz peak in mel bin 25..42, got $maxBin", maxBin in 25..42)
    }

    @Test
    fun tokenTableMaterializesSentencePieceAndUtf8ByteFallback() {
        val rawTable = """
            <blk> 0
            <sos/eos> 1
            <unk> 2
            <0x44> 3
            <0xE2> 4
            <0x80> 5
            <0x99> 6
            <0xFF> 7
            ▁ 8
            ursley 9
            s 10
            ▁, 11
            ▁the 12
        """.trimIndent()
        val table = EnglishTokenTable.parse(rawTable)
        assertEquals(0, table.blankId)
        assertEquals(2, table.unkId)
        assertEquals(1, table.eosId)
        assertTrue(table.isSentencePiece)

        // " Dursley’s, the" with byte-fallback uppercase D and UTF-8 right single quote.
        val ids = intArrayOf(8, 3, 9, 4, 5, 6, 10, 11, 12)
        val times = longArrayOf(100, 140, 200, 300, 340, 380, 420, 460, 520)
        val decoded = table.materialize(ids, times)

        assertEquals(" Dursley’s, the", decoded.text)
        assertEquals(7, decoded.tokens.size)
        assertEquals("D", decoded.tokens[1])
        assertEquals(140L, decoded.tokenOffsetsMs[1])
        assertEquals("’", decoded.tokens[3])
        assertEquals(300L, decoded.tokenOffsetsMs[3])
        assertEquals(",", decoded.tokens[5])

        // Malformed UTF-8 byte sequence must not throw.
        val bad = table.materialize(intArrayOf(7), longArrayOf(40))
        assertEquals("\uFFFD", bad.text)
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

        // Continuous 25s speech with a quiet dip at 17s must force-split near the dip.
        val longAudio = FloatArray(25 * sampleRate) { i ->
            val sec = i.toDouble() / sampleRate
            val amp = if (sec in 16.8..17.2) 0.02f else 0.3f
            (amp * sin(2.0 * PI * 300.0 * i / sampleRate)).toFloat()
        }
        val longVad = EnglishVadSegmenter(EnglishEnergyVadScorer(), maxSegmentMs = 20_000)
        val splitSegs = ArrayList<EnglishSpeechSegment>()
        pos = 0
        while (pos < longAudio.size) {
            val end = minOf(longAudio.size, pos + 4096)
            splitSegs.addAll(longVad.feed(EnglishPcmChunk(pos.toLong(), longAudio.copyOfRange(pos, end))))
            pos = end
        }
        splitSegs.addAll(longVad.flush())
        assertTrue("Expected force split into >= 2 segments, got ${splitSegs.size}", splitSegs.size >= 2)
        assertTrue("Split should land near 17s dip, got ${splitSegs[0].rawEndMs}ms", splitSegs[0].rawEndMs in 16_000L..18_000L)
        assertEquals(splitSegs[0].endSample, splitSegs[1].startSample)
    }

    @Test
    fun cueBuilderProtectsEnglishAbbreviationsDecimalsAndSplitsLongGaps() {
        val builder = EnglishAsrCueBuilder()
        val seg = EnglishTranscribedSegment(
            startMs = 0L,
            endMs = 9_000L,
            rawStartMs = 500L,
            rawEndMs = 8_500L,
            tokens = listOf(
                " Mr", ".", " Dursley", " met", " J", ".", " K", ".", " Rowling", " at", " 3", ".", "14", ".", "”",
                " Hello", "!",
            ),
            tokenTimesMs = listOf(
                600L, 700L, 900L, 1200L, 1500L, 1600L, 1800L, 1900L, 2100L, 2500L, 2800L, 2900L, 3000L, 3300L, 3400L,
                5500L, 6000L,
            ),
        )
        val cues = builder.build(listOf(seg))
        assertEquals(2, cues.size)
        assertEquals("Mr. Dursley met J. K. Rowling at 3.14.”", cues[0].text)
        assertEquals(500L, cues[0].startMs)
        assertEquals("Hello!", cues[1].text)
        assertTrue(cues[0].endMs <= cues[1].startMs)
        assertTrue(cues[1].endMs <= 9_000L)

        // Verify abbreviation helper directly.
        assertTrue(EnglishAsrCueBuilder.isAbbreviationDot("Mrs."))
        assertTrue(EnglishAsrCueBuilder.isAbbreviationDot("of No."))
        assertTrue(EnglishAsrCueBuilder.isAbbreviationDot("J."))
        assertFalse(EnglishAsrCueBuilder.isAbbreviationDot("normal."))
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
            moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset.Light,
            availableProcessors = 8,
        )
        assertEquals(1, light8.workerCount)
        assertEquals(1, light8.intraOpThreads)

        val balanced8 = EnglishZipformerTranscriptionBackend.parallelismForPreset(
            moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset.Balanced,
            availableProcessors = 8,
        )
        assertEquals(2, balanced8.workerCount)
        assertEquals(2, balanced8.intraOpThreads)

        val fast8 = EnglishZipformerTranscriptionBackend.parallelismForPreset(
            moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset.Fast,
            availableProcessors = 8,
        )
        assertEquals(4, fast8.workerCount)
        assertEquals(2, fast8.intraOpThreads)

        val fast2 = EnglishZipformerTranscriptionBackend.parallelismForPreset(
            moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset.Fast,
            availableProcessors = 2,
        )
        assertEquals(2, fast2.workerCount)
        assertEquals(1, fast2.intraOpThreads)
    }
}
