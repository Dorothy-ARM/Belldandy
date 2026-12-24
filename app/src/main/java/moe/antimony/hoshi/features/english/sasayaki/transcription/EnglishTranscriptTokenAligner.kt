package moe.antimony.hoshi.features.english.sasayaki.transcription

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.epub.isReaderMatchableCodePoint
import moe.antimony.hoshi.features.sasayaki.SasayakiEnglishProjection
import moe.antimony.hoshi.features.sasayaki.englishChapters

/**
 * Nakuru-inspired word-stream EPUB aligner for on-device English audiobook transcription.
 *
 * Instead of splitting noisy ASR output into rigid SRT cues and fuzzy-matching cue-by-cue,
 * this aligner:
 * 1. Projects the EPUB once into reversible publication text + exact reader matchable offsets
 *    (`isReaderMatchableCodePoint()`), guaranteeing 100% WebView DOM highlight fidelity.
 * 2. Extracts timestamped word streams directly from `EnglishTranscribedSegment` token emissions.
 * 3. Finds globally monotonic anchors across the entire book using unique 3-gram/4-gram phrases
 *    plus weighted Longest Increasing Subsequence (handling intro credits, large chapter skips,
 *    and wrong-book rejection cleanly in O(K log K)).
 * 4. Runs bounded Myers word-diff between consecutive anchors to map exact words and short
 *    in-context substitutions while leaving unvoiced omitted passages (such as Full-Cast omitted
 *    narrator tags) untimed instead of hallucinating timestamps.
 * 5. Emits publication-clean EPUB text in each `SasayakiMatch` with calibrated, monotonic,
 *    non-overlapping timestamps.
 */
internal class EnglishTranscriptTokenAligner(
    book: EpubBook,
    checkCancellation: () -> Unit = {},
) {
    private data class BookWord(
        val norm: String,
        val chapterIndex: Int,
        val matchStart: Int,
        val matchEnd: Int,
        val visStart: Int,
        val visEnd: Int,
        val startsBlock: Boolean,
        val endsSentence: Boolean,
        val endsClause: Boolean,
    )

    private data class BookUnit(
        val chapterIndex: Int,
        val chapterVisible: String,
        val chapterMatchCount: Int,
        val wordStart: Int,
        val wordEnd: Int,
    )

    private data class SpeechWord(
        val norm: String,
        val startSec: Double,
        val endSec: Double,
        val segRawStartSec: Double,
        val segRawEndSec: Double,
        val segIndex: Int,
    )

    private data class WordTiming(
        val startSec: Double,
        val endSec: Double,
        val exact: Boolean,
        val segRawStartSec: Double,
        val segRawEndSec: Double,
    )

    private data class Anchor(
        val speech: Int,
        val book: Int,
    )

    private val bookWords: List<BookWord>
    private val bookUnits: List<BookUnit>
    private val unique3Grams: HashMap<Long, Int>
    private val unique4Grams: HashMap<Long, Int>

    val isEmpty: Boolean get() = bookWords.isEmpty()

    init {
        val words = ArrayList<BookWord>(16_384)
        val units = ArrayList<BookUnit>(4_096)

        for ((chapterIndex, rawChapter) in englishChapters(book)) {
            checkCancellation()
            val visible = SasayakiEnglishProjection.extractVisibleChapterText(rawChapter)
            val chapterStartWord = words.size
            val chapterMatchCount = extractBookWords(chapterIndex, visible, words)
            val chapterEndWord = words.size
            if (chapterEndWord > chapterStartWord && chapterMatchCount > 0) {
                buildChapterUnits(
                    chapterIndex = chapterIndex,
                    visible = visible,
                    chapterMatchCount = chapterMatchCount,
                    words = words,
                    fromWord = chapterStartWord,
                    toWord = chapterEndWord,
                    out = units,
                )
            }
        }

        bookWords = words
        bookUnits = units
        unique3Grams = buildUniqueNgramIndex(words, n = 3, checkCancellation = checkCancellation)
        unique4Grams = buildUniqueNgramIndex(words, n = 4, checkCancellation = checkCancellation)
    }

    fun align(
        segments: List<EnglishTranscribedSegment>,
        finalPass: Boolean,
        checkCancellation: () -> Unit = {},
    ): SasayakiMatchData {
        checkCancellation()
        if (segments.isEmpty() || bookWords.isEmpty()) {
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }

        val speechWords = extractSpeechWords(segments, checkCancellation)
        if (speechWords.isEmpty()) {
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }

        val anchors = findGlobalAnchors(speechWords, checkCancellation)
        if (anchors.isEmpty()) {
            val fallback = tryShortBookAlignment(speechWords, checkCancellation)
            if (fallback != null) return fallback
            return SasayakiMatchData(emptyList(), countNonEmptySegments(segments), SasayakiMatchSource.Transcription)
        }

        val timings = arrayOfNulls<WordTiming>(bookWords.size)
        val matchedSpeechMask = BooleanArray(speechWords.size)

        // Seed exact anchor word hits first.
        for (anchor in anchors) {
            val maxSpan = min(3, min(speechWords.size - anchor.speech, bookWords.size - anchor.book))
            for (k in 0 until maxSpan) {
                val sIdx = anchor.speech + k
                val bIdx = anchor.book + k
                if (speechWords[sIdx].norm == bookWords[bIdx].norm) {
                    val sw = speechWords[sIdx]
                    timings[bIdx] = WordTiming(
                        startSec = sw.startSec,
                        endSec = sw.endSec,
                        exact = true,
                        segRawStartSec = sw.segRawStartSec,
                        segRawEndSec = sw.segRawEndSec,
                    )
                    matchedSpeechMask[sIdx] = true
                }
            }
        }

        // Align head before first anchor (bounded to local chapter opening / intro tail).
        val firstAnchor = anchors.first()
        if (firstAnchor.speech > 0 && firstAnchor.book > 0) {
            val headBookStart = max(0, firstAnchor.book - min(EDGE_WINDOW_WORDS, firstAnchor.speech + 24))
            val headSpeechStart = max(0, firstAnchor.speech - min(EDGE_WINDOW_WORDS, (firstAnchor.book - headBookStart) + 24))
            alignSpan(
                speechWords = speechWords,
                sStart = headSpeechStart,
                sEnd = firstAnchor.speech,
                bStart = headBookStart,
                bEnd = firstAnchor.book,
                timings = timings,
                matchedSpeechMask = matchedSpeechMask,
                checkCancellation = checkCancellation,
            )
        }

        // Align between consecutive anchors.
        for (i in 0 until anchors.lastIndex) {
            if ((i and 63) == 0) checkCancellation()
            val cur = anchors[i]
            val next = anchors[i + 1]
            val sStart = cur.speech + 1
            val sEnd = next.speech
            val bStart = cur.book + 1
            val bEnd = next.book
            if (sStart >= sEnd || bStart >= bEnd) continue

            val ds = sEnd - sStart
            val db = bEnd - bStart
            if (ds <= MAX_GAP_WORDS && db <= MAX_GAP_WORDS &&
                db <= max(SKIP_ASYMMETRY_FLOOR, ds * SKIP_ASYMMETRY_RATIO) &&
                ds <= max(SKIP_ASYMMETRY_FLOOR, db * SKIP_ASYMMETRY_RATIO)
            ) {
                alignSpan(
                    speechWords = speechWords,
                    sStart = sStart,
                    sEnd = sEnd,
                    bStart = bStart,
                    bEnd = bEnd,
                    timings = timings,
                    matchedSpeechMask = matchedSpeechMask,
                    checkCancellation = checkCancellation,
                )
            } else {
                // Large chapter skip or long non-book interlude: align only bounded edges next
                // to each confirmed anchor so skipped chapters never get bridged falsely.
                val headLen = min(EDGE_WINDOW_WORDS, min(ds, db))
                if (headLen > 0) {
                    alignSpan(
                        speechWords = speechWords,
                        sStart = sStart,
                        sEnd = min(sEnd, sStart + headLen),
                        bStart = bStart,
                        bEnd = min(bEnd, bStart + headLen),
                        timings = timings,
                        matchedSpeechMask = matchedSpeechMask,
                        checkCancellation = checkCancellation,
                    )
                }
                val tailLen = min(EDGE_WINDOW_WORDS, min(ds - headLen, db - headLen))
                if (tailLen > 0) {
                    alignSpan(
                        speechWords = speechWords,
                        sStart = sEnd - tailLen,
                        sEnd = sEnd,
                        bStart = bEnd - tailLen,
                        bEnd = bEnd,
                        timings = timings,
                        matchedSpeechMask = matchedSpeechMask,
                        checkCancellation = checkCancellation,
                    )
                }
            }
        }

        // Align tail after last anchor (bounded to trailing end-of-chapter / end-of-book words).
        val lastAnchor = anchors.last()
        val tailSpeechStart = lastAnchor.speech + 1
        val tailBookStart = lastAnchor.book + 1
        if (tailSpeechStart < speechWords.size && tailBookStart < bookWords.size) {
            val remSpeech = speechWords.size - tailSpeechStart
            val remBook = bookWords.size - tailBookStart
            val tailSpeechEnd = tailSpeechStart + min(remSpeech, min(EDGE_WINDOW_WORDS, remBook + 24))
            val tailBookEnd = tailBookStart + min(remBook, min(EDGE_WINDOW_WORDS, remSpeech + 24))
            alignSpan(
                speechWords = speechWords,
                sStart = tailSpeechStart,
                sEnd = tailSpeechEnd,
                bStart = tailBookStart,
                bEnd = tailBookEnd,
                timings = timings,
                matchedSpeechMask = matchedSpeechMask,
                checkCancellation = checkCancellation,
            )
        }

        // Global book-match coherence check (wrong-book rejection).
        var exactBookWords = 0
        for (t in timings) {
            if (t?.exact == true) exactBookWords += 1
        }
        if (!passesCoherenceGate(exactBookWords, speechWords.size, bookWords.size, finalPass)) {
            return SasayakiMatchData(emptyList(), countNonEmptySegments(segments), SasayakiMatchSource.Transcription)
        }

        val matches = emitMatches(timings, checkCancellation)
        if (matches.isEmpty()) {
            return SasayakiMatchData(emptyList(), countNonEmptySegments(segments), SasayakiMatchSource.Transcription)
        }

        val unmatchedSegments = countUnmatchedSegments(segments, speechWords, matchedSpeechMask)
        return SasayakiMatchData(
            matches = matches,
            unmatched = unmatchedSegments,
            source = SasayakiMatchSource.Transcription,
        )
    }

    private fun tryShortBookAlignment(
        speechWords: List<SpeechWord>,
        checkCancellation: () -> Unit,
    ): SasayakiMatchData? {
        // Tiny synthetic/test books (< 250 words) where every 3-gram might repeat or speech is short.
        if (bookWords.size > 250 || speechWords.size > 300) return null
        val timings = arrayOfNulls<WordTiming>(bookWords.size)
        val matchedSpeechMask = BooleanArray(speechWords.size)
        alignSpan(
            speechWords = speechWords,
            sStart = 0,
            sEnd = speechWords.size,
            bStart = 0,
            bEnd = bookWords.size,
            timings = timings,
            matchedSpeechMask = matchedSpeechMask,
            checkCancellation = checkCancellation,
        )
        var exactCount = 0
        for (t in timings) {
            if (t?.exact == true) exactCount += 1
        }
        val minRequired = min(4, min(speechWords.size, bookWords.size)).coerceAtLeast(1)
        if (exactCount < minRequired || exactCount * 3 < min(speechWords.size, bookWords.size)) {
            return null
        }
        val matches = emitMatches(timings, checkCancellation)
        if (matches.isEmpty()) return null
        return SasayakiMatchData(matches = matches, unmatched = 0, source = SasayakiMatchSource.Transcription)
    }

    private fun passesCoherenceGate(
        exactBookWords: Int,
        speechWordCount: Int,
        bookWordCount: Int,
        finalPass: Boolean,
    ): Boolean {
        if (exactBookWords == 0) return false
        val referenceWords = min(speechWordCount, bookWordCount)
        if (referenceWords <= 12) {
            return exactBookWords >= min(4, referenceWords) && exactBookWords * 3 >= referenceWords
        }
        if (finalPass) {
            val minExact = max(8, (referenceWords * 0.08).toInt())
            return exactBookWords >= minExact
        }
        // Incremental pass during live playback may include opening credits before Chapter 1.
        val minExact = max(6, (referenceWords * 0.06).toInt())
        return exactBookWords >= minExact
    }

    private fun findGlobalAnchors(
        speechWords: List<SpeechWord>,
        checkCancellation: () -> Unit,
    ): List<Anchor> {
        val n = speechWords.size
        if (n < 3 || bookWords.size < 3) return emptyList()

        val rawHits = ArrayList<Anchor>(n / 2 + 16)
        var i = 0
        while (i + 3 <= n) {
            if ((i and 255) == 0) checkCancellation()
            val h3 = ngramHash3(speechWords[i].norm, speechWords[i + 1].norm, speechWords[i + 2].norm)
            val b3 = unique3Grams[h3]
            if (b3 != null && b3 >= 0 && matchesNgram(speechWords, i, b3, 3)) {
                rawHits.add(Anchor(i, b3))
                i += 1
                continue
            }
            if (i + 4 <= n) {
                val h4 = ngramHash4(
                    speechWords[i].norm,
                    speechWords[i + 1].norm,
                    speechWords[i + 2].norm,
                    speechWords[i + 3].norm,
                )
                val b4 = unique4Grams[h4]
                if (b4 != null && b4 >= 0 && matchesNgram(speechWords, i, b4, 4)) {
                    rawHits.add(Anchor(i, b4))
                }
            }
            i += 1
        }
        if (rawHits.isEmpty()) return emptyList()

        // Patience-sorting Longest Increasing Subsequence over book index (strictly increasing in both).
        val lis = longestIncreasingSubsequence(rawHits, checkCancellation)
        if (lis.isEmpty()) return emptyList()

        // Filter isolated random outlier hits using local slope consistency so a single accidental
        // 3-gram collision in intro/outro credits never pulls an anchor into the wrong chapter.
        if (lis.size <= 2) {
            return if (lis.size == 2 && isConsistentPair(lis[0], lis[1])) lis else emptyList()
        }
        val filtered = ArrayList<Anchor>(lis.size)
        for (idx in lis.indices) {
            val cur = lis[idx]
            var supported = false
            val lo = max(0, idx - 6)
            val hi = min(lis.lastIndex, idx + 6)
            for (j in lo..hi) {
                if (j == idx) continue
                val other = lis[j]
                if (if (j < idx) isConsistentPair(other, cur) else isConsistentPair(cur, other)) {
                    supported = true
                    break
                }
            }
            if (supported) filtered.add(cur)
        }
        return filtered
    }

    private fun isConsistentPair(a: Anchor, b: Anchor): Boolean {
        val ds = b.speech - a.speech
        val db = b.book - a.book
        if (ds <= 0 || db <= 0) return false
        if (ds > 220 || db > 280) return false
        val tol = max(25, (max(ds, db) * 0.45).toInt())
        return abs(db - ds) <= tol
    }

    private fun longestIncreasingSubsequence(
        hits: List<Anchor>,
        checkCancellation: () -> Unit,
    ): List<Anchor> {
        val m = hits.size
        val tailIndices = IntArray(m)
        val prev = IntArray(m) { -1 }
        var len = 0
        for (idx in 0 until m) {
            if ((idx and 511) == 0) checkCancellation()
            val targetBook = hits[idx].book
            var lo = 0
            var hi = len
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (hits[tailIndices[mid]].book < targetBook) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            if (lo > 0) prev[idx] = tailIndices[lo - 1]
            tailIndices[lo] = idx
            if (lo == len) len += 1
        }
        if (len == 0) return emptyList()
        val out = ArrayList<Anchor>(len)
        var cur = tailIndices[len - 1]
        while (cur >= 0) {
            out.add(hits[cur])
            cur = prev[cur]
        }
        out.reverse()
        return out
    }

    private fun alignSpan(
        speechWords: List<SpeechWord>,
        sStart: Int,
        sEnd: Int,
        bStart: Int,
        bEnd: Int,
        timings: Array<WordTiming?>,
        matchedSpeechMask: BooleanArray,
        checkCancellation: () -> Unit,
    ) {
        val n = sEnd - sStart
        val m = bEnd - bStart
        if (n <= 0 || m <= 0) return

        // Fast path: identical word sequence.
        if (n == m) {
            var allSame = true
            for (k in 0 until n) {
                if (speechWords[sStart + k].norm != bookWords[bStart + k].norm) {
                    allSame = false
                    break
                }
            }
            if (allSame) {
                for (k in 0 until n) {
                    val sw = speechWords[sStart + k]
                    timings[bStart + k] = WordTiming(
                        startSec = sw.startSec,
                        endSec = sw.endSec,
                        exact = true,
                        segRawStartSec = sw.segRawStartSec,
                        segRawEndSec = sw.segRawEndSec,
                    )
                    matchedSpeechMask[sStart + k] = true
                }
                return
            }
        }

        val maxD = min(n + m, MAX_MYERS_EDIT_DISTANCE)
        val pairs = myersAlignWords(speechWords, sStart, n, bStart, m, maxD, checkCancellation)
        if (pairs == null) {
            // Span edit distance exceeded budget (e.g. heavily abridged section): fall back to
            // greedy forward exact matching within a narrow diagonal band.
            greedyBandAlign(speechWords, sStart, sEnd, bStart, bEnd, timings, matchedSpeechMask)
            return
        }

        // Apply exact matches first and record substitution hunks between exact matches.
        var prevS = sStart - 1
        var prevB = bStart - 1
        for (p in pairs.indices) {
            val sIdx = sStart + (pairs[p] ushr 32).toInt()
            val bIdx = bStart + (pairs[p] and 0xFFFF_FFFFL).toInt()
            val sw = speechWords[sIdx]
            timings[bIdx] = WordTiming(
                startSec = sw.startSec,
                endSec = sw.endSec,
                exact = true,
                segRawStartSec = sw.segRawStartSec,
                segRawEndSec = sw.segRawEndSec,
            )
            matchedSpeechMask[sIdx] = true

            fillSubstitutionHunk(
                speechWords = speechWords,
                sFrom = prevS + 1,
                sTo = sIdx,
                bFrom = prevB + 1,
                bTo = bIdx,
                timings = timings,
                matchedSpeechMask = matchedSpeechMask,
            )
            prevS = sIdx
            prevB = bIdx
        }

        // Trailing hunk after the last exact match in this span (bounded to small substitutions).
        fillSubstitutionHunk(
            speechWords = speechWords,
            sFrom = prevS + 1,
            sTo = sEnd,
            bFrom = prevB + 1,
            bTo = bEnd,
            timings = timings,
            matchedSpeechMask = matchedSpeechMask,
        )
    }

    /**
     * Maps short substitution hunks (`sCount > 0 && bCount > 0`) — such as ASR misspellings
     * (`Faldemore` -> `Voldemort`, `Petruny` -> `Petunia`) or UK/US wording variants
     * (`sherbet lemon` <-> `lemon drop`) — linearly across the spoken hunk duration.
     *
     * Crucially, when `sCount == 0` (the audiobook omitted a narrator tag or clause), nothing is
     * filled so unvoiced passages are NOT falsely hallucinated into the timeline.
     */
    private fun fillSubstitutionHunk(
        speechWords: List<SpeechWord>,
        sFrom: Int,
        sTo: Int,
        bFrom: Int,
        bTo: Int,
        timings: Array<WordTiming?>,
        matchedSpeechMask: BooleanArray,
    ) {
        val sCount = sTo - sFrom
        val bCount = bTo - bFrom
        if (sCount <= 0 || bCount <= 0) return
        if (bCount > MAX_SUBSTITUTION_WORDS || sCount > MAX_SUBSTITUTION_WORDS) return
        // Reject wildly unbalanced hunks (e.g. 1 spoken filler word vs 10 omitted narration words).
        if (bCount > max(3, sCount * 3) || sCount > max(3, bCount * 3)) return
        // For multi-word hunks (>3 words), require character-bigram similarity so unrelated
        // music/noise hallucinations between anchors cannot falsely populate unvoiced book text.
        if (bCount > 3 || sCount > 3) {
            if (hunkBigramDice(speechWords, sFrom, sTo, bFrom, bTo) < MIN_LONG_HUNK_SIMILARITY) {
                return
            }
        }

        val firstSw = speechWords[sFrom]
        val lastSw = speechWords[sTo - 1]
        val hunkStart = firstSw.startSec
        val hunkEnd = max(hunkStart + 0.04, lastSw.endSec)
        val totalDur = hunkEnd - hunkStart
        // Do not stretch a short substitution across a multi-second silence/music gap.
        if (totalDur > max(4.0, bCount * 1.4)) return

        for (s in sFrom until sTo) matchedSpeechMask[s] = true
        for (k in 0 until bCount) {
            val bIdx = bFrom + k
            if (timings[bIdx] != null) continue
            val wStart = hunkStart + totalDur * k / bCount
            val wEnd = hunkStart + totalDur * (k + 1) / bCount
            timings[bIdx] = WordTiming(
                startSec = wStart,
                endSec = max(wStart + 0.02, wEnd),
                exact = false,
                segRawStartSec = firstSw.segRawStartSec,
                segRawEndSec = lastSw.segRawEndSec,
            )
        }
    }

    /**
     * Myers O(ND) diff returning packed `(relSpeechIdx << 32) | relBookIdx` exact-match pairs,
     * or null when edit distance exceeds [maxD].
     */
    private fun myersAlignWords(
        speechWords: List<SpeechWord>,
        sStart: Int,
        n: Int,
        bStart: Int,
        m: Int,
        maxD: Int,
        checkCancellation: () -> Unit,
    ): LongArray? {
        val offset = maxD
        val width = 2 * maxD + 1
        var v = IntArray(width)
        val trace = ArrayList<IntArray>(min(maxD + 1, 64))
        var foundD = -1

        search@ for (d in 0..maxD) {
            if ((d and 31) == 0) checkCancellation()
            val snapshot = IntArray(2 * d + 1)
            for (k in -d..d step 2) {
                val xStart = if (k == -d || (k != d && v[k - 1 + offset] < v[k + 1 + offset])) {
                    v[k + 1 + offset]
                } else {
                    v[k - 1 + offset] + 1
                }
                var x = xStart
                var y = x - k
                while (x < n && y < m && speechWords[sStart + x].norm == bookWords[bStart + y].norm) {
                    x += 1
                    y += 1
                }
                v[k + offset] = x
                snapshot[k + d] = x
                if (x >= n && y >= m) {
                    foundD = d
                    trace.add(snapshot)
                    break@search
                }
            }
            trace.add(snapshot)
        }
        if (foundD < 0) return null

        // Backtrack diagonal snake matches.
        val matches = LongArray(min(n, m))
        var matchCount = 0
        var x = n
        var y = m
        for (d in foundD downTo 1) {
            val prevV = trace[d - 1]
            val prevOffset = d - 1
            val k = x - y
            val prevK = if (k == -d || (k != d && prevV[k - 1 + prevOffset] < prevV[k + 1 + prevOffset])) {
                k + 1
            } else {
                k - 1
            }
            val prevX = prevV[prevK + prevOffset]
            val prevY = prevX - prevK
            while (x > prevX && y > prevY) {
                x -= 1
                y -= 1
                matches[matchCount++] = (x.toLong() shl 32) or (y.toLong() and 0xFFFF_FFFFL)
            }
            x = prevX
            y = prevY
        }
        while (x > 0 && y > 0) {
            x -= 1
            y -= 1
            matches[matchCount++] = (x.toLong() shl 32) or (y.toLong() and 0xFFFF_FFFFL)
        }

        // Reverse into ascending order.
        val out = LongArray(matchCount)
        for (i in 0 until matchCount) {
            out[i] = matches[matchCount - 1 - i]
        }
        return out
    }

    private fun greedyBandAlign(
        speechWords: List<SpeechWord>,
        sStart: Int,
        sEnd: Int,
        bStart: Int,
        bEnd: Int,
        timings: Array<WordTiming?>,
        matchedSpeechMask: BooleanArray,
    ) {
        var bCursor = bStart
        for (s in sStart until sEnd) {
            val norm = speechWords[s].norm
            val limit = min(bEnd, bCursor + 12)
            for (b in bCursor until limit) {
                if (bookWords[b].norm == norm) {
                    val sw = speechWords[s]
                    timings[b] = WordTiming(
                        startSec = sw.startSec,
                        endSec = sw.endSec,
                        exact = true,
                        segRawStartSec = sw.segRawStartSec,
                        segRawEndSec = sw.segRawEndSec,
                    )
                    matchedSpeechMask[s] = true
                    bCursor = b + 1
                    break
                }
            }
        }
    }

    private fun emitMatches(
        timings: Array<WordTiming?>,
        checkCancellation: () -> Unit,
    ): List<SasayakiMatch> {
        val rawMatches = ArrayList<SasayakiMatch>(bookUnits.size)
        for (uIdx in bookUnits.indices) {
            if ((uIdx and 255) == 0) checkCancellation()
            val unit = bookUnits[uIdx]
            val unitLen = unit.wordEnd - unit.wordStart
            if (unitLen <= 0) continue

            // Partition unit into voiced sub-spans if an interior unvoiced gap (e.g. an omitted
            // Full-Cast mid-sentence narrator clause) exceeds MAX_INTERIOR_OMITTED_WORDS.
            var cursor = unit.wordStart
            while (cursor < unit.wordEnd) {
                while (cursor < unit.wordEnd && timings[cursor] == null) cursor += 1
                if (cursor >= unit.wordEnd) break
                val firstTimed = cursor
                var lastTimed = cursor
                var timedCount = 0
                var exactCount = 0
                var gapRun = 0
                var scan = cursor
                while (scan < unit.wordEnd) {
                    val t = timings[scan]
                    if (t != null) {
                        if (gapRun > MAX_INTERIOR_OMITTED_WORDS) break
                        gapRun = 0
                        lastTimed = scan
                        timedCount += 1
                        if (t.exact) exactCount += 1
                    } else {
                        gapRun += 1
                    }
                    scan += 1
                }
                cursor = lastTimed + 1

                val spanStartLimit = if (firstTimed == unit.wordStart) unit.wordStart else firstTimed
                val spanEndLimit = if (scan >= unit.wordEnd) unit.wordEnd else lastTimed + 1
                val subLen = spanEndLimit - spanStartLimit
                if (timedCount == 0 || subLen <= 0) continue

                // Require either an exact word hit inside the sub-span OR strong substitution support
                // anchored by nearby exact matches (recovers short proper-noun / UK-US utterances
                // while refusing unanchored noise).
                if (exactCount == 0) {
                    if (timedCount * 2 < subLen) continue
                    if (!hasLocalExactSupport(timings, spanStartLimit, spanEndLimit)) continue
                }

                // Snap only tiny non-tag edge drops (<= 1-2 words) to sentence boundaries;
                // never pull an unvoiced trailing dialogue tag ("said Harry", "he whispered")
                // across a clause/quote boundary back into the subtitle.
                val canSnapHead = firstTimed > unit.wordStart &&
                    firstTimed - unit.wordStart <= EDGE_SNAP_WORDS &&
                    !startsWithDialogueTag(unit.wordStart, firstTimed)
                val emitStartWord = if (canSnapHead) unit.wordStart else firstTimed

                val trailingUntimed = (spanEndLimit - 1) - lastTimed
                val canSnapTail = trailingUntimed > 0 &&
                    trailingUntimed <= EDGE_SNAP_WORDS &&
                    !bookWords[lastTimed].endsClause &&
                    !startsWithDialogueTag(lastTimed + 1, spanEndLimit)
                val emitEndWord = if (canSnapTail) spanEndLimit else lastTimed + 1

                val firstT = timings[firstTimed]!!
                val lastT = timings[lastTimed]!!

                val leadIn = if (emitStartWord == unit.wordStart) CUE_LEAD_IN_SEC else 0.06
                var startSec = max(0.0, firstT.startSec - leadIn)
                if (firstT.segRawStartSec in 0.0..firstT.startSec && firstT.startSec - firstT.segRawStartSec <= 0.35) {
                    startSec = min(startSec, firstT.segRawStartSec)
                }
                var endSec = max(startSec + MIN_CUE_DURATION_SEC, lastT.endSec + CUE_TAIL_PAD_SEC)
                if (lastT.segRawEndSec > lastT.endSec && lastT.segRawEndSec - lastT.endSec <= 0.35) {
                    endSec = max(endSec, lastT.segRawEndSec)
                }

                val wordCount = emitEndWord - emitStartWord
                val maxReasonableDur = max(4.0, 2.5 + wordCount * 1.1)
                if (endSec - startSec > maxReasonableDur) {
                    // Guard against an outlier timestamp inside a long unit stretching across a gap.
                    val trimmed = tightenTimedBounds(timings, emitStartWord, emitEndWord) ?: continue
                    startSec = trimmed.first
                    endSec = trimmed.second
                    if (endSec <= startSec || endSec - startSec > maxReasonableDur * 1.5) continue
                }

                val firstBookWord = bookWords[emitStartWord]
                val lastBookWord = bookWords[emitEndWord - 1]
                val matchStart = firstBookWord.matchStart
                val matchLength = lastBookWord.matchEnd - matchStart
                if (matchStart < 0 || matchLength <= 0 || matchStart + matchLength > unit.chapterMatchCount) continue

                val cleanText = extractDisplayText(
                    visible = unit.chapterVisible,
                    emitStartWord = emitStartWord,
                    emitEndWord = emitEndWord,
                    unitWordStart = unit.wordStart,
                    unitWordEnd = unit.wordEnd,
                )
                if (cleanText.isEmpty()) continue

                rawMatches.add(
                    SasayakiMatch(
                        id = "${unit.chapterIndex}-$matchStart",
                        startTime = startSec,
                        endTime = endSec,
                        text = cleanText,
                        chapterIndex = unit.chapterIndex,
                        start = matchStart,
                        length = matchLength,
                    ),
                )
            }
        }

        if (rawMatches.isEmpty()) return emptyList()
        rawMatches.sortWith(compareBy<SasayakiMatch> { it.startTime }.thenBy { it.chapterIndex }.thenBy { it.start })

        // Enforce strictly non-overlapping, smooth cue transitions.
        val out = ArrayList<SasayakiMatch>(rawMatches.size)
        for (match in rawMatches) {
            var cur = match
            if (out.isNotEmpty()) {
                val prev = out.last()
                if (cur.startTime < prev.endTime) {
                    val midpoint = (prev.endTime + cur.startTime) * 0.5
                    val clampedPrevEnd = when {
                        cur.startTime > prev.startTime + 0.08 -> cur.startTime
                        midpoint > prev.startTime + 0.04 -> midpoint
                        else -> prev.endTime
                    }
                    out[out.lastIndex] = prev.copy(endTime = clampedPrevEnd)
                    if (cur.startTime < clampedPrevEnd) {
                        val newStart = clampedPrevEnd
                        val newEnd = max(newStart + 0.04, cur.endTime)
                        cur = cur.copy(startTime = newStart, endTime = newEnd)
                    }
                }
            }
            out.add(cur)
        }
        return out
    }

    private fun startsWithDialogueTag(fromWord: Int, toWord: Int): Boolean {
        if (fromWord >= toWord) return false
        for (w in fromWord until min(toWord, fromWord + 2)) {
            if (bookWords[w].norm in dialogueTagWords) return true
        }
        return false
    }

    private fun hunkBigramDice(
        speechWords: List<SpeechWord>,
        sFrom: Int,
        sTo: Int,
        bFrom: Int,
        bTo: Int,
    ): Double {
        val sText = buildString { for (i in sFrom until sTo) append(speechWords[i].norm) }
        val bText = buildString { for (i in bFrom until bTo) append(bookWords[i].norm) }
        if (sText.length < 2 || bText.length < 2) {
            return if (sText == bText) 1.0 else 0.0
        }
        val counts = HashMap<Int, Int>(sText.length)
        var sBigrams = 0
        for (i in 0 until sText.length - 1) {
            val key = (sText[i].code shl 16) or sText[i + 1].code
            counts[key] = (counts[key] ?: 0) + 1
            sBigrams += 1
        }
        var overlap = 0
        val bBigrams = bText.length - 1
        for (i in 0 until bBigrams) {
            val key = (bText[i].code shl 16) or bText[i + 1].code
            val rem = counts[key] ?: 0
            if (rem > 0) {
                overlap += 1
                counts[key] = rem - 1
            }
        }
        return (2.0 * overlap) / (sBigrams + bBigrams)
    }

    private fun hasLocalExactSupport(
        timings: Array<WordTiming?>,
        wordStart: Int,
        wordEnd: Int,
    ): Boolean {
        val lo = max(0, wordStart - 12)
        val hi = min(bookWords.size, wordEnd + 12)
        var exact = 0
        for (w in lo until hi) {
            if (timings[w]?.exact == true) exact += 1
        }
        return exact >= 3
    }

    private fun tightenTimedBounds(
        timings: Array<WordTiming?>,
        wordStart: Int,
        wordEnd: Int,
    ): Pair<Double, Double>? {
        val list = ArrayList<WordTiming>(wordEnd - wordStart)
        for (w in wordStart until wordEnd) {
            timings[w]?.let(list::add)
        }
        if (list.isEmpty()) return null
        var lo = 0
        var hi = list.lastIndex
        while (lo < hi && list[lo + 1].startSec - list[lo].endSec > 1.5) lo += 1
        while (hi > lo && list[hi].startSec - list[hi - 1].endSec > 1.5) hi -= 1
        val start = max(0.0, list[lo].startSec - CUE_LEAD_IN_SEC)
        val end = max(start + MIN_CUE_DURATION_SEC, list[hi].endSec + CUE_TAIL_PAD_SEC)
        return start to end
    }

    private fun extractDisplayText(
        visible: String,
        emitStartWord: Int,
        emitEndWord: Int,
        unitWordStart: Int,
        unitWordEnd: Int,
    ): String {
        val firstWord = bookWords[emitStartWord]
        val lastWord = bookWords[emitEndWord - 1]
        val leftBound = if (emitStartWord > unitWordStart) {
            bookWords[emitStartWord - 1].visEnd
        } else if (emitStartWord > 0 && bookWords[emitStartWord - 1].chapterIndex == firstWord.chapterIndex) {
            bookWords[emitStartWord - 1].visEnd
        } else {
            0
        }
        val rightBound = if (emitEndWord < unitWordEnd) {
            bookWords[emitEndWord].visStart
        } else if (emitEndWord < bookWords.size && bookWords[emitEndWord].chapterIndex == lastWord.chapterIndex) {
            bookWords[emitEndWord].visStart
        } else {
            visible.length
        }

        // Expand left to include attached opening quotes/brackets on the same block.
        var startPos = firstWord.visStart
        var scan = startPos
        while (scan > leftBound) {
            val prevCp = visible.codePointBefore(scan)
            val prevIdx = scan - Character.charCount(prevCp)
            if (prevCp == '\n'.code || prevCp == '\r'.code) break
            if (isOpeningPunctuation(prevCp)) {
                startPos = prevIdx
                scan = prevIdx
            } else if (Character.isWhitespace(prevCp)) {
                break
            } else {
                break
            }
        }

        // Expand right to include attached trailing sentence/clause punctuation & closing quotes.
        var endPos = lastWord.visEnd
        var rScan = endPos
        while (rScan < rightBound) {
            val cp = visible.codePointAt(rScan)
            val nextIdx = rScan + Character.charCount(cp)
            if (cp == '\n'.code || cp == '\r'.code) break
            if (isTrailingPunctuation(cp)) {
                endPos = nextIdx
                rScan = nextIdx
            } else {
                break
            }
        }

        val raw = visible.substring(startPos.coerceIn(0, visible.length), endPos.coerceIn(startPos, visible.length))
        val sb = StringBuilder(raw.length)
        var lastWasSpace = true
        for (ch in raw) {
            if (ch == '\n' || ch == '\r' || ch == '\t' || ch == ' ') {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            } else {
                sb.append(ch)
                lastWasSpace = false
            }
        }
        return sb.toString().trim()
    }

    private fun extractBookWords(
        chapterIndex: Int,
        visible: String,
        out: MutableList<BookWord>,
    ): Int {
        val len = visible.length
        var i = 0
        var matchIdx = 0
        var sawBlockBreak = true
        val normBuf = StringBuilder(24)

        var inWord = false
        var wordMatchStart = 0
        var wordMatchEnd = 0
        var wordVisStart = 0
        var wordVisEnd = 0
        var wordStartsBlock = false

        val initialCapacity = len / 5 + 16
        var rawCount = 0
        val tempNorms = ArrayList<String>(initialCapacity)
        var rMStart = IntArray(initialCapacity)
        var rMEnd = IntArray(initialCapacity)
        var rVStart = IntArray(initialCapacity)
        var rVEnd = IntArray(initialCapacity)
        var rBlock = BooleanArray(initialCapacity)

        fun ensureCapacity(needed: Int) {
            if (needed <= rMStart.size) return
            val grown = max(needed, rMStart.size * 2)
            rMStart = rMStart.copyOf(grown)
            rMEnd = rMEnd.copyOf(grown)
            rVStart = rVStart.copyOf(grown)
            rVEnd = rVEnd.copyOf(grown)
            rBlock = rBlock.copyOf(grown)
        }

        fun commitTempWord() {
            if (!inWord) return
            inWord = false
            val norm = normBuf.toString()
            normBuf.setLength(0)
            if (norm.isEmpty()) return
            ensureCapacity(rawCount + 1)
            tempNorms.add(norm)
            rMStart[rawCount] = wordMatchStart
            rMEnd[rawCount] = wordMatchEnd
            rVStart[rawCount] = wordVisStart
            rVEnd[rawCount] = wordVisEnd
            rBlock[rawCount] = wordStartsBlock
            rawCount += 1
        }

        while (i < len) {
            val cp = visible.codePointAt(i)
            val charLen = Character.charCount(cp)
            if (cp.isReaderMatchableCodePoint()) {
                if (!inWord) {
                    inWord = true
                    wordMatchStart = matchIdx
                    wordVisStart = i
                    wordStartsBlock = sawBlockBreak
                    sawBlockBreak = false
                }
                normBuf.appendCodePoint(Character.toLowerCase(cp))
                matchIdx += 1
                wordMatchEnd = matchIdx
                wordVisEnd = i + charLen
            } else {
                val isApostrophe = (cp == '\''.code || cp == '’'.code || cp == 'ʼ'.code)
                val nextIsMatchable = isApostrophe && inWord && (i + charLen < len) &&
                    visible.codePointAt(i + charLen).isReaderMatchableCodePoint()
                if (nextIsMatchable) {
                    // Keep contractions like "don't" and possessives like "farmer's" as one word
                    // ("dont", "farmers") while leaving hyphens split ("rusty-looking" -> "rusty", "looking").
                    wordVisEnd = i + charLen
                } else {
                    commitTempWord()
                    if (cp == '\n'.code) {
                        sawBlockBreak = true
                    }
                }
            }
            i += charLen
        }
        commitTempWord()

        for (w in 0 until rawCount) {
            val gapStart = rVEnd[w]
            val gapEnd = if (w + 1 < rawCount) rVStart[w + 1] else len
            val norm = tempNorms[w]
            var endsSentence = false
            var endsClause = false
            var p = gapStart
            while (p < gapEnd) {
                val cp = visible.codePointAt(p)
                p += Character.charCount(cp)
                when {
                    cp == '\n'.code -> endsSentence = true
                    cp == '!'.code || cp == '?'.code || cp == '…'.code || cp == '‥'.code -> endsSentence = true
                    cp == '.'.code -> {
                        if (!isAbbreviationWord(norm, visible, rVStart[w], rVEnd[w], gapStart, gapEnd)) {
                            endsSentence = true
                        }
                    }
                    cp == ','.code || cp == ';'.code || cp == ':'.code ||
                        cp == '—'.code || cp == '–'.code || cp == '”'.code || cp == '"'.code -> {
                        endsClause = true
                    }
                }
            }
            out.add(
                BookWord(
                    norm = norm,
                    chapterIndex = chapterIndex,
                    matchStart = rMStart[w],
                    matchEnd = rMEnd[w],
                    visStart = rVStart[w],
                    visEnd = rVEnd[w],
                    startsBlock = rBlock[w],
                    endsSentence = endsSentence || (w == rawCount - 1),
                    endsClause = endsClause && !endsSentence,
                ),
            )
        }
        return matchIdx
    }

    private fun buildChapterUnits(
        chapterIndex: Int,
        visible: String,
        chapterMatchCount: Int,
        words: List<BookWord>,
        fromWord: Int,
        toWord: Int,
        out: MutableList<BookUnit>,
    ) {
        var unitStart = fromWord
        for (w in fromWord until toWord) {
            val word = words[w]
            val atEnd = w == toWord - 1
            val nextStartsBlock = !atEnd && words[w + 1].startsBlock
            if (word.endsSentence || nextStartsBlock || atEnd) {
                emitSplitUnits(
                    chapterIndex = chapterIndex,
                    visible = visible,
                    chapterMatchCount = chapterMatchCount,
                    words = words,
                    start = unitStart,
                    end = w + 1,
                    out = out,
                )
                unitStart = w + 1
            }
        }
    }

    private fun emitSplitUnits(
        chapterIndex: Int,
        visible: String,
        chapterMatchCount: Int,
        words: List<BookWord>,
        start: Int,
        end: Int,
        out: MutableList<BookUnit>,
    ) {
        val len = end - start
        if (len <= 0) return
        if (len <= MAX_UNIT_WORDS) {
            out.add(BookUnit(chapterIndex, visible, chapterMatchCount, start, end))
            return
        }
        // Split very long sentences cleanly at clause boundaries near the middle.
        val mid = start + len / 2
        val lo = start + max(MIN_SPLIT_WORDS, len / 4)
        val hi = end - max(MIN_SPLIT_WORDS, len / 4)
        var bestSplit = -1
        var bestDist = Int.MAX_VALUE
        for (w in lo until hi) {
            if (words[w].endsClause) {
                val dist = abs(w + 1 - mid)
                if (dist < bestDist) {
                    bestDist = dist
                    bestSplit = w + 1
                }
            }
        }
        val cut = if (bestSplit > start && bestSplit < end) bestSplit else mid
        emitSplitUnits(chapterIndex, visible, chapterMatchCount, words, start, cut, out)
        emitSplitUnits(chapterIndex, visible, chapterMatchCount, words, cut, end, out)
    }

    private fun extractSpeechWords(
        segments: List<EnglishTranscribedSegment>,
        checkCancellation: () -> Unit,
    ): List<SpeechWord> {
        val ordered = segments.sortedBy { it.startMs }
        val out = ArrayList<SpeechWord>(ordered.size * 10)
        val normBuf = StringBuilder(24)

        for (segIdx in ordered.indices) {
            if ((segIdx and 127) == 0) checkCancellation()
            val seg = ordered[segIdx]
            val tokens = seg.tokens
            val times = seg.tokenTimesMs
            val endTimes = seg.tokenEndTimesMs
            if (tokens.isEmpty()) continue
            val rawStartSec = seg.rawStartMs / 1000.0
            val rawEndSec = seg.rawEndMs / 1000.0
            val segEndSec = seg.endMs / 1000.0

            var inWord = false
            var wordStartMs = 0L
            var wordLastTokenMs = 0L
            var wordExplicitEndMs = -1L

            fun flushSpeechWord(nextTokenMs: Long?) {
                if (!inWord) return
                inWord = false
                val norm = normBuf.toString()
                normBuf.setLength(0)
                if (norm.isEmpty()) return
                val startSec = wordStartMs / 1000.0
                val endMs = if (wordExplicitEndMs > wordStartMs) {
                    min(seg.endMs, wordExplicitEndMs)
                } else {
                    val fallbackEndMs = min(seg.endMs, wordLastTokenMs + 160L)
                    if (nextTokenMs != null && nextTokenMs > wordStartMs) {
                        min(fallbackEndMs, nextTokenMs)
                    } else {
                        max(wordLastTokenMs + EnglishAsrConstants.ENCODER_FRAME_MS, min(seg.rawEndMs, fallbackEndMs))
                    }
                }
                val endSec = max(startSec + 0.04, min(segEndSec, endMs / 1000.0))
                out.add(
                    SpeechWord(
                        norm = norm,
                        startSec = startSec,
                        endSec = endSec,
                        segRawStartSec = rawStartSec,
                        segRawEndSec = rawEndSec,
                        segIndex = segIdx,
                    ),
                )
                wordExplicitEndMs = -1L
            }

            for (ti in tokens.indices) {
                val tok = tokens[ti]
                val tokMs = times[ti]
                val tokEndMs = endTimes?.get(ti) ?: -1L
                if (tok.isEmpty()) continue

                var p = 0
                while (p < tok.length) {
                    val cp = tok.codePointAt(p)
                    val charLen = Character.charCount(cp)
                    if (cp.isReaderMatchableCodePoint()) {
                        if (!inWord) {
                            inWord = true
                            wordStartMs = tokMs
                            wordExplicitEndMs = tokEndMs
                        } else if (tokEndMs > wordExplicitEndMs) {
                            wordExplicitEndMs = tokEndMs
                        }
                        normBuf.appendCodePoint(Character.toLowerCase(cp))
                        wordLastTokenMs = tokMs
                    } else {
                        val isApostrophe = (cp == '\''.code || cp == '’'.code || cp == 'ʼ'.code)
                        if (isApostrophe && inWord) {
                            // Keep contractions unified ("don't" -> "dont", "I've" -> "ive").
                            wordLastTokenMs = tokMs
                            if (tokEndMs > wordExplicitEndMs) wordExplicitEndMs = tokEndMs
                        } else {
                            flushSpeechWord(nextTokenMs = tokMs)
                        }
                    }
                    p += charLen
                }
            }
            flushSpeechWord(nextTokenMs = null)
        }
        return out
    }

    private fun buildUniqueNgramIndex(
        words: List<BookWord>,
        n: Int,
        checkCancellation: () -> Unit,
    ): HashMap<Long, Int> {
        val count = words.size - n + 1
        if (count <= 0) return HashMap()
        val map = HashMap<Long, Int>((count * 4) / 3 + 16)
        for (i in 0 until count) {
            if ((i and 2047) == 0) checkCancellation()
            val hash = if (n == 3) {
                ngramHash3(words[i].norm, words[i + 1].norm, words[i + 2].norm)
            } else {
                ngramHash4(words[i].norm, words[i + 1].norm, words[i + 2].norm, words[i + 3].norm)
            }
            val existing = map[hash]
            if (existing == null) {
                map[hash] = i
            } else if (existing >= 0) {
                map[hash] = DUPLICATE_NGRAM
            }
        }
        return map
    }

    private fun matchesNgram(speechWords: List<SpeechWord>, sIdx: Int, bIdx: Int, n: Int): Boolean {
        if (bIdx < 0 || bIdx + n > bookWords.size || sIdx + n > speechWords.size) return false
        for (k in 0 until n) {
            if (speechWords[sIdx + k].norm != bookWords[bIdx + k].norm) return false
        }
        return true
    }

    private fun countNonEmptySegments(segments: List<EnglishTranscribedSegment>): Int =
        segments.count { it.tokens.isNotEmpty() }

    private fun countUnmatchedSegments(
        segments: List<EnglishTranscribedSegment>,
        speechWords: List<SpeechWord>,
        matchedSpeechMask: BooleanArray,
    ): Int {
        val matchedSeg = BooleanArray(segments.size)
        val hasWords = BooleanArray(segments.size)
        for (i in speechWords.indices) {
            val sIdx = speechWords[i].segIndex
            hasWords[sIdx] = true
            if (matchedSpeechMask[i]) matchedSeg[sIdx] = true
        }
        var unmatched = 0
        for (i in segments.indices) {
            if (hasWords[i] && !matchedSeg[i]) unmatched += 1
        }
        return unmatched
    }

    companion object {
        private const val DUPLICATE_NGRAM = -1
        private const val MAX_GAP_WORDS = 450
        private const val MAX_MYERS_EDIT_DISTANCE = 260
        private const val EDGE_WINDOW_WORDS = 96
        private const val SKIP_ASYMMETRY_FLOOR = 64
        private const val SKIP_ASYMMETRY_RATIO = 4
        private const val MAX_SUBSTITUTION_WORDS = 12
        private const val MIN_LONG_HUNK_SIMILARITY = 0.25
        private const val EDGE_SNAP_WORDS = 2
        private const val MAX_INTERIOR_OMITTED_WORDS = 3
        private const val MAX_UNIT_WORDS = 24
        private const val MIN_SPLIT_WORDS = 5
        private const val CUE_LEAD_IN_SEC = 0.08
        private const val CUE_TAIL_PAD_SEC = 0.12
        private const val MIN_CUE_DURATION_SEC = 0.28

        private val dialogueTagWords = setOf(
            "said", "asked", "replied", "answered", "whispered", "snapped", "shouted",
            "muttered", "murmured", "yelled", "cried", "called", "added", "continued",
            "exclaimed", "groaned", "sighed", "grunted", "barked", "roared", "hissed",
            "laughed", "chuckled", "breathed", "gasped", "stammered", "interrupted",
            "he", "she", "they",
        )

        private val dotAbbreviations = setOf(
            "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "mt", "no", "vs", "etc",
            "rev", "gen", "col", "lt", "sgt", "capt", "maj", "hon", "esq",
            "inc", "ltd", "co", "corp", "dept", "vol", "ch", "fig",
        )

        private fun isAbbreviationWord(
            norm: String,
            visible: String,
            visStart: Int,
            visEnd: Int,
            gapStart: Int,
            gapEnd: Int,
        ): Boolean {
            if (norm in dotAbbreviations) return true
            if (norm.length == 1 && visStart < visEnd && visible[visStart].isUpperCase()) {
                // Single uppercase initial like "J. K. Rowling" when followed by another word on same block.
                if (gapEnd < visible.length && !visible.substring(gapStart, gapEnd).contains('\n')) {
                    return true
                }
            }
            // Decimal number like 3.5
            if (norm.all(Char::isDigit) && gapEnd < visible.length && visible[gapEnd].isDigit() && gapEnd == gapStart + 1) {
                return true
            }
            return false
        }

        private fun isOpeningPunctuation(cp: Int): Boolean =
            cp == '"'.code || cp == '“'.code || cp == '\''.code || cp == '‘'.code ||
                cp == '('.code || cp == '['.code || cp == '«'.code || cp == '—'.code || cp == '–'.code

        private fun isTrailingPunctuation(cp: Int): Boolean =
            cp == '.'.code || cp == '!'.code || cp == '?'.code || cp == ','.code ||
                cp == ';'.code || cp == ':'.code || cp == '…'.code || cp == '‥'.code ||
                cp == '"'.code || cp == '”'.code || cp == '\''.code || cp == '’'.code ||
                cp == ')'.code || cp == ']'.code || cp == '»'.code || cp == '—'.code || cp == '–'.code

        private fun hashWord(word: String): Long {
            var h = -3750763034362895579L // FNV-1a 64-bit offset basis
            for (i in word.indices) {
                h = (h xor word[i].code.toLong()) * 1099511628211L
            }
            return h
        }

        private fun ngramHash3(w0: String, w1: String, w2: String): Long {
            var h = hashWord(w0)
            h = (h * -7046029254386353131L) xor hashWord(w1)
            h = (h * -7046029254386353131L) xor hashWord(w2)
            return h
        }

        private fun ngramHash4(w0: String, w1: String, w2: String, w3: String): Long {
            var h = ngramHash3(w0, w1, w2)
            h = (h * -7046029254386353131L) xor hashWord(w3)
            return h
        }
    }
}
