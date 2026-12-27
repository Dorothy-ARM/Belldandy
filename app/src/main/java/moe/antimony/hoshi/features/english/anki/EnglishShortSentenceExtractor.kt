package moe.antimony.hoshi.features.anki

import java.util.Locale

/**
 * Pure offline, deterministic English short-sentence extractor for `Lapis-EN`'s `ShortSentence` field.
 *
 * Extracts a single contiguous, grammatically self-contained clause around the exact tapped word
 * occurrence when the source sentence is long (>= 22 words), preserving `<b>...</b>` highlighting
 * and falling back to an empty string (`""`) whenever the sentence is already short or cannot be
 * reduced reliably without distorting meaning.
 */
internal object EnglishShortSentenceExtractor {
    private const val MIN_TRIGGER_WORDS = 22
    private const val MIN_SHORT_WORDS = 6
    private const val MIN_WORDS_REMOVED = 6
    private const val MAX_LEFT_STARTS_PER_SCOPE = 16
    private const val MAX_RIGHT_BOUNDARIES_PER_SCOPE = 24

    private val wordRegex = Regex("""[\p{L}\p{N}][\p{L}\p{N}\p{M}]*(?:['’\-][\p{L}\p{N}][\p{L}\p{N}\p{M}]*)*""")
    private val dashDelimiterRegex = Regex("""\s*(?:—|–|--)\s*""")

    private data class WordToken(
        val text: String,
        val lower: String,
        val start: Int,
        val end: Int,
    )

    private data class QuotePair(
        val open: Int,
        val close: Int,
    )

    private data class Candidate(
        val start: Int,
        val end: Int,
        val scopeStart: Int,
        val baseScore: Int,
        val isQuoteInterior: Boolean = false,
    )

    fun extractHtml(
        sentence: String,
        matched: String,
        sentenceOffset: Int?,
    ): String {
        if (sentence.isBlank() || matched.isBlank()) return ""
        val matchStart = resolveStrictMatchStart(sentence, matched, sentenceOffset) ?: return ""
        return extractHtmlFromRange(sentence, matchStart, matchStart + matched.length)
    }

    internal fun extractHtmlFromRange(
        sentence: String,
        matchStart: Int,
        matchEnd: Int,
    ): String {
        if (sentence.isBlank() || matchStart < 0 || matchEnd <= matchStart || matchEnd > sentence.length) {
            return ""
        }
        val tokens = tokenize(sentence)
        val totalWords = tokens.size
        if (totalWords < MIN_TRIGGER_WORDS) return ""
        // A redirect can match a unique substring of an unrelated word in the original sentence.
        if (tokens.any { (it.start < matchStart && matchStart < it.end) ||
                (it.start < matchEnd && matchEnd < it.end) }) return ""
        val maxWords = maxWordsFor(totalWords)

        val quotePairs = findQuotePairs(sentence)
        val candidates = ArrayList<Candidate>()

        // Scope 1: Full sentence.
        collectScopeCandidates(
            sentence = sentence,
            allTokens = tokens,
            scopeStart = 0,
            scopeEnd = sentence.length,
            matchStart = matchStart,
            matchEnd = matchEnd,
            baseBoost = 0,
            isQuoteScope = false,
            out = candidates,
        )

        // Scope 2: Any matched quote interior strictly enclosing the target occurrence,
        // excluding both halves of interrupted dialogue quotes (e.g. `“I knew...,” she said, “was hidden.”`).
        val interruptedQuoteIndices = findInterruptedQuoteIndices(sentence, quotePairs)
        for ((pairIdx, pair) in quotePairs.withIndex()) {
            if (pairIdx in interruptedQuoteIndices) continue
            if (pair.open < matchStart && matchEnd <= pair.close) {
                val inner = trimQuoteInterior(sentence, pair.open + 1, pair.close)
                if (inner.first < inner.second && inner.first <= matchStart && matchEnd <= inner.second) {
                    if (isResumedInterruptedQuote(sentence, pair.open, inner.first, inner.second)) continue
                    candidates += Candidate(
                        start = inner.first,
                        end = inner.second,
                        scopeStart = inner.first,
                        baseScore = 42,
                        isQuoteInterior = true,
                    )
                    collectScopeCandidates(
                        sentence = sentence,
                        allTokens = tokens,
                        scopeStart = inner.first,
                        scopeEnd = inner.second,
                        matchStart = matchStart,
                        matchEnd = matchEnd,
                        baseBoost = 6,
                        isQuoteScope = true,
                        out = candidates,
                    )
                }
            }
        }

        var best: Candidate? = null
        var bestScore = Int.MIN_VALUE
        for (candidate in candidates) {
            val trimmed = trimCandidateBounds(sentence, candidate.start, candidate.end)
            if (trimmed.first >= trimmed.second) continue
            if (trimmed.first > matchStart || trimmed.second < matchEnd) continue
            if (trimmed.first == 0 && trimmed.second == sentence.length) continue

            // Fast pre-check word count against pre-tokenized sentence before allocating substrings.
            val sliceTokens = sliceTokensInRange(tokens, trimmed.first, trimmed.second)
            val wordCount = sliceTokens.size
            if (wordCount < MIN_SHORT_WORDS || wordCount > maxWords) continue
            if (totalWords - wordCount < MIN_WORDS_REMOVED) continue
            if (wordCount * 4 > totalWords * 3) continue

            val slice = sentence.substring(trimmed.first, trimmed.second)
            val score = scoreCandidate(
                sentence = sentence,
                slice = slice,
                sliceStart = trimmed.first,
                sliceEnd = trimmed.second,
                scopeStart = candidate.scopeStart,
                matchStart = matchStart,
                matchEnd = matchEnd,
                sliceTokens = sliceTokens,
                baseScore = candidate.baseScore,
                isQuoteInterior = candidate.isQuoteInterior,
            ) ?: continue
            if (score > bestScore) {
                bestScore = score
                best = candidate.copy(start = trimmed.first, end = trimmed.second)
            }
        }

        val winner = best ?: return ""
        return formatHtml(
            sentence = sentence,
            sliceStart = winner.start,
            sliceEnd = winner.end,
            matchStart = matchStart,
            matchEnd = matchEnd,
            allowCapitalize = winner.start > winner.scopeStart || winner.isQuoteInterior,
        )
    }

    private fun findInterruptedQuoteIndices(
        sentence: String,
        quotePairs: List<QuotePair>,
    ): Set<Int> {
        if (quotePairs.size < 2) return emptySet()
        val interrupted = HashSet<Int>()
        for (i in quotePairs.indices) {
            val first = quotePairs[i]
            // Check if quote ends with a comma right before closing quote (e.g. `“I knew that...,”`).
            var k = first.close - 1
            while (k > first.open && sentence[k].isWhitespace()) k--
            if (k <= first.open || sentence[k] != ',') continue
            // If any subsequent non-overlapping quote in the same sentence resumes with a lowercase letter,
            // both halves belong to one interrupted utterance and neither should be extracted alone.
            for (j in (i + 1) until quotePairs.size) {
                val next = quotePairs[j]
                if (next.open <= first.close) continue
                val inner = trimQuoteInterior(sentence, next.open + 1, next.close)
                if (inner.first < inner.second && isResumedInterruptedQuote(sentence, next.open, inner.first, inner.second)) {
                    interrupted += i
                    interrupted += j
                }
            }
        }
        return interrupted
    }

    private fun isResumedInterruptedQuote(
        sentence: String,
        quoteOpen: Int,
        innerStart: Int,
        innerEnd: Int,
    ): Boolean {
        val hasLeadingText = (0 until quoteOpen).any { !sentence[it].isWhitespace() }
        if (!hasLeadingText) return false
        var i = innerStart
        while (i < innerEnd && !sentence[i].isLetter()) i++
        return i < innerEnd && sentence[i].isLowerCase()
    }

    private fun resolveStrictMatchStart(
        sentence: String,
        matched: String,
        sentenceOffset: Int?,
    ): Int? {
        if (sentenceOffset != null) {
            return if (
                sentenceOffset >= 0 &&
                sentenceOffset + matched.length <= sentence.length &&
                sentence.regionMatches(sentenceOffset, matched, 0, matched.length)
            ) {
                sentenceOffset
            } else {
                null
            }
        }
        val first = sentence.indexOf(matched)
        if (first < 0) return null
        // Without an explicit offset, refuse ambiguous duplicate matches instead of guessing.
        if (sentence.indexOf(matched, first + 1) >= 0) return null
        return first
    }

    private fun maxWordsFor(totalWords: Int): Int = when {
        totalWords < 30 -> 16
        totalWords < 35 -> 18
        else -> 22
    }

    private fun collectScopeCandidates(
        sentence: String,
        allTokens: List<WordToken>,
        scopeStart: Int,
        scopeEnd: Int,
        matchStart: Int,
        matchEnd: Int,
        baseBoost: Int,
        isQuoteScope: Boolean,
        out: MutableList<Candidate>,
    ) {
        val scopeText = sentence.substring(scopeStart, scopeEnd)
        val depthAt = computeNestingDepths(scopeText)
        val scopeTokens = sliceTokensInRange(allTokens, scopeStart, scopeEnd)
        val scopeStartsConditional = startsWithConditionalScope(scopeTokens)

        // Track left-start candidates (start index -> base score) to allow combined left + right trimming.
        val leftStarts = LinkedHashMap<Int, Int>()
        leftStarts[scopeStart] = baseBoost

        fun recordLeft(pos: Int, score: Int) {
            if (pos <= scopeStart || pos > matchStart) return
            val trimmedStart = skipLeadingSpaces(sentence, pos, scopeEnd)
            if (trimmedStart > matchStart) return
            val existing = leftStarts[trimmedStart]
            if (existing == null || score > existing) {
                leftStarts[trimmedStart] = score
            }
        }

        val rightSemicolons = ArrayList<Int>()
        // 1. Semicolons and colons at top level of scope.
        for (i in scopeText.indices) {
            if (depthAt[i] != 0) continue
            val ch = scopeText[i]
            val absIdx = scopeStart + i
            if (ch == ';') {
                if (absIdx < matchStart && !scopeStartsConditional) {
                    recordLeft(absIdx + 1, 34 + baseBoost)
                    out += Candidate(absIdx + 1, scopeEnd, scopeStart, 34 + baseBoost, isQuoteScope)
                } else if (absIdx >= matchEnd) {
                    rightSemicolons += absIdx
                    out += Candidate(scopeStart, absIdx, scopeStart, 34 + baseBoost, isQuoteScope)
                }
            } else if (ch == ':') {
                // Skip time/ratio colons (10:30, 3:1) and URL schemes (https://).
                val prevCh = sentence.getOrNull(absIdx - 1)
                val nextCh = sentence.getOrNull(absIdx + 1)
                if (prevCh?.isDigit() == true && nextCh?.isDigit() == true) continue
                if (nextCh == '/' && sentence.getOrNull(absIdx + 2) == '/') continue
                val afterColon = skipLeadingSpaces(sentence, absIdx + 1, scopeEnd)
                if (absIdx < matchStart && afterColon <= matchStart && !scopeStartsConditional) {
                    val rightTokens = sliceTokensInRange(allTokens, afterColon, scopeEnd)
                    if (hasFinitePredicate(rightTokens)) {
                        recordLeft(afterColon, 28 + baseBoost)
                        out += Candidate(afterColon, scopeEnd, scopeStart, 28 + baseBoost, isQuoteScope)
                    }
                } else if (absIdx >= matchEnd) {
                    val leftTokens = sliceTokensInRange(allTokens, scopeStart, absIdx)
                    if (hasFinitePredicate(leftTokens) && leftTokens.size >= MIN_SHORT_WORDS) {
                        out += Candidate(scopeStart, absIdx, scopeStart, 26 + baseBoost, isQuoteScope)
                    }
                }
            }
        }

        // 2. Em-dash / en-dash / double-hyphen boundaries at top level of scope.
        val dashMatches = dashDelimiterRegex.findAll(scopeText)
            .filter { m ->
                val dashCharIdx = (m.range.first..m.range.last).firstOrNull {
                    scopeText[it] == '—' || scopeText[it] == '–' || scopeText[it] == '-'
                } ?: m.range.first
                if (depthAt[dashCharIdx] != 0) return@filter false
                val absStart = scopeStart + m.range.first
                val absEnd = scopeStart + m.range.last + 1
                val prevCh = sentence.getOrNull(absStart - 1)
                val nextCh = sentence.getOrNull(absEnd)
                // Skip numeric ranges (10–20, 1914–1918) and unspaced compound en-dashes (New York–London).
                if (prevCh?.isDigit() == true && nextCh?.isDigit() == true) return@filter false
                if (m.value == "–" && prevCh?.isLetterOrDigit() == true && nextCh?.isLetterOrDigit() == true) {
                    return@filter false
                }
                true
            }
            .toList()
        val rightDashStarts = ArrayList<Int>()
        for (m in dashMatches) {
            val absStart = scopeStart + m.range.first
            val absEnd = scopeStart + m.range.last + 1
            if (absEnd <= matchStart && !scopeStartsConditional) {
                recordLeft(absEnd, 26 + baseBoost)
                out += Candidate(absEnd, scopeEnd, scopeStart, 26 + baseBoost, isQuoteScope)
            } else if (absStart >= matchEnd) {
                rightDashStarts += absStart
                out += Candidate(scopeStart, absStart, scopeStart, 26 + baseBoost, isQuoteScope)
            }
        }

        // 3. Comma-based leading subordinate/adverbial/participial & coordinate splits.
        val hasSafeLeadingOpener = !scopeStartsConditional && startsWithSafeLeadingOpener(scopeTokens)
        val commaPositions = ArrayList<Int>()
        for (i in scopeText.indices) {
            if (depthAt[i] == 0 && scopeText[i] == ',') {
                commaPositions += scopeStart + i
            }
        }

        val leftCommas = commaPositions.filter { it < matchStart }.takeLast(MAX_LEFT_STARTS_PER_SCOPE)
        for (commaAbs in leftCommas) {
            val afterComma = skipLeadingSpaces(sentence, commaAbs + 1, scopeEnd)
            if (afterComma >= scopeEnd) continue
            val rightText = sentence.substring(afterComma, scopeEnd)
            val rightTokens = sliceTokensInRange(allTokens, afterComma, scopeEnd)
            if (rightTokens.isEmpty()) continue

            // 3a. Coordinate conjunction after comma: ", and / , but / , yet / , so <independent clause>"
            val firstRight = rightTokens.first()
            if (!scopeStartsConditional && firstRight.lower in COORDINATE_CONJUNCTIONS) {
                val afterConj = skipLeadingSpaces(sentence, afterComma + firstRight.end, scopeEnd)
                if (afterConj <= matchStart) {
                    val strippedLeft = sentence.substring(scopeStart, commaAbs)
                    val clauseTokens = sliceTokensInRange(allTokens, afterConj, scopeEnd)
                    if (!hasUnclosedCorrelativePrefix(strippedLeft, firstRight.lower) &&
                        startsWithExplicitSubject(clauseTokens) &&
                        hasFinitePredicate(clauseTokens)
                    ) {
                        recordLeft(afterConj, 22 + baseBoost)
                        out += Candidate(afterConj, scopeEnd, scopeStart, 22 + baseBoost, isQuoteScope)
                    }
                }
            }
            // 3b. Leading subordinate / adverbial / participial clause strip.
            if (hasSafeLeadingOpener && afterComma <= matchStart) {
                val strippedLeft = sentence.substring(scopeStart, commaAbs)
                val strippedTokens = sliceTokensInRange(allTokens, scopeStart, commaAbs)
                val prepositionalAlreadyHasMainClause =
                    startsWithSimplePreposition(scopeTokens) && hasMainClausePredicate(strippedLeft, strippedTokens)
                if (!prepositionalAlreadyHasMainClause &&
                    !hasUnclosedCorrelativePrefix(strippedLeft, null) &&
                    startsWithExplicitSubject(rightTokens) &&
                    hasMainClausePredicate(rightText, rightTokens)
                ) {
                    recordLeft(afterComma, 26 + baseBoost)
                    out += Candidate(afterComma, scopeEnd, scopeStart, 26 + baseBoost, isQuoteScope)
                }
            }
        }

        // Bound left-starts and right-boundaries near [matchStart, matchEnd] to keep candidate work strictly O(1).
        val boundedLeftStarts = leftStarts.entries
            .sortedByDescending { it.key }
            .take(MAX_LEFT_STARTS_PER_SCOPE)
        val boundedRightSemicolons = rightSemicolons.take(MAX_RIGHT_BOUNDARIES_PER_SCOPE)
        val boundedRightDashes = rightDashStarts.take(MAX_RIGHT_BOUNDARIES_PER_SCOPE)
        val boundedRightCommas = commaPositions.filter { it >= matchEnd }.take(MAX_RIGHT_BOUNDARIES_PER_SCOPE)

        // 4. Right-side trims (from both scopeStart and bounded valid leftStarts for combined trimming).
        for ((lStart, lScore) in boundedLeftStarts) {
            val isCombined = lStart > scopeStart
            val combinePenalty = if (isCombined) -2 else 0

            // 4a. Trailing semicolon/dash right-trims paired with a left trim.
            if (isCombined) {
                for (absIdx in boundedRightSemicolons) {
                    if (absIdx > lStart) {
                        out += Candidate(lStart, absIdx, scopeStart, minOf(lScore, 34 + baseBoost) + combinePenalty, isQuoteScope)
                    }
                }
                for (absStart in boundedRightDashes) {
                    if (absStart > lStart) {
                        out += Candidate(lStart, absStart, scopeStart, minOf(lScore, 26 + baseBoost) + combinePenalty, isQuoteScope)
                    }
                }
            }

            // 4b. Trailing detachable clauses after commas.
            for (commaAbs in boundedRightCommas) {
                if (commaAbs <= lStart) continue
                val afterComma = skipLeadingSpaces(sentence, commaAbs + 1, scopeEnd)
                if (afterComma >= scopeEnd) continue
                val leftTokens = sliceTokensInRange(allTokens, lStart, commaAbs)
                if (leftTokens.size < MIN_SHORT_WORDS) continue
                val leftSlice = sentence.substring(lStart, commaAbs)
                if (!hasMainClausePredicate(leftSlice, leftTokens)) continue
                // Never slice mid-list after a colon when the post-colon segment has no main predicate of its own.
                val lastColon = leftSlice.lastIndexOf(':')
                if (lastColon >= 0) {
                    val afterColonSlice = leftSlice.substring(lastColon + 1)
                    val afterColonTokens = sliceTokensInRange(allTokens, lStart + lastColon + 1, commaAbs)
                    if (!hasMainClausePredicate(afterColonSlice, afterColonTokens)) continue
                }

                val rightTokens = sliceTokensInRange(allTokens, afterComma, scopeEnd)
                if (rightTokens.size < 3) continue

                val tailScore = classifyDetachableTail(leftSlice, leftTokens, rightTokens) ?: continue
                val effectiveScore = if (isCombined) {
                    ((lScore + tailScore + baseBoost) / 2) + combinePenalty
                } else {
                    tailScore + baseBoost
                }
                out += Candidate(lStart, commaAbs, scopeStart, effectiveScore, isQuoteScope)
            }
        }
    }

    private fun classifyDetachableTail(
        leftSlice: String,
        leftTokens: List<WordToken>,
        rightTokens: List<WordToken>,
    ): Int? {
        val first = rightTokens[0].lower
        val second = rightTokens.getOrNull(1)?.lower

        // Trailing dialogue attribution: ", said Hermione, looking..."
        if (first in DIALOGUE_TAIL_VERBS && rightTokens.size >= 2) {
            return 24
        }

        // Non-restrictive relative clauses: ", which / , who / , whom / , whose / , where ..."
        if (first in NON_RESTRICTIVE_RELATIVES && hasFinitePredicate(rightTokens)) {
            return 22
        }

        // Trailing subordinate clauses: ", although / , while / , because / , since / ..."
        val isTwoWordSub = (first == "even" && second == "though") || (first == "so" && second == "that")
        if (isTwoWordSub || first in TRAILING_SUBORDINATORS) {
            val isNegationSensitive = first in NEGATION_SENSITIVE_TAIL_SUBORDINATORS ||
                (first == "so" && second == "that")
            if (isNegationSensitive && containsNegation(leftTokens)) return null
            if (!hasFinitePredicate(rightTokens)) return null
            return 20
        }

        // Trailing coordinate clauses: ", and / , but / , yet / , so <clause>"
        if (first in COORDINATE_CONJUNCTIONS) {
            val tailAfterConj = rightTokens.drop(1)
            if (tailAfterConj.size < 4) return null
            if (!hasFinitePredicate(tailAfterConj)) return null
            if (hasUnclosedCorrelativePrefix(leftSlice, first)) return null
            if (first == "and" && !startsWithExplicitSubject(tailAfterConj) && ',' in leftSlice) {
                return null
            }
            return 20
        }

        // Trailing participial modifier: ", glancing nervously at the door..."
        if (isParticipialModifierOpener(rightTokens[0]) && rightTokens.size >= 4) {
            return 18
        }

        return null
    }

    private fun scoreCandidate(
        sentence: String,
        slice: String,
        sliceStart: Int,
        sliceEnd: Int,
        scopeStart: Int,
        matchStart: Int,
        matchEnd: Int,
        sliceTokens: List<WordToken>,
        baseScore: Int,
        isQuoteInterior: Boolean,
    ): Int? {
        val wordCount = sliceTokens.size
        if (!hasBalancedDelimiters(slice)) return null

        val firstToken = sliceTokens.firstOrNull() ?: return null
        val lastToken = sliceTokens.lastOrNull() ?: return null

        // Forbid dangling starts.
        if (firstToken.lower in ALWAYS_FORBIDDEN_STARTS) return null
        if (sliceStart > scopeStart && firstToken.lower in TRIMMED_FORBIDDEN_STARTS) return null
        if (isQuoteInterior && firstToken.lower in QUOTE_INTERIOR_FORBIDDEN_STARTS && !endsWithQuestionMark(slice)) {
            return null
        }

        // Forbid dangling ends (articles, prepositions, auxiliaries, intro verbs).
        if (lastToken.lower in FORBIDDEN_ENDS) return null

        // Ensure complete main-clause predicate verb exists (not only a verb inside a relative clause).
        if (!hasMainClausePredicate(slice, sliceTokens)) return null

        // Never leave a standalone leading subordinate clause whose main clause was cut off.
        if (isBareLeadingSubordinateClause(slice, sliceTokens, trimmedRight = sliceEnd < sentence.length)) return null

        // Never drop a trailing conditional clause ("only if...", "unless...", "as long as...", etc.) on any right-cut path.
        if (sliceEnd < sentence.length && dropsConditionalTail(sentence, sliceEnd)) return null

        // Centralized negation-scope guard across ALL right-cut paths (comma, dash, semicolon, colon, combined).
        if (sliceEnd < sentence.length && dropsNegationSensitiveTail(sentence, sliceEnd, sliceTokens)) return null

        // Never leave a severed interrupted-quotation tail like '—he skipped...—“consists of...'.
        if (interruptedQuoteTailRegex.containsMatchIn(slice)) return null

        // Forbid breaking correlative pairs inside the kept slice.
        if (hasBrokenCorrelative(sliceTokens, sliceStart > 0, sliceEnd < sentence.length)) return null

        // Guard against stripping a preceding quote and leaving only its narration dialogue tag.
        if (!isQuoteInterior && sliceStart > 0 && isDetachedDialogueTagAfterQuote(sentence, sliceStart, sliceTokens)) {
            return null
        }

        var score = baseScore
        // Prefer the crisp 8..16 word sweet spot.
        score += when (wordCount) {
            in 8..15 -> 12
            in 16..18 -> 8
            in 6..7 -> 3
            else -> 2
        }
        // Prefer keeping context on both sides of the target word when available.
        val localMatchStart = matchStart - sliceStart
        val localMatchEnd = matchEnd - sliceStart
        val wordsBefore = sliceTokens.count { it.end <= localMatchStart }
        val wordsAfter = sliceTokens.count { it.start >= localMatchEnd }
        if (wordsBefore >= 1 && wordsAfter >= 1) score += 4
        if (sliceStart == 0 || sliceEnd == sentence.length) score += 2
        return score
    }

    private fun dropsConditionalTail(
        sentence: String,
        sliceEnd: Int,
    ): Boolean {
        val tailWords = leadingTailWords(sentence, sliceEnd, limit = 3)
        val first = tailWords.getOrNull(0) ?: return false
        val second = tailWords.getOrNull(1)
        if (first in TRAILING_CONDITIONAL_STARTS) return true
        if (second != null && "$first $second" in TRAILING_CONDITIONAL_TWO_WORD) return true
        // Handle focus adverb before conditional ("precisely if...", "solely unless...", "simply provided...").
        if (second != null && (first in CAUSAL_FOCUS_MODIFIERS || first.endsWith("ly")) &&
            second in TRAILING_CONDITIONAL_STARTS
        ) {
            return true
        }
        return false
    }

    private fun dropsNegationSensitiveTail(
        sentence: String,
        sliceEnd: Int,
        sliceTokens: List<WordToken>,
    ): Boolean {
        if (!containsNegation(sliceTokens)) return false
        val tailWords = leadingTailWords(sentence, sliceEnd, limit = 3)
        val first = tailWords.getOrNull(0) ?: return false
        val second = tailWords.getOrNull(1)
        val third = tailWords.getOrNull(2)
        if (first in NEGATION_SENSITIVE_TAIL_SUBORDINATORS || (first == "so" && second == "that")) {
            return true
        }
        // Guard modified causal/limit tails ("precisely because", "only because", "just because", "not until", etc.).
        if (second != null && (first in CAUSAL_FOCUS_MODIFIERS || first.endsWith("ly"))) {
            if (second in NEGATION_SENSITIVE_TAIL_SUBORDINATORS || (second == "so" && third == "that")) {
                return true
            }
        }
        return false
    }

    private fun leadingTailWords(sentence: String, sliceEnd: Int, limit: Int): List<String> {
        var i = sliceEnd
        while (i < sentence.length && (sentence[i].isWhitespace() || sentence[i] in ",;:—–-")) i++
        if (i >= sentence.length) return emptyList()
        val probe = sentence.substring(i, minOf(sentence.length, i + 40))
        return wordRegex.findAll(probe).take(limit).map { it.value.lowercase(Locale.ROOT) }.toList()
    }

    private fun endsWithQuestionMark(text: String): Boolean {
        var i = text.length - 1
        while (i >= 0 && text[i] in "”\"’'»›)]} ") i--
        return i >= 0 && text[i] == '?'
    }

    private fun isDetachedDialogueTagAfterQuote(
        sentence: String,
        sliceStart: Int,
        sliceTokens: List<WordToken>,
    ): Boolean {
        var i = sliceStart - 1
        while (i >= 0 && sentence[i].isWhitespace()) i--
        if (i < 0 || sentence[i] !in CLOSING_QUOTES) return false
        val first = sliceTokens.getOrNull(0)?.lower ?: return false
        val second = sliceTokens.getOrNull(1)?.lower
        val third = sliceTokens.getOrNull(2)?.lower
        return first in DIALOGUE_TAIL_VERBS ||
            second in DIALOGUE_TAIL_VERBS ||
            third in DIALOGUE_TAIL_VERBS
    }

    private fun startsWithConditionalScope(tokens: List<WordToken>): Boolean {
        if (tokens.isEmpty()) return false
        val first = tokens[0].lower
        if (first in CONDITIONAL_OPENERS) return true
        val second = tokens.getOrNull(1)?.lower ?: return false
        return "$first $second" in CONDITIONAL_TWO_WORD_OPENERS
    }

    private fun startsWithSafeLeadingOpener(tokens: List<WordToken>): Boolean {
        if (tokens.isEmpty() || startsWithConditionalScope(tokens)) return false
        val first = tokens[0].lower
        val second = tokens.getOrNull(1)?.lower
        if (second != null) {
            if ("$first $second" in SAFE_TWO_WORD_LEADING_OPENERS) return true
            val third = tokens.getOrNull(2)?.lower
            if (third != null && "$first $second $third" in SAFE_THREE_WORD_LEADING_OPENERS) return true
        }
        if (first in SAFE_SINGLE_LEADING_OPENERS) return true
        return isParticipialModifierOpener(tokens[0])
    }

    private fun startsWithSimplePreposition(tokens: List<WordToken>): Boolean {
        val first = tokens.firstOrNull()?.lower ?: return false
        return first in SIMPLE_PREPOSITION_OPENERS
    }

    private fun startsWithExplicitSubject(tokens: List<WordToken>): Boolean {
        val first = tokens.firstOrNull() ?: return false
        if (first.lower in FORBIDDEN_SUBJECT_STARTS) return false
        if (first.lower in SUBJECT_PRONOUNS_AND_DETERMINERS) return true
        // Capitalized proper noun ("Harry", "Émile") or mixed-case brand/identifier ("iPhone", "eBay").
        val ch = first.text.firstOrNull() ?: return false
        if (ch.isUpperCase() && first.lower !in NON_SUBJECT_CAPITALIZED_STARTERS) return true
        return ch.isLowerCase() && first.text.any { it.isUpperCase() }
    }

    private fun isParticipialModifierOpener(token: WordToken): Boolean {
        val w = token.lower
        if (w.length < 5 || !w.endsWith("ing")) return false
        return w !in NON_PARTICIPLE_ING_WORDS
    }

    private fun hasMainClausePredicate(text: String, tokens: List<WordToken>): Boolean {
        if (tokens.isEmpty()) return false
        var insideRelative = false
        for (i in tokens.indices) {
            val token = tokens[i]
            val w = token.lower
            if (!insideRelative && i > 0 && w in RELATIVE_CLAUSE_INTRODUCERS) {
                insideRelative = true
                continue
            }
            if (insideRelative) {
                val prevEnd = tokens[i - 1].end
                val gap = text.substring(prevEnd, token.start)
                if (',' in gap || ';' in gap || '—' in gap || '–' in gap) {
                    insideRelative = false
                } else {
                    continue
                }
            }
            if (isFinitePredicateToken(tokens, i)) return true
        }
        return false
    }

    private fun hasFinitePredicate(tokens: List<WordToken>): Boolean {
        for (i in tokens.indices) {
            if (isFinitePredicateToken(tokens, i)) return true
        }
        return false
    }

    private fun isBareLeadingSubordinateClause(
        slice: String,
        tokens: List<WordToken>,
        trimmedRight: Boolean,
    ): Boolean {
        if (tokens.isEmpty()) return false
        val first = tokens[0].lower
        val second = tokens.getOrNull(1)?.lower
        val isTwoWordSub = second != null && "$first $second" in PURE_TWO_WORD_SUBORDINATORS
        val isPrepSub = first in PREP_OR_CLAUSE_SUBORDINATORS && (
            second in PRONOUN_SUBJECTS ||
                (trimmedRight && tokens.getOrNull(2)?.lower !in PRONOUN_SUBJECTS && tokens.getOrNull(3)?.lower !in PRONOUN_SUBJECTS)
        )
        if (!isTwoWordSub && !isPrepSub && first !in PURE_CLAUSE_SUBORDINATORS) return false

        // Allow genuine questions starting with "When ...?"
        if (first == "when" && endsWithQuestionMark(slice)) return false

        // Valid only if a top-level comma/semicolon/dash introduces an independent main clause.
        val depthAt = computeNestingDepths(slice)
        for (i in slice.indices) {
            if (depthAt[i] != 0) continue
            val ch = slice[i]
            if (ch != ',' && ch != ';' && ch != '—' && ch != '–') continue
            val afterStart = skipLeadingSpaces(slice, i + 1, slice.length)
            if (afterStart >= slice.length) continue
            val afterText = slice.substring(afterStart)
            val afterTokens = tokenize(afterText)
            val afterFirst = afterTokens.firstOrNull()?.lower ?: continue
            if (afterFirst in NON_MAIN_CLAUSE_CONTINUATIONS) continue
            if (hasMainClausePredicate(afterText, afterTokens)) return false
        }
        return true
    }

    private fun isFinitePredicateToken(tokens: List<WordToken>, i: Int): Boolean {
        val token = tokens[i]
        val w = token.lower
        val prev = tokens.getOrNull(i - 1)?.lower
        if (w in AUXILIARIES_AND_MODALS) {
            if (w in MODAL_NOUN_HOMOGRAPHS && prev in NON_FINITE_VERB_PRECEDERS) return false
            return true
        }
        if (w in UNAMBIGUOUS_FINITE_VERBS) {
            if (prev in NON_FINITE_VERB_PRECEDERS) return false
            if ((w in PAST_OR_NOUN_HOMOGRAPHS || w in NOUN_HOMOGRAPH_S_VERBS) &&
                isInsideDeterminerNounPhrase(tokens, i)
            ) {
                return false
            }
            return true
        }
        if (w in BASE_FORM_VERBS) {
            // Bare base-form verbs can only be finite predicates as clause-initial imperatives
            // or after 1st/2nd-person / plural subjects (never inside singular NPs like "The bright red light").
            if (prev in NON_FINITE_VERB_PRECEDERS) return false
            if (i == 0) return true
            return hasPluralOrFirstSecondSubjectBefore(tokens, i)
        }
        if (w.endsWith("n't") || w.endsWith("n’t") ||
            w.endsWith("'s") || w.endsWith("’s") ||
            w.endsWith("'re") || w.endsWith("’re") ||
            w.endsWith("'ve") || w.endsWith("’ve") ||
            w.endsWith("'ll") || w.endsWith("’ll") ||
            w.endsWith("'d") || w.endsWith("’d") ||
            w == "i'm" || w == "i’m"
        ) {
            val isPossessiveOnly = (w.endsWith("'s") || w.endsWith("’s")) && w !in CONTRACTION_S_FORMS
            if (!isPossessiveOnly) return true
        }
        if (w.length >= 4 && w.endsWith("ed") && w !in NON_VERB_ED_WORDS) {
            // Avoid counting attributive past-participle adjectives ("the tired man", "of buttered peas", "a brightly painted door").
            if (prev in DETERMINERS_BEFORE_ADJ) return false
            val prev2 = tokens.getOrNull(i - 2)?.lower
            if (prev != null && prev2 in DETERMINERS_BEFORE_ADJ &&
                (prev.endsWith("ly") || prev in ADJ_MODIFIERS_BEFORE_PARTICIPLE)
            ) {
                return false
            }
            return true
        }
        return false
    }

    private fun isInsideDeterminerNounPhrase(tokens: List<WordToken>, index: Int): Boolean {
        for (step in 1..3) {
            val prev = tokens.getOrNull(index - step)?.lower ?: break
            if (prev in NON_FINITE_VERB_PRECEDERS) return true
            if (prev in PLURAL_OR_FIRST_SECOND_SUBJECTS || prev in AUXILIARIES_AND_MODALS) return false
        }
        return false
    }

    private fun hasPluralOrFirstSecondSubjectBefore(tokens: List<WordToken>, index: Int): Boolean {
        var j = index - 1
        while (j >= 0 && tokens[j].lower in PRE_VERB_ADVERBS) j--
        if (j < 0) return false
        val subj = tokens[j].lower
        if (subj in PLURAL_OR_FIRST_SECOND_SUBJECTS || subj in IRREGULAR_PLURAL_SUBJECTS) return true
        if (subj.length >= 3 && subj.endsWith("s") &&
            !subj.endsWith("ss") && !subj.endsWith("us") && !subj.endsWith("is") && !subj.endsWith("ous") &&
            subj !in NON_PLURAL_S_WORDS
        ) {
            return true
        }
        return false
    }

    private fun containsNegation(tokens: List<WordToken>): Boolean =
        tokens.any { t ->
            t.lower in NEGATION_WORDS || t.lower.endsWith("n't") || t.lower.endsWith("n’t")
        }

    private fun hasUnclosedCorrelativePrefix(prefix: String, conjunction: String?): Boolean {
        val lower = prefix.lowercase(Locale.ROOT)
        if ("not only" in lower && (conjunction == "but" || "but" !in lower)) return true
        if (Regex("""\beither\b""").containsMatchIn(lower) && !Regex("""\bor\b""").containsMatchIn(lower)) return true
        if (Regex("""\bneither\b""").containsMatchIn(lower) && !Regex("""\bnor\b""").containsMatchIn(lower)) return true
        if (Regex("""\bboth\b""").containsMatchIn(lower) && !Regex("""\band\b""").containsMatchIn(lower)) return true
        if (Regex("""\bwhether\b""").containsMatchIn(lower) && !Regex("""\bor\b""").containsMatchIn(lower)) return true
        if (Regex("""\bno sooner\b""").containsMatchIn(lower) && !Regex("""\bthan\b""").containsMatchIn(lower)) return true
        if (Regex("""\bthe (?:more|less|better|worse|longer|sooner|faster|harder)\b""").containsMatchIn(lower)) return true
        return false
    }

    private fun hasBrokenCorrelative(
        tokens: List<WordToken>,
        trimmedLeft: Boolean,
        trimmedRight: Boolean,
    ): Boolean {
        val lowers = tokens.map { it.lower }
        val joined = lowers.joinToString(" ")
        if (trimmedRight) {
            if ("not only" in joined && "but" !in lowers) return true
            if ("neither" in lowers && "nor" !in lowers) return true
            if ("no sooner" in joined && "than" !in lowers) return true
            if ("either" in lowers && "or" !in lowers && lowers.last() != "either") return true
            if ("whether" in lowers && "or" !in lowers && tokens.size <= 8) return true
            val tailWindow = lowers.takeLast(4)
            if ("too" in tailWindow && "to" !in tailWindow) return true
            if ("so" in tailWindow && "that" !in tailWindow) return true
        }
        if (trimmedLeft) {
            val headWindow = lowers.take(3)
            if (headWindow.firstOrNull() == "also" || headWindow.firstOrNull() == "nor") return true
        }
        return false
    }

    private fun findQuotePairs(text: String): List<QuotePair> {
        val pairs = ArrayList<QuotePair>()
        val curlyDoubleStack = ArrayDeque<Int>()
        val curlySingleStack = ArrayDeque<Int>()
        var straightDoubleOpen = -1
        var straightSingleOpen = -1
        for (i in text.indices) {
            when (text[i]) {
                '“' -> curlyDoubleStack.addLast(i)
                '”' -> if (curlyDoubleStack.isNotEmpty()) {
                    pairs += QuotePair(curlyDoubleStack.removeLast(), i)
                }
                '"' -> if (straightDoubleOpen < 0) {
                    straightDoubleOpen = i
                } else {
                    pairs += QuotePair(straightDoubleOpen, i)
                    straightDoubleOpen = -1
                }
                '‘' -> if (!isWordInternalApostrophe(text, i)) curlySingleStack.addLast(i)
                '’' -> if (!isWordInternalApostrophe(text, i) && curlySingleStack.isNotEmpty() &&
                    !isMidQuotePluralPossessive(text, i, '’')
                ) {
                    pairs += QuotePair(curlySingleStack.removeLast(), i)
                }
                '\'' -> if (!isWordInternalApostrophe(text, i)) {
                    if (straightSingleOpen < 0) {
                        if (!isTrailingPossessiveApostrophe(text, i)) {
                            straightSingleOpen = i
                        }
                    } else if (!isMidQuotePluralPossessive(text, i, '\'')) {
                        pairs += QuotePair(straightSingleOpen, i)
                        straightSingleOpen = -1
                    }
                }
            }
        }
        return pairs
    }

    private fun computeNestingDepths(text: String): IntArray {
        val depths = IntArray(text.length)
        var paren = 0
        var bracket = 0
        var curlyDouble = 0
        var curlySingle = 0
        var straightDouble = false
        var straightSingle = false
        fun currentDepth() = paren + bracket + curlyDouble + curlySingle +
            (if (straightDouble) 1 else 0) + (if (straightSingle) 1 else 0)
        for (i in text.indices) {
            when (text[i]) {
                '(' -> {
                    depths[i] = currentDepth()
                    paren++
                }
                ')' -> {
                    if (paren > 0) paren--
                    depths[i] = currentDepth()
                }
                '[' -> {
                    depths[i] = currentDepth()
                    bracket++
                }
                ']' -> {
                    if (bracket > 0) bracket--
                    depths[i] = currentDepth()
                }
                '“' -> {
                    depths[i] = currentDepth()
                    curlyDouble++
                }
                '”' -> {
                    if (curlyDouble > 0) curlyDouble--
                    depths[i] = currentDepth()
                }
                '‘' -> {
                    depths[i] = currentDepth()
                    if (!isWordInternalApostrophe(text, i)) curlySingle++
                }
                '’' -> {
                    if (!isWordInternalApostrophe(text, i) && curlySingle > 0 && !isMidQuotePluralPossessive(text, i, '’')) {
                        curlySingle--
                    }
                    depths[i] = currentDepth()
                }
                '"' -> {
                    if (!straightDouble) {
                        depths[i] = currentDepth()
                        straightDouble = true
                    } else {
                        straightDouble = false
                        depths[i] = currentDepth()
                    }
                }
                '\'' -> {
                    if (isWordInternalApostrophe(text, i)) {
                        depths[i] = currentDepth()
                    } else if (!straightSingle) {
                        depths[i] = currentDepth()
                        if (!isTrailingPossessiveApostrophe(text, i)) straightSingle = true
                    } else if (isMidQuotePluralPossessive(text, i, '\'')) {
                        depths[i] = currentDepth()
                    } else {
                        straightSingle = false
                        depths[i] = currentDepth()
                    }
                }
                else -> depths[i] = currentDepth()
            }
        }
        return depths
    }

    private fun hasBalancedDelimiters(text: String): Boolean {
        var paren = 0
        var bracket = 0
        var curlyDouble = 0
        var straightDouble = 0
        var curlySingle = 0
        var straightSingle = 0
        for (i in text.indices) {
            when (text[i]) {
                '(' -> paren++
                ')' -> if (--paren < 0) return false
                '[' -> bracket++
                ']' -> if (--bracket < 0) return false
                '“' -> curlyDouble++
                '”' -> if (--curlyDouble < 0) return false
                '"' -> straightDouble++
                '‘' -> if (!isWordInternalApostrophe(text, i)) curlySingle++
                '’' -> if (!isWordInternalApostrophe(text, i)) {
                    val isPossessive = (curlySingle == 0 && isTrailingPossessiveApostrophe(text, i)) ||
                        (curlySingle > 0 && isMidQuotePluralPossessive(text, i, '’'))
                    if (!isPossessive && --curlySingle < 0) return false
                }
                '\'' -> if (!isWordInternalApostrophe(text, i)) {
                    val isPossessive = (straightSingle % 2 == 0 && isTrailingPossessiveApostrophe(text, i)) ||
                        (straightSingle % 2 == 1 && isMidQuotePluralPossessive(text, i, '\''))
                    if (!isPossessive) straightSingle++
                }
                else -> Unit
            }
        }
        return paren == 0 && bracket == 0 && curlyDouble == 0 &&
            (straightDouble % 2 == 0) && curlySingle == 0 && (straightSingle % 2 == 0)
    }

    private fun isWordInternalApostrophe(text: String, index: Int): Boolean =
        index > 0 && index + 1 < text.length &&
            text[index - 1].isLetterOrDigit() && text[index + 1].isLetterOrDigit()

    private fun isTrailingPossessiveApostrophe(text: String, index: Int): Boolean {
        if (index <= 0) return false
        val prev = text[index - 1]
        val next = text.getOrNull(index + 1)
        // Plural possessive (boys' room, James' hat) or dialect elision at word end (jus' one, goin' home).
        return prev.isLetter() && (next == null || !next.isLetter())
    }

    private fun isMidQuotePluralPossessive(text: String, index: Int, closeChar: Char): Boolean {
        if (index < 2) return false
        val prev = text[index - 1]
        if ((prev != 's' && prev != 'S') || !text[index - 2].isLetter()) return false
        val next = text.getOrNull(index + 1) ?: return false
        if (!next.isWhitespace()) return false
        var afterWs = index + 1
        while (afterWs < text.length && text[afterWs].isWhitespace()) afterWs++
        if (afterWs >= text.length || !text[afterWs].isLetter()) return false
        // Confirm a real closing quote still appears later in the string so genuine end-of-quote is never skipped.
        for (j in (afterWs + 1) until text.length) {
            if (text[j] == closeChar && !isWordInternalApostrophe(text, j)) {
                return true
            }
        }
        return false
    }

    private fun trimQuoteInterior(sentence: String, start: Int, end: Int): Pair<Int, Int> {
        var s = skipLeadingSpaces(sentence, start, end)
        var e = end
        while (e > s && sentence[e - 1].isWhitespace()) e--
        while (e > s && sentence[e - 1] in ",;:") e--
        while (e > s && sentence[e - 1].isWhitespace()) e--
        return s to e
    }

    private fun trimCandidateBounds(sentence: String, start: Int, end: Int): Pair<Int, Int> {
        var s = skipLeadingSpaces(sentence, start, end)
        var e = end
        while (e > s && sentence[e - 1].isWhitespace()) e--
        while (e > s && sentence[e - 1] in ",;:—–-") {
            e--
            while (e > s && sentence[e - 1].isWhitespace()) e--
        }
        return s to e
    }

    private fun skipLeadingSpaces(text: String, start: Int, end: Int): Int {
        var i = start
        while (i < end && text[i].isWhitespace()) i++
        return i
    }

    private fun tokenize(text: String): List<WordToken> =
        wordRegex.findAll(text).map { match ->
            WordToken(
                text = match.value,
                lower = match.value.lowercase(Locale.ROOT),
                start = match.range.first,
                end = match.range.last + 1,
            )
        }.toList()

    private fun sliceTokensInRange(
        tokens: List<WordToken>,
        start: Int,
        end: Int,
    ): List<WordToken> {
        if (tokens.isEmpty() || start >= end) return emptyList()
        var lo = 0
        var hi = tokens.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (tokens[mid].start < start) lo = mid + 1 else hi = mid
        }
        if (lo >= tokens.size || tokens[lo].end > end) return emptyList()
        val result = ArrayList<WordToken>()
        var idx = lo
        while (idx < tokens.size) {
            val t = tokens[idx]
            if (t.end > end) break
            result += WordToken(
                text = t.text,
                lower = t.lower,
                start = t.start - start,
                end = t.end - start,
            )
            idx++
        }
        return result
    }

    private fun formatHtml(
        sentence: String,
        sliceStart: Int,
        sliceEnd: Int,
        matchStart: Int,
        matchEnd: Int,
        allowCapitalize: Boolean,
    ): String {
        val raw = sentence.substring(sliceStart, sliceEnd)
        val chars = raw.toCharArray()
        if (allowCapitalize) {
            capitalizeLeadingClauseChar(chars)
        }
        val normalized = String(chars)
        val relStart = matchStart - sliceStart
        val relEnd = matchEnd - sliceStart
        val prefix = escapeHtml(normalized.substring(0, relStart))
        val body = escapeHtml(normalized.substring(relStart, relEnd))
        val suffixRaw = normalized.substring(relEnd)
        val suffix = escapeHtml(suffixRaw)
        val needsPeriod = !hasTerminalPunctuation(normalized)
        return buildString(normalized.length + 12) {
            append(prefix)
            append("<b>")
            append(body)
            append("</b>")
            append(suffix)
            if (needsPeriod) append('.')
        }
    }

    private fun capitalizeLeadingClauseChar(chars: CharArray) {
        var i = 0
        while (i < chars.size && chars[i] in "“\"‘'([ ") i++
        if (i >= chars.size) return
        if (!chars[i].isLowerCase()) return
        // Preserve mixed-case identifiers like "iPhone", "eBay", "iPad", "e.e.".
        var wordEnd = i + 1
        while (wordEnd < chars.size && (chars[wordEnd].isLetter() || chars[wordEnd] == '.')) {
            if (chars[wordEnd].isUpperCase()) return
            wordEnd++
        }
        if (wordEnd - i >= 3 && chars[i + 1] == '.') return
        chars[i] = chars[i].uppercaseChar()
    }

    private fun hasTerminalPunctuation(text: String): Boolean {
        var i = text.length - 1
        while (i >= 0 && text[i] in "”\"’'»›)]}") i--
        return i >= 0 && text[i] in ".!?…"
    }

    private fun escapeHtml(text: String): String {
        if ('&' !in text && '<' !in text && '>' !in text) return text
        return buildString(text.length + 8) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    else -> append(ch)
                }
            }
        }
    }

    private const val CLOSING_QUOTES = "”\"’'»›"

    private val COORDINATE_CONJUNCTIONS = setOf("and", "but", "yet", "so")

    private val CONDITIONAL_OPENERS = setOf(
        "if", "unless", "provided", "providing", "suppose", "supposing", "whether",
    )

    private val CONDITIONAL_TWO_WORD_OPENERS = setOf(
        "as long", "so long", "even if", "only if", "in case", "on condition", "provided that", "providing that",
    )

    private val SAFE_SINGLE_LEADING_OPENERS = setOf(
        "although", "though", "while", "whereas", "because", "since", "when", "whenever",
        "before", "after", "until", "once", "despite", "without", "during", "through",
        "throughout", "behind", "beneath", "under", "over", "between", "among", "around",
        "across", "beside", "besides", "inside", "outside", "within", "beyond", "toward",
        "towards", "against", "along", "from", "with", "into", "onto", "upon", "for",
        "at", "in", "on", "by", "as",
    )

    private val SAFE_TWO_WORD_LEADING_OPENERS = setOf(
        "even though", "as soon", "now that", "instead of", "because of",
        "apart from", "except for", "rather than", "according to", "at last", "at once",
        "by now", "by then", "in fact", "in truth", "for once", "all at",
    )

    private val SAFE_THREE_WORD_LEADING_OPENERS = setOf(
        "in spite of", "in order to", "by the time", "at the moment", "on the way",
        "in the middle", "as soon as", "for a moment",
        "after a moment", "for a while", "after a while",
    )

    private val NON_RESTRICTIVE_RELATIVES = setOf("which", "who", "whom", "whose", "where")

    private val TRAILING_SUBORDINATORS = setOf(
        "although", "though", "while", "whereas", "because", "since", "as", "until", "before", "after",
    )

    private val NEGATION_SENSITIVE_TAIL_SUBORDINATORS = setOf(
        "because", "since", "as", "until", "unless", "if",
    )

    private val TRAILING_CONDITIONAL_STARTS = setOf(
        "if", "unless", "provided", "providing", "whether",
    )

    private val TRAILING_CONDITIONAL_TWO_WORD = setOf(
        "only if", "even if", "except if", "except when", "just if",
        "as long", "so long", "in case", "on condition", "provided that", "providing that",
    )

    private val CAUSAL_FOCUS_MODIFIERS = setOf(
        "only", "just", "not", "even", "still", "also", "solely", "merely", "simply", "precisely",
    )

    private val DIALOGUE_TAIL_VERBS = setOf(
        "said", "asked", "replied", "answered", "whispered", "shouted", "cried", "yelled",
        "called", "screamed", "murmured", "muttered", "mumbled", "growled", "snapped",
        "hissed", "roared", "bellowed", "thundered", "gasped", "moaned", "groaned",
        "sneered", "demanded", "inquired", "exclaimed", "declared", "announced",
        "continued", "added", "insisted", "protested", "interrupted", "explained",
        "suggested", "remarked", "observed", "concluded", "says", "asks", "replies",
    )

    private val SUBJECT_PRONOUNS_AND_DETERMINERS = setOf(
        "i", "you", "he", "she", "it", "we", "they", "there", "here",
        "this", "that", "these", "those", "the", "a", "an",
        "my", "your", "his", "her", "its", "our", "their",
        "no", "none", "neither", "both", "all", "some", "any", "every", "each", "many", "most", "few", "several",
        "someone", "somebody", "something", "everyone", "everybody", "everything",
        "anyone", "anybody", "anything", "nobody", "nothing",
        "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "i'm", "i’m", "i've", "i’ve", "i'd", "i’d", "i'll", "i’ll",
        "he's", "he’s", "he'd", "he’d", "he'll", "he’ll",
        "she's", "she’s", "she'd", "she’d", "she'll", "she’ll",
        "it's", "it’s", "it'd", "it’d", "it'll", "it’ll",
        "we're", "we’re", "we've", "we’ve", "we'd", "we’d", "we'll", "we’ll",
        "they're", "they’re", "they've", "they’ve", "they'd", "they’d", "they'll", "they’ll",
        "you're", "you’re", "you've", "you’ve", "you'd", "you’d", "you'll", "you’ll",
        "there's", "there’s", "that's", "that’s",
    )

    private val FORBIDDEN_SUBJECT_STARTS = setOf(
        "and", "but", "or", "nor", "yet", "so", "which", "who", "whom", "whose", "where", "when",
        "while", "whereas", "because", "although", "though", "unless", "until", "if", "since",
        "than", "then", "to", "of", "in", "on", "at", "for", "with", "by", "from", "into",
        "was", "were", "is", "are", "am", "be", "been", "being", "had", "has", "have",
        "did", "does", "do", "will", "would", "shall", "should", "can", "could", "may", "might", "must",
        "not", "never", "also", "too", "else", "instead", "however", "therefore", "otherwise",
    )

    private val NON_SUBJECT_CAPITALIZED_STARTERS = setOf(
        "and", "but", "or", "nor", "yet", "so", "for", "of", "to", "in", "on", "at", "with", "by", "from",
        "which", "who", "whom", "whose", "where", "when", "while", "because", "although", "though",
        "unless", "until", "if", "since", "then", "however", "therefore", "otherwise",
    )

    private val ALWAYS_FORBIDDEN_STARTS = setOf(
        "and", "but", "or", "nor", "yet", "so", "which", "who", "whom", "whose", "than", "of", "also", "else",
    )

    private val TRIMMED_FORBIDDEN_STARTS = setOf(
        "that", "then", "to", "because", "although", "though", "unless", "until", "while", "whereas",
        "if", "since", "as", "however", "therefore", "otherwise", "nevertheless", "meanwhile",
        "furthermore", "moreover", "instead", "either", "neither", "too",
    )

    private val QUOTE_INTERIOR_FORBIDDEN_STARTS = setOf(
        "was", "were", "is", "are", "am", "had", "has", "have",
        "would", "could", "should", "might", "must", "shall", "will",
    )

    private val FORBIDDEN_ENDS = setOf(
        "the", "a", "an", "my", "your", "his", "her", "its", "our", "their", "this", "that", "these", "those",
        "and", "but", "or", "nor", "yet", "so",
        "to", "of", "in", "on", "at", "for", "with", "by", "from", "into", "onto", "upon",
        "about", "between", "among", "through", "during", "without", "against", "under", "over", "toward", "towards",
        "is", "am", "are", "was", "were", "be", "been", "being",
        "have", "has", "had", "do", "does", "did",
        "will", "would", "shall", "should", "can", "could", "may", "might", "must",
        "not", "very", "quite", "rather", "just", "almost", "even", "only", "still", "also",
        "said", "asked", "replied", "told", "which", "who", "whom", "whose", "where", "when", "whether", "if", "as", "than",
    )

    private val NEGATION_WORDS = setOf(
        "not", "never", "no", "none", "neither", "nor", "nothing", "nobody", "nowhere",
        "hardly", "scarcely", "seldom", "rarely", "cannot",
    )

    private val interruptedQuoteTailRegex = Regex("""[—–][“"][\p{Ll}]""")

    private val RELATIVE_CLAUSE_INTRODUCERS = setOf("which", "who", "whom", "whose", "where", "that")

    private val SIMPLE_PREPOSITION_OPENERS = setOf(
        "in", "on", "at", "by", "for", "from", "with", "without", "during", "through", "throughout",
        "behind", "beneath", "under", "over", "between", "among", "around", "across", "beside",
        "besides", "inside", "outside", "within", "beyond", "toward", "towards", "against", "along",
        "into", "onto", "upon", "despite",
    )

    private val PURE_CLAUSE_SUBORDINATORS = setOf(
        "although", "though", "because", "while", "whereas", "if", "unless",
        "when", "whenever", "wherever", "provided", "providing", "whether",
    )

    private val PURE_TWO_WORD_SUBORDINATORS = setOf(
        "even though", "even if", "as soon", "as long", "so long", "now that", "in case",
    )

    private val PREP_OR_CLAUSE_SUBORDINATORS = setOf(
        "before", "after", "since", "until", "once",
    )

    private val PRONOUN_SUBJECTS = setOf(
        "i", "you", "he", "she", "it", "we", "they", "there",
    )

    private val NON_MAIN_CLAUSE_CONTINUATIONS = setOf(
        "as", "which", "who", "whom", "whose", "where", "that", "and", "or", "nor", "but",
        "although", "though", "because", "while", "whereas", "if", "unless", "when", "whenever",
        "before", "after", "since", "until", "than", "however",
    )

    private val MODAL_NOUN_HOMOGRAPHS = setOf("will", "can", "may", "might", "must")

    private val NON_FINITE_VERB_PRECEDERS = setOf(
        "the", "a", "an", "my", "your", "his", "her", "its", "our", "their",
        "to", "of", "in", "on", "at", "for", "with", "by", "from", "into", "onto", "upon",
        "about", "under", "over", "through", "without", "within", "as", "like",
    )

    private val DETERMINERS_BEFORE_ADJ = setOf(
        "the", "a", "an", "this", "that", "these", "those", "my", "your", "his", "her", "its", "our", "their", "some", "any",
        "of", "with", "in", "on", "from", "for", "by", "as", "like", "into", "onto", "and",
    )

    private val ADJ_MODIFIERS_BEFORE_PARTICIPLE = setOf(
        "very", "most", "more", "so", "too", "quite", "half", "well", "ill", "new", "old", "bright", "dark", "deep",
    )

    private val PLURAL_OR_FIRST_SECOND_SUBJECTS = setOf(
        "i", "you", "we", "they", "who", "these", "those", "both", "all", "many", "most", "some", "few", "several", "others",
    )

    private val IRREGULAR_PLURAL_SUBJECTS = setOf(
        "people", "men", "women", "children", "police", "folk", "folks", "cattle", "sheep", "fish", "mice", "geese", "teeth", "feet",
    )

    private val PRE_VERB_ADVERBS = setOf(
        "never", "always", "often", "still", "also", "just", "only", "almost", "hardly", "already",
        "nearly", "really", "actually", "usually", "sometimes", "now", "then", "here", "there",
        "suddenly", "quietly", "slowly", "quickly", "seldom", "rarely", "scarcely", "even", "soon",
    )

    private val NON_PLURAL_S_WORDS = setOf(
        "this", "his", "its", "was", "has", "does", "yes", "thus", "plus", "news", "chaos", "gas", "as", "is",
    )

    private val NON_PARTICIPLE_ING_WORDS = setOf(
        "thing", "things", "something", "nothing", "everything", "anything",
        "morning", "evening", "spring", "string", "king", "ring", "wing", "ceiling",
        "building", "feeling", "meaning", "meeting", "wedding", "painting", "drawing",
        "warning", "blessing", "clothing", "lightning", "during", "nothing", "darling",
        "shilling", "pudding", "stocking", "landing", "ending", "beginning", "opening",
    )

    private val NON_VERB_ED_WORDS = setOf(
        "red", "bed", "shed", "sled", "hundred", "naked", "wicked", "sacred", "beloved",
        "crooked", "ragged", "jagged", "rugged", "wretched", "aged", "dogged", "learned",
        "hatred", "kindred", "biped", "quadruped", "indeed", "seed", "need", "speed", "reed",
        "weed", "deed", "feed", "greed", "creed", "bleed", "breed", "steed", "tweed", "freed",
    )

    private val CONTRACTION_S_FORMS = setOf(
        "he's", "he’s", "she's", "she’s", "it's", "it’s", "that's", "that’s",
        "there's", "there’s", "here's", "here’s", "what's", "what’s", "who's", "who’s",
        "where's", "where’s", "when's", "when’s", "how's", "how’s", "let's", "let’s",
    )

    private val AUXILIARIES_AND_MODALS = setOf(
        "am", "is", "are", "was", "were", "have", "has", "had", "do", "does", "did",
        "will", "would", "shall", "should", "can", "could", "may", "might", "must", "cannot",
        "ought",
    )

    private val PAST_OR_NOUN_HOMOGRAPHS = setOf("rose", "left", "saw", "felt")

    private val NOUN_HOMOGRAPH_S_VERBS = setOf(
        "leaves", "rings", "tears", "watches", "remains", "works", "looks", "turns", "calls",
        "moves", "lives", "hopes", "stops", "starts", "falls", "flies", "runs", "shows", "winds",
        "springs", "sticks", "strikes", "swings", "sets", "rides", "drives", "deals", "breaks",
        "holds", "leads", "leaps", "lies", "means", "needs", "likes", "loves", "hates", "tries",
        "uses", "wants", "stands", "waits", "helps", "shoots", "sinks", "slides", "spins",
        "spreads", "stings", "sweeps", "swims", "throws", "wakes", "wears", "wins", "shakes",
        "shines", "rises", "meets", "pays", "follows", "asks", "opens", "closes",
    )

    private val UNAMBIGUOUS_FINITE_VERBS = setOf(
        "becomes", "became", "begins", "began", "breaks", "broke", "brings", "brought",
        "builds", "built", "buys", "bought", "catches", "caught", "chooses", "chose",
        "comes", "came", "deals", "dealt", "draws", "drew", "drinks", "drank", "drives", "drove",
        "eats", "ate", "falls", "fell", "feels", "felt", "fights", "fought", "finds", "found",
        "flies", "flew", "forgets", "forgot", "forgave", "froze",
        "gets", "got", "gives", "gave", "goes", "went", "grows", "grew", "hangs", "hung",
        "hears", "heard", "hides", "hid", "holds", "held", "hurts",
        "keeps", "kept", "knows", "knew", "lays", "laid", "leads", "led",
        "leans", "leant", "leaps", "leapt", "leaves", "left", "lends", "lent", "lets",
        "lies", "lit", "loses", "lost", "makes", "made", "means", "meant", "meets", "met",
        "pays", "paid", "puts", "reads", "rides", "rode", "rings", "rang", "rises", "rose",
        "runs", "ran", "says", "said", "sees", "saw", "seeks", "sought", "sells", "sold",
        "sends", "sent", "sets", "shakes", "shook", "shines", "shone", "shoots", "shot",
        "shows", "shuts", "sings", "sang", "sinks", "sank", "sits", "sat", "sleeps", "slept",
        "slides", "slid", "speaks", "spoke", "spends", "spent", "spins", "spun",
        "spreads", "springs", "sprang", "stands", "stood", "steals", "stole",
        "sticks", "stuck", "stings", "stung", "strikes", "struck", "swears", "swore",
        "sweeps", "swept", "swims", "swam", "swings", "swung", "takes", "took",
        "teaches", "taught", "tears", "tore", "tells", "told", "thinks", "thought",
        "throws", "threw", "understands", "understood", "wakes", "woke", "wears", "wore",
        "weeps", "wept", "wins", "won", "winds", "wound", "writes", "wrote",
        "wants", "needs", "likes", "loves", "hates", "seems", "looks", "turns", "tries",
        "uses", "works", "calls", "asks", "moves", "lives", "believes", "remembers",
        "hopes", "waits", "watches", "opens", "closes", "stops", "starts", "follows",
        "helps", "happens", "appears", "remains", "refuses", "agrees", "decides",
    )

    private val BASE_FORM_VERBS = setOf(
        "become", "begin", "break", "bring", "build", "buy", "catch", "choose", "come",
        "cost", "cut", "deal", "draw", "drink", "drive", "eat", "fall", "feel", "fight",
        "find", "fly", "forget", "forgive", "freeze", "get", "give", "go", "grow", "hang",
        "hear", "hide", "hit", "hold", "hurt", "keep", "know", "lay", "lead", "lean",
        "leap", "leave", "lend", "let", "lie", "light", "lose", "make", "mean", "meet",
        "pay", "put", "read", "ride", "ring", "rise", "run", "say", "see", "seek", "sell",
        "send", "set", "shake", "shine", "shoot", "show", "shut", "sing", "sink", "sit",
        "sleep", "slide", "speak", "spend", "spin", "split", "spread", "spring", "stand",
        "steal", "stick", "sting", "strike", "swear", "sweep", "swim", "swing", "take",
        "teach", "tear", "tell", "think", "throw", "understand", "wake", "wear", "weep",
        "win", "wind", "write",
        "want", "need", "like", "love", "hate", "seem", "look", "turn", "try", "use",
        "work", "call", "ask", "move", "live", "believe", "remember", "hope", "wait",
        "watch", "open", "close", "stop", "start", "follow", "help", "happen", "appear",
        "remain", "refuse", "agree", "decide", "list",
    )
}
