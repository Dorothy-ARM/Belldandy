package moe.antimony.hoshi.features.sasayaki

import java.text.Normalizer
import java.util.Locale
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.filteredReaderText
import moe.antimony.hoshi.epub.isReaderMatchableCodePoint
import moe.antimony.hoshi.epub.visibleReaderText

internal fun englishChapters(book: EpubBook): List<IndexedValue<EpubChapter>> =
    book.chapters.mapIndexedNotNull { index, chapter ->
        if (isIncluded(chapter)) IndexedValue(index, chapter) else null
    }

private fun isIncluded(chapter: EpubChapter): Boolean {
    val path = chapter.href.lowercase(Locale.ROOT)
    return chapter.linear && !chapter.isGuideToc &&
        chapter.properties?.splitToSequence(Regex("\\s+"))?.none { it.equals("nav", ignoreCase = true) } != false &&
        listOf("toc", "caution", "colophon").none(path::contains)
}
