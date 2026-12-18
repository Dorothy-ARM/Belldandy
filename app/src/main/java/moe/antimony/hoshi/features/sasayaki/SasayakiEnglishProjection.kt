package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.isReaderMatchableCodePoint
import moe.antimony.hoshi.epub.visibleReaderText
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.util.Locale

internal object SasayakiEnglishProjection {
    private const val bookSamplePerPoint = 1_500
    private const val cueSampleLimit = 2_000
    private const val minEffectiveLettersForDetection = 16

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

    private val explicitCjkPrefixes = setOf("ja", "jpn", "zh", "zho", "chi", "ko", "kor")

    private val headingPattern = Regex(
        """\b(chapter|part|book|volume|section)\s+((?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)[\s-]+(?:one|two|three|four|five|six|seven|eight|nine)|[a-z0-9]+)\b(?!['’])""",
        RegexOption.IGNORE_CASE,
    )

    private val pronounGuardPrecedingWords = setOf(
        "a", "an", "the", "this", "that", "these", "those",
        "my", "his", "her", "their", "our", "your",
        "which", "what", "one", "some", "any", "every", "each", "only", "first", "last", "next",
    )

    private val headingKeywords = setOf("chapter", "part", "book", "volume", "section")

    private val spokenYearHundredAndPattern = Regex(
        """\b(eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen)\s+hundred\s+and\s+(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[\s-]+(?:one|two|three|four|five|six|seven|eight|nine))?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val spokenYearHundredPattern = Regex(
        """\b(eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen)\s+hundred\b""",
        RegexOption.IGNORE_CASE,
    )

    private val spokenYearOhPattern = Regex(
        """\b(eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\s+(?:oh|o)\s+(one|two|three|four|five|six|seven|eight|nine)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val spokenYearPairPattern = Regex(
        """\b(eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)[\s-]+(ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[\s-]+(?:one|two|three|four|five|six|seven|eight|nine))?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val spokenYearTwoThousandPattern = Regex(
        """\btwo\s+thousand(?:\s+and)?\s+(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[\s-]+(?:one|two|three|four|five|six|seven|eight|nine))?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val spokenYearTwoThousandExactPattern = Regex(
        """\btwo\s+thousand\b""",
        RegexOption.IGNORE_CASE,
    )

    private val romanToNumber = mapOf(
        "i" to 1, "ii" to 2, "iii" to 3, "iv" to 4, "v" to 5,
        "vi" to 6, "vii" to 7, "viii" to 8, "ix" to 9, "x" to 10,
        "xi" to 11, "xii" to 12, "xiii" to 13, "xiv" to 14, "xv" to 15,
        "xvi" to 16, "xvii" to 17, "xviii" to 18, "xix" to 19, "xx" to 20,
        "xxi" to 21, "xxii" to 22, "xxiii" to 23, "xxiv" to 24, "xxv" to 25,
        "xxvi" to 26, "xxvii" to 27, "xxviii" to 28, "xxix" to 29, "xxx" to 30,
        "xxxi" to 31, "xxxii" to 32, "xxxiii" to 33, "xxxiv" to 34, "xxxv" to 35,
        "xxxvi" to 36, "xxxvii" to 37, "xxxviii" to 38, "xxxix" to 39,
    )

    private val onesWords = mapOf(
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15,
        "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
        "first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5,
        "sixth" to 6, "seventh" to 7, "eighth" to 8, "ninth" to 9, "tenth" to 10,
    )

    private val tensWords = mapOf(
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
        "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
    )

    internal data class ProjectedChapter(
        val chapterIndex: Int,
        val text: IntArray,
        val wordStart: BooleanArray,
        val wordEnd: BooleanArray,
        val blockStart: BooleanArray,
    )

    internal data class ProjectedCue(
        val cue: SasayakiCue,
        val text: IntArray,
        val canonicalText: IntArray?,
        val hasHeadingKeyword: Boolean,
        val isLowConfidence: Boolean,
    ) {
        val isSearchable: Boolean
            get() = text.isNotEmpty() && !(isLowConfidence && text.size < 5)
    }

    internal data class CanonicalSlice(
        val text: IntArray,
        val origStart: IntArray,
        val origEnd: IntArray,
        val wordStart: BooleanArray,
        val wordEnd: BooleanArray,
    )

    /**
     * Checks whether the book and cues are English/Latin-dominant without constructing full-book
     * filtered text. Explicitly tagged CJK books immediately return false; books missing language
     * metadata are sampled across start, middle, and end chapters to prevent English title pages
     * or epigraphs in CJK books from misrouting into the English aligner.
     */
    fun shouldUseEnglishAlignment(book: EpubBook, cues: List<SasayakiCue>): Boolean {
        if (cues.isEmpty()) return false
        val language = book.language?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (isExplicitCjkLanguage(language)) return false

        val included = SasayakiSource.includedChapters(book)
        if (included.isEmpty()) return false

        val sampleChapterIndices = if (included.size <= 5) {
            included.indices.toList()
        } else {
            listOf(
                0,
                included.size / 4,
                included.size / 2,
                (included.size * 3) / 4,
                included.lastIndex,
            ).distinct()
        }
        var bookLatin = 0
        var bookNonLatin = 0
        for (idx in sampleChapterIndices) {
            val visible = included[idx].value.html.visibleReaderText()
            val sampleOffsets = if (visible.length > bookSamplePerPoint * 3) {
                listOf(
                    0,
                    visible.length / 2,
                    (visible.length - bookSamplePerPoint * 2).coerceAtLeast(visible.length / 2),
                ).distinct()
            } else {
                listOf(0)
            }
            val perOffsetLimit = if (sampleOffsets.size == 1) bookSamplePerPoint * 3 else bookSamplePerPoint
            for (startOffset in sampleOffsets) {
                var sampled = 0
                var i = startOffset
                if (i in 1 until visible.length && Character.isLowSurrogate(visible[i])) {
                    i += 1
                }
                while (i < visible.length && sampled < perOffsetLimit) {
                    val cp = visible.codePointAt(i)
                    i += Character.charCount(cp)
                    if (!cp.isReaderMatchableCodePoint()) continue
                    when {
                        isAsciiLatinLetter(cp) -> bookLatin += 1
                        isCjkOrHangulCodePoint(cp) -> bookNonLatin += 1
                    }
                    sampled += 1
                }
            }
        }
        val bookLetters = bookLatin + bookNonLatin
        if (bookLetters == 0 || bookLatin * 5 < bookLetters * 4) return false
        if (language.isEmpty() && bookLetters < minEffectiveLettersForDetection && bookNonLatin > 0) return false

        var cueLatin = 0
        var cueNonLatin = 0
        var cueSampled = 0
        val cueStep = maxOf(1, cues.size / 64)
        var cIdx = 0
        while (cIdx < cues.size && cueSampled < cueSampleLimit) {
            val cleaned = cleanCueRawText(cues[cIdx].text)
            var i = 0
            while (i < cleaned.length && cueSampled < cueSampleLimit) {
                val cp = cleaned.codePointAt(i)
                i += Character.charCount(cp)
                if (!cp.isReaderMatchableCodePoint()) continue
                when {
                    isAsciiLatinLetter(cp) -> cueLatin += 1
                    isCjkOrHangulCodePoint(cp) -> cueNonLatin += 1
                }
                cueSampled += 1
            }
            cIdx += cueStep
        }
        val cueLetters = cueLatin + cueNonLatin
        return cueLatin > 0 && cueLatin * 5 >= cueLetters * 4 &&
            (language.startsWith("en") || (bookLetters >= minEffectiveLettersForDetection && cueLetters >= minEffectiveLettersForDetection) ||
                (bookNonLatin == 0 && cueNonLatin == 0))
    }

    /**
     * Checks book-wide cue language across beginning, middle, and end of matched cues so
     * English quotes inside a Japanese book stay strictly on the original audio resolver path.
     */
    fun isLatinDominantMatchData(matchData: SasayakiMatchData): Boolean {
        val matches = matchData.matches
        if (matches.isEmpty()) return false
        var latin = 0
        var nonLatin = 0
        val step = maxOf(1, matches.size / 48)
        var i = 0
        var sampled = 0
        while (i < matches.size && sampled < 2_000) {
            val cleaned = cleanCueRawText(matches[i].text)
            var p = 0
            while (p < cleaned.length && sampled < 2_000) {
                val cp = cleaned.codePointAt(p)
                p += Character.charCount(cp)
                when {
                    isAsciiLatinLetter(cp) -> {
                        latin += 1
                        sampled += 1
                    }
                    isCjkOrHangulCodePoint(cp) -> {
                        nonLatin += 1
                        sampled += 1
                    }
                }
            }
            i += step
        }
        val total = latin + nonLatin
        return latin > 0 && latin * 5 >= total * 4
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

    fun projectChapters(
        book: EpubBook,
        checkCancellation: () -> Unit = {},
    ): List<ProjectedChapter> =
        SasayakiSource.includedChapters(book).map { (chapterIndex, rawChapter) ->
            checkCancellation()
            projectChapter(
                chapterIndex = chapterIndex,
                visibleText = extractVisibleChapterText(rawChapter),
            )
        }

    /** Iterative DOM traversal (stack-safe on deeply nested HTML) mirroring ReaderBookDocument.kt:112,130-139. */
    fun extractVisibleChapterText(chapter: EpubChapter): String {
        val doc = parseChapterDocument(chapter.html, chapter.mediaType)
        val root: Node = doc.selectFirst("body") ?: doc
        val out = StringBuilder(chapter.html.length.coerceAtMost(65_536))
        val stack = ArrayDeque<Any>()
        stack.addLast(root)
        val boundaryEndSentinel = Any()

        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (current === boundaryEndSentinel) {
                if (out.isNotEmpty() && out[out.lastIndex] != '\n') out.append('\n')
                continue
            }
            when (current) {
                is TextNode -> {
                    val rawText = current.wholeText
                    if (rawText.indexOf('\n') >= 0 || rawText.indexOf('\r') >= 0) {
                        for (c in rawText) {
                            out.append(if (c == '\n' || c == '\r') ' ' else c)
                        }
                    } else {
                        out.append(rawText)
                    }
                }
                is Element -> {
                    val tag = current.normalName()
                    if (tag in skippedTags) continue
                    val isBoundary = tag in boundaryTags
                    if (isBoundary) {
                        if (out.isNotEmpty() && out[out.lastIndex] != '\n') out.append('\n')
                        stack.addLast(boundaryEndSentinel)
                    }
                    val children = current.childNodes()
                    for (i in children.size - 1 downTo 0) {
                        stack.addLast(children[i])
                    }
                }
            }
        }
        return out.toString()
    }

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
        val blockStart = BooleanArray(count)

        var out = 0
        var sawBreak = true
        var sawBlockBreak = true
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
                if (out == 0 || sawBlockBreak) {
                    blockStart[out] = true
                }
                sawBreak = false
                sawBlockBreak = false
                out += 1
            } else {
                if (cp == '\n'.code) {
                    sawBlockBreak = true
                    sawBreak = true
                } else if (!isIntraWordConnector(cp)) {
                    sawBreak = true
                }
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
            blockStart = blockStart,
        )
    }

    fun normalizeSubtitleCueText(raw: String): String {
        val cleaned = cleanCueRawText(raw)
        return buildString(cleaned.length) {
            var i = 0
            while (i < cleaned.length) {
                val cp = cleaned.codePointAt(i)
                i += Character.charCount(cp)
                if (cp.isReaderMatchableCodePoint()) {
                    appendCodePoint(Character.toLowerCase(cp))
                }
            }
        }
    }

    fun projectCue(cue: SasayakiCue): ProjectedCue {
        val raw = cue.text
        val cleaned = cleanCueRawText(raw)
        val trimmedVisible = cleaned.trimStart()
        val text = toLowerMatchableCodePoints(cleaned)
        val (canonicalString, hasHeading) = canonicalizeSpokenNumbersAndHeadingsWithFlag(cleaned)
        val canonicalInts = if (canonicalString != null) {
            val ints = toLowerMatchableCodePoints(canonicalString)
            if (!ints.contentEquals(text) && ints.isNotEmpty()) ints else null
        } else {
            null
        }
        val isLowConfidence = raw.startsWith("＊") || raw.startsWith("*") ||
            trimmedVisible.startsWith("＊") || trimmedVisible.startsWith("*")
        return ProjectedCue(
            cue = cue,
            text = text,
            canonicalText = canonicalInts,
            hasHeadingKeyword = hasHeading,
            isLowConfidence = isLowConfidence,
        )
    }

    /**
     * Canonicalizes high-confidence spoken English forms to digits purely for secondary matching:
     * - Context-scoped headings (`Chapter III` / `Chapter Three` / `Part II` / `Part Two` -> `chapter3` / `part2`),
     *   never touching standalone pronoun `I` or phrases like `the part I liked`.
     * - Spoken 4-digit years (`nineteen hundred` -> `1900`, `eighteen forty nine` -> `1849`, `nineteen oh five` -> `1905`,
     *   `two thousand and one` -> `2001`).
     * Returns null when no canonical transformation applies.
     */
    fun canonicalizeSpokenNumbersAndHeadings(text: String): String? =
        canonicalizeSpokenNumbersAndHeadingsWithFlag(text).first

    private fun canonicalizeSpokenNumbersAndHeadingsWithFlag(text: String): Pair<String?, Boolean> {
        var result = text
        var changed = false
        var hasHeading = false

        val headingReplaced = headingPattern.replace(result) { match ->
            val keyword = match.groupValues[1]
            val numToken = match.groupValues[2]
            if (numToken.equals("i", ignoreCase = true) && isPrecededByDeterminer(result, match.range.first)) {
                return@replace match.value
            }
            val parsed = parseHeadingNumber(numToken)
            if (parsed != null) {
                hasHeading = true
                val replacement = "$keyword $parsed"
                if (!replacement.equals(match.value, ignoreCase = true)) {
                    changed = true
                }
                replacement
            } else {
                match.value
            }
        }
        result = headingReplaced

        val hundredAndReplaced = spokenYearHundredAndPattern.replace(result) { match ->
            val century = onesWords[match.groupValues[1].lowercase(Locale.ROOT)]
            val tail = parseOneToNinetyNine(match.groupValues[2])
            if (century != null && tail != null) {
                changed = true
                "${century * 100 + tail}"
            } else {
                match.value
            }
        }
        result = hundredAndReplaced

        val hundredReplaced = spokenYearHundredPattern.replace(result) { match ->
            val century = onesWords[match.groupValues[1].lowercase(Locale.ROOT)]
            if (century != null) {
                changed = true
                "${century * 100}"
            } else {
                match.value
            }
        }
        result = hundredReplaced

        val ohReplaced = spokenYearOhPattern.replace(result) { match ->
            val century = parseOneToTwenty(match.groupValues[1])
            val unit = onesWords[match.groupValues[2].lowercase(Locale.ROOT)]
            if (century != null && unit != null && unit in 1..9) {
                changed = true
                "${century * 100 + unit}"
            } else {
                match.value
            }
        }
        result = ohReplaced

        val pairReplaced = spokenYearPairPattern.replace(result) { match ->
            val century = parseOneToTwenty(match.groupValues[1])
            val tail = parseTenToNinetyNine(match.groupValues[2])
            if (century != null && tail != null) {
                changed = true
                "${century * 100 + tail}"
            } else {
                match.value
            }
        }
        result = pairReplaced

        val twoThousandReplaced = spokenYearTwoThousandPattern.replace(result) { match ->
            val tail = parseOneToNinetyNine(match.groupValues[1])
            if (tail != null) {
                changed = true
                "${2000 + tail}"
            } else {
                match.value
            }
        }
        result = twoThousandReplaced

        val twoThousandExactReplaced = spokenYearTwoThousandExactPattern.replace(result) {
            changed = true
            "2000"
        }
        result = twoThousandExactReplaced

        return (if (changed) result else null) to hasHeading
    }

    private fun isPrecededByDeterminer(text: String, matchStart: Int): Boolean {
        var end = matchStart - 1
        while (end >= 0 && text[end].isWhitespace()) end -= 1
        if (end < 0 || !text[end].isLetter()) return false
        var start = end
        while (start > 0 && text[start - 1].isLetter()) start -= 1
        val prevWord = text.substring(start, end + 1).lowercase(Locale.ROOT)
        return prevWord in pronounGuardPrecedingWords
    }

    /**
     * Parses heading keywords + Roman/word/digit numbers directly from projected book coordinates,
     * preserving exact per-character original DOM start/end coordinates so `CHAPTER FOURTEEN` or
     * `Chapter 3` matches `Chapter XIV` / `Chapter III` with exact DOM highlights.
     */
    fun canonicalizeProjectedHeadingSlice(
        source: IntArray,
        wordStart: BooleanArray,
        wordEnd: BooleanArray,
        blockStart: BooleanArray,
        lb: Int,
        ub: Int,
    ): CanonicalSlice? {
        val len = ub - lb
        if (len <= 0) return null
        val words = ArrayList<Pair<Int, Int>>()
        var p = lb
        while (p < ub) {
            if (!wordStart[p]) {
                p += 1
                continue
            }
            var e = p
            while (e < ub && !wordEnd[e]) e += 1
            if (e < ub) {
                words += p to (e + 1)
                p = e + 1
            } else {
                break
            }
        }
        if (words.size < 2) return null

        val outChars = ArrayList<Int>(len)
        val outOrigStart = ArrayList<Int>(len)
        val outOrigEnd = ArrayList<Int>(len)
        val outWs = ArrayList<Boolean>(len)
        val outWe = ArrayList<Boolean>(len)
        var changed = false
        var wi = 0
        while (wi < words.size) {
            val (ws, we) = words[wi]
            val wordStr = String(source, ws, we - ws)
            if (wordStr in headingKeywords && wi + 1 < words.size) {
                val (ns1, ne1) = words[wi + 1]
                if (!blockStart[ns1]) {
                    val next1 = String(source, ns1, ne1 - ns1)
                    val skipPronounI = next1 == "i" && wi > 0 && !blockStart[ws] &&
                        String(source, words[wi - 1].first, words[wi - 1].second - words[wi - 1].first) in pronounGuardPrecedingWords
                    var num = if (skipPronounI) null else parseHeadingNumber(next1)
                    var consumed = 1
                    var numEnd = ne1
                    if (wi + 2 < words.size && next1 in tensWords) {
                        val (ns2, ne2) = words[wi + 2]
                        if (!blockStart[ns2]) {
                            val next2 = String(source, ns2, ne2 - ns2)
                            val combined = parseHeadingNumber("$next1 $next2")
                            if (combined != null) {
                                num = combined
                                consumed = 2
                                numEnd = ne2
                            }
                        }
                    }
                    if (num != null) {
                        for (k in ws until we) {
                            outChars += source[k]
                            outOrigStart += k
                            outOrigEnd += k + 1
                            outWs += (k == ws)
                            outWe += (k == we - 1)
                        }
                        val digits = num.toString()
                        if (digits != String(source, ns1, numEnd - ns1)) changed = true
                        for (dIdx in digits.indices) {
                            outChars += digits[dIdx].code
                            outOrigStart += ns1
                            outOrigEnd += numEnd
                            outWs += (dIdx == 0)
                            outWe += (dIdx == digits.lastIndex)
                        }
                        wi += 1 + consumed
                        continue
                    }
                }
            }
            for (k in ws until we) {
                outChars += source[k]
                outOrigStart += k
                outOrigEnd += k + 1
                outWs += (k == ws)
                outWe += (k == we - 1)
            }
            wi += 1
        }
        if (!changed) return null
        return CanonicalSlice(
            text = IntArray(outChars.size) { outChars[it] },
            origStart = IntArray(outOrigStart.size) { outOrigStart[it] },
            origEnd = IntArray(outOrigEnd.size) { outOrigEnd[it] },
            wordStart = BooleanArray(outWs.size) { outWs[it] },
            wordEnd = BooleanArray(outWe.size) { outWe[it] },
        )
    }

    private fun parseHeadingNumber(raw: String): Int? {
        val cleaned = raw.trim().lowercase(Locale.ROOT)
        cleaned.toIntOrNull()?.takeIf { it in 1..99 }?.let { return it }
        romanToNumber[cleaned]?.let { return it }
        return parseOneToNinetyNine(cleaned)
    }

    private fun parseOneToTwenty(raw: String): Int? {
        val lower = raw.trim().lowercase(Locale.ROOT)
        return if (lower == "twenty") 20 else onesWords[lower]
    }

    private fun parseTenToNinetyNine(raw: String): Int? {
        val parts = raw.trim().lowercase(Locale.ROOT).split(Regex("[\\s-]+")).filter { it.isNotEmpty() }
        return when (parts.size) {
            1 -> onesWords[parts[0]]?.takeIf { it >= 10 } ?: tensWords[parts[0]]
            2 -> {
                val tens = tensWords[parts[0]] ?: return null
                val ones = onesWords[parts[1]]?.takeIf { it in 1..9 } ?: return null
                tens + ones
            }
            else -> null
        }
    }

    private fun parseOneToNinetyNine(raw: String): Int? {
        val parts = raw.trim().lowercase(Locale.ROOT).split(Regex("[\\s-]+")).filter { it.isNotEmpty() }
        return when (parts.size) {
            1 -> onesWords[parts[0]] ?: tensWords[parts[0]]
            2 -> {
                val tens = tensWords[parts[0]] ?: return null
                val ones = onesWords[parts[1]]?.takeIf { it in 1..9 } ?: return null
                tens + ones
            }
            else -> null
        }
    }

    private fun cleanCueRawText(raw: String): String {
        val stripped = if (raw.indexOf('<') >= 0) cueTagRegex.replace(raw, " ") else raw
        return if (stripped.indexOf('&') >= 0) Parser.unescapeEntities(stripped, false) else stripped
    }

    private fun toLowerMatchableCodePoints(text: String): IntArray {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp.isReaderMatchableCodePoint()) count += 1
        }
        val out = IntArray(count)
        var pos = 0
        i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp.isReaderMatchableCodePoint()) {
                out[pos++] = Character.toLowerCase(cp)
            }
        }
        return out
    }

    private fun isIntraWordConnector(cp: Int): Boolean =
        when (cp) {
            '\''.code, 0x2019, 0x02BC, '`'.code -> true
            else -> Character.isLetter(cp) || Character.getType(cp) == Character.NON_SPACING_MARK.toInt()
        }

    private fun isExplicitCjkLanguage(language: String): Boolean {
        if (language.isEmpty()) return false
        val primary = language.substringBefore('-').substringBefore('_')
        return primary in explicitCjkPrefixes
    }

    private fun isAsciiLatinLetter(cp: Int): Boolean =
        cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code

    private fun isCjkOrHangulCodePoint(cp: Int): Boolean =
        cp in 0x3040..0x30FF || // Hiragana & Katakana
            cp in 0x31F0..0x31FF || // Katakana Phonetic Extensions
            cp in 0xFF66..0xFF9F || // Halfwidth Katakana
            cp in 0x3400..0x4DBF || // CJK Extension A
            cp in 0x4E00..0x9FFF || // CJK Unified Ideographs
            cp in 0xF900..0xFAFF || // CJK Compatibility Ideographs
            cp in 0x20000..0x323AF || // CJK Extensions B-H
            cp in 0xAC00..0xD7AF || // Hangul Syllables
            cp in 0x1100..0x11FF || // Hangul Jamo
            cp in 0x3130..0x318F // Hangul Compatibility Jamo
}
