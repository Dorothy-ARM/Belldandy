package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.isReaderMatchableCodePoint
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.util.Locale

internal object SasayakiEnglishProjection {
    private const val bookSampleLimit = 4_000
    private const val cueSampleLimit = 2_000

    // Mirrors ReaderBookDocument.kt:112 plus ruby annotations skipped by reader-dom-text.js.
    private val skippedTags = setOf(
        "head", "rt", "rp", "script", "style",
        "iframe", "frame", "frameset", "object", "embed",
        "base", "meta", "link", "template", "noscript",
    )

    private val boundaryTags = setOf(
        "address", "article", "aside", "blockquote", "body", "br", "dd", "div", "dl", "dt",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6",
        "header", "hr", "img", "image", "li", "main", "nav", "ol", "p",
        "picture", "pre", "section", "svg", "table", "td", "th", "tr", "ul", "video", "audio",
        "canvas",
    )

    private val cueTagRegex = Regex("<[^>]+>")

    internal data class ProjectedChapter(
        val chapterIndex: Int,
        val text: IntArray,
        val wordStart: BooleanArray,
        val wordEnd: BooleanArray,
    )

    internal data class ProjectedCue(
        val cue: SasayakiCue,
        val text: IntArray,
        val isLowConfidence: Boolean,
    ) {
        val isSearchable: Boolean
            get() = text.isNotEmpty() && !(isLowConfidence && text.size < 5)
    }

    fun shouldUseEnglishAlignment(book: EpubBook, cues: List<SasayakiCue>): Boolean {
        if (cues.isEmpty()) return false
        val language = book.language?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (isExplicitCjkLanguage(language)) return false

        val includedChapters = SasayakiSource.chapters(book)
        if (includedChapters.isEmpty()) return false

        var bookLatin = 0
        var bookNonLatin = 0
        var bookSampled = 0
        for (chapter in includedChapters) {
            for (cp in chapter.text) {
                when {
                    isAsciiLatinLetter(cp) -> bookLatin += 1
                    isCjkOrHangulCodePoint(cp) -> bookNonLatin += 1
                }
                bookSampled += 1
                if (bookSampled >= bookSampleLimit) break
            }
            if (bookSampled >= bookSampleLimit) break
        }
        val bookLetters = bookLatin + bookNonLatin
        if (bookLatin == 0 || bookLatin * 5 < bookLetters * 4) return false

        var cueLatin = 0
        var cueNonLatin = 0
        var cueSampled = 0
        for (cue in cues) {
            val raw = cue.text
            var i = 0
            while (i < raw.length && cueSampled < cueSampleLimit) {
                val cp = raw.codePointAt(i)
                i += Character.charCount(cp)
                if (!cp.isReaderMatchableCodePoint()) continue
                when {
                    isAsciiLatinLetter(cp) -> cueLatin += 1
                    isCjkOrHangulCodePoint(cp) -> cueNonLatin += 1
                }
                cueSampled += 1
            }
            if (cueSampled >= cueSampleLimit) break
        }
        val cueLetters = cueLatin + cueNonLatin
        return cueLatin > 0 && cueLatin * 5 >= cueLetters * 4
    }

    fun isLatinDominantText(text: String): Boolean {
        var latin = 0
        var nonLatin = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when {
                isAsciiLatinLetter(cp) -> latin += 1
                isCjkOrHangulCodePoint(cp) -> nonLatin += 1
            }
        }
        val letters = latin + nonLatin
        return latin > 0 && latin * 5 >= letters * 4
    }

    fun containsCjkOrHangul(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (isCjkOrHangulCodePoint(cp)) return true
        }
        return false
    }

    fun projectChapters(book: EpubBook): List<ProjectedChapter> =
        SasayakiSource.chapters(book).map { sourceChapter ->
            val rawChapter = book.chapters[sourceChapter.index]
            projectChapter(
                chapterIndex = sourceChapter.index,
                visibleText = extractVisibleChapterText(rawChapter),
            )
        }

    fun extractVisibleChapterText(chapter: EpubChapter): String {
        val doc = parseChapterDocument(chapter.html, chapter.mediaType)
        val root: Node = doc.selectFirst("body") ?: doc
        val out = StringBuilder(chapter.html.length.coerceAtMost(65_536))
        fun visit(node: Node) {
            when (node) {
                is TextNode -> out.append(node.wholeText)
                is Element -> {
                    val tag = node.normalName()
                    if (tag in skippedTags) return
                    val isBoundary = tag in boundaryTags
                    if (isBoundary && out.isNotEmpty() && out[out.lastIndex] != '\n') {
                        out.append('\n')
                    }
                    val children = node.childNodes()
                    for (i in 0 until children.size) {
                        visit(children[i])
                    }
                    if (isBoundary && out.isNotEmpty() && out[out.lastIndex] != '\n') {
                        out.append('\n')
                    }
                }
            }
        }
        visit(root)
        return out.toString()
    }

    /** Mirrors ReaderBookDocument.parseBookChapter for XHTML/HTML recovery parity. */
    private fun parseChapterDocument(source: String, mediaType: String): Document {
        if (!mediaType.substringBefore(';').trim().equals("application/xhtml+xml", ignoreCase = true)) {
            return Jsoup.parse(source)
        }
        val xml = Jsoup.parse(source, "", Parser.xmlParser())
        if (xml.selectFirst("html > body") != null) return xml
        xml.select("script, style:empty").remove()
        return Jsoup.parse(xml.outerHtml())
    }

    fun projectChapter(chapterIndex: Int, visibleText: String): ProjectedChapter {
        var count = 0
        var i = 0
        while (i < visibleText.length) {
            val cp = visibleText.codePointAt(i)
            i += Character.charCount(cp)
            if (cp.isReaderMatchableCodePoint()) count += 1
        }
        val text = IntArray(count)
        val wordStart = BooleanArray(count)
        val wordEnd = BooleanArray(count)

        var out = 0
        var sawBreak = true
        i = 0
        while (i < visibleText.length) {
            val cp = visibleText.codePointAt(i)
            i += Character.charCount(cp)
            if (cp.isReaderMatchableCodePoint()) {
                text[out] = Character.toLowerCase(cp)
                if (out == 0 || sawBreak) {
                    wordStart[out] = true
                    if (out > 0) wordEnd[out - 1] = true
                }
                sawBreak = false
                out += 1
            } else if (!isIntraWordConnector(cp)) {
                sawBreak = true
            }
        }
        if (out > 0) {
            wordEnd[out - 1] = true
        }
        return ProjectedChapter(
            chapterIndex = chapterIndex,
            text = text,
            wordStart = wordStart,
            wordEnd = wordEnd,
        )
    }

    fun normalizeSubtitleCueText(raw: String): String {
        val stripped = if (raw.indexOf('<') >= 0) cueTagRegex.replace(raw, " ") else raw
        val unescaped = if (stripped.indexOf('&') >= 0) Parser.unescapeEntities(stripped, false) else stripped
        return buildString(unescaped.length) {
            var i = 0
            while (i < unescaped.length) {
                val cp = unescaped.codePointAt(i)
                i += Character.charCount(cp)
                if (cp.isReaderMatchableCodePoint()) {
                    appendCodePoint(Character.toLowerCase(cp))
                }
            }
        }
    }

    fun projectCue(cue: SasayakiCue): ProjectedCue {
        val raw = cue.text
        val stripped = if (raw.indexOf('<') >= 0) cueTagRegex.replace(raw, " ") else raw
        val unescaped = if (stripped.indexOf('&') >= 0) Parser.unescapeEntities(stripped, false) else stripped
        val trimmedVisible = unescaped.trimStart()
        var count = 0
        var i = 0
        while (i < unescaped.length) {
            val cp = unescaped.codePointAt(i)
            i += Character.charCount(cp)
            if (cp.isReaderMatchableCodePoint()) count += 1
        }
        val text = IntArray(count)
        var out = 0
        i = 0
        while (i < unescaped.length) {
            val cp = unescaped.codePointAt(i)
            i += Character.charCount(cp)
            if (cp.isReaderMatchableCodePoint()) {
                text[out++] = Character.toLowerCase(cp)
            }
        }
        val isLowConfidence = raw.startsWith("＊") || raw.startsWith("*") ||
            trimmedVisible.startsWith("＊") || trimmedVisible.startsWith("*")
        return ProjectedCue(
            cue = cue,
            text = text,
            isLowConfidence = isLowConfidence,
        )
    }

    private fun isIntraWordConnector(cp: Int): Boolean =
        when (cp) {
            '\''.code, 0x2019, 0x02BC, '`'.code -> true
            else -> Character.isLetter(cp) || Character.getType(cp) == Character.NON_SPACING_MARK.toInt()
        }

    private fun isExplicitCjkLanguage(language: String): Boolean =
        language == "ja" || language.startsWith("ja-") || language.startsWith("ja_") ||
            language == "zh" || language.startsWith("zh-") || language.startsWith("zh_") ||
            language == "ko" || language.startsWith("ko-") || language.startsWith("ko_")

    private fun isAsciiLatinLetter(cp: Int): Boolean =
        cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code

    private fun isCjkOrHangulCodePoint(cp: Int): Boolean =
        cp >= 0x2E80 && cp !in 0xFF10..0xFF5A
}
