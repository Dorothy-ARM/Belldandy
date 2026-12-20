package moe.antimony.hoshi.features.sasayaki

import java.util.Locale
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.epub.filteredReaderText
import kotlin.math.max

internal data class SasayakiCueAudioRange(
    val startTime: Double,
    val endTime: Double,
)

internal object SasayakiCueAudioRangeResolver {
    private const val fuzzyMinChars = 6
    private const val fuzzyMaxCueChars = 320
    private const val fuzzyMaxSentenceChars = 640
    private const val fuzzyMinSimilarity = 0.80
    private const val maxBookCoordinateGap = 4

    private data class TargetSpan(
        val start: Int,
        val end: Int,
        val exact: Boolean,
    )

    fun resolve(
        matchData: SasayakiMatchData?,
        cue: SasayakiMatch,
        sentence: String,
        delay: Double,
        english: Boolean = true,
    ): SasayakiCueAudioRange {
        val expanded = expandCue(matchData, cue, sentence, english)
        val start = max(0.0, expanded.startTime + delay)
        val end = max(start, expanded.endTime + delay)
        return SasayakiCueAudioRange(startTime = start, endTime = end)
    }

    private fun expandCue(
        matchData: SasayakiMatchData?,
        cue: SasayakiMatch,
        sentence: String,
        english: Boolean,
    ): SasayakiCueAudioRange {
        val cues = matchData
            ?.matches
            ?.filter { it.chapterIndex == cue.chapterIndex }
            ?: return cue.audioRange()
        val index = cues.indexOfFirst { it.id == cue.id }
        if (index < 0) return cue.audioRange()

        if (!english) return expandOriginal(cues, index, sentence)

        val isEnglishSubtitle = matchData.source == SasayakiMatchSource.Subtitles &&
            SasayakiEnglishProjection.isLatinDominantMatchData(matchData) &&
            !SasayakiEnglishProjection.containsCjkOrHangul(sentence) &&
            !SasayakiEnglishProjection.containsCjkOrHangul(cues[index].text) &&
            SasayakiEnglishProjection.isLatinDominantText(sentence) &&
            SasayakiEnglishProjection.isLatinDominantText(cues[index].text)

        val filteredSentence = if (isEnglishSubtitle) {
            SasayakiEnglishProjection.normalizeSubtitleCueText(sentence)
        } else {
            sentence.filteredReaderText().lowercase(Locale.ROOT)
        }
        val targetText = normalizeCueForExpansion(cues[index].text, isEnglishSubtitle)
        if (filteredSentence.isEmpty() || targetText.isEmpty()) {
            return cue.audioRange()
        }

        val targetSpans = buildList {
            var searchFrom = 0
            while (searchFrom <= filteredSentence.length - targetText.length) {
                val found = filteredSentence.indexOf(targetText, searchFrom)
                if (found < 0) break
                add(TargetSpan(found, found + targetText.length, exact = true))
                searchFrom = found + 1
            }
            if (isEmpty() && isEnglishSubtitle &&
                targetText.length in fuzzyMinChars..fuzzyMaxCueChars &&
                filteredSentence.length <= fuzzyMaxSentenceChars
            ) {
                findFuzzySpan(targetText, filteredSentence)?.let { (s, e) ->
                    add(TargetSpan(s, e, exact = false))
                }
            }
        }
        if (targetSpans.isEmpty()) {
            return cue.audioRange()
        }

        var bestStart = index
        var bestEnd = index
        var bestScore = -1
        for (targetSpan in targetSpans) {
            var start = index
            var end = index
            var sentenceStart = targetSpan.start
            var sentenceEnd = targetSpan.end
            var matchedChars = targetSpan.end - targetSpan.start

            var usedFuzzyBack = !targetSpan.exact
            var usedFuzzyForward = !targetSpan.exact

            while (start > cues.indices.first && sentenceStart > 0) {
                val prevCue = cues[start - 1]
                val curCue = cues[start]
                val previousText = normalizeCueForExpansion(prevCue.text, isEnglishSubtitle)
                if (previousText.isEmpty()) break
                val contiguous = isBookContiguous(prevCue, curCue)
                val exactAllowed = !usedFuzzyBack || contiguous
                val exactFound = if (exactAllowed && sentenceStart >= previousText.length) {
                    filteredSentence.lastIndexOf(previousText, sentenceStart - previousText.length)
                } else {
                    -1
                }
                if (exactFound >= 0 && (!usedFuzzyBack || sentenceStart - (exactFound + previousText.length) <= maxBookCoordinateGap)) {
                    sentenceStart = exactFound
                    matchedChars += previousText.length
                    start -= 1
                    continue
                }
                if (isEnglishSubtitle && contiguous &&
                    !SasayakiEnglishProjection.containsCjkOrHangul(prevCue.text) &&
                    previousText.length in fuzzyMinChars..fuzzyMaxCueChars &&
                    filteredSentence.length <= fuzzyMaxSentenceChars
                ) {
                    val fuzzyStart = findFuzzySuffixStart(previousText, filteredSentence, sentenceStart)
                    if (fuzzyStart >= 0) {
                        matchedChars += sentenceStart - fuzzyStart
                        sentenceStart = fuzzyStart
                        usedFuzzyBack = true
                        start -= 1
                        continue
                    }
                }
                break
            }
            while (end < cues.indices.last && sentenceEnd < filteredSentence.length) {
                val curCue = cues[end]
                val nextCue = cues[end + 1]
                val nextText = normalizeCueForExpansion(nextCue.text, isEnglishSubtitle)
                if (nextText.isEmpty()) break
                val contiguous = isBookContiguous(curCue, nextCue)
                val exactAllowed = !usedFuzzyForward || contiguous
                val exactFound = if (exactAllowed && sentenceEnd <= filteredSentence.length - nextText.length) {
                    filteredSentence.indexOf(nextText, sentenceEnd)
                } else {
                    -1
                }
                if (exactFound >= 0 && (!usedFuzzyForward || exactFound - sentenceEnd <= maxBookCoordinateGap)) {
                    sentenceEnd = exactFound + nextText.length
                    matchedChars += nextText.length
                    end += 1
                    continue
                }
                if (isEnglishSubtitle && contiguous &&
                    !SasayakiEnglishProjection.containsCjkOrHangul(nextCue.text) &&
                    nextText.length in fuzzyMinChars..fuzzyMaxCueChars &&
                    filteredSentence.length <= fuzzyMaxSentenceChars
                ) {
                    val fuzzyEnd = findFuzzyPrefixEnd(nextText, filteredSentence, sentenceEnd)
                    if (fuzzyEnd > sentenceEnd) {
                        matchedChars += fuzzyEnd - sentenceEnd
                        sentenceEnd = fuzzyEnd
                        usedFuzzyForward = true
                        end += 1
                        continue
                    }
                }
                break
            }
            if (matchedChars > bestScore) {
                bestScore = matchedChars
                bestStart = start
                bestEnd = end
            }
        }
        return SasayakiCueAudioRange(startTime = cues[bestStart].startTime, endTime = cues[bestEnd].endTime)
    }

    private fun normalizeCueForExpansion(text: String, isEnglishSubtitle: Boolean): String =
        if (isEnglishSubtitle) {
            SasayakiEnglishProjection.normalizeSubtitleCueText(text)
        } else {
            text.filteredReaderText().lowercase(Locale.ROOT)
        }

    private fun expandOriginal(cues: List<SasayakiMatch>, index: Int, sentence: String): SasayakiCueAudioRange {
        var start = index
        var end = index
        val filteredSentence = sentence.filteredReaderText()
        while (start > cues.indices.first && filteredSentence.contains(cues[start - 1].text.filteredReaderText())) {
            start -= 1
        }
        while (end < cues.indices.last && filteredSentence.contains(cues[end + 1].text.filteredReaderText())) {
            end += 1
        }
        return SasayakiCueAudioRange(startTime = cues[start].startTime, endTime = cues[end].endTime)
    }

    private fun isBookContiguous(left: SasayakiMatch, right: SasayakiMatch): Boolean {
        if (left.chapterIndex != right.chapterIndex || left.length <= 0 || right.length <= 0) return false
        val gap = right.start - (left.start + left.length)
        return gap in 0..maxBookCoordinateGap
    }

    /** O(needle.length * haystack.length) Sellers semi-global edit-distance search with reverse start refinement. */
    private fun findFuzzySpan(needle: String, haystack: String): Pair<Int, Int>? {
        val n = needle.length
        val m = haystack.length
        val minLen = (n * 75 + 99) / 100
        val maxLen = minOf(m, (n * 130) / 100)
        if (n < fuzzyMinChars || maxLen < minLen) return null

        var prevD = IntArray(n + 1) { it }
        var currD = IntArray(n + 1)
        var prevS = IntArray(n + 1)
        var currS = IntArray(n + 1)
        var bestEnd = -1
        var bestSim = -1.0

        for (j in 1..m) {
            val cj = haystack[j - 1]
            currD[0] = 0
            currS[0] = j
            for (i in 1..n) {
                var d = prevD[i - 1] + if (needle[i - 1] == cj) 0 else 1
                var s = prevS[i - 1]
                val dl = prevD[i] + 1
                if (dl < d) {
                    d = dl
                    s = prevS[i]
                }
                val du = currD[i - 1] + 1
                if (du < d) {
                    d = du
                    s = currS[i - 1]
                }
                currD[i] = d
                currS[i] = s
            }
            val len = j - currS[n]
            if (len in minLen..maxLen) {
                val sim = 1.0 - currD[n].toDouble() / maxOf(n, len)
                if (sim > bestSim) {
                    bestSim = sim
                    bestEnd = j
                }
            }
            val td = prevD; prevD = currD; currD = td
            val ts = prevS; prevS = currS; currS = ts
        }
        if (bestEnd < 0 || bestSim < fuzzyMinSimilarity) return null
        val refinedStart = findFuzzySuffixStart(needle, haystack, bestEnd)
        return if (refinedStart >= 0) refinedStart to bestEnd else null
    }

    private fun findFuzzySuffixStart(needle: String, haystack: String, endExclusive: Int): Int {
        val n = needle.length
        val minLen = (n * 75 + 99) / 100
        val maxLen = minOf(endExclusive, (n * 130) / 100)
        if (maxLen < minLen) return -1
        var prev = IntArray(maxLen + 1) { it }
        var curr = IntArray(maxLen + 1)
        for (i in 1..n) {
            curr[0] = i
            val ca = needle[n - i]
            for (j in 1..maxLen) {
                val cost = if (ca == haystack[endExclusive - j]) 0 else 1
                curr[j] = minOf(prev[j - 1] + cost, minOf(prev[j] + 1, curr[j - 1] + 1))
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        var bestLen = -1
        var bestSim = -1.0
        for (len in minLen..maxLen) {
            val sim = 1.0 - prev[len].toDouble() / maxOf(n, len)
            if (sim > bestSim) {
                bestSim = sim
                bestLen = len
            }
        }
        return if (bestLen > 0 && bestSim >= fuzzyMinSimilarity) endExclusive - bestLen else -1
    }

    private fun findFuzzyPrefixEnd(needle: String, haystack: String, start: Int): Int {
        val n = needle.length
        val minLen = (n * 75 + 99) / 100
        val maxLen = minOf(haystack.length - start, (n * 130) / 100)
        if (maxLen < minLen) return -1
        var prev = IntArray(maxLen + 1) { it }
        var curr = IntArray(maxLen + 1)
        for (i in 1..n) {
            curr[0] = i
            val ca = needle[i - 1]
            for (j in 1..maxLen) {
                val cost = if (ca == haystack[start + j - 1]) 0 else 1
                curr[j] = minOf(prev[j - 1] + cost, minOf(prev[j] + 1, curr[j - 1] + 1))
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        var bestLen = -1
        var bestSim = -1.0
        for (len in minLen..maxLen) {
            val sim = 1.0 - prev[len].toDouble() / maxOf(n, len)
            if (sim > bestSim) {
                bestSim = sim
                bestLen = len
            }
        }
        return if (bestLen > 0 && bestSim >= fuzzyMinSimilarity) start + bestLen else -1
    }

    private fun SasayakiMatch.audioRange(): SasayakiCueAudioRange =
        SasayakiCueAudioRange(startTime = startTime, endTime = endTime)
}
