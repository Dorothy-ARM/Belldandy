package moe.antimony.hoshi.features.english.sasayaki.transcription

import com.sun.jna.Pointer
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelFile
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishAcousticGapRefinerTest {
    private fun gap(text: String, duration: Double = 5.0) =
        AcousticGapCandidate(17, text.split(' '), 1.0, 1.0 + duration)

    @Test
    fun enginePassesLocalFramesAndModelTokenIdsToNativeAlignmentAndHonoursClose() {
        val vocab = listOf("<blk>", "<sos/eos>", "<unk>", "▁", "i", "'", "m", "h", "e", "r")
        var destroyed = false
        val api = Proxy.newProxyInstance(
            VerdandiNative::class.java.classLoader, arrayOf(VerdandiNative::class.java),
        ) { _, method, args ->
            when (method.name) {
                "verdandi_create" -> Pointer(1L)
                "verdandi_vocab_size" -> vocab.size
                "verdandi_token" -> vocab[args[1] as Int]
                "verdandi_encode_pcm" -> {
                    assertEquals(16000, args[2])
                    (args[3] as FloatArray)[0] = -0.25f
                    40
                }
                "verdandi_ctc_force_align" -> {
                    assertEquals(-0.25f, (args[0] as FloatArray)[0])
                    assertEquals(40, args[1])
                    assertEquals(vocab.size, args[2])
                    assertEquals(listOf(4, 5, 6, 3, 7, 8, 9, 8), (args[3] as IntArray).toList())
                    assertEquals(0, args[5])
                    (args[7] as IntArray)[7] = 38
                    1
                }
                "verdandi_destroy" -> { destroyed = true; null }
                else -> error(method.name)
            }
        } as VerdandiNative
        val file = Files.createTempFile("fake-verdandi", ".pack").toFile()
        try {
            val engine = VerdandiEngine.open(file, api = api)
            val pcm = FloatArray(16000)
            engine.use {
                assertNull(it.encodePcmToLogProbs(FloatArray(80)) {})
                val (data, n) = it.encodePcmToLogProbs(pcm) {}!!
                val result = it.forceAlign(data, n, it.tokenIds("i'm here")!!)!!
                assertEquals(38, result.endFrames.last())
                assertNull(it.tokenIds("unknown!"))
            }
            assertTrue(destroyed)
            assertThrows(IllegalStateException::class.java) { engine.encodePcmToLogProbs(pcm) {} }
        } finally {
            file.delete()
        }
    }

    @Test
    fun spokenFormsKeepOneRangePerEpubWordAndExclusiveFrameEnds() {
        val target = gap("1637 1997 2000 1 Mr. Mrs. Dr. St. can’t 24 100 0 9999").target()!!
        assertEquals(
            listOf("sixteen thirty seven", "nineteen ninety seven", "two thousand", "one",
                "mister", "missus", "doctor", "saint", "can't", "twenty four", "one hundred",
                "zero", "nine thousand nine hundred ninety nine"),
            target.ranges.map { target.text.substring(it.tokStart, it.tokEnd) },
        )
        assertEquals((17..29).toList(), target.ranges.map { it.bookIndex })
        assertTrue(target.ranges.zipWithNext().all { (a, b) -> a.tokEnd + 1 == b.tokStart })
        val n = target.text.length
        val result = VerdandiForceAlignResult(
            IntArray(n) { it * 2 }, IntArray(n) { it * 2 + 1 },
            FloatArray(n) { if (target.text[it] == ' ') -8f else -0.5f },
        )
        val hits = target.aggregate(result, 10.0, 20, 30)
        assertEquals(17, hits.first().bookIndex)
        assertEquals(10.03, hits.first().startSec, 1e-8)
        assertEquals(10.81, hits.first().endSec, 1e-8)
        assertTrue(hits.all { it.llr == -0.5 })
        assertNull(gap("10000").target())
    }

    private fun AcousticGapCandidate.scored(vararg scores: Double): List<AcousticWordHit> {
        assertEquals(words.size, scores.size)
        return scores.mapIndexed { i, llr ->
            val start = startSec + 0.3 * i
            AcousticWordHit(firstBookIndex + i, start, start + 0.26, llr)
        }
    }

    private fun confirm(text: String, vararg scores: Double) = gap(text).run {
        confirmed(target()!!, scored(*scores))
    }

    @Test
    fun rejectsMissingNarrationWrongBookAndWeakShortTags() {
        assertTrue(confirm("said Professor McGonagall", -3.34, -4.87, -4.97).isEmpty())
        assertTrue(confirm("said Professor McGonagall", -1.1, -0.1, -0.2).isEmpty())
        assertTrue(confirm("said Professor McGonagall", -0.9, -0.9, -0.9).isEmpty())
        assertTrue(confirm("waiting for the mysterious stranger", -4.0, 0.0, -0.2, -4.4, -3.3).isEmpty())
        assertTrue(confirm("of the", 0.0, 0.0).isEmpty())
        assertTrue(confirm("the stranger", 0.0, -1.6).isEmpty())
        assertTrue(confirm("silent stranger", -1.5, -1.5).isEmpty())
        assertTrue(confirm("Harry", 0.0).isEmpty())
        assertTrue(confirm("Gryffindor", -0.76).isEmpty())
        assertEquals(1, confirm("Gryffindor", -0.75).size)
    }

    @Test
    fun trimsWeakEdgesAndRequiresStrongCloseNeighboursForOneBridge() {
        assertEquals(listOf(18, 19, 20),
            confirm("the keep me quiet now", -1.6, -0.4, -2.6, -0.2, -3.4).map { it.bookIndex })
        assertTrue(confirm("keep me quiet", -1.31, -2.0, -0.1).isEmpty())
        assertTrue(confirm("keep me quiet", 0.0, -2.61, 0.0).isEmpty())
        assertTrue(confirm("keep me so quiet", 0.0, -2.0, -2.0, 0.0).isEmpty())
        val g = gap("keep me quiet")
        val hits = g.scored(0.0, -2.0, 0.0).toMutableList()
        hits[2] = hits[2].copy(startSec = 2.0, endSec = 2.3)
        assertTrue(g.confirmed(g.target()!!, hits).isEmpty())
    }

    @Test
    fun rejectsOverlapsOutOfBoundsShortOrImplausiblyFastWords() {
        val g = gap("keep quiet")
        val hits = g.scored(0.0, 0.0)
        fun reject(a: AcousticWordHit, b: AcousticWordHit) {
            assertTrue(g.confirmed(g.target()!!, listOf(a, b)).isEmpty())
        }
        reject(hits[0], hits[1].copy(startSec = 1.25))
        reject(hits[0].copy(startSec = 0.84), hits[1])
        reject(hits[0], hits[1].copy(startSec = 5.9, endSec = 6.16))
        reject(hits[0].copy(endSec = 1.07), hits[1])
        reject(hits[0].copy(endSec = 1.08), hits[1].copy(startSec = 1.081, endSec = 1.19))
        reject(hits[0], hits[1].copy(endSec = 4.0))
        reject(hits[0], hits[1].copy(llr = Double.NaN))
    }

    @Test
    fun budgetsIncludePaddingAndOverlapAndPreferMoreRecoverableWords() {
        val tiny = gap("longer", 0.44)
        val huge = gap("huge chapter", 24.01)
        val dense = gap("keep me quiet", 1.0)
        val plans = planAcousticGaps(List(200) { gap("longer", 1.0) } + listOf(tiny, huge, dense)) {}
        assertEquals(150, plans.size)
        assertEquals(dense, plans.first().gap)
        assertEquals(0.70, plans.first().windows.single().originSec, 1e-9)
        assertEquals(25600, plans.first().windows.single().sampleCount)
        assertTrue(plans.none { it.gap == tiny || it.gap == huge })
        val long = planAcousticGaps(List(150) { gap("longer dialogue", 24.0) }) {}
        assertEquals(16, long.size)
        val windows = long.flatMap { it.windows }
        assertEquals(32, windows.size)
        assertTrue(windows.all { it.sampleCount <= 15.5 * 16000 })
        assertTrue(windows.sumOf { it.sampleCount } <= 420 * 16000)
        assertTrue(planAcousticGaps(listOf(gap("of the"), gap("short"))) {}.isEmpty())
        val edge = planAcousticGaps(listOf(gap("longer", 14.9), gap("longer", 14.901))) {}
        assertEquals(listOf(1, 2), edge.map { it.windows.size })
    }

    @Test
    fun shortOmissionsCannotCrowdRealDialogueOutOfTheBudget() {
        val omission = gap("he is up to it so we go on by", 0.6)
        val dialogue = gap("best if I keep me mouth shut", 6.0)
        val capped = gap("we go down to see it at dawn", 1.25)
        val partial = gap("when my Great Auntie Enid offered him a meringue", 2.0).copy(untimedCount = 1)
        val candidates = List(150) { omission } + listOf(partial, capped, dialogue, partial.copy(untimedCount = 0))
        assertEquals(listOf(dialogue, capped, partial), planAcousticGaps(candidates) {}.map { it.gap })
    }

    @Test
    fun joinsOverlappingEncodesOnOriginalFrameClock() {
        val windows = planAcousticGaps(listOf(gap("long dialogue", 20.0))) {}.single().windows
        val (data, frames) = encodeWindows(windows, 2, 20) { w ->
            val offset = (w.startSample - windows.first().startSample) / 320
            val n = w.sampleCount / 320 - 5
            FloatArray(n * 2) { (2 * offset + it).toFloat() } to n
        }!!
        assertEquals(1025, frames)
        assertTrue(data.indices.all { data[it] == it.toFloat() })
    }

    private val left = "Bright lanterns filled every corner"
    private val right = "Suddenly several owls flew away"
    private fun fixture(middle: String): EpubBook {
        val html = "<html><body><p>$left.</p><p>$middle!</p><p>$right.</p></body></html>"
        return EpubBook(title = "Fixture", language = "en",
            chapters = listOf(EpubChapter("x", "x.xhtml", "application/xhtml+xml", html)))
    }

    private val segments = listOf(left, right).mapIndexed { i, line ->
        val start = 1000L + i * 7000L
        val words = line.split(' ').map { " $it" }
        val times = words.indices.map { start + 300L * it }
        EnglishTranscribedSegment(start, start + 1400, start, start + 1400, words, times, times.map { it + 200 })
    }

    @Test
    fun mixedGapRecoversOnlySpokenDialogueAndPreservesAnchorsDomAndReadability() {
        val missing = "Vernon Aunt Petunia was saying in a quivering voice"
        val spoken = "look at the address"
        val aligner = EnglishIncrementalAligner(fixture("$missing $spoken"))
        val initial = aligner.alignFinal(segments)
        val result = aligner.alignFinal(segments, EnglishAcousticGapRefiner { plans, _ ->
            val (gap, target) = plans.single()
            assertEquals("$missing $spoken", gap.words.joinToString(" "))
            assertEquals(5, gap.firstBookIndex)
            val hits = gap.scored(-3.25, -8.05, -4.0, -5.0, -4.3, -3.6, -4.1, -5.8, -3.3, 0.0, 0.0, -0.91, -0.65)
            gap.confirmed(target, hits) + AcousticWordHit(4, 40.0, 41.0, 0.0)
        })
        assertEquals(listOf("$left.", "$right."), initial.matches.map { it.text })
        assertEquals(initial.matches, listOf(result.matches.first(), result.matches.last()))
        val cue = result.matches[1]
        assertEquals("$spoken!", cue.text)
        assertEquals(5.04, cue.startTime, 1e-8)
        assertEquals(6.38, cue.endTime, 1e-8)
        assertEquals((left + missing).count(Char::isLetter), cue.start)
        assertEquals(spoken.count(Char::isLetter), cue.length)
        assertEquals("0-${cue.start}", cue.id)
        assertTrue(result.matches.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
        assertTrue(result.matches.all { it.endTime - it.startTime >= 0.28 && it.text.length / (it.endTime - it.startTime) <= 50 })
    }

    @Test
    fun fullyTimedSubstitutionsNeverEnterTheAcousticPass() {
        val aligner = EnglishIncrementalAligner(fixture("narrator keep quiet"))
        val noise = EnglishTranscribedSegment(
            3000, 3900, 3000, 3900, listOf(" strange", " broken", " noise"),
            listOf(3000L, 3300L, 3600L), listOf(3250L, 3550L, 3850L),
        )
        val rows = listOf(segments.first(), noise, segments.last())
        val initial = aligner.alignFinal(rows)
        assertEquals(listOf("$left.", "narrator keep quiet!", "$right."), initial.matches.map { it.text })
        val result = aligner.alignFinal(rows, EnglishAcousticGapRefiner { _, _ ->
            throw AssertionError("Fully timed substitutions consumed acoustic budget")
        })
        assertEquals(initial, result)
    }

    @Test
    fun mixedGapKeepsBothConfirmedAndUnconfirmedSubstitutionTimes() {
        val aligner = EnglishIncrementalAligner(fixture("lemon drop the address looks strange"))
        val partial = EnglishTranscribedSegment(
            3000, 3900, 3000, 3900, listOf(" sherbet", " candy", " the"),
            listOf(3000L, 3300L, 3600L), listOf(3250L, 3550L, 3850L),
        )
        val rows = listOf(segments.first(), partial, segments.last())
        val initial = aligner.alignFinal(rows).matches[1]
        assertEquals("lemon drop the", initial.text)
        for (score in listOf(-5.0, 0.0)) {
            val result = aligner.alignFinal(rows, EnglishAcousticGapRefiner { plans, _ ->
                val (gap, target) = plans.single()
                assertEquals(3, gap.untimedCount)
                val hits = gap.scored(score, score, 0.0, 0.0, 0.0, 0.0)
                gap.confirmed(target, hits.map { it.copy(startSec = it.startSec + 1, endSec = it.endSec + 1) })
            })
            val cue = result.matches[1]
            assertEquals("lemon drop the address looks strange!", cue.text)
            assertEquals(initial.startTime, cue.startTime, 1e-8)
            assertTrue(cue.endTime > initial.endTime)
        }
    }

    @Test
    fun isolatedTheDoesNotSplitTheWerewolfWindow() {
        val line = "learned about the 1637 Werewolf Code of Conduct"
        val aligner = EnglishIncrementalAligner(fixture(line))
        val isolated = EnglishTranscribedSegment(
            6000, 6200, 6000, 6200, listOf(" the"), listOf(6000L), listOf(6200L),
        )
        val rows = listOf(segments.first(), isolated, segments.last())
        val result = aligner.alignFinal(rows, EnglishAcousticGapRefiner { plans, _ ->
            val (gap, target) = plans.single()
            assertEquals(line, gap.words.joinToString(" "))
            assertEquals(7, gap.untimedCount)
            assertEquals(2.4, gap.startSec, 1e-8)
            assertEquals(8.0, gap.endSec, 1e-8)
            assertEquals("learned about the sixteen thirty seven werewolf code of conduct", target.text)
            gap.confirmed(target, gap.scored(-0.1, -0.69, 0.0, -1.46, -1.83, -0.23, 0.0, 0.0))
        })
        assertEquals(listOf("$left.", "$line!", "$right."), result.matches.map { it.text })
    }

    @Test
    fun adjacentExactWordsKeepFunctionAnchorAndMissingFunctionWordsAloneDoNotQualify() {
        val anchor = EnglishTranscribedSegment(
            4000, 4500, 4000, 4500, listOf(" heard", " the"), listOf(4000L, 4300L), listOf(4200L, 4500L),
        )
        val rows = listOf(segments.first(), anchor, segments.last())
        val aligner = EnglishIncrementalAligner(fixture("they heard the train arriving"))
        val result = aligner.alignFinal(rows, EnglishAcousticGapRefiner { plans, _ ->
            val (gap, target) = plans.single()
            assertEquals(listOf("train", "arriving"), gap.words)
            assertEquals(4.5, gap.startSec, 1e-8)
            gap.confirmed(target, gap.scored(0.0, 0.0))
        })
        assertTrue(result.matches.any { "train arriving" in it.text })
    }

    @Test
    fun rejectedHeadAndTailCannotSnapBackIntoSubtitle() {
        val aligner = EnglishIncrementalAligner(fixture("missing words keep quiet narrator"))
        val cues = aligner.alignFinal(segments, EnglishAcousticGapRefiner { plans, _ ->
            val (gap, target) = plans.single()
            gap.confirmed(target, gap.scored(-4.0, -5.0, 0.0, 0.0, -6.0))
        }).matches
        assertEquals("keep quiet", cues[1].text)
    }

    @Test
    fun missingModelSkipsRefinementWithoutOpeningTransport() = runTest {
        val dir = Files.createTempDirectory("acoustic-missing").toFile()
        try {
            var opened = false
            val store = SasayakiModelStore(
                directory = dir,
                transport = { _, _ -> opened = true; error("unexpected download") },
                ioDispatcher = StandardTestDispatcher(testScheduler),
                files = listOf(SasayakiModelFile("missing.pack", "unused", 100, "missing")),
            )
            assertNull(verifiedAcousticDirectories(listOf(store)))
            assertTrue(!opened && dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failureIsAtomicCancellationPropagatesAndIncrementalNeverRefines() {
        val aligner = EnglishTranscriptTokenAligner(fixture("keep quiet"))
        val pass1 = aligner.align(segments, true)
        var calls = 0
        val failing = EnglishAcousticGapRefiner { _, _ -> calls++; throw IOException("decoder") }
        assertEquals(pass1, aligner.align(segments, false, failing))
        assertEquals(0, calls)
        assertEquals(pass1, aligner.align(segments, true, failing))
        assertEquals(1, calls)
        assertEquals(pass1, aligner.align(segments, true, EnglishAcousticGapRefiner { _, _ -> throw UnsatisfiedLinkError() }))
        var deleted = false
        val cancelled = EnglishAcousticGapRefiner { _, check ->
            deleted = true
            check()
            error("continued after deletion")
        }
        assertThrows(CancellationException::class.java) {
            aligner.align(segments, true, cancelled) { if (deleted) throw CancellationException() }
        }
    }
}
