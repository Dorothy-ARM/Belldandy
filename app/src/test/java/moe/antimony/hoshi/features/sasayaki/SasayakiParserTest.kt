package moe.antimony.hoshi.features.sasayaki

import org.junit.Assert.assertEquals
import org.junit.Test

class SasayakiParserTest {
    @Test
    fun parsesSubplzSrtBlocksLikeIos() {
        val srt = """
            1
            00:00:19,124 --> 00:00:22,016
            ＊シックスイヤーザー号、

            2
            00:00:24,148 --> 00:00:28,468
            渚　それはある日の、あたし達にとっては日常の光景だった。
        """.trimIndent().replace("\n", "\r\n")

        val cues = SasayakiParser.parseCues(srt.toByteArray())

        assertEquals(2, cues.size)
        assertEquals("0", cues[0].id)
        assertEquals(19.124, cues[0].startTime, 0.0001)
        assertEquals(22.016, cues[0].endTime, 0.0001)
        assertEquals("＊シックスイヤーザー号、", cues[0].text)
        assertEquals("1", cues[1].id)
        assertEquals(24.148, cues[1].startTime, 0.0001)
        assertEquals(28.468, cues[1].endTime, 0.0001)
        assertEquals("渚　それはある日の、あたし達にとっては日常の光景だった。", cues[1].text)
    }

    @Test
    fun ignoresMalformedBlocksLikeIos() {
        val cues = SasayakiParser.parseCues(
            """
                not-a-cue

                2
                00:00:01,000 --> 00:00:02,000
                text
            """.trimIndent().toByteArray(),
        )

        assertEquals(listOf("1"), cues.map { it.id })
    }

    @Test
    fun japaneseKeepsOriginalBlockNumbersAndRequiresSequenceLines() {
        val bytes = ("00:00:01,000 --> 00:00:02,000\n一\n\n" +
            "2\n00:00:02,000 --> 00:00:03,000\n二").toByteArray()
        assertEquals(listOf("1"), SasayakiParser.parseCues(bytes).map { it.id })
        assertEquals(listOf("0", "1"), EnglishSasayakiParser.parseEnglishCues(bytes).map { it.id })
    }

    @Test
    fun handlesExtraBlankLinesWhitespaceSeparatorsAndCrEndings() {
        val srt = "\uFEFF1\r00:00:01,500 --> 00:00:03,000\rFirst line.\r   \r\r2\r01:02.250 --> 01:04.750\rSecond line.\r\t\r"

        val cues = EnglishSasayakiParser.parseEnglishCues(srt.toByteArray())

        assertEquals(2, cues.size)
        assertEquals(1.5, cues[0].startTime, 0.0001)
        assertEquals(3.0, cues[0].endTime, 0.0001)
        assertEquals("First line.", cues[0].text)
        assertEquals(62.25, cues[1].startTime, 0.0001)
        assertEquals(64.75, cues[1].endTime, 0.0001)
        assertEquals("Second line.", cues[1].text)
    }

    @Test
    fun parsesCuesWithoutSequenceNumbersAndWithTrailingPositionSettings() {
        val srt = """
            00:00:01,000 --> 00:00:02,500 align:start position:10%
            No index line here.

            2
            00:00:03,000 --> 00:00:05,000 X1:40 X2:600
            With positioning settings.
        """.trimIndent()

        val cues = EnglishSasayakiParser.parseEnglishCues(srt.toByteArray())

        assertEquals(2, cues.size)
        assertEquals("No index line here.", cues[0].text)
        assertEquals(1.0, cues[0].startTime, 0.0001)
        assertEquals(2.5, cues[0].endTime, 0.0001)
        assertEquals("With positioning settings.", cues[1].text)
        assertEquals(3.0, cues[1].startTime, 0.0001)
        assertEquals(5.0, cues[1].endTime, 0.0001)
    }

    @Test
    fun rejectsMalformedOrReversedTimestampsWithoutDroppingValidNeighbors() {
        val srt = """
            1
            00:00:05,000 --> 00:00:04,000
            Reversed timestamps.

            2
            -00:00:01,000 --> 00:00:02,000
            Negative timestamp.

            3
            00:00:01,000 --> 00:00:02,000 --> 00:00:03,000
            Extra arrow.

            4
            00:00:10,000 --> 00:00:12,500
            Valid surviving cue.

            5
            00:00:13,000 --> 00:00:13,000
            Zero duration cue.
        """.trimIndent()

        val cues = EnglishSasayakiParser.parseEnglishCues(srt.toByteArray())

        assertEquals(1, cues.size)
        assertEquals("Valid surviving cue.", cues[0].text)
        assertEquals(10.0, cues[0].startTime, 0.0001)
        assertEquals(12.5, cues[0].endTime, 0.0001)
    }
}
