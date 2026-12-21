package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.EpubChapter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishChaptersTest {
    private fun chapter(
        href: String,
        linear: Boolean = true,
        isGuideToc: Boolean = false,
        properties: String? = null,
    ) = EpubChapter(
        id = href,
        href = href,
        mediaType = "application/xhtml+xml",
        html = "<p>Sample chapter text.</p>",
        linear = linear,
        isGuideToc = isGuideToc,
        properties = properties,
    )

    @Test fun keepsOrdinaryChaptersWhosePathsContainExcludedSubstrings() {
        for (href in listOf(
            "OEBPS/Text/stock.xhtml",
            "OEBPS/Stockholm/chapter01.xhtml",
            "OEBPS/Text/aristocrat.xhtml",
            "OEBPS/Text/protocol.xhtml",
            "OEBPS/Text/precaution.xhtml",
            "OEBPS/Text/chapter01.xhtml#toc",
        )) {
            assertTrue("Expected normal chapter to be included: $href", isIncludedEnglishChapter(chapter(href)))
        }
    }

    @Test fun excludesActualTocCautionColophonAndNavChapters() {
        for (href in listOf(
            "OEBPS/Text/toc.xhtml",
            "OEBPS/Text/toc01.xhtml",
            "OEBPS/Text/book-toc.xhtml",
            "OEBPS/Text/nav_toc.html",
            "OEBPS/Text/caution.xhtml",
            "OEBPS/Text/colophon.xhtml",
            "OEBPS/Text/end-colophon.xhtml",
        )) {
            assertFalse("Expected front/back matter to be excluded: $href", isIncludedEnglishChapter(chapter(href)))
        }
        assertFalse(isIncludedEnglishChapter(chapter("OEBPS/Text/ch01.xhtml", linear = false)))
        assertFalse(isIncludedEnglishChapter(chapter("OEBPS/Text/ch01.xhtml", isGuideToc = true)))
        assertFalse(isIncludedEnglishChapter(chapter("OEBPS/Text/ch01.xhtml", properties = "nav")))
    }
}
