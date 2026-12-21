package moe.antimony.hoshi.features.sasayaki

import java.util.Locale
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter

private val excludedChapterTokenPattern = Regex("^(?:toc|caution|colophon)\\d*$")
private val chapterTokenSeparator = Regex("[^a-z0-9]+")

internal fun englishChapters(book: EpubBook): List<IndexedValue<EpubChapter>> =
    book.chapters.mapIndexedNotNull { index, chapter ->
        if (isIncluded(chapter)) IndexedValue(index, chapter) else null
    }

internal fun isIncludedEnglishChapter(chapter: EpubChapter): Boolean = isIncluded(chapter)

private fun isIncluded(chapter: EpubChapter): Boolean {
    val fileName = chapter.href
        .substringBefore('#')
        .substringBefore('?')
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .substringBeforeLast('.')
        .lowercase(Locale.ROOT)
    val tokens = fileName.split(chapterTokenSeparator).filter { it.isNotEmpty() }
    return chapter.linear && !chapter.isGuideToc &&
        chapter.properties?.splitToSequence(Regex("\\s+"))?.none { it.equals("nav", ignoreCase = true) } != false &&
        tokens.none { excludedChapterTokenPattern.matches(it) }
}
