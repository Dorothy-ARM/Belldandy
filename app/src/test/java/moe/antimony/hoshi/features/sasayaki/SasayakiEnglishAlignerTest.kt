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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

        assertEquals(listOf("0", "1", "2"), result.matches.map { it.id })
        assertEquals(0, result.unmatched)
        assertTrue(result.matches[0].start > 500)
        assertEquals(result.matches[0].start + result.matches[0].length, result.matches[1].start)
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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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

        val result = SasayakiMatcher.match(book, cues)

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
            val result = SasayakiMatcher.match(book = book, cues = testCues)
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
}
