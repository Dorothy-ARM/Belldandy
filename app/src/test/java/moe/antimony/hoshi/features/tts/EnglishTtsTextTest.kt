package moe.antimony.hoshi.features.tts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishTtsTextTest {
    @Test fun splitsDeclarativeSentencesAndPreservesAbbreviationsAndTitles() {
        val html = "<p>When Mr. and Mrs. Dursley woke up at 5 p.m. on Friday, it rained. " +
            "The meeting starts at 5 p.m. Monday. " +
            "The office closes at 5 p.m. Eastern time. " +
            "They arrived at 5 p.m. He left. " +
            "He lives in the U.S. Alice lives in Canada. " +
            "She returned to the U.S. Birds were singing. " +
            "The U.S. Army marched north. " +
            "Try e.g. Alice or Bob. " +
            "I chose plan A. He agreed. " +
            "I met J. Smith yesterday. " +
            "She thanked A. Brown. " +
            "The author was J. Tolkien. " +
            "J. K. Rowling wrote this book. " +
            "Harry S. Truman signed it for $1.87. Done.</p>"
        val sentences = EnglishTtsText.chapter(0, html)
        assertEquals(
            listOf(
                "When Mr. and Mrs. Dursley woke up at 5 p.m. on Friday, it rained.",
                "The meeting starts at 5 p.m. Monday.",
                "The office closes at 5 p.m. Eastern time.",
                "They arrived at 5 p.m.",
                "He left.",
                "He lives in the U.S.",
                "Alice lives in Canada.",
                "She returned to the U.S.",
                "Birds were singing.",
                "The U.S. Army marched north.",
                "Try e.g. Alice or Bob.",
                "I chose plan A.",
                "He agreed.",
                "I met J. Smith yesterday.",
                "She thanked A. Brown.",
                "The author was J. Tolkien.",
                "J. K. Rowling wrote this book.",
                "Harry S. Truman signed it for $1.87.",
                "Done.",
            ),
            sentences.map { it.text },
        )
        var expectedOffset = 0
        for (sentence in sentences) {
            assertEquals(expectedOffset, sentence.start)
            assertTrue(sentence.length > 0)
            expectedOffset += sentence.length
        }
    }

    @Test fun collapsesSoftSourceLineWrapsWhileKeepingParagraphsBrAndPreBlocks() {
        val html = """
            <body>
              <p>Mr. and
              Mrs. Smith walked
              through the park. Next
              sentence.</p>
              <p>Line one.<br/>Line two.</p>
              <p>First block.

              Second block.</p>
              <pre>Verse line one
Verse line two</pre>
            </body>
        """.trimIndent()
        val sentences = EnglishTtsText.chapter(0, html)
        assertEquals(
            listOf(
                "Mr. and Mrs. Smith walked through the park.",
                "Next sentence.",
                "Line one.",
                "Line two.",
                "First block.",
                "Second block.",
                "Verse line one",
                "Verse line two",
            ),
            sentences.map { it.text },
        )
        // Matchable code-point offsets must equal standard TtsText chapter total.
        val jpTotal = TtsText.chapter(0, html).sumOf { it.length }
        val enTotal = sentences.sumOf { it.length }
        assertEquals(jpTotal, enTotal)
        var offset = 0
        for (sentence in sentences) {
            assertEquals(offset, sentence.start)
            offset += sentence.length
        }
    }

    @Test fun preservesEnglishDialogueQuotesApostrophesAndEllipses() {
        val html = "<p>“Go.” He left. “I know. It’s strange.” She nodded. Wait... He left. Wait... what happened? End.</p>"
        val sentences = EnglishTtsText.chapter(0, html)
        assertEquals(
            listOf(
                "“Go.”",
                "He left.",
                "“I know.",
                "It’s strange.”",
                "She nodded.",
                "Wait...",
                "He left.",
                "Wait... what happened?",
                "End.",
            ),
            sentences.map { it.text },
        )
        assertEquals(
            listOf(
                TtsTextRole.Dialogue,
                TtsTextRole.Narration,
                TtsTextRole.Dialogue,
                TtsTextRole.Dialogue,
                TtsTextRole.Narration,
                TtsTextRole.Narration,
                TtsTextRole.Narration,
                TtsTextRole.Narration,
                TtsTextRole.Narration,
            ),
            sentences.map { it.roles.single().role },
        )
    }

    @Test fun clauseSplittingPreservesThousandsSeparatorsAndKeepsOffsetsExact() {
        val html = "<p>He paid 1,000 dollars, and then he walked away.</p>"
        val coarse = EnglishTtsText.chapter(0, html, splitAtClausePunctuation = false)
        assertEquals(listOf("He paid 1,000 dollars, and then he walked away."), coarse.map { it.text })

        val fine = EnglishTtsText.chapter(0, html, splitAtClausePunctuation = true)
        assertEquals(listOf("He paid 1,000 dollars,", "and then he walked away."), fine.map { it.text })
        assertEquals(coarse.single().length, fine.sumOf { it.length })
        assertEquals(0, fine[0].start)
        assertEquals(fine[0].length, fine[1].start)
    }

    @Test fun japaneseBaselineTtsTextRemainsUnchanged() {
        val html = "<p>First line.\nSecond line.</p>"
        assertEquals(listOf("First line.", "Second line."), TtsText.chapter(0, html).map { it.text })
        assertEquals(listOf("First. Second."), TtsText.chapter(0, "<p>First. Second.</p>").map { it.text })
    }

    @Test fun bookRepositoryCachesEnglishAndNonEnglishSegmentationSeparately() = runBlocking {
        val book = EpubBook(
            title = "Switch",
            chapters = listOf(
                EpubChapter("ch0", "ch0.xhtml", "application/xhtml+xml", "<p>First sentence. Second sentence.</p>"),
                EpubChapter("ch1", "ch1.xhtml", "application/xhtml+xml", "<p>Third sentence.\nFourth sentence.</p>"),
            ),
        )
        val repository = TtsBookRepository(Dispatchers.Unconfined)
        val nonEnglish = repository.chapter(book, 0, splitAtClausePunctuation = false, english = false)
        val english = repository.chapter(book, 0, splitAtClausePunctuation = false, english = true)
        assertNotSame(nonEnglish, english)
        assertEquals(listOf("First sentence. Second sentence."), nonEnglish.map { it.text })
        assertEquals(listOf("First sentence.", "Second sentence."), english.map { it.text })

        val position = requireNotNull(repository.at(book, 0, 14, splitAtClausePunctuation = false, english = true))
        assertEquals("Second sentence.", position.sentence.text)
        val nextChapter = requireNotNull(repository.adjacent(book, position, 1))
        assertEquals(1, nextChapter.sentence.chapter)
        assertEquals("Third sentence.", nextChapter.sentence.text)
        assertEquals(listOf("Third sentence.", "Fourth sentence."), nextChapter.sentences.map { it.text })
    }
}
