package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import moe.antimony.hoshi.features.sasayaki.SasayakiCue

internal data class EnglishAsrCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val tokens: List<String>,
    val tokenOffsetsMs: LongArray,
) {
    val durationMs: Long get() = endMs - startMs

    fun toSasayakiCue(index: Int): SasayakiCue = SasayakiCue(
        id = "en-$index",
        startTime = startMs / 1000.0,
        endTime = endMs / 1000.0,
        text = text,
    )
}

/**
 * Converts transcribed English segments into sentence-level cues with abbreviation protection,
 * silence-gap / max-duration splitting, and RNN-T emission-lag compensation.
 */
internal class EnglishAsrCueBuilder(
    val leadInMs: Long = 150L,
    val gapSplitMs: Long = 1_200L,
    val minCueMs: Long = 300L,
    val maxCueMs: Long = 15_000L,
    val tailPadMs: Long = 80L,
) {
    fun build(segments: List<EnglishTranscribedSegment>): List<EnglishAsrCue> {
        if (segments.isEmpty()) return emptyList()
        val ordered = segments.sortedBy { it.startMs }
        val out = ArrayList<EnglishAsrCue>(ordered.size * 2)
        for (seg in ordered) {
            buildForSegment(seg, out)
        }
        // Enforce strictly monotonic, non-overlapping cues across segment boundaries.
        for (i in 1 until out.size) {
            val prev = out[i - 1]
            val cur = out[i]
            if (cur.startMs < prev.endMs) {
                val clampedEnd = if (cur.startMs > prev.startMs) cur.startMs else prev.endMs
                out[i - 1] = prev.copy(endMs = clampedEnd)
            }
        }
        return out
    }

    private fun buildForSegment(seg: EnglishTranscribedSegment, out: MutableList<EnglishAsrCue>) {
        if (seg.tokens.isEmpty()) return
        val sentences = splitSentences(seg)
        val segCues = ArrayList<EnglishAsrCue>(sentences.size)
        for (s in sentences.indices) {
            val idx = sentences[s]
            val text = joinTokens(seg.tokens, idx)
            if (text.isEmpty() || punctuationOnlyRegex.matches(text)) continue
            val firstTokenMs = seg.tokenTimesMs[idx.first()]
            val lastTokenMs = seg.tokenTimesMs[idx.last()]
            val isFirst = s == 0
            val isLast = s == sentences.lastIndex

            var start = if (isFirst) seg.rawStartMs else firstTokenMs - leadInMs
            if (segCues.isNotEmpty() && start < segCues.last().endMs) start = segCues.last().endMs
            if (start < seg.startMs) start = seg.startMs

            var end = if (isLast) {
                if (tailPadMs >= 0L) {
                    val spokenChars = nonSpokenRegex.replace(text, "").length
                    val minHold = start + if (spokenChars <= 3) 500L else 800L
                    min(seg.endMs, max(seg.rawEndMs + tailPadMs, minHold))
                } else {
                    seg.endMs
                }
            } else {
                val nextFirstMs = seg.tokenTimesMs[sentences[s + 1].first()]
                nextFirstMs - leadInMs
            }

            val floor = lastTokenMs + EnglishAsrConstants.ENCODER_FRAME_MS
            if (end < floor) end = floor
            if (end - start < minCueMs) end = start + minCueMs
            if (end > seg.endMs) end = seg.endMs
            if (end <= start) end = start + EnglishAsrConstants.ENCODER_FRAME_MS

            val cueTokens = ArrayList<String>(idx.size)
            val cueOffsets = LongArray(idx.size)
            for (k in idx.indices) {
                val ti = idx[k]
                cueTokens.add(seg.tokens[ti])
                cueOffsets[k] = max(0L, seg.tokenTimesMs[ti] - start)
            }
            segCues.add(
                EnglishAsrCue(
                    startMs = start,
                    endMs = end,
                    text = text,
                    tokens = cueTokens,
                    tokenOffsetsMs = cueOffsets,
                ),
            )
        }
        out.addAll(segCues)
    }

    private fun splitSentences(seg: EnglishTranscribedSegment): List<List<Int>> {
        val sentences = ArrayList<List<Int>>()
        var current = ArrayList<Int>()
        val n = seg.tokens.size
        var i = 0
        while (i < n) {
            val tok = seg.tokens[i]
            if (current.isNotEmpty() && seg.tokenTimesMs[i] - seg.tokenTimesMs[current.last()] > gapSplitMs) {
                sentences.add(current)
                current = ArrayList()
            }
            current.add(i)
            if (endsWithTerminator(tok)) {
                val nextTok = if (i + 1 < n) seg.tokens[i + 1] else null
                val soFar = joinTokens(seg.tokens, current)
                val isDecimal = soFar.endsWith(".") &&
                    soFar.length >= 2 &&
                    soFar[soFar.length - 2].isDigit() &&
                    nextTok != null &&
                    nextTok.isNotEmpty() &&
                    nextTok[0].isDigit()
                val isEllipsisContinuation = tok.trimEnd().endsWith(".") && nextTok != null && nextTok.trim() == "."
                if (!isDecimal && !isEllipsisContinuation && !isAbbreviationDot(soFar)) {
                    while (i + 1 < n && isClosingMark(seg.tokens[i + 1])) {
                        i += 1
                        current.add(i)
                    }
                    sentences.add(current)
                    current = ArrayList()
                }
            }
            i += 1
        }
        if (current.isNotEmpty()) sentences.add(current)
        val out = ArrayList<List<Int>>(sentences.size)
        for (sentence in sentences) {
            splitOverlongInto(seg, sentence, out)
        }
        return out
    }

    private fun splitOverlongInto(
        seg: EnglishTranscribedSegment,
        sentence: List<Int>,
        out: MutableList<List<Int>>,
    ) {
        val span = seg.tokenTimesMs[sentence.last()] - seg.tokenTimesMs[sentence.first()]
        if (span <= maxCueMs || sentence.size < 4) {
            out.add(sentence)
            return
        }
        val lo = sentence.size / 4
        val hi = (sentence.size * 3) / 4
        var bestAt = -1
        var bestGap = -1L
        for (k in lo until hi) {
            if (k + 1 >= sentence.size) break
            val gap = seg.tokenTimesMs[sentence[k + 1]] - seg.tokenTimesMs[sentence[k]]
            if (gap > bestGap) {
                bestGap = gap
                bestAt = k
            }
        }
        if (bestAt < 0) {
            out.add(sentence)
            return
        }
        splitOverlongInto(seg, sentence.subList(0, bestAt + 1), out)
        splitOverlongInto(seg, sentence.subList(bestAt + 1, sentence.size), out)
    }

    private fun joinTokens(tokens: List<String>, indices: List<Int>): String {
        val sb = StringBuilder(indices.size * 4)
        for (idx in indices) sb.append(tokens[idx])
        return sb.toString().trim()
    }

    companion object {
        private val sentenceTerminators = setOf('.', '!', '?', '…', '‥', '。', '！', '？')
        private val closingMarks = setOf("\"", "”", "’", "'", ")", "]", "»", "」", "』", "）")
        private val dotAbbreviations = setOf(
            "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "mt", "no", "vs", "etc",
            "rev", "gen", "col", "lt", "sgt", "capt", "maj", "hon", "esq",
            "inc", "ltd", "co", "corp", "dept", "vol", "ch", "fig",
            "e.g", "i.e", "u.s", "u.k", "a.m", "p.m",
        )
        private val punctuationOnlyRegex = Regex("^[\\s.,!?;:'\"“”‘’()\\[\\]{}…‥\\-—–~·•。！？、]+$")
        private val nonSpokenRegex = Regex("[\\s\\p{P}\\p{S}]")

        internal fun endsWithTerminator(token: String): Boolean {
            val trimmed = token.trimEnd()
            return trimmed.isNotEmpty() && trimmed.last() in sentenceTerminators
        }

        internal fun isClosingMark(token: String): Boolean = token.trim() in closingMarks

        internal fun isAbbreviationDot(sentenceSoFar: String): Boolean {
            val s = sentenceSoFar.trimEnd()
            if (!s.endsWith('.')) return false
            val body = s.substring(0, s.length - 1)
            val cut = body.indexOfLast { it.isWhitespace() }
            val rawWord = (if (cut < 0) body else body.substring(cut + 1)).trim()
            val word = rawWord.trimStart('"', '“', '‘', '\'', '(', '[')
            if (word.isEmpty()) return false
            if (word.length == 1 && word[0].isUpperCase()) return true
            return word.lowercase(Locale.ROOT) in dotAbbreviations
        }
    }
}
