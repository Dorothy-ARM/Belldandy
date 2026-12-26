package moe.antimony.hoshi.features.tts

import moe.antimony.hoshi.epub.isReaderMatchableCodePoint
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/**
 * English-aware TTS chapter segmentation.
 *
 * Collapses soft source line wraps inside ordinary EPUB paragraphs while preserving `<pre>`,
 * `<br>`, blank lines, and block boundaries, and splits English declarative sentences at `.`
 * without breaking honorifics, abbreviations, initials, decimals, ellipses, or closing quotes.
 *
 * Output coordinates strictly match Reader DOM matchable code-point offsets (`isReaderMatchableCodePoint`).
 */
internal object EnglishTtsText {
    private val honorificTitlePattern = Regex("""\b(?:Mr|Mrs|Ms|Mx|Dr|Prof|Rev|Capt|Lt|Gen|Col|Sgt|Hon|St)$""")
    private val honorificFollowPattern = Regex("""^(?:\s+(?:(?:and|or|&)\s+)?[A-Z]|,\s+(?:(?:and|or|&)\s+)?[A-Z])""")
    private val neverSentenceEndAbbrevPattern = Regex("""\b(?:e\.g|i\.e)$""", RegexOption.IGNORE_CASE)
    private val timeMeridiemAbbrevPattern = Regex("""\b(?:a\.m|p\.m)$""", RegexOption.IGNORE_CASE)
    private val timeContinuationWordPattern = Regex(
        """^(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday|Mon|Tue|Tues|Wed|Thu|Thur|Thurs|Fri|Sat|Sun|January|February|March|April|May|June|July|August|September|October|November|December|Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec|Eastern|Central|Mountain|Pacific|Atlantic|Alaska|Hawaii|Greenwich|British|London|Tokyo|Beijing|Local|Standard|Daylight|EST|EDT|CST|CDT|MST|MDT|PST|PDT|GMT|UTC|BST|CET|CEST|JST|ET|CT|MT|PT)\b""",
    )
    private val dottedAbbrevContinuationPattern = Regex(
        """^(?:Army|Navy|Marines?|Air|Coast|Space|Forces?|Military|President|Vice|Senate|Senator|Congress|House|Supreme|Court|Department|Dept|Government|Federal|State|Treasury|Postal|Embassy|Consulate|Customs|Border|Marshals?|Attorney|Ambassador|Secretary|Cabinet|Parliament|Security|General|Council|Dollar|Dollars|Bank|Mint|Census|Bureau|Agency|Office|Commission|Committee|National|History|Constitution|Law|Code|Open|Cup|Team|Chamber|Trade|Market|Citizenship|District|Circuit|Steel|Airways|News|Route|Highway|Interstate)\b""",
    )
    private val labelNounBeforeInitialPattern = Regex(
        """\b(?:plan|option|grade|part|type|section|class|group|phase|step|tier|level|item|choice|case|exhibit|appendix|annex|figure|table|vitamin|category|schedule|model|version|form|route|gate|track|platform|terminal|building|block|wing|zone|sector|room|ward|suite|deck|floor|team|squad|unit|plot|lot)\s+[A-Z]$""",
        RegexOption.IGNORE_CASE,
    )
    private val sentenceStarterWordPattern = Regex(
        """^(?:The|This|That|These|Those|There|Here|He|She|It|They|We|You|I|But|And|Or|So|Yet|Then|Now|Still|Soon|Later|Finally|However|Meanwhile|Suddenly|After|Before|When|While|If|Although|Though|Because|Since|Once|Until|Unless|Every|All|Some|Most|Many|Few|No|Not|None|Neither|Both|Each|One|Two|Three|Yes|Well|Perhaps|Maybe|My|His|Her|Our|Their|Your|Its|In|On|At|For|From|With|Without|By|As|To|Of)\b""",
    )
    private val trailingAfterDotPattern = Regex("""^[”’"'»›)\]}]+""")
    private val leadingQuoteOpenersPattern = Regex("""^[“"‘'(\[]*""")
    private val ellipsisLowercaseFollowPattern = Regex("""^\s+[a-z]""")
    private val trailingSingleInitialPattern = Regex("""\b[A-Z]$""")
    private val leadingUpperFollowPattern = Regex("""^\s+[A-Z]""")
    private val leadingDottedInitialFollowPattern = Regex("""^\s+[A-Z]\.""")
    private val preStylePattern = Regex("""white-space\s*:\s*(?:pre|break-spaces)""", RegexOption.IGNORE_CASE)
    private val paragraphElements = setOf("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "section", "td", "tr")

    fun chapter(
        chapter: Int,
        html: String,
        mediaType: String = "text/html",
        splitAtClausePunctuation: Boolean = false,
    ): List<TtsSentence> = extractChapter(chapter, html, mediaType, splitAtClausePunctuation).sentences

    internal fun extractChapter(
        chapter: Int,
        html: String,
        mediaType: String,
        splitAtClausePunctuation: Boolean = false,
        shouldHoldImage: (Element) -> Boolean = { true },
    ): TtsChapterText {
        val result = mutableListOf<TtsSentence>()
        val source = StringBuilder()
        val sourceStarts = mutableListOf<Int>()
        val text = StringBuilder()
        val rubies = mutableListOf<TtsRuby>()
        var offset = 0
        var imageBefore = false

        fun flush(paragraphEnd: Boolean = false) {
            val minLen = rubies.maxOfOrNull { it.end } ?: 0
            while (text.length > minLen && text[text.length - 1].isWhitespace()) {
                text.deleteCharAt(text.length - 1)
            }
            val value = text.toString()
            val length = value.codePoints().filter { it.isReaderMatchableCodePoint() }.count().toInt()
            if (length > 0) {
                sourceStarts += source.length
                result += TtsSentence(chapter, offset, length, value, rubies.toList(), imageBefore)
                imageBefore = false
            }
            offset += length
            source.append(value)
            if (paragraphEnd) source.append('\n')
            text.clear()
            rubies.clear()
        }

        fun appendSoftSpace() {
            if (text.isNotEmpty() && !text[text.length - 1].isWhitespace()) {
                text.append(' ')
            }
        }

        fun append(value: String, reading: String? = null, preserveNewlines: Boolean = false) {
            if (reading != null) {
                rubies += TtsRuby(text.length, text.length + value.length, reading)
                text.append(value)
                return
            }
            if (preserveNewlines) {
                value.forEach { c ->
                    if (c == '\n' || c == '\r') flush()
                    else if (text.isNotEmpty() || !c.isWhitespace()) text.append(c)
                }
                return
            }
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '\n' || c == '\r') {
                    // Blank lines inside a container stay hard paragraph breaks; single source wraps join with a space.
                    var j = if (c == '\r' && i + 1 < value.length && value[i + 1] == '\n') i + 2 else i + 1
                    var blankLine = false
                    while (j < value.length && (value[j] == ' ' || value[j] == '\t' || value[j] == '\n' || value[j] == '\r')) {
                        if (value[j] == '\n' || value[j] == '\r') blankLine = true
                        j++
                    }
                    if (blankLine) flush(paragraphEnd = true) else appendSoftSpace()
                    i = j
                } else if (c == ' ' || c == '\t') {
                    appendSoftSpace()
                    i++
                } else {
                    text.append(c)
                    i++
                }
            }
        }

        fun rubyBase(node: Node): String = when (node) {
            is TextNode -> node.wholeText
            is Element -> if (node.normalName() in setOf("rt", "rp", "script", "style")) "" else node.childNodes().joinToString("") { rubyBase(it) }
            else -> ""
        }

        fun visit(node: Node, preserveNewlines: Boolean) {
            when (node) {
                is TextNode -> append(node.wholeText, preserveNewlines = preserveNewlines)
                is Element -> when (node.normalName()) {
                    "head", "rt", "rp", "script", "style" -> Unit
                    "img", "svg" -> {
                        flush()
                        imageBefore = imageBefore || shouldHoldImage(node)
                    }
                    "br" -> flush()
                    "ruby" -> {
                        val reading = node.select("rt").joinToString("") { it.wholeText() }
                        val base = rubyBase(node)
                        if (base.isNotEmpty() || node.selectFirst("img, svg") != null) {
                            append(base, reading.takeIf { it.isNotBlank() }, preserveNewlines = preserveNewlines)
                        }
                    }
                    else -> {
                        val pre = preserveNewlines || node.normalName() == "pre" ||
                            preStylePattern.containsMatchIn(node.attr("style"))
                        val paragraph = node.normalName() in paragraphElements || node.normalName() == "pre"
                        if (paragraph) flush(paragraphEnd = true)
                        node.childNodes().forEach { visit(it, pre) }
                        if (paragraph) flush(paragraphEnd = true)
                    }
                }
            }
        }

        val body = if (mediaType == "application/xhtml+xml") {
            val document = Jsoup.parse(html, "", Parser.xmlParser())
            document.selectFirst("body") ?: document
        } else {
            Jsoup.parse(html).body()
        }
        visit(body, preserveNewlines = false)
        flush()

        val chapterText = source.toString()
        val matchable = IntArray(chapterText.length + 1)
        var sourceCursor = 0
        while (sourceCursor < chapterText.length) {
            val point = chapterText.codePointAt(sourceCursor)
            val next = sourceCursor + Character.charCount(point)
            for (i in sourceCursor + 1..next) {
                matchable[i] = matchable[sourceCursor] + if (point.isReaderMatchableCodePoint()) 1 else 0
            }
            sourceCursor = next
        }

        val pairs = TtsDialogue.pairedQuotes(chapterText)
        val quotes = TtsDialogue.outerQuotes(pairs)
        val openers = pairs.mapTo(hashSetOf()) { it.first }
        val closers = pairs.mapTo(hashSetOf()) { it.last }
        val roles = TtsDialogue.ranges(chapterText, quotes)

        fun isClosingQuote(pos: Int, limit: Int): Boolean {
            val ch = chapterText[pos]
            if (ch != '"' && ch != '\'' && ch != '’') return false
            if (pos in openers) return false
            val next = if (pos + 1 < limit) chapterText[pos + 1] else null
            return next == null || !isEnglishWordChar(next)
        }

        fun trailingEnd(from: Int, limit: Int): Int {
            var end = from
            while (end < limit && end !in openers) {
                val ch = chapterText[end]
                val isTrailing = ch in "）】)]}！？!?。、,，─；;…‥.»›”" || end in closers || isClosingQuote(end, limit)
                if (!isTrailing) break
                end++
            }
            return end
        }

        val quoteCuts = quotes.flatMap { listOf(it.first, trailingEnd(it.last + 1, chapterText.length)) }
        val sentences = result.flatMapIndexed { index, sentence ->
            val start = sourceStarts[index]
            val end = start + sentence.text.length
            fun safe(cut: Int) = cut > start && cut < end && sentence.ruby.none { cut - start > it.start && cut - start < it.end }
            val cuts = quoteCuts.filterTo(sortedSetOf()) { safe(it) }
            sentence.text.forEachIndexed { local, c ->
                if (sentence.ruby.any { local >= it.start && local < it.end }) return@forEachIndexed
                val isSentenceEnd = when (c) {
                    '。', '！', '？', '!', '?' -> true
                    '.' -> isEnglishSentenceEndDot(sentence.text, local)
                    else -> false
                }
                if (isSentenceEnd) {
                    val cut = trailingEnd(start + local + 1, end)
                    if (safe(cut)) cuts += cut
                }
            }
            if (splitAtClausePunctuation) {
                val mandatory = listOf(start) + cuts + end
                mandatory.zipWithNext().forEach { (from, until) ->
                    var fragment = from
                    var cursor = from
                    fun count(a: Int, b: Int) = matchable[b] - matchable[a]
                    while (cursor < until) {
                        val next = clausePunctuationEnd(chapterText, cursor, until)
                        if (next > cursor) {
                            val cut = trailingEnd(next, until)
                            if (safe(cut) && count(fragment, next) >= 2 && count(cut, until) >= 2 &&
                                chapterText.substring(next, cut).none { it in "。！？!?" }
                            ) {
                                cuts += cut
                                fragment = cut
                            }
                            cursor = cut
                        } else {
                            cursor += Character.charCount(chapterText.codePointAt(cursor))
                        }
                    }
                }
            }
            splitPieces(sentence.copy(roles = TtsDialogue.slice(roles, start, end)), cuts.map { it - start })
        }
        return TtsChapterText(sentences, imageBefore)
    }

    private fun isEnglishSentenceEndDot(text: String, offset: Int): Boolean {
        val prev = text.getOrNull(offset - 1)
        val next = text.getOrNull(offset + 1)
        if (prev != null && next != null && prev.isDigit() && next.isDigit()) return false
        // Keep ellipsis runs atomic; evaluate boundary on the last dot of the run.
        if (next == '.') return false
        val before = text.substring((offset - 24).coerceAtLeast(0), offset)
        val after = text.substring(offset + 1, (offset + 33).coerceAtMost(text.length))
        if (prev == '.') {
            val afterTrailing = trailingAfterDotPattern.replaceFirst(after, "")
            return !ellipsisLowercaseFollowPattern.containsMatchIn(afterTrailing)
        }
        if (honorificTitlePattern.containsMatchIn(before) && honorificFollowPattern.containsMatchIn(after)) return false
        if (isDottedAbbreviationPeriod(text, offset)) {
            if (next != null && isEnglishLetter(next)) return false
            if (neverSentenceEndAbbrevPattern.containsMatchIn(before)) return false
            val afterQuoteOrSpace = trailingAfterDotPattern.replaceFirst(after, "")
            val followingStart = afterQuoteOrSpace.trimStart()
            if (followingStart.isEmpty()) return true
            if (afterQuoteOrSpace.length == followingStart.length) return false
            val starterCandidate = leadingQuoteOpenersPattern.replaceFirst(followingStart, "")
            if (starterCandidate.firstOrNull()?.let { it in 'A'..'Z' } != true) return false
            if (timeMeridiemAbbrevPattern.containsMatchIn(before)) {
                return !timeContinuationWordPattern.containsMatchIn(starterCandidate)
            }
            return !dottedAbbrevContinuationPattern.containsMatchIn(starterCandidate)
        }
        if (trailingSingleInitialPattern.containsMatchIn(before) && leadingUpperFollowPattern.containsMatchIn(after)) {
            if (leadingDottedInitialFollowPattern.containsMatchIn(after)) return false
            val followingWord = after.trimStart()
            if (!labelNounBeforeInitialPattern.containsMatchIn(before) && !sentenceStarterWordPattern.containsMatchIn(followingWord)) return false
        }
        return true
    }

    private fun isDottedAbbreviationPeriod(text: String, offset: Int): Boolean {
        val prev = text.getOrNull(offset - 1) ?: return false
        if (!isEnglishLetter(prev)) return false
        val next = text.getOrNull(offset + 1)
        if (next != null && isEnglishLetter(next)) return true
        return offset >= 3 && text[offset - 2] == '.' && isEnglishLetter(text[offset - 3])
    }

    private fun isEnglishLetter(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '\u00C0'..'\u02AF' || ch in '\u1E00'..'\u1EFF'

    private fun isEnglishWordChar(ch: Char): Boolean = ch.isDigit() || isEnglishLetter(ch)

    private fun clausePunctuationEnd(text: String, start: Int, limit: Int): Int {
        val mark = text[start]
        if (mark == ',' && start > 0 && start + 1 < limit && text[start - 1].isDigit() && text[start + 1].isDigit()) {
            return start
        }
        if (mark in "、,，─；;") return start + 1
        if (mark !in "…‥⋯—―.．") return start
        var end = start + 1
        while (end < limit && text[end] == mark) end++
        return if (mark in ".．" && end - start < 3) start else end
    }

    private fun splitPieces(sentence: TtsSentence, cuts: List<Int>): List<TtsSentence> {
        if (cuts.isEmpty()) return listOf(sentence)
        val spans = mutableListOf<IntRange>()
        var start = 0
        for (end in cuts + sentence.text.length) {
            if (sentence.text.substring(start, end).codePoints().anyMatch { it.isReaderMatchableCodePoint() }) {
                spans += start until end
                start = end
            } else if (end == sentence.text.length && spans.isNotEmpty()) {
                spans[spans.lastIndex] = spans.last().first until end
            }
        }
        var offset = sentence.start
        return spans.mapIndexed { index, span ->
            var spanStart = span.first
            var end = span.last + 1
            // Keep leading/trailing spaces out of English sentence pieces while preserving ruby/role coordinates.
            val pieceRubies = sentence.ruby.filter { it.start >= spanStart && it.end <= end }
            val firstRubyStart = pieceRubies.minOfOrNull { it.start } ?: end
            while (spanStart < firstRubyStart && spanStart < end && sentence.text[spanStart].isWhitespace()) {
                spanStart++
            }
            val lastRubyEnd = pieceRubies.maxOfOrNull { it.end } ?: spanStart
            while (end > lastRubyEnd && end > spanStart && sentence.text[end - 1].isWhitespace()) {
                end--
            }
            val value = sentence.text.substring(spanStart, end)
            val length = value.codePoints().filter { it.isReaderMatchableCodePoint() }.count().toInt()
            val ruby = sentence.ruby.filter {
                it.start >= spanStart && it.end <= end &&
                    (it.start < end || end == sentence.text.length)
            }.map { it.copy(start = it.start - spanStart, end = it.end - spanStart) }
            sentence.copy(
                start = offset,
                length = length,
                text = value,
                ruby = ruby,
                imageBefore = sentence.imageBefore && index == 0,
                roles = TtsDialogue.slice(sentence.roles, spanStart, end),
            ).also { offset += length }
        }
    }
}
