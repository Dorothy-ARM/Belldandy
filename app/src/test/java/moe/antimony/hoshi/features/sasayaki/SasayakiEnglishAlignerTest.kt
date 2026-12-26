package moe.antimony.hoshi.features.sasayaki

import com.sun.management.ThreadMXBean
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.SasayakiMatchSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.management.ManagementFactory

class SasayakiEnglishAlignerTest {
    @Test
    fun decodesHtmlQuoteEntitiesAndSkipsNonBodyContainersLikeReaderBookDocument() {
        val book = EpubBook(
            title = "Quoted Dialogue",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <object>Fallback</object>
                          <noscript>Ignored</noscript>
                          <template>Hidden</template>
                          <p>Where she stopped, the sign read &quot;Madame Sofronie.&quot;</p>
                          <p>&quot;Give it to me quick,&quot; said Della.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, """Where she stopped, the sign read "Madame Sofronie.""""),
            SasayakiCue("1", 2.0, 4.0, """"Give it to me quick," said Della."""),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
        assertEquals(0, result.matches[0].start)
        assertEquals("whereshestoppedthesignreadmadamesofronie".length, result.matches[0].length)
        assertEquals("whereshestoppedthesignreadmadamesofronie".length, result.matches[1].start)
        assertEquals("giveittomequicksaiddella".length, result.matches[1].length)
    }

    @Test
    fun shortCueDoesNotStealPrefixOfFollowingWordRightAtCursor() {
        val book = EpubBook(
            title = "Cursor Prefix Guard",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>The door opened slowly in the quiet hallway.</p>
                          <p>Harry stepped inside and looked around the room.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "The door opened slowly in the quiet hallway."),
            SasayakiCue("1", 2.0, 2.5, "Ha!"),
            SasayakiCue("2", 2.5, 5.0, "Harry stepped inside and looked around the room."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "2"), result.matches.map { it.id })
        assertEquals(1, result.unmatched)
    }

    @Test
    fun choosesCoherentChapterOpeningOverEarlierRepeatedEpigraph() {
        val opening = "Dorothy lived in the midst of the great Kansas prairies."
        val second = "Their house was small because the lumber had to be carried many miles."
        val third = "There were four walls, a floor and a roof, which made one room."
        val book = EpubBook(
            title = "Epigraph Book",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>$opening</p>
                          <p>${"Unrelated preface commentary filling space before the story begins. ".repeat(20)}</p>
                          <p>$opening</p>
                          <p>$second</p>
                          <p>$third</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 3.0, opening),
            SasayakiCue("1", 3.0, 6.0, second),
            SasayakiCue("2", 6.0, 9.0, third),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
        assertTrue(result.matches[0].start > 500)
        assertEquals(result.matches[0].start + result.matches[0].length, result.matches[1].start)
    }

    @Test
    fun enforcesMonotonicTimestampsForCueTimelineLookup() {
        val srt = """
            1
            00:00:05,000 --> 00:00:08,000
            Second sentence in the story.

            2
            00:00:01,000 --> 00:00:04,000
            First sentence in the story.
        """.trimIndent()
        val parsed = EnglishSasayakiParser.parseEnglishCues(srt.toByteArray(Charsets.UTF_8))
        assertEquals(listOf(1.0, 5.0), parsed.map { it.startTime })

        val book = EpubBook(
            title = "Timeline Order",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>First sentence in the story. Second sentence in the story. Third sentence in the story.</p></body></html>",
                ),
            ),
        )
        // Direct aligner call with out-of-order cue timestamps must still emit monotonic startTime for CueTimeline.
        val invertedCues = listOf(
            SasayakiCue("0", 1.0, 4.0, "First sentence in the story."),
            SasayakiCue("1", 9.0, 12.0, "Second sentence in the story."),
            SasayakiCue("2", 6.0, 8.0, "Third sentence in the story."),
        )
        val matched = SasayakiEnglishAligner.match(book, invertedCues)
        for (i in 1 until matched.matches.size) {
            assertTrue(
                "Emitted matches must have monotonic startTime for CueTimeline binary search",
                matched.matches[i].startTime >= matched.matches[i - 1].startTime,
            )
        }
        val timeline = CueTimeline(matched)
        assertEquals("0", timeline.cueAt(2.0)?.id)
        assertEquals("1", timeline.cueAt(10.0)?.id)
    }

    @Test
    fun equalStartTimeDialoguePreservesOriginalOrderAndAdvancesStrictlyInCueTimeline() {
        val srt = """
            1
            00:00:09,000 --> 00:00:11,000
            Fourth sentence at the end.

            2
            00:00:02,000 --> 00:00:05,000
            First speaker line at two seconds.

            3
            00:00:02,000 --> 00:00:04,500
            Second speaker line also at two seconds.

            4
            00:00:02,000 --> 00:00:04,000
            Third speaker line also at two seconds.
        """.trimIndent()
        val parsed = EnglishSasayakiParser.parseEnglishCues(srt.toByteArray(Charsets.UTF_8))
        assertEquals(
            listOf(
                "First speaker line at two seconds.",
                "Second speaker line also at two seconds.",
                "Third speaker line also at two seconds.",
                "Fourth sentence at the end.",
            ),
            parsed.map { it.text },
        )

        val book = EpubBook(
            title = "Equal Timestamp Dialogue",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>First speaker line at two seconds. Second speaker line also at two seconds. Third speaker line also at two seconds. Fourth sentence at the end.</p></body></html>",
                ),
            ),
        )
        val matched = SasayakiEnglishAligner.match(book, parsed)
        assertEquals(4, matched.matches.size)
        for (i in 1 until matched.matches.size) {
            assertTrue(
                "Emitted matches must have strictly increasing startTime so CueTimeline.nextCue never loops",
                matched.matches[i].startTime > matched.matches[i - 1].startTime,
            )
        }
        val timeline = CueTimeline(matched)
        var cursor = matched.matches[0].startTime
        for (i in 1 until matched.matches.size) {
            val nextTime = timeline.nextCue(cursor)
            assertEquals(matched.matches[i].startTime, nextTime!!, 1e-6)
            assertEquals(matched.matches[i].id, timeline.cueAt(nextTime)?.id)
            cursor = nextTime
        }

        // Also verify non-English fallback matcher enforces strictly increasing startTime across 3 equal-timestamp cues.
        val jpBook = EpubBook(
            title = "日本語同刻字幕",
            language = "ja",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>最初の発言です。二番目の発言です。三番目の発言です。</p></body></html>",
                ),
            ),
        )
        val jpCues = listOf(
            SasayakiCue("0", 2.0, 5.0, "最初の発言です。"),
            SasayakiCue("1", 2.0, 4.5, "二番目の発言です。"),
            SasayakiCue("2", 2.0, 4.0, "三番目の発言です。"),
        )
        val jpMatched = EnglishSasayakiMatcher.match(jpBook, jpCues)
        assertEquals(3, jpMatched.matches.size)
        val jpTimeline = CueTimeline(jpMatched)
        val jpSecond = jpTimeline.nextCue(jpMatched.matches[0].startTime)
        assertEquals(jpMatched.matches[1].startTime, jpSecond!!, 1e-6)
        val jpThird = jpTimeline.nextCue(jpSecond)
        assertEquals(jpMatched.matches[2].startTime, jpThird!!, 1e-6)
    }

    @Test
    fun backfillsShortExactOpeningDialogueBeforeFirstAnchorWhileRejectingAmbiguousLines() {
        val book = EpubBook(
            title = "Short Opening Dialogue",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Good night.</p>
                          <p>Good night.</p>
                          <p>Hello.</p>
                          <p>Everyone gathered around the wooden table quietly.</p>
                          <p>They waited for the lamp to flicker back on.</p>
                          <p>Outside the rain hammered steadily against the glass.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 1.0, "Good night."),
            SasayakiCue("1", 1.0, 2.0, "Hello."),
            SasayakiCue("2", 2.0, 4.0, "Everyone gathered around the wooden table quietly."),
            SasayakiCue("3", 4.0, 6.0, "They waited for the lamp to flicker back on."),
            SasayakiCue("4", 6.0, 8.0, "Outside the rain hammered steadily against the glass."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        // Ambiguous "Good night." (appears twice before anchor) must stay unmatched,
        // while unique tight "Hello." immediately preceding the first anchor is recovered.
        assertEquals(listOf("1", "2", "3", "4"), result.matches.map { it.id })
        assertEquals(1, result.unmatched)
    }

    @Test
    fun detectsLowConfidenceStarMarkerInsideInlineHtmlTags() {
        val cue = SasayakiEnglishProjection.projectCue(
            SasayakiCue("0", 0.0, 1.0, "<i>＊ Thank you.</i>"),
        )
        assertTrue(cue.isLowConfidence)
    }

    @Test
    fun shortCueDoesNotMatchInsideAnotherEnglishWordAndBreakNextSentence() {
        val book = EpubBook(
            title = "Word Boundary",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>And some day I shall get the other one from you too.</p>
                          <p>This made Dorothy so very angry that she picked up the bucket of water and dashed it over the Witch.</p>
                          <p>Instantly the wicked woman gave a loud cry of fear.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 3.0, "And some day I shall get the other one from you too."),
            SasayakiCue("1", 3.0, 3.5, """Ha!""""),
            SasayakiCue("2", 3.5, 8.0, "This made Dorothy so very angry that she picked up the bucket of water and dashed it over the Witch."),
            SasayakiCue("3", 8.0, 10.0, "Instantly the wicked woman gave a loud cry of fear."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "2", "3"), result.matches.map { it.id })
        assertEquals(1, result.unmatched)
    }

    @Test
    fun matchesContiguousMidWordSplitCuesAtExactCursor() {
        val book = EpubBook(
            title = "Split Contraction",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>Madam Hooch shouted loudly. DON&apos;T FLY! Everybody stopped at once.</p></body></html>",
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "Madam Hooch shouted loudly."),
            SasayakiCue("1", 2.0, 2.5, "DON’"),
            SasayakiCue("2", 2.5, 3.5, "T FLY!”"),
            SasayakiCue("3", 3.5, 5.5, "Everybody stopped at once."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2", "3"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
    }

    @Test
    fun matchesSplitWordFirstHalfEvenWhenNextCueHasLaterSpellingDifference() {
        val book = EpubBook(
            title = "Split Word With Spelling Diff",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>She warned them quietly. DON&apos;T change the colour of the wooden door. Everyone nodded at once.</p></body></html>",
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "She warned them quietly."),
            SasayakiCue("1", 2.0, 2.5, "DON’"),
            SasayakiCue("2", 2.5, 5.0, "T change the color of the wooden door."),
            SasayakiCue("3", 5.0, 7.0, "Everyone nodded at once."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2", "3"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
    }

    @Test
    fun resynchronizesAfterLongGarbageStretchEvenWithBackoff() {
        val resumedLines = listOf(
            "Dorothy walked along the yellow brick road with Toto at her heels.",
            "The Scarecrow followed behind them whistling a cheerful country tune.",
            "Soon the Tin Woodman joined the company near the edge of the forest.",
            "They hoped the great Wizard would grant every one of their wishes.",
        )
        val book = EpubBook(
            title = "Long Unmatched Intro",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = buildString {
                        append("<html><body>")
                        append("<p>Initial story line that locks the cursor before a long interruption.</p>")
                        append("<p>").append("Unrecorded printed appendix text skipped by narrator. ".repeat(15)).append("</p>")
                        resumedLines.forEach { append("<p>").append(it).append("</p>") }
                        append("</body></html>")
                    },
                ),
            ),
        )
        val garbageCues = List(44) { idx ->
            SasayakiCue("g$idx", idx + 1.0, idx + 2.0, "Long unrelated audiobook commentary segment number $idx not in book.")
        }
        val resumedCues = resumedLines.mapIndexed { idx, line ->
            SasayakiCue("r$idx", 50.0 + idx * 3, 53.0 + idx * 3, line)
        }
        val cues = listOf(SasayakiCue("open", 0.0, 1.0, "Initial story line that locks the cursor before a long interruption.")) +
            garbageCues + resumedCues

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("open", "r0", "r1", "r2", "r3"), result.matches.map { it.id })
        assertEquals(44, result.unmatched)
    }

    @Test
    fun lowConfidenceStarCueDoesNotJumpOverOpeningSentences() {
        val book = EpubBook(
            title = "Opening Guard",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "title",
                    href = "title.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>Harry Potter and the Philosopher's Stone</p><p>J.K. Rowling</p></body></html>",
                ),
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>CHAPTER ONE</p>
                          <p>The Boy Who Lived</p>
                          <p>Mr. and Mrs. Dursley, of number four, Privet Drive, were proud to say that they were perfectly normal, thank you very much.</p>
                          <p>They were the last people you'd expect to be involved in anything strange or mysterious.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "Harry Potter and the Philosopher's Stone"),
            SasayakiCue("1", 2.0, 3.0, "Rowling"),
            SasayakiCue("2", 3.0, 3.5, "＊ Thank you."),
            SasayakiCue("3", 4.0, 6.0, "CHAPTER ONE The Boy Who Lived"),
            SasayakiCue("4", 6.0, 9.0, "Mr. and Mrs. Dursley, of number four, Privet Drive,"),
            SasayakiCue("5", 9.0, 12.0, "were proud to say that they were perfectly normal,"),
            SasayakiCue("6", 12.0, 13.5, "thank you very much."),
            SasayakiCue("7", 13.5, 17.0, "They were the last people you'd expect to be involved in anything strange or mysterious."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "3", "4", "5", "6", "7"), result.matches.map { it.id })
        assertEquals(1, result.unmatched)
    }

    @Test
    fun fuzzyMatchesSpellingAndAsrDifferencesUsingBookSpanLength() {
        val book = EpubBook(
            title = "Spelling And ASR",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Three times Della counted the money in her hand.</p>
                          <p>But her face had lost its color within twenty seconds.</p>
                          <p>Uncle Henry and Aunt Em had a big bed in one corner and Dorothy a little bed in another corner.</p>
                          <p>The sun had baked the plowed land into a gray mass with little cracks running through it.</p>
                          <p>She walked quietly back to the small wooden table.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "Three times Della counted the money in her hand."),
            SasayakiCue("1", 2.0, 4.0, "But her face had lost its colour within twenty seconds."),
            SasayakiCue("2", 4.0, 7.0, "Uncle Henry and Aunt Sem had a big bed in one corner and Dorothy a little bed in another corner."),
            SasayakiCue("3", 7.0, 10.0, "The sun had baked the ploughed land into a gray mass with little cracks running through it."),
            SasayakiCue("4", 10.0, 12.0, "She walked quietly back to the small wooden table."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2", "3", "4"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
        // Cue text is preserved verbatim, while stored length matches the book's shorter spelling.
        assertEquals("But her face had lost its colour within twenty seconds.", result.matches[1].text)
        assertEquals("butherfacehadlostitscolorwithintwentyseconds".length, result.matches[1].length)
        assertEquals(
            "unclehenryandauntemhadabigbedinonecorneranddorothyalittlebedinanothercorner".length,
            result.matches[2].length,
        )
        assertEquals(
            "thesunhadbakedtheplowedlandintoagraymasswithlittlecracksrunningthroughit".length,
            result.matches[3].length,
        )
        // Contiguous non-overlapping spans across all five sentences.
        assertTrue(
            result.matches.zipWithNext().all { (a, b) -> a.start + a.length == b.start },
        )
    }

    @Test
    fun rejectsNonBookChapterAnnouncementsWhileRecoveringRealChapterText() {
        val book = EpubBook(
            title = "Public Domain Novel",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Dorothy lived in the midst of the great Kansas prairies with Uncle Henry and Aunt Em.</p>
                          <p>Their house was small, for the lumber to build it had to be carried by wagon many miles.</p>
                          <p>When Dorothy stood in the doorway and looked around, she could see nothing but the great gray prairie on every side.</p>
                        </body></html>
                    """.trimIndent(),
                ),
                EpubChapter(
                    id = "ch2",
                    href = "ch2.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Chapter II</p>
                          <p>The Council with the Munchkins</p>
                          <p>She was awakened by a shock, so sudden and severe that if Dorothy had not been lying on the soft bed she might have been hurt.</p>
                          <p>As it was, the jar made her catch her breath and wonder what had happened.</p>
                          <p>Dorothy sat up and noticed that the house was not moving nor was it dark.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "All LibriVox recordings are in the public domain."),
            SasayakiCue("1", 2.0, 3.0, "Read by Val Roth."),
            SasayakiCue("2", 3.0, 6.0, "Dorothy lived in the midst of the great Kansas prairies with Uncle Henry and Aunt Sem."),
            SasayakiCue("3", 6.0, 9.0, "Their house was small, for the lumber to build it had to be carried by wagon many miles."),
            SasayakiCue("4", 9.0, 12.0, "When Dorothy stood in the doorway and looked around, she could see nothing but the great grey prairie on every side."),
            SasayakiCue("5", 12.0, 14.0, "This LibriVox recording is in the public domain."),
            SasayakiCue("6", 14.0, 15.0, "Read by Val Roth."),
            SasayakiCue("7", 15.0, 16.5, "The Council with the Munchkins."),
            SasayakiCue("8", 16.5, 20.0, "She was awakened by a shock, so sudden and severe that if Dorothy had not been lying on the soft bed she might have been hurt."),
            SasayakiCue("9", 20.0, 23.0, "As it was, the jar made her catch her breath and wonder what had happened."),
            SasayakiCue("10", 23.0, 26.0, "Dorothy sat up and noticed that the house was not moving nor was it dark."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("2", "3", "4", "7", "8", "9", "10"), result.matches.map { it.id })
        assertEquals(4, result.unmatched)
        assertEquals(listOf(0, 0, 0, 1, 1, 1, 1), result.matches.map { it.chapterIndex })
    }

    @Test
    fun recoversShortExactCueInTrueDualAnchorGapAfterForwardMiss() {
        // Force forward pass to miss the 180-char gap before "Pennies." and trigger resync on the
        // following three coherent sentences so Stage 2 dual-anchor gap fill must recover both the
        // fuzzy mid-gap line and "Pennies.".
        val book = EpubBook(
            title = "Gap Short Cue",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>One dollar and eighty-seven cents, that was all.</p>
                          <p>A long unrecorded footnote paragraph inserted into the print edition explains currency history across nineteenth century New York markets and banking houses in considerable detail.</p>
                          <p>And sixty cents of it in the smallest pieces of money!</p>
                          <p>Pennies.</p>
                          <p>Pennies saved one and two at a time by negotiating with the men at the market.</p>
                          <p>Three times Della counted it carefully by the window.</p>
                          <p>The next day would be Christmas and she had nothing else.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "One dollar and eighty seven cents that was all."),
            SasayakiCue("1", 2.0, 4.0, "Unrelated audio side remark not present anywhere in the printed text."),
            SasayakiCue("2", 4.0, 6.0, "Another audio side remark absent from the printed chapter."),
            SasayakiCue("3", 6.0, 8.0, "And sixty cents of it in the smallest pieces of monie!"),
            SasayakiCue("4", 8.0, 9.0, "Pennies."),
            SasayakiCue("5", 9.0, 12.0, "Pennies saved one and two at a time by negotiating with the men at the market."),
            SasayakiCue("6", 12.0, 14.0, "Three times Della counted it carefully by the window."),
            SasayakiCue("7", 14.0, 16.0, "The next day would be Christmas and she had nothing else."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "3", "4", "5", "6", "7"), result.matches.map { it.id })
        assertEquals(2, result.unmatched)
    }

    @Test
    fun oversizedSingleCueAndLargeMismatchedBookStayBounded() {
        val longBookText = "The travelers walked steadily along the yellow brick road through the forest. ".repeat(500)
        val giantCue = "The travelers walked steadily along the yellow brick road through the wood. ".repeat(40)
        val book = EpubBook(
            title = "Bounded Budget Book",
            language = "en",
            chapters = listOf(
                EpubChapter("ch1", "ch1.xhtml", "application/xhtml+xml", "<html><body><p>$longBookText</p></body></html>"),
            ),
        )
        val cues = listOf(SasayakiCue("giant", 0.0, 60.0, giantCue)) +
            List(1_500) { i ->
                SasayakiCue("m$i", i + 61.0, i + 62.0, "Completely different mismatched transcript line number $i here.")
            }

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(0, result.matches.size)
        assertEquals(cues.size, result.unmatched)
    }

    @Test
    fun doesNotMatchAcrossChapterBoundariesInEnglishMode() {
        val book = EpubBook(
            title = "Cross Chapter",
            language = "en",
            chapters = listOf(
                EpubChapter("a", "a.xhtml", "application/xhtml+xml", "<html><body><p>First half of the sentence</p></body></html>"),
                EpubChapter("b", "b.xhtml", "application/xhtml+xml", "<html><body><p>second half of the sentence</p></body></html>"),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "First half of the sentence second half of the sentence"),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(0, result.matches.size)
        assertEquals(1, result.unmatched)
    }

    @Test
    fun languageDetectionKeepsCjkBooksOnExactMatcher() {
        val jpBook = EpubBook(
            title = "Japanese Book",
            language = "ja",
            chapters = listOf(
                EpubChapter("ch1", "ch1.xhtml", "application/xhtml+xml", "<html><body><p>Hello world and English title.</p></body></html>"),
            ),
        )
        val enBook = EpubBook(
            title = "English Book",
            language = null,
            chapters = listOf(
                EpubChapter("ch1", "ch1.xhtml", "application/xhtml+xml", "<html><body><p>Dorothy lived in the midst of the great Kansas prairies.</p></body></html>"),
            ),
        )
        val enCues = listOf(SasayakiCue("0", 0.0, 2.0, "Dorothy lived in the midst of the great Kansas prairies."))
        val jpCues = listOf(SasayakiCue("0", 0.0, 2.0, "これは日本語の字幕です。"))

        assertFalse(SasayakiEnglishProjection.shouldUseEnglishAlignment(jpBook, enCues))
        assertFalse(SasayakiEnglishProjection.shouldUseEnglishAlignment(enBook, jpCues))
        assertTrue(SasayakiEnglishProjection.shouldUseEnglishAlignment(enBook, enCues))
    }

    @Test
    fun englishUnmatchedAllocationScalesNearLinearly() {
        val allocationBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        assumeTrue(allocationBean?.isThreadAllocatedMemorySupported == true)
        allocationBean ?: return
        allocationBean.isThreadAllocatedMemoryEnabled = true

        val book = EpubBook(
            title = "English Allocation Test",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>${"Dorothy walked along the yellow brick road. ".repeat(120)}</p></body></html>",
                ),
            ),
        )

        fun cues(count: Int): List<SasayakiCue> =
            List(count) { index ->
                SasayakiCue(
                    id = index.toString(),
                    startTime = index.toDouble(),
                    endTime = index + 1.0,
                    text = "Completely unrelated spoken transcript sentence number $index here.",
                )
            }

        fun allocatedBytes(cueCount: Int): Long {
            val testCues = cues(cueCount)
            @Suppress("DEPRECATION")
            val threadId = Thread.currentThread().id
            val before = allocationBean.getThreadAllocatedBytes(threadId)
            val result = EnglishSasayakiMatcher.match(book = book, cues = testCues)
            val allocated = allocationBean.getThreadAllocatedBytes(threadId) - before
            assertEquals(0, result.matches.size)
            assertEquals(cueCount, result.unmatched)
            assertEquals(SasayakiMatchSource.Subtitles, result.source)
            return allocated
        }

        allocatedBytes(200)
        val smallAllocation = allocatedBytes(1_000)
        val largeAllocation = allocatedBytes(2_000)

        assertTrue(
            "Expected near-linear English aligner allocation growth, small=$smallAllocation large=$largeAllocation",
            largeAllocation < smallAllocation * 2.25,
        )
    }

    @Test
    fun snapsTrailingWordSpellingDifferenceToWordBoundary() {
        val book = EpubBook(
            title = "Trailing Spelling Snap",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>The old sailor smiled at the quiet harbor.</p>
                          <p>He knew the boy was Johnnie.</p>
                          <p>He was a very fine fellow.</p>
                          <p>The wind cooled his tired legs.</p>
                          <p>She walked back to the wooden house.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "The old sailor smiled at the quiet harbor."),
            SasayakiCue("1", 2.0, 4.0, "He knew the boy was Johnny."),
            SasayakiCue("2", 4.0, 6.0, "He was a very fine fella."),
            SasayakiCue("3", 6.0, 8.0, "The wind cooled his tired lea."),
            SasayakiCue("4", 8.0, 10.0, "She walked back to the wooden house."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2", "3", "4"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
        assertEquals("heknewtheboywasjohnnie".length, result.matches[1].length)
        assertEquals("hewasaveryfinefellow".length, result.matches[2].length)
        assertEquals("thewindcooledhistiredlegs".length, result.matches[3].length)
        assertTrue(result.matches.zipWithNext().all { (a, b) -> a.start + a.length == b.start })
    }

    @Test
    fun matchesSpokenYearsAndContextScopedRomanChapterHeadingsWithoutBreakingPronounI() {
        val book = EpubBook(
            title = "Years And Roman Chapters",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Chicago, April, 1900.</p>
                          <p>In 1849 many travelers crossed the western plains.</p>
                          <p>The part I liked best was the quiet ending.</p>
                        </body></html>
                    """.trimIndent(),
                ),
                EpubChapter(
                    id = "ch2",
                    href = "ch2.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Chapter XIV</p>
                          <p>The Winged Monkeys</p>
                          <p>Dorothy looked up at the golden cap in her hands.</p>
                          <p>Part II</p>
                          <p>Chapter XXIV</p>
                          <p>Home Again</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "Chicago, April, nineteen hundred."),
            SasayakiCue("1", 2.0, 5.0, "In eighteen forty-nine many travelers crossed the western plains."),
            SasayakiCue("2", 5.0, 8.0, "The part I liked best was the quiet ending."),
            SasayakiCue("3", 8.0, 10.0, "Chapter Fourteen."),
            SasayakiCue("4", 10.0, 12.0, "The Winged Monkeys."),
            SasayakiCue("5", 12.0, 15.0, "Dorothy looked up at the golden cap in her hands."),
            SasayakiCue("6", 15.0, 16.5, "Part Two."),
            SasayakiCue("7", 16.5, 18.0, "Chapter Twenty-Four."),
            SasayakiCue("8", 18.0, 19.5, "Home Again."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2", "3", "4", "5", "6", "7", "8"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
        // Exact DOM offsets for digits & Roman numerals in the EPUB:
        assertEquals("chicagoapril1900".length, result.matches[0].length)
        assertEquals("chapterxiv".length, result.matches[3].length)
        assertEquals("partii".length, result.matches[6].length)
        assertEquals("chapterxxiv".length, result.matches[7].length)
        // Pronoun guard: "the part I liked" must NOT canonicalize "I" to "1".
        assertEquals(null, SasayakiEnglishProjection.canonicalizeSpokenNumbersAndHeadings("The part I liked best."))
        assertEquals(null, SasayakiEnglishProjection.canonicalizeSpokenNumbersAndHeadings("A book I've read twice."))
    }

    @Test
    fun missingLanguageJapaneseBookWithLongEnglishTitlePageAndThreeLetterCjkTagsStayOnExactMatcher() {
        val jpBookNoLang = EpubBook(
            title = "Japanese Novel With English Frontmatter",
            language = null,
            chapters = listOf(
                EpubChapter(
                    id = "cover",
                    href = "cover.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>${"COPYRIGHT ALL RIGHTS RESERVED PUBLISHED IN TOKYO ".repeat(10)}</p></body></html>",
                ),
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>${"彼女は静かな図書室の窓辺に座り、遠い街の明かりを見つめていた。".repeat(20)}</p></body></html>",
                ),
                EpubChapter(
                    id = "ch2",
                    href = "ch2.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>${"夜の風がカーテンを揺らし、古い時計の音が部屋に響いていた。".repeat(20)}</p></body></html>",
                ),
            ),
        )
        val enCues = listOf(SasayakiCue("0", 0.0, 2.0, "Copyright all rights reserved published in Tokyo."))
        assertFalse(SasayakiEnglishProjection.shouldUseEnglishAlignment(jpBookNoLang, enCues))

        for (code in listOf("jpn", "zho", "chi", "kor", "ja-JP", "zh-Hans")) {
            val taggedBook = EpubBook(
                title = "Tagged CJK",
                language = code,
                chapters = listOf(
                    EpubChapter("ch1", "ch1.xhtml", "application/xhtml+xml", "<html><body><p>English epigraph text here.</p></body></html>"),
                ),
            )
            assertFalse("Expected $code to stay off English aligner", SasayakiEnglishProjection.shouldUseEnglishAlignment(taggedBook, enCues))
        }
    }

    @Test
    fun singleRepeatedShortAnchorDoesNotJumpIntoMiddleOfBook() {
        val repeated = "Good morning sir."
        val book = EpubBook(
            title = "Repeated Short Line",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>${"Completely different opening story text before anything happens. ".repeat(30)}</p>
                          <p>$repeated</p>
                          <p>${"More unrelated middle chapter content filling the middle section. ".repeat(30)}</p>
                          <p>$repeated</p>
                          <p>${"Ending narrative paragraph completely different from the transcript. ".repeat(30)}</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "Wrong audiobook introduction not in this novel at all."),
            SasayakiCue("1", 2.0, 4.0, repeated),
            SasayakiCue("2", 4.0, 6.0, "Another completely unrelated sentence from another book."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(0, result.matches.size)
        assertEquals(3, result.unmatched)
    }

    @Test
    fun cooperativeCancellationAbortsMatchingPromptly() {
        val book = EpubBook(
            title = "Cancelable Book",
            language = "en",
            chapters = List(10) { idx ->
                EpubChapter(
                    id = "ch$idx",
                    href = "ch$idx.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>${"Dorothy walked along the yellow brick road through Oz. ".repeat(40)}</p></body></html>",
                )
            },
        )
        val cues = List(200) { idx ->
            SasayakiCue("$idx", idx.toDouble(), idx + 1.0, "Dorothy walked along the yellow brick road through Oz.")
        }
        var checks = 0
        var aborted = false
        try {
            EnglishSasayakiMatcher.match(book, cues) {
                checks += 1
                if (checks >= 3) throw IllegalStateException("cancelled-for-test")
            }
        } catch (error: IllegalStateException) {
            aborted = error.message == "cancelled-for-test"
        }
        assertTrue("Expected matcher to invoke checkCancellation and abort", aborted)
    }

    @Test
    fun extractVisibleChapterTextHandlesDeeplyNestedHtmlWithoutStackOverflow() {
        val depth = 2_500
        val deepHtml = buildString(depth * 11 + 64) {
            append("<html><body>")
            repeat(depth) { append("<div>") }
            append("Deeply nested sentence survives.")
            repeat(depth) { append("</div>") }
            append("</body></html>")
        }
        val chapter = EpubChapter(
            id = "deep",
            href = "deep.xhtml",
            mediaType = "application/xhtml+xml",
            html = deepHtml,
        )

        val extracted = SasayakiEnglishProjection.extractVisibleChapterText(chapter)

        assertTrue(extracted.contains("Deeply nested sentence survives."))
    }

    @Test
    fun localFuzzySearchSkipsEmptyDividerChapterBetweenAdjacentChapters() {
        // Keep cursor strictly inside ch1 after cue 0 (via un-narrated trailing footnote)
        // so findLocalFuzzyMatch must skip the empty divider chapter to reach ch2.
        val book = EpubBook(
            title = "Empty Divider Chapter",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>Dorothy stepped carefully through the open garden gate.</p><p>Printed footnote skipped in audio.</p></body></html>",
                ),
                EpubChapter(
                    id = "divider",
                    href = "divider.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><img src='plate1.png'/></body></html>",
                ),
                EpubChapter(
                    id = "ch2",
                    href = "ch2.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>Her favourite colour was bright emerald green across the valley.</p></body></html>",
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 3.0, "Dorothy stepped carefully through the open garden gate."),
            SasayakiCue("1", 3.0, 6.0, "Her favorite color was bright emerald green across the valley."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1"), result.matches.map { it.id })
        assertEquals(listOf(0, 2), result.matches.map { it.chapterIndex })
    }

    @Test
    fun crossChapterDicePeakMidpointResolvesToNextChapter() {
        // Cue 0 ends 2 chars before ch1 ends, and cue 1's wider Dice window overlaps those 2 chars
        // while matching a fuzzy sentence in ch2. Midpoint chapter resolution must land in ch2.
        val book = EpubBook(
            title = "Cross Chapter Dice Peak",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>Dorothy stepped carefully through the open garden gate. Go.</p></body></html>",
                ),
                EpubChapter(
                    id = "ch2",
                    href = "ch2.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>Her favourite colour was bright emerald green across the valley.</p></body></html>",
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 3.0, "Dorothy stepped carefully through the open garden gate."),
            SasayakiCue("1", 3.0, 6.0, "Her favorite color was bright emerald green across the valley."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1"), result.matches.map { it.id })
        assertEquals(listOf(0, 1), result.matches.map { it.chapterIndex })
        assertEquals(0, result.matches[1].start)
        assertEquals("herfavouritecolourwasbrightemeraldgreenacrossthevalley".length, result.matches[1].length)
    }

    @Test
    fun canonicalMatchingRejectsMismatchedChapterNumbersAndYearsAndAmbiguousHeadings() {
        val book = EpubBook(
            title = "Canonical Guardrails",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Chapter 2</p>
                          <p>Chapter 1</p>
                          <p>Chapter 1</p>
                          <p>Dorothy walked briskly down the quiet village street.</p>
                          <p>In 1848 many travelers crossed the western plains.</p>
                          <p>She waited quietly by the wooden fence until sunset.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("wrong-ch", 0.0, 1.0, "Chapter Three."),
            SasayakiCue("ambig-ch", 1.0, 2.0, "Chapter One."),
            SasayakiCue("anchor1", 2.0, 4.0, "Dorothy walked briskly down the quiet village street."),
            SasayakiCue("wrong-year", 4.0, 7.0, "In eighteen forty-nine many travelers crossed the western plains."),
            SasayakiCue("anchor2", 7.0, 9.0, "She waited quietly by the wooden fence until sunset."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("anchor1", "anchor2"), result.matches.map { it.id })
        assertEquals(3, result.unmatched)
    }

    @Test
    fun canonicalHeadingSliceDoesNotMergeCompoundNumberAcrossBlockBoundary() {
        val book = EpubBook(
            title = "Block Boundary Heading",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <h1>Chapter Twenty</h1>
                          <p>One day the young boy walked down to the clear river.</p>
                          <p>He watched the silver fish swimming beneath the bridge.</p>
                          <p>Later that evening he returned home before the rain began.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("bad-heading", 0.0, 1.5, "Chapter 21."),
            SasayakiCue("line1", 1.5, 4.0, "One day the young boy walked down to the clear river."),
            SasayakiCue("line2", 4.0, 6.5, "He watched the silver fish swimming beneath the bridge."),
            SasayakiCue("line3", 6.5, 9.0, "Later that evening he returned home before the rain began."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("line1", "line2", "line3"), result.matches.map { it.id })
        assertEquals(1, result.unmatched)
    }

    @Test
    fun matchesSpokenYearTwoThousandAndNineteenHundredAndFive() {
        val book = EpubBook(
            title = "Year Variants",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>In the year 2000 the bridge finally opened to traffic.</p>
                          <p>The letter was dated 1905 in neat blue ink.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 3.0, "In the year two thousand the bridge finally opened to traffic."),
            SasayakiCue("1", 3.0, 6.0, "The letter was dated nineteen hundred and five in neat blue ink."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
        assertEquals("intheyear2000thebridgefinallyopenedtotraffic".length, result.matches[0].length)
        assertEquals("theletterwasdated1905inneatblueink".length, result.matches[1].length)
    }

    @Test
    fun singleChapterMissingLanguageJapaneseBookWithLongEnglishFrontmatterStaysOffEnglishAligner() {
        val frontmatter = "ALL RIGHTS RESERVED COPYRIGHT TOKYO PUBLISHING HOUSE ENGLISH EDITION NOTICE ".repeat(30)
        val japaneseBody = "彼女は静かな図書室の窓辺に座り、遠い街の明かりをじっと見つめていた。".repeat(250)
        val book = EpubBook(
            title = "Single Chapter JP Book",
            language = null,
            chapters = listOf(
                EpubChapter(
                    id = "all",
                    href = "all.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>$frontmatter</p><p>$japaneseBody</p></body></html>",
                ),
            ),
        )
        val enCues = listOf(SasayakiCue("0", 0.0, 2.0, "All rights reserved copyright Tokyo publishing house."))

        assertFalse(SasayakiEnglishProjection.shouldUseEnglishAlignment(book, enCues))
    }

    @Test
    fun cooperativeCancellationAbortsJapaneseMatchingBeforeProcessingAllChapters() {
        val book = EpubBook(
            title = "Cancelable Japanese Book",
            language = "ja",
            chapters = List(10) { idx ->
                EpubChapter(
                    id = "ch$idx",
                    href = "ch$idx.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>彼女は静かな部屋で本を読んでいた。</p></body></html>",
                )
            },
        )
        val cues = listOf(SasayakiCue("0", 0.0, 2.0, "彼女は静かな部屋で本を読んでいた。"))
        var checks = 0
        var aborted = false
        try {
            EnglishSasayakiMatcher.match(book, cues) {
                checks += 1
                if (checks >= 2) throw IllegalStateException("jp-cancelled")
            }
        } catch (error: IllegalStateException) {
            aborted = error.message == "jp-cancelled"
        }
        assertTrue("Expected non-English matcher path to abort promptly during chapter extraction", aborted)
        assertEquals(2, checks)
    }

    @Test
    fun wrongBookSrtWithCommonShortWordsProducesZeroMatches() {
        val book = EpubBook(
            title = "Wizard Of Oz Excerpt",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>Dorothy and Toto waited near the porch. You are not afraid, are you? No, where did Uncle Henry go?</p></body></html>",
                ),
            ),
        )
        val wrongBookCues = listOf(
            SasayakiCue("0", 0.0, 2.0, "Harry Potter stepped quietly onto platform nine and three quarters."),
            SasayakiCue("1", 2.0, 3.0, "and,"),
            SasayakiCue("2", 3.0, 4.0, "No."),
            SasayakiCue("3", 4.0, 5.0, "You are not."),
            SasayakiCue("4", 5.0, 6.0, "Where?"),
            SasayakiCue("5", 6.0, 8.0, "Hogwarts Express whistled loudly as the steam rose above the tracks."),
        )

        val result = EnglishSasayakiMatcher.match(book, wrongBookCues)

        assertEquals(0, result.matches.size)
        assertEquals(wrongBookCues.size, result.unmatched)
    }

    @Test
    fun allShortDialogueBookStillMatchesFullyWithoutStartCluster() {
        val lines = listOf("Hello.", "Who are you?", "Come in.", "Sit down.", "Thank you.", "Good night.")
        val book = EpubBook(
            title = "Short Dialogue Play",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body>${lines.joinToString("") { "<p>$it</p>" }}</body></html>",
                ),
            ),
        )
        val cues = lines.mapIndexed { i, text -> SasayakiCue("$i", i.toDouble(), i + 1.0, text) }

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2", "3", "4", "5"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
    }

    @Test
    fun sourceNewlineInsideSingleHeadingElementStillMatchesCanonicalHeading() {
        val book = EpubBook(
            title = "Wrapped Heading",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><h1>Chapter\nXIV</h1><h2>Chapter Twenty\nFour</h2><p>Dorothy stepped into the bright hall.</p></body></html>",
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("0", 0.0, 2.0, "Chapter 14."),
            SasayakiCue("1", 2.0, 4.0, "Chapter 24."),
            SasayakiCue("2", 4.0, 7.0, "Dorothy stepped into the bright hall."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2"), result.matches.map { it.id })
        assertEquals("chapterxiv".length, result.matches[0].length)
        assertEquals("chaptertwentyfour".length, result.matches[1].length)
    }

    @Test
    fun mixedArabicAndRomanDuplicateHeadingsBeforeAnchorAreRejectedAsAmbiguous() {
        val book = EpubBook(
            title = "Mixed Ambiguous Headings",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    id = "ch1",
                    href = "ch1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = """
                        <html><body>
                          <p>Chapter 1</p>
                          <p>Chapter I</p>
                          <p>Dorothy walked briskly down the quiet village street.</p>
                          <p>She waited quietly by the wooden fence until sunset.</p>
                        </body></html>
                    """.trimIndent(),
                ),
            ),
        )
        val cues = listOf(
            SasayakiCue("ambig", 0.0, 1.5, "Chapter One."),
            SasayakiCue("a1", 1.5, 4.0, "Dorothy walked briskly down the quiet village street."),
            SasayakiCue("a2", 4.0, 6.5, "She waited quietly by the wooden fence until sunset."),
        )

        val result = EnglishSasayakiMatcher.match(book, cues)

        assertEquals(listOf("a1", "a2"), result.matches.map { it.id })
        assertEquals(1, result.unmatched)
    }

    @Test
    fun shortSingleChapterJapaneseBookWithEnglishFrontmatterUnder4500CharsStaysOffEnglishAligner() {
        val frontmatter = "ALL RIGHTS RESERVED COPYRIGHT TOKYO PUBLISHING HOUSE ".repeat(31) // ~1643 chars
        val japaneseBody = "彼女は静かな図書室の窓辺に座り、遠い街の明かりを見つめていた。".repeat(85) // ~2635 chars (total ~4278 < 4500)
        val book = EpubBook(
            title = "Short Single Chapter JP",
            language = null,
            chapters = listOf(
                EpubChapter(
                    id = "all",
                    href = "all.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = "<html><body><p>$frontmatter</p><p>$japaneseBody</p></body></html>",
                ),
            ),
        )
        val enCues = listOf(SasayakiCue("0", 0.0, 2.0, "All rights reserved copyright Tokyo publishing house."))

        assertFalse(SasayakiEnglishProjection.shouldUseEnglishAlignment(book, enCues))
    }
}
