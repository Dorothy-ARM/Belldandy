package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import org.junit.Assert.assertEquals
import org.junit.Test

class EnglishSasayakiCueAudioRangeResolverTest {
    @Test
    fun expandsCueAudioToAdjacentCuesContainedInSentence() {
        val target = cue(id = "b", start = 12.0, end = 13.0, text = "は")
        val matchData = SasayakiMatchData(
            matches = listOf(
                cue(id = "a", start = 10.0, end = 12.0, text = "僕"),
                target,
                cue(id = "c", start = 13.0, end = 15.5, text = "学校へ行った"),
                cue(id = "d", start = 20.0, end = 21.0, text = "次の文"),
            ),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "「僕は学校へ行った。」",
            delay = 0.25,
        )

        assertEquals(10.25, range.startTime, 0.0001)
        assertEquals(15.75, range.endTime, 0.0001)
    }

    @Test
    fun japaneseExpansionKeepsAdjacentTextWhenTargetDiffersFromPrintedSentence() {
        val target = cue("a", 1.0, 2.0, "きょうは")
        val next = cue("b", 2.0, 4.0, "晴れだ")
        val data = SasayakiMatchData(listOf(target, next), 0)
        val range = SasayakiCueAudioRangeResolver.resolve(data, target, "今日は晴れだ。", 0.0)
        assertEquals(SasayakiCueAudioRange(1.0, 4.0), range)
    }

    @Test
    fun expansionDoesNotCrossChapterBoundary() {
        val target = cue(id = "b", start = 12.0, end = 13.0, text = "は")
        val matchData = SasayakiMatchData(
            matches = listOf(
                cue(id = "a", start = 10.0, end = 12.0, text = "僕"),
                target,
                cue(id = "other", start = 13.0, end = 15.5, text = "学校へ行った", chapterIndex = 1),
            ),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "僕は学校へ行った。",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(13.0, range.endTime, 0.0001)
    }

    @Test
    fun fallsBackToCueRangeWhenCueIsMissingFromMatchData() {
        val target = cue(id = "missing", start = 12.0, end = 13.0, text = "は")
        val matchData = SasayakiMatchData(
            matches = listOf(cue(id = "a", start = 10.0, end = 12.0, text = "僕")),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "僕は学校へ行った。",
            delay = -0.25,
        )

        assertEquals(11.75, range.startTime, 0.0001)
        assertEquals(12.75, range.endTime, 0.0001)
    }

    @Test
    fun expandsEnglishCueAudioCaseInsensitivelyAcrossSplitSentenceCues() {
        val target = cue(id = "a", start = 10.0, end = 12.5, text = "THE QUICK BROWN FOX")
        val matchData = SasayakiMatchData(
            matches = listOf(
                cue(id = "prev", start = 8.0, end = 9.5, text = "EARLIER LINE."),
                target,
                cue(id = "b", start = 12.5, end = 14.0, text = "JUMPS AWAY"),
                cue(id = "next", start = 15.0, end = 17.0, text = "NEXT SENTENCE."),
            ),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "The quick brown fox jumps away.",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(14.0, range.endTime, 0.0001)
    }

    @Test
    fun doesNotSwallowAdjacentSentenceWhoseLowercasedTextIsASubstringOfCurrentSentence() {
        val target = cue(id = "first", start = 5.0, end = 6.5, text = "I know.")
        val matchData = SasayakiMatchData(
            matches = listOf(
                cue(id = "prev", start = 3.0, end = 4.5, text = "Know"),
                target,
                cue(id = "next", start = 7.0, end = 8.0, text = "No."),
            ),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "I know.",
            delay = 0.0,
        )

        assertEquals(5.0, range.startTime, 0.0001)
        assertEquals(6.5, range.endTime, 0.0001)
    }

    @Test
    fun expandsFuzzyMatchedEnglishSplitSentenceCuesAcrossContiguousBookOffsets() {
        val prev = SasayakiMatch(
            id = "prev",
            startTime = 8.0,
            endTime = 9.5,
            text = "Earlier sentence.",
            chapterIndex = 0,
            start = 0,
            length = 15,
        )
        val target = SasayakiMatch(
            id = "a",
            startTime = 10.0,
            endTime = 12.5,
            text = "Mr. Dursley had a very large mustache",
            chapterIndex = 0,
            start = 15,
            length = "mrdursleyhadaverylargemoustache".length,
        )
        val next = SasayakiMatch(
            id = "b",
            startTime = 12.5,
            endTime = 14.5,
            text = "and spied on his neighbors.",
            chapterIndex = 0,
            start = target.start + target.length,
            length = "andspiedonhisneighbours".length,
        )
        val after = SasayakiMatch(
            id = "after",
            startTime = 15.0,
            endTime = 17.0,
            text = "Next sentence entirely.",
            chapterIndex = 0,
            start = next.start + next.length,
            length = 20,
        )
        val matchData = SasayakiMatchData(
            matches = listOf(prev, target, next, after),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "Mr. Dursley had a very large moustache and spied on his neighbours.",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(14.5, range.endTime, 0.0001)
    }

    @Test
    fun fuzzyFallbackDoesNotExpandAcrossNonContiguousBookOffsets() {
        val target = SasayakiMatch(
            id = "a",
            startTime = 10.0,
            endTime = 12.5,
            text = "Mr. Dursley had a very large mustache",
            chapterIndex = 0,
            start = 0,
            length = "mrdursleyhadaverylargemoustache".length,
        )
        val distantNext = SasayakiMatch(
            id = "b",
            startTime = 22.0,
            endTime = 24.5,
            text = "and spied on his neighbors.",
            chapterIndex = 0,
            start = 500,
            length = "andspiedonhisneighbours".length,
        )
        val matchData = SasayakiMatchData(
            matches = listOf(target, distantNext),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "Mr. Dursley had a very large moustache and spied on his neighbours.",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(12.5, range.endTime, 0.0001)
    }

    @Test
    fun fuzzyFallbackDoesNotAlterJapaneseExpansionBehavior() {
        val target = SasayakiMatch(
            id = "a",
            startTime = 1.0,
            endTime = 2.0,
            text = "僕は",
            chapterIndex = 0,
            start = 0,
            length = 2,
        )
        val next = SasayakiMatch(
            id = "b",
            startTime = 2.0,
            endTime = 5.0,
            text = "昨日学校へ行った彼は",
            chapterIndex = 0,
            start = 2,
            length = 10,
        )
        val matchData = SasayakiMatchData(matches = listOf(target, next), unmatched = 0)

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "僕は昨日学校へ行った。",
            delay = 0.0,
        )

        assertEquals(1.0, range.startTime, 0.0001)
        assertEquals(2.0, range.endTime, 0.0001)
    }

    @Test
    fun fuzzyTargetMatchDoesNotSwallowNonContiguousExactSubstringNextCue() {
        val target = SasayakiMatch(
            id = "a",
            startTime = 10.0,
            endTime = 12.0,
            text = "Her favorite colour",
            chapterIndex = 0,
            start = 0,
            length = "herfavouritecolour".length,
        )
        val distantRed = SasayakiMatch(
            id = "b",
            startTime = 14.0,
            endTime = 15.0,
            text = "Red.",
            chapterIndex = 0,
            start = "herfavouritecolourwasreddish".length,
            length = 3,
        )
        val matchData = SasayakiMatchData(matches = listOf(target, distantRed), unmatched = 0)

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "Her favourite colour was reddish.",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(12.0, range.endTime, 0.0001)
    }

    @Test
    fun expandsEnglishCuesContainingHtmlQuoteEntities() {
        val target = SasayakiMatch(
            id = "a",
            startTime = 10.0,
            endTime = 12.0,
            text = "He said &quot;yes&quot;",
            chapterIndex = 0,
            start = 0,
            length = "hesaidyes".length,
        )
        val next = SasayakiMatch(
            id = "b",
            startTime = 12.0,
            endTime = 13.5,
            text = "and left.",
            chapterIndex = 0,
            start = "hesaidyes".length,
            length = "andleft".length,
        )
        val matchData = SasayakiMatchData(matches = listOf(target, next), unmatched = 0)

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = """He said "yes" and left.""",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(13.5, range.endTime, 0.0001)
    }

    @Test
    fun exactTargetFollowedByFuzzyCueDoesNotSwallowNonContiguousExactSubstringCue() {
        val first = SasayakiMatch(
            id = "a",
            startTime = 10.0,
            endTime = 11.0,
            text = "She said",
            chapterIndex = 0,
            start = 0,
            length = "shesaid".length,
        )
        val fuzzyMid = SasayakiMatch(
            id = "b",
            startTime = 11.0,
            endTime = 13.0,
            text = "her favorite colour",
            chapterIndex = 0,
            start = first.start + first.length,
            length = "herfavouritecolour".length,
        )
        val distantRed = SasayakiMatch(
            id = "c",
            startTime = 16.0,
            endTime = 17.0,
            text = "Red.",
            chapterIndex = 0,
            start = "shesaidherfavouritecolourwasreddish".length,
            length = 3,
        )
        val matchData = SasayakiMatchData(matches = listOf(first, fuzzyMid, distantRed), unmatched = 0)

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = first,
            sentence = "She said her favourite colour was reddish.",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(13.0, range.endTime, 0.0001)
    }

    @Test
    fun englishDialogueInsideJapaneseBookDoesNotFuzzySwallowJapaneseContinuation() {
        val target = SasayakiMatch(
            id = "a",
            startTime = 1.0,
            endTime = 2.0,
            text = "Welcome",
            chapterIndex = 0,
            start = 0,
            length = "welcome".length,
        )
        val next = SasayakiMatch(
            id = "b",
            startTime = 2.0,
            endTime = 5.0,
            text = "to Wonderland。私は",
            chapterIndex = 0,
            start = "welcome".length,
            length = "towonderland私は".length,
        )
        val matchData = SasayakiMatchData(matches = listOf(target, next), unmatched = 0)

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "Welcome to Wonderland。",
            delay = 0.0,
        )

        assertEquals(1.0, range.startTime, 0.0001)
        assertEquals(2.0, range.endTime, 0.0001)
    }

    @Test
    fun exactEnglishTargetDoesNotSwallowNonContiguousExactSubstringNextCue() {
        val target = SasayakiMatch(
            id = "a",
            startTime = 10.0,
            endTime = 12.0,
            text = "Her favourite colour",
            chapterIndex = 0,
            start = 0,
            length = "herfavouritecolour".length,
        )
        val distantRed = SasayakiMatch(
            id = "b",
            startTime = 14.0,
            endTime = 15.0,
            text = "Red.",
            chapterIndex = 0,
            start = "herfavouritecolourwasreddish".length,
            length = 3,
        )
        val matchData = SasayakiMatchData(matches = listOf(target, distantRed), unmatched = 0)

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "Her favourite colour was reddish.",
            delay = 0.0,
        )

        assertEquals(10.0, range.startTime, 0.0001)
        assertEquals(12.0, range.endTime, 0.0001)
    }

    @Test
    fun exactEnglishTargetDoesNotSwallowNonContiguousExactSubstringPrevCue() {
        val distantRed = SasayakiMatch(
            id = "a",
            startTime = 5.0,
            endTime = 6.0,
            text = "Red.",
            chapterIndex = 0,
            start = 0,
            length = 3,
        )
        val target = SasayakiMatch(
            id = "b",
            startTime = 20.0,
            endTime = 22.0,
            text = "was her favourite colour.",
            chapterIndex = 0,
            start = 20,
            length = "washerfavouritecolour".length,
        )
        val matchData = SasayakiMatchData(matches = listOf(distantRed, target), unmatched = 0)

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "Reddish brown was her favourite colour.",
            delay = 0.0,
        )

        assertEquals(20.0, range.startTime, 0.0001)
        assertEquals(22.0, range.endTime, 0.0001)
    }

    @Test
    fun pureEnglishQuoteInsideJapaneseBookStaysOnExactResolverWithoutFuzzyExpansion() {
        val jp1 = SasayakiMatch("j1", 0.0, 2.0, "少女は看板の文字を読み上げた。", 0, 0, 14)
        val jp2 = SasayakiMatch("j2", 2.0, 4.0, "そこには英語でこう書かれていた。", 0, 14, 15)
        val target = SasayakiMatch(
            id = "e1",
            startTime = 4.0,
            endTime = 5.0,
            text = "Welcome",
            chapterIndex = 0,
            start = 29,
            length = "welcome".length,
        )
        val fuzzyEnglishNext = SasayakiMatch(
            id = "e2",
            startTime = 5.0,
            endTime = 7.0,
            text = "to Wonderlands.",
            chapterIndex = 0,
            start = target.start + target.length,
            length = "towonderland".length,
        )
        val jp3 = SasayakiMatch("j3", 7.0, 9.0, "彼女は静かに扉を開けた。", 0, 60, 11)
        val matchData = SasayakiMatchData(
            matches = listOf(jp1, jp2, target, fuzzyEnglishNext, jp3),
            unmatched = 0,
        )

        val range = EnglishSasayakiCueAudioRangeResolver.resolve(
            matchData = matchData,
            cue = target,
            sentence = "Welcome to Wonderland.",
            delay = 0.0,
        )

        assertEquals(4.0, range.startTime, 0.0001)
        assertEquals(5.0, range.endTime, 0.0001)
    }

    private fun cue(
        id: String,
        start: Double,
        end: Double,
        text: String,
        chapterIndex: Int = 0,
    ): SasayakiMatch = SasayakiMatch(
        id = id,
        startTime = start,
        endTime = end,
        text = text,
        chapterIndex = chapterIndex,
        start = 0,
        length = text.length,
    )
}
