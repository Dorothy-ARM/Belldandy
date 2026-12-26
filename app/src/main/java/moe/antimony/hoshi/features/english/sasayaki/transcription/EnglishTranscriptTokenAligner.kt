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
        val first: SpeechWord,
        val last: SpeechWord = first,
        val exact: Boolean = true,
        val startSec: Double = first.startSec,
        val endSec: Double = last.endSec,
    )

    private data class Cue(val match: SasayakiMatch, val from: Int, val to: Int, val exact: Int, val timed: Int)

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
        acousticRefiner: EnglishAcousticGapRefiner? = null,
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
        val refiner = acousticRefiner.takeIf { finalPass }
        if (anchors.isEmpty()) {
            val fallback = tryShortBookAlignment(segments.size, speechWords, refiner, checkCancellation)
            if (fallback != null) return fallback
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }

        val timings = arrayOfNulls<WordTiming>(bookWords.size)

        // Anchor the start only. Overlapping n-grams can disagree on the last word
        // across an omitted clause. The intervening diff owns those words.
        for (anchor in anchors) {
            timings[anchor.book] = WordTiming(speechWords[anchor.speech])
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
                checkCancellation = checkCancellation,
            )
        }

        // Align between consecutive anchors. Defer large-skip edge recovery until after the
        // global coherence gate so edge recovery can never weaken wrong-book rejection.
        val largeSkipIndices = ArrayList<Int>()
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
                    checkCancellation = checkCancellation,
                )
            } else {
                largeSkipIndices.add(i)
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
                checkCancellation = checkCancellation,
            )
        }

        // Global book-match coherence check (wrong-book rejection).
        var exactBookWords = 0
        for (t in timings) {
            if (t?.exact == true) exactBookWords += 1
        }
        if (!passesCoherenceGate(exactBookWords, speechWords.size, bookWords.size, finalPass)) {
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }

        for (i in largeSkipIndices) {
            checkCancellation()
            val cur = anchors[i]
            val next = anchors[i + 1]
            alignLargeSkipGap(
                speechWords = speechWords,
                sStart = cur.speech + 1,
                sEnd = next.speech,
                bStart = cur.book + 1,
                bEnd = next.book,
                timings = timings,
                checkCancellation = checkCancellation,
            )
        }

        return finishAlignment(timings, segments.size, speechWords, refiner, checkCancellation)
    }

    private fun tryShortBookAlignment(
        segmentCount: Int,
        speechWords: List<SpeechWord>,
        refiner: EnglishAcousticGapRefiner?,
        checkCancellation: () -> Unit,
    ): SasayakiMatchData? {
        // Tiny synthetic/test books (< 250 words) where every 3-gram might repeat or speech is short.
        if (bookWords.size > 250 || speechWords.size > 300) return null
        val timings = arrayOfNulls<WordTiming>(bookWords.size)
        alignSpan(
            speechWords = speechWords,
            sStart = 0,
            sEnd = speechWords.size,
            bStart = 0,
            bEnd = bookWords.size,
            timings = timings,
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
        return finishAlignment(timings, segmentCount, speechWords, refiner, checkCancellation)
    }

    private fun finishAlignment(
        timings: Array<WordTiming?>,
        segmentCount: Int,
        speech: List<SpeechWord>,
        refiner: EnglishAcousticGapRefiner?,
        checkCancellation: () -> Unit,
    ): SasayakiMatchData {
        if (refiner != null) {
            val refined = optionalAcousticPass {
                val plans = planAcousticGaps(acousticGaps(timings, checkCancellation), checkCancellation)
                if (plans.isEmpty()) return@optionalAcousticPass null
                val hits = refiner.refine(plans, checkCancellation).associateBy { it.bookIndex }
                checkCancellation()
                if (hits.isEmpty()) return@optionalAcousticPass null
                val updated = timings.copyOf()
                val rejected = BooleanArray(timings.size)
                for (plan in plans) {
                    checkCancellation()
                    val ranges = plan.target.ranges.filter {
                        timings[it.bookIndex] == null || isolatedFunctionAnchor(timings, it.bookIndex)
                    }
                    if (ranges.none { it.bookIndex in hits }) continue
                    for (range in ranges) {
                        val index = range.bookIndex
                        val hit = hits[index]
                        if (hit == null) {
                            if (timings[index] == null) rejected[index] = true else updated[index] = null
                            continue
                        }
                        // VAD may have skipped the entire utterance. Do not claim an adjacent ASR segment.
                        val word = SpeechWord(bookWords[index].norm, hit.startSec, hit.endSec, hit.startSec, hit.endSec, -1)
                        updated[index] = WordTiming(word)
                    }
                }
                emitMatches(updated, segmentCount, speech, checkCancellation, rejected)
            }
            checkCancellation()
            if (refined != null && refined.matches.isNotEmpty()) return refined
        }
        return emitMatches(timings, segmentCount, speech, checkCancellation)
    }

    private fun isolatedFunctionAnchor(timings: Array<WordTiming?>, index: Int): Boolean =
        timings[index]?.exact == true && bookWords[index].norm in functionWords &&
            timings.getOrNull(index - 1)?.exact != true && timings.getOrNull(index + 1)?.exact != true

    private fun acousticGaps(timings: Array<WordTiming?>, checkCancellation: () -> Unit): List<AcousticGapCandidate> {
        val visible = bookUnits.associate { it.chapterIndex to it.chapterVisible }
        val gaps = ArrayList<AcousticGapCandidate>()
        var left = -1
        for (right in timings.indices) {
            if (right % 256 == 0) checkCancellation()
            val anchor = timings[right] ?: continue
            if (!anchor.exact || isolatedFunctionAnchor(timings, right)) continue
            val prev = left
            left = right
            if (prev < 0 || right - prev !in 2..MAX_GAP_WORDS) continue
            val start = timings[prev]!!.endSec
            if (anchor.startSec - start !in 0.45..24.0) continue
            val chapter = bookWords[prev].chapterIndex
            if (chapter != bookWords[right].chapterIndex) continue
            val interior = prev + 1 until right
            var untimedCount = 0
            var missingContent = false
            for (index in interior) {
                if (timings[index] != null) continue
                untimedCount++
                val key = bookWords[index].norm
                if (key !in functionWords && key !in dialogueTagWords) missingContent = true
            }
            if (!missingContent) continue
            val text = visible.getValue(chapter)
            val words = interior.map { i ->
                val word = bookWords[i]
                text.substring(word.visStart, word.visEnd)
            }
            gaps.add(AcousticGapCandidate(prev + 1, words, start, anchor.startSec, untimedCount))
        }
        return gaps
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

    private data class EdgeCandidate(
        val bFrom: Int,
        val speechStart: Int,
        val speechEnd: Int,
        val bookStart: Int,
        val bookEnd: Int,
        val score: Double,
        val timings: Array<WordTiming?>,
    )

    private fun alignLargeSkipGap(
        speechWords: List<SpeechWord>,
        sStart: Int,
        sEnd: Int,
        bStart: Int,
        bEnd: Int,
        timings: Array<WordTiming?>,
        checkCancellation: () -> Unit,
    ) {
        val left = evaluateEdgeCandidate(
            speechWords = speechWords,
            sStart = sStart,
            sEnd = sEnd,
            bStart = bStart,
            bEnd = bEnd,
            anchorAtEnd = false,
            checkCancellation = checkCancellation,
        )
        val right = evaluateEdgeCandidate(
            speechWords = speechWords,
            sStart = sStart,
            sEnd = sEnd,
            bStart = bStart,
            bEnd = bEnd,
            anchorAtEnd = true,
            checkCancellation = checkCancellation,
        )
        if (left == null && right == null) return
        if (left != null && right != null &&
            left.speechEnd <= right.speechStart &&
            left.bookEnd <= right.bookStart
        ) {
            commitEdgeCandidate(left, timings)
            commitEdgeCandidate(right, timings)
            return
        }
        val pickRight = right != null && (left == null || right.score >= left.score)
        if (pickRight) {
            val winner = requireNotNull(right)
            commitEdgeCandidate(winner, timings)
            if (sStart < winner.speechStart && bStart < winner.bookStart) {
                evaluateEdgeCandidate(
                    speechWords = speechWords,
                    sStart = sStart,
                    sEnd = winner.speechStart,
                    bStart = bStart,
                    bEnd = winner.bookStart,
                    anchorAtEnd = false,
                    checkCancellation = checkCancellation,
                )?.let { commitEdgeCandidate(it, timings) }
            }
        } else {
            val winner = requireNotNull(left)
            commitEdgeCandidate(winner, timings)
            if (winner.speechEnd < sEnd && winner.bookEnd < bEnd) {
                evaluateEdgeCandidate(
                    speechWords = speechWords,
                    sStart = winner.speechEnd,
                    sEnd = sEnd,
                    bStart = winner.bookEnd,
                    bEnd = bEnd,
                    anchorAtEnd = true,
                    checkCancellation = checkCancellation,
                )?.let { commitEdgeCandidate(it, timings) }
            }
        }
    }

    private fun evaluateEdgeCandidate(
        speechWords: List<SpeechWord>,
        sStart: Int,
        sEnd: Int,
        bStart: Int,
        bEnd: Int,
        anchorAtEnd: Boolean,
        checkCancellation: () -> Unit,
    ): EdgeCandidate? {
        val ds = sEnd - sStart
        val db = bEnd - bStart
        if (ds <= 0 || db <= 0) return null

        val sLen = min(ds, min(EDGE_WINDOW_WORDS, db + EDGE_SLACK_WORDS))
        val bLen = min(db, min(EDGE_WINDOW_WORDS, ds + EDGE_SLACK_WORDS))
        if (sLen <= 0 || bLen <= 0) return null

        val sFrom = if (anchorAtEnd) sEnd - sLen else sStart
        val sTo = if (anchorAtEnd) sEnd else sStart + sLen
        val bFrom = if (anchorAtEnd) bEnd - bLen else bStart
        val bTo = if (anchorAtEnd) bEnd else bStart + bLen

        val scratch = arrayOfNulls<WordTiming>(bLen)
        alignSpan(
            speechWords = speechWords,
            sStart = sFrom,
            sEnd = sTo,
            bStart = bFrom,
            bEnd = bTo,
            timings = scratch,
            checkCancellation = checkCancellation,
            timingsOffset = bFrom,
            requireSpellingEvidence = true,
        )

        fun speechIndexOf(word: SpeechWord): Int {
            for (idx in sFrom until sTo) {
                if (speechWords[idx] === word) return idx
            }
            return -1
        }

        // Prune disconnected matches far from the confirmed anchor so an isolated TOC/interlude
        // word across an unspoken gap is never absorbed. Multiple book words may legitimately share
        // the exact same speech span (e.g., joined ASR word "icecream" -> "Ice cream").
        if (!anchorAtEnd) {
            var lastKeptBook = -1
            var lastKeptFirst = sFrom - 1
            var lastKeptLast = sFrom - 1
            var hasKept = false
            var cut = false
            for (k in 0 until bLen) {
                val t = scratch[k] ?: continue
                if (cut) {
                    scratch[k] = null
                    continue
                }
                val sFirst = speechIndexOf(t.first)
                val sLast = speechIndexOf(t.last)
                val bookGap = k - lastKeptBook - 1
                val sharedSpan = hasKept && sFirst == lastKeptFirst && sLast == lastKeptLast
                val speechGap = when {
                    sFirst < 0 || sLast < sFirst -> Int.MAX_VALUE
                    sharedSpan -> 0
                    else -> sFirst - lastKeptLast - 1
                }
                if (bookGap > MAX_EDGE_ANCHOR_GAP || speechGap < 0 || speechGap > MAX_EDGE_ANCHOR_GAP) {
                    scratch[k] = null
                    cut = true
                } else {
                    lastKeptBook = k
                    lastKeptFirst = sFirst
                    lastKeptLast = sLast
                    hasKept = true
                }
            }
        } else {
            var nextKeptBook = bLen
            var nextKeptFirst = sTo
            var nextKeptLast = sTo
            var hasKept = false
            var cut = false
            for (k in bLen - 1 downTo 0) {
                val t = scratch[k] ?: continue
                if (cut) {
                    scratch[k] = null
                    continue
                }
                val sFirst = speechIndexOf(t.first)
                val sLast = speechIndexOf(t.last)
                val bookGap = nextKeptBook - k - 1
                val sharedSpan = hasKept && sFirst == nextKeptFirst && sLast == nextKeptLast
                val speechGap = when {
                    sFirst < 0 || sLast < sFirst -> Int.MAX_VALUE
                    sharedSpan -> 0
                    else -> nextKeptFirst - sLast - 1
                }
                if (bookGap > MAX_EDGE_ANCHOR_GAP || speechGap < 0 || speechGap > MAX_EDGE_ANCHOR_GAP) {
                    scratch[k] = null
                    cut = true
                } else {
                    nextKeptBook = k
                    nextKeptFirst = sFirst
                    nextKeptLast = sLast
                    hasKept = true
                }
            }
        }

        var minS = Int.MAX_VALUE
        var maxS = -1
        var minB = Int.MAX_VALUE
        var maxB = -1
        var exactContent = 0
        var exactFunc = 0
        var fuzzyContent = 0
        var fuzzyFunc = 0
        for (k in 0 until bLen) {
            val t = scratch[k] ?: continue
            val sFirst = speechIndexOf(t.first)
            val sLast = speechIndexOf(t.last)
            if (sFirst < 0 || sLast < sFirst) {
                scratch[k] = null
                continue
            }
            val bIdx = bFrom + k
            minS = min(minS, sFirst)
            maxS = max(maxS, sLast)
            minB = min(minB, bIdx)
            maxB = max(maxB, bIdx)
            val isFunc = bookWords[bIdx].norm in functionWords
            if (t.exact) {
                if (isFunc) exactFunc++ else exactContent++
            } else {
                if (isFunc) fuzzyFunc++ else fuzzyContent++
            }
        }
        val totalMatched = exactContent + exactFunc + fuzzyContent + fuzzyFunc
        if (totalMatched == 0 || minS > maxS || minB > maxB) return null
        // Reject a lone function word with no surrounding support.
        if (totalMatched == 1 && exactContent == 0 && fuzzyContent == 0) return null

        val anchorBookGap = if (!anchorAtEnd) minB - bFrom else (bTo - 1) - maxB
        val anchorSpeechGap = if (!anchorAtEnd) minS - sFrom else (sTo - 1) - maxS
        // A single isolated word separated from the anchor by an unaligned gap is too weak.
        if (totalMatched == 1 && (anchorBookGap > 1 || anchorSpeechGap > 1)) return null

        val score = exactContent * 2.0 +
            exactFunc * 0.6 +
            fuzzyContent * 1.1 +
            fuzzyFunc * 0.3 -
            anchorBookGap * 0.35 -
            anchorSpeechGap * 0.25
        if (score <= 0.0) return null

        return EdgeCandidate(
            bFrom = bFrom,
            speechStart = minS,
            speechEnd = maxS + 1,
            bookStart = minB,
            bookEnd = maxB + 1,
            score = score,
            timings = scratch,
        )
    }

    private fun commitEdgeCandidate(candidate: EdgeCandidate, timings: Array<WordTiming?>) {
        for (k in candidate.timings.indices) {
            val t = candidate.timings[k] ?: continue
            timings[candidate.bFrom + k] = t
        }
    }

    private fun alignSpan(
        speechWords: List<SpeechWord>,
        sStart: Int,
        sEnd: Int,
        bStart: Int,
        bEnd: Int,
        timings: Array<WordTiming?>,
        checkCancellation: () -> Unit,
        timingsOffset: Int = 0,
        requireSpellingEvidence: Boolean = false,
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
                    timings[bStart + k - timingsOffset] = WordTiming(sw)
                }
                return
            }
        }

        val maxD = min(n + m, MAX_MYERS_EDIT_DISTANCE)
        val pairs = myersAlignWords(speechWords, sStart, n, bStart, m, maxD, checkCancellation)
        if (pairs == null) {
            // Span edit distance exceeded budget (e.g. heavily abridged section): fall back to
            // greedy forward exact matching within a narrow diagonal band.
            greedyBandAlign(speechWords, sStart, sEnd, bStart, bEnd, timings, timingsOffset)
            return
        }

        preferContiguousRuns(pairs, speechWords, sStart, bStart, bEnd)

        // Apply exact matches first and record substitution hunks between exact matches.
        var prevS = sStart - 1
        var prevB = bStart - 1
        for (p in pairs.indices) {
            val sIdx = sStart + (pairs[p] ushr 32).toInt()
            val bIdx = bStart + (pairs[p] and 0xFFFF_FFFFL).toInt()
            val sw = speechWords[sIdx]
            timings[bIdx - timingsOffset] = WordTiming(sw)

            fillSubstitutionHunk(
                speechWords = speechWords,
                sFrom = prevS + 1,
                sTo = sIdx,
                bFrom = prevB + 1,
                bTo = bIdx,
                timings = timings,
                timingsOffset = timingsOffset,
                requireSpellingEvidence = requireSpellingEvidence,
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
            timingsOffset = timingsOffset,
            requireSpellingEvidence = requireSpellingEvidence,
        )
    }

    private fun sentenceBreak(b: Int) = bookWords[b].startsBlock || bookWords[b - 1].endsSentence

    private fun pause(left: SpeechWord, right: SpeechWord): Boolean {
        val threshold = if (left.segIndex == right.segIndex) 0.55 else 0.40
        return right.startSec - left.endSec >= threshold - 1e-9
    }

    // Myers can match a repeated word to an earlier, unspoken dialogue tag.
    // Slide it only within the gap between its two neighbours, never across a hit.
    private fun preferContiguousRuns(
        pairs: LongArray,
        speech: List<SpeechWord>,
        sStart: Int,
        bStart: Int,
        bEnd: Int,
    ) {
        fun run(s: Int, b: Int, step: Int): Int {
            for (k in 1..8) {
                val i = s + k * step
                val j = b + k * step
                if (i !in speech.indices || j !in bookWords.indices ||
                    sentenceBreak(max(j, j - step)) || speech[i].norm != bookWords[j].norm
                ) return k - 1
            }
            return 8
        }
        for (p in pairs.indices.reversed()) {
            val s = sStart + (pairs[p] ushr 32).toInt()
            val b = bStart + pairs[p].toInt()
            val next = if (p == pairs.lastIndex) bEnd else bStart + pairs[p + 1].toInt()
            val candidate = next - 1
            if (candidate <= b || bookWords[b].norm != bookWords[candidate].norm) continue
            if (run(s, candidate, 1) > run(s, b, -1)) {
                pairs[p] = ((s - sStart).toLong() shl 32) or (candidate - bStart).toLong()
            }
        }
    }

    private fun fillSubstitutionHunk(
        speechWords: List<SpeechWord>,
        sFrom: Int,
        sTo: Int,
        bFrom: Int,
        bTo: Int,
        timings: Array<WordTiming?>,
        timingsOffset: Int = 0,
        requireSpellingEvidence: Boolean = false,
    ) {
        val sCount = sTo - sFrom
        val bCount = bTo - bFrom
        if (sCount <= 0 || bCount <= 0) return
        val first = speechWords[sFrom]
        val last = speechWords[sTo - 1]
        val duration = last.endSec - first.startSec
        val size = max(sCount, bCount)
        val smaller = min(sCount, bCount)
        if (size > MAX_SUBSTITUTION_WORDS || size > smaller * 3) {
            rescueLocalWords(speechWords, sFrom, sTo, bFrom, bTo, timings, timingsOffset)
            return
        }
        val pauses = (sFrom + 1 until sTo).filter { pause(speechWords[it - 1], speechWords[it]) }
        val breaks = (bFrom + 1 until bTo).filter { sentenceBreak(it) }
        val continuous = pauses.isEmpty() && breaks.isEmpty()
        val expandingTag = bCount > sCount && (bFrom until bTo).any { bookWords[it].norm in dialogueTagWords }
        val supported = when {
            requireSpellingEvidence -> hunkSimilarity(speechWords, sFrom, sTo, bFrom, bTo, local = true) >= MIN_JOIN_SIMILARITY
            size <= 3 && sCount == bCount -> true
            expandingTag -> hunkSimilarity(speechWords, sFrom, sTo, bFrom, bTo) >= MIN_JOIN_SIMILARITY
            smaller == 1 -> hunkSimilarity(speechWords, sFrom, sTo, bFrom, bTo, local = true) >= MIN_JOIN_SIMILARITY
            size <= 3 && duration >= 0.12 * bCount -> true
            else -> hunkSimilarity(speechWords, sFrom, sTo, bFrom, bTo) >= MIN_LONG_HUNK_SIMILARITY
        }
        if (!continuous || !supported || duration !in 0.0..max(4.0, bCount * 1.4)) {
            if (smaller > 1 && (!continuous || !expandingTag)) {
                val split = findLocalSplit(speechWords, sFrom, sTo, bFrom, bTo, pauses, breaks, supported)
                if (split != null) {
                    fillSubstitutionHunk(
                        speechWords, sFrom, split.speech, bFrom, split.book, timings, timingsOffset, requireSpellingEvidence,
                    )
                    fillSubstitutionHunk(
                        speechWords, split.speech, sTo, split.book, bTo, timings, timingsOffset, requireSpellingEvidence,
                    )
                    return
                }
            }
            rescueLocalWords(speechWords, sFrom, sTo, bFrom, bTo, timings, timingsOffset)
            return
        }
        for (k in 0 until bCount) {
            timings[bFrom + k - timingsOffset] = if (sCount == bCount) {
                WordTiming(speechWords[sFrom + k], exact = false)
            } else {
                WordTiming(
                    first, last, exact = false,
                    startSec = first.startSec + duration * k / bCount,
                    endSec = first.startSec + duration * (k + 1) / bCount,
                )
            }
        }
    }

    // Cut on a pause or sentence break before allocating time. Without a boundary,
    // require independent spelling evidence on both sides of a rejected hunk.
    private fun findLocalSplit(
        speech: List<SpeechWord>,
        sFrom: Int,
        sTo: Int,
        bFrom: Int,
        bTo: Int,
        pauses: List<Int>,
        breaks: List<Int>,
        supported: Boolean,
    ): Anchor? {
        val continuous = pauses.isEmpty() && breaks.isEmpty()
        val speechCuts = pauses.ifEmpty { (sFrom + 1 until sTo).toList() }
        val bookCuts = breaks.ifEmpty { (bFrom + 1 until bTo).toList() }
        var best: Anchor? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in speechCuts) for (j in bookCuts) {
            val left = hunkSimilarity(speech, sFrom, i, bFrom, j, local = true)
            val right = hunkSimilarity(speech, i, sTo, j, bTo, local = true)
            if (continuous && min(left, right) < 0.15) continue
            if (!supported && (pauses.isEmpty() || breaks.isEmpty()) && left + right < 0.5) continue
            val balance = abs((i - sFrom).toDouble() / (sTo - sFrom) - (j - bFrom).toDouble() / (bTo - bFrom))
            val score = left + right - balance
            if (score > bestScore) {
                bestScore = score
                best = Anchor(i, j)
            }
        }
        return best
    }

    private data class LocalHit(val s: Int, val b: Int, val ds: Int, val db: Int, val similarity: Double)

    // Bounded weighted subsequence. Skips carry no timing. A joined word must stay
    // on one side of a speech pause and inside a single publication clause.
    private fun rescueLocalWords(
        speech: List<SpeechWord>,
        sFrom: Int,
        sTo: Int,
        bFrom: Int,
        bTo: Int,
        timings: Array<WordTiming?>,
        timingsOffset: Int = 0,
    ) {
        val n = sTo - sFrom
        val m = bTo - bFrom
        if (max(n, m) > EDGE_WINDOW_WORDS) return
        val score = Array(n + 1) { DoubleArray(m + 1) }
        val hits = Array(n + 1) { arrayOfNulls<LocalHit>(m + 1) }
        for (i in 1..n) for (j in 1..m) {
            val s = sFrom + i - 1
            val b = bFrom + j - 1
            score[i][j] = max(score[i - 1][j], score[i][j - 1])
            fun consider(ds: Int, db: Int, spoken: String, written: String) {
                val similarity = editSimilarity(spoken, written)
                if (similarity < MIN_JOIN_SIMILARITY || (min(spoken.length, written.length) < 3 && similarity < 0.65)) return
                val continues = i < n && j < m && !sentenceBreak(b + 1) &&
                    editSimilarity(speech[s + 1].norm, bookWords[b + 1].norm) >= 0.65
                val value = score[i - ds][j - db] + similarity - MIN_JOIN_SIMILARITY + if (continues) 0.15 else 0.0
                if (value > score[i][j]) {
                    score[i][j] = value
                    hits[i][j] = LocalHit(s + 1 - ds, b + 1 - db, ds, db, similarity)
                }
            }
            val spoken = speech[s].norm
            val written = bookWords[b].norm
            consider(1, 1, spoken, written)
            if (i > 1 && !pause(speech[s - 1], speech[s])) {
                consider(2, 1, speech[s - 1].norm + spoken, written)
            }
            if (j > 1 && !sentenceBreak(b) && !bookWords[b - 1].endsClause) {
                consider(1, 2, spoken, bookWords[b - 1].norm + written)
            }
        }

        var i = n
        var j = m
        val path = ArrayList<LocalHit>()
        while (i > 0 && j > 0) {
            val hit = hits[i][j]
            if (hit != null) {
                path.add(hit)
                i -= hit.ds
                j -= hit.db
            } else if (score[i][j] == score[i - 1][j]) {
                i--
            } else {
                j--
            }
        }
        fun supports(left: LocalHit, right: LocalHit): Boolean {
            val gap = left.b + left.db
            return left.s + left.ds == right.s && right.b - gap in 0..1 &&
                speech[right.s].startSec - speech[right.s - 1].endSec <= 1.2 &&
                (gap == right.b || bookWords[gap].norm in functionWords) &&
                (gap..right.b).none { sentenceBreak(it) } &&
                left.similarity + right.similarity >= 1.2
        }
        for ((k, hit) in path.withIndex()) {
            val paired = (k > 0 && supports(hit, path[k - 1])) ||
                (k < path.lastIndex && supports(path[k + 1], hit))
            val edge = (hit.s == sFrom && hit.b == bFrom) ||
                (hit.s + hit.ds == sTo && hit.b + hit.db == bTo)
            if (!paired) {
                val minimum = when {
                    edge && m > 1 && max(n, m) <= MAX_SUBSTITUTION_WORDS -> MIN_JOIN_SIMILARITY
                    edge -> 0.65
                    else -> 0.8
                }
                if (hit.similarity < minimum ||
                    (hit.b until hit.b + hit.db).all { bookWords[it].norm in functionWords }
                ) continue
            }
            val timing = WordTiming(speech[hit.s], speech[hit.s + hit.ds - 1], exact = false)
            for (b in hit.b until hit.b + hit.db) timings[b - timingsOffset] = timing
        }
    }

    private fun editSimilarity(a: String, b: String, orderedLetters: Boolean = false): Double {
        val length = max(a.length, b.length)
        if (length > 32 || min(a.length, b.length) * 2 < length) return 0.0
        // For noisy joined fragments, count a replacement as a deletion plus an
        // insertion. Normalizing by both lengths then scores the common subsequence.
        val subsequence = orderedLetters && min(a.length, b.length) >= 4
        val row = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            var diagonal = row[0]
            row[0] = i + 1
            for (j in b.indices) {
                val old = row[j + 1]
                row[j + 1] = if (a[i] == b[j]) diagonal else {
                    1 + minOf(if (subsequence) diagonal + 1 else diagonal, old, row[j])
                }
                diagonal = old
            }
        }
        return 1.0 - row.last().toDouble() / (if (subsequence) a.length + b.length else length)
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
        timingsOffset: Int = 0,
    ) {
        var bCursor = bStart
        for (s in sStart until sEnd) {
            val norm = speechWords[s].norm
            val limit = min(bEnd, bCursor + 12)
            for (b in bCursor until limit) {
                if (bookWords[b].norm == norm) {
                    val sw = speechWords[s]
                    timings[b - timingsOffset] = WordTiming(sw)
                    bCursor = b + 1
                    break
                }
            }
        }
    }

    private fun emitMatches(
        timings: Array<WordTiming?>,
        segmentCount: Int,
        speech: List<SpeechWord>,
        checkCancellation: () -> Unit,
        rejected: BooleanArray? = null,
    ): SasayakiMatchData {
        val rawMatches = ArrayList<Cue>(bookUnits.size)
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
                    if (rejected?.get(scan) == true) break
                    val t = timings[scan]
                    if (t != null) {
                        if (gapRun > MAX_INTERIOR_OMITTED_WORDS ||
                            (gapRun > 0 && startsWithDialogueTag(scan - gapRun, scan))
                        ) break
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

                val spanEndLimit = if (scan >= unit.wordEnd) unit.wordEnd else lastTimed + 1
                val subLen = spanEndLimit - firstTimed
                if (timedCount == 0 || subLen <= 0) continue

                if (timedCount == 1 && bookWords[firstTimed].norm in functionWords) continue
                val firstT = timings[firstTimed]!!
                val lastT = timings[lastTimed]!!
                if (unitLen <= 6 && startsWithDialogueTag(unit.wordStart, unit.wordEnd) &&
                    !bookWords[unit.wordStart].endsClause
                ) {
                    if (timedCount < 2) continue
                    if (exactCount == 0 && (timedCount < unitLen || lastT.endSec - firstT.startSec < 0.40 - 1e-9)) continue
                }

                // Require either an exact word hit inside the sub-span OR strong substitution support
                // anchored by nearby exact matches (recovers short proper-noun / UK-US utterances
                // while refusing unanchored noise).
                if (exactCount == 0) {
                    if (timedCount * 2 < subLen) continue
                    if (!hasLocalExactSupport(timings, firstTimed, spanEndLimit)) continue
                }

                // Snap only tiny non-tag edge drops (<= 1-2 words) to sentence boundaries;
                // never pull an unvoiced trailing dialogue tag ("said Harry", "he whispered")
                // across a clause/quote boundary back into the subtitle.
                val canSnapHead = firstTimed > unit.wordStart &&
                    firstTimed - unit.wordStart <= EDGE_SNAP_WORDS &&
                    (unit.wordStart until firstTimed).none { rejected?.get(it) == true } &&
                    !startsWithDialogueTag(unit.wordStart, firstTimed)
                val emitStartWord = if (canSnapHead) unit.wordStart else firstTimed

                val trailingUntimed = (spanEndLimit - 1) - lastTimed
                val canSnapTail = trailingUntimed > 0 &&
                    trailingUntimed <= EDGE_SNAP_WORDS &&
                    !bookWords[lastTimed].endsClause &&
                    !startsWithDialogueTag(lastTimed + 1, spanEndLimit)
                val emitEndWord = if (canSnapTail) spanEndLimit else lastTimed + 1

                val leadIn = if (emitStartWord == unit.wordStart) CUE_LEAD_IN_SEC else 0.06
                var startSec = max(0.0, firstT.startSec - leadIn)
                val rawStart = firstT.first.segRawStartSec
                if (rawStart in 0.0..firstT.startSec && firstT.startSec - rawStart <= 0.35) {
                    startSec = min(startSec, rawStart)
                }
                var endSec = max(startSec + MIN_CUE_DURATION_SEC, lastT.endSec + CUE_TAIL_PAD_SEC)
                val rawEnd = lastT.last.segRawEndSec
                if (rawEnd - lastT.endSec in 0.0..0.35) endSec = max(endSec, rawEnd)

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

                val match = SasayakiMatch(
                    id = "${unit.chapterIndex}-$matchStart",
                    startTime = startSec,
                    endTime = endSec,
                    text = cleanText,
                    chapterIndex = unit.chapterIndex,
                    start = matchStart,
                    length = matchLength,
                )
                rawMatches.add(Cue(match, firstTimed, lastTimed + 1, exactCount, timedCount))
            }
        }

        rawMatches.sortBy { it.match.startTime }
        val out = ArrayList<Cue>(rawMatches.size)
        candidates@ for (cue in rawMatches) {
            val cur = cue.match
            var start = cur.startTime
            val end = max(cur.endTime, Math.nextUp(start + MIN_CUE_DURATION_SEC))
            if (!readable(cur, start, end)) continue
            while (out.isNotEmpty() && out.last().match.endTime > start) {
                val prev = out.last()
                val minimum = max(MIN_CUE_DURATION_SEC, prev.match.text.length / MAX_CHARS_PER_SECOND)
                val cut = max(start, Math.nextUp(prev.match.startTime + minimum))
                val stronger = prev.exact > cue.exact || (prev.exact == cue.exact && prev.timed > cue.timed)
                // A short interjection may yield a little time to a better-supported line.
                val allowance = if (stronger || prev.timed > 1) MAX_OVERLAP_TRIM_SEC else 0.0
                val latest = timings[cue.from]!!.startSec + allowance
                if (cut <= min(prev.match.endTime, latest) &&
                    readable(prev.match, prev.match.startTime, cut) && readable(cur, cut, end)
                ) {
                    out[out.lastIndex] = prev.copy(match = prev.match.copy(endTime = cut))
                    start = cut
                    break
                }
                if (stronger) continue@candidates
                out.removeAt(out.lastIndex)
            }
            out.add(cue.copy(match = cur.copy(startTime = start, endTime = end)))
        }
        val matched = BooleanArray(segmentCount)
        for (cue in out) for (w in cue.from until cue.to) {
            val timing = timings[w] ?: continue
            if (timing.first.segIndex < 0) continue
            for (segment in timing.first.segIndex..timing.last.segIndex) matched[segment] = true
        }
        return SasayakiMatchData(
            matches = out.map { it.match },
            unmatched = countUnmatchedSegments(speech, matched),
            source = SasayakiMatchSource.Transcription,
        )
    }

    private fun readable(match: SasayakiMatch, start: Double, end: Double): Boolean {
        val duration = end - start
        return duration >= MIN_CUE_DURATION_SEC && match.text.length / duration <= MAX_CHARS_PER_SECOND
    }

    private fun startsWithDialogueTag(fromWord: Int, toWord: Int): Boolean {
        if (fromWord >= toWord) return false
        for (w in fromWord until min(toWord, fromWord + 2)) {
            if (bookWords[w].norm in dialogueTagWords) return true
        }
        return false
    }

    private fun hunkSimilarity(
        speechWords: List<SpeechWord>,
        sFrom: Int,
        sTo: Int,
        bFrom: Int,
        bTo: Int,
        local: Boolean = false,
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
        val dice = (2.0 * overlap) / (sBigrams + bBigrams)
        return if (local) max(dice, editSimilarity(sText, bText, orderedLetters = true)) else dice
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
                    norm = matchKey(norm),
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
                        norm = matchKey(norm),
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

    private fun countUnmatchedSegments(speech: List<SpeechWord>, matched: BooleanArray): Int {
        val first = matched.indexOfFirst { it }
        val last = matched.indexOfLast { it }
        var previous = -1
        var unmatched = 0
        for (word in speech) {
            val i = word.segIndex
            if (i != previous && i > first && i < last && !matched[i]) unmatched++
            previous = i
        }
        return unmatched
    }

    companion object {
        private const val DUPLICATE_NGRAM = -1
        private const val MAX_GAP_WORDS = 450
        private const val MAX_MYERS_EDIT_DISTANCE = 260
        private const val EDGE_WINDOW_WORDS = 96
        private const val EDGE_SLACK_WORDS = 12
        private const val MAX_EDGE_ANCHOR_GAP = 6
        private const val SKIP_ASYMMETRY_FLOOR = 64
        private const val SKIP_ASYMMETRY_RATIO = 4
        private const val MAX_SUBSTITUTION_WORDS = 12
        private const val MIN_JOIN_SIMILARITY = 0.45
        private const val MIN_LONG_HUNK_SIMILARITY = 0.25
        private const val EDGE_SNAP_WORDS = 2
        private const val MAX_INTERIOR_OMITTED_WORDS = 3
        private const val MAX_UNIT_WORDS = 24
        private const val MIN_SPLIT_WORDS = 5
        private const val CUE_LEAD_IN_SEC = 0.08
        private const val CUE_TAIL_PAD_SEC = 0.12
        private const val MIN_CUE_DURATION_SEC = 0.28
        private const val MAX_OVERLAP_TRIM_SEC = 0.12
        private const val MAX_CHARS_PER_SECOND = 50.0
        private val variants = buildMap {
            listOf(
                "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
                "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen",
                "nineteen", "twenty",
            ).forEachIndexed { n, word -> put(n.toString(), word) }
            put("mister", "mr")
            put("missus", "mrs")
            put("jewellery", "jewelry")
            put("marvellous", "marvelous")
            put("pyjamas", "pajamas")
            put("travelling", "traveling")
            put("travelled", "traveled")
            val ourWords = listOf(
                "neighbour", "colour", "honour", "humour", "labour", "favour", "flavour",
                "rumour", "odour", "harbour", "armour", "parlour", "behaviour",
            )
            for (word in ourWords) {
                for (suffix in listOf("", "s", "ed", "ing")) put(word + suffix, word.replace("our", "or") + suffix)
            }
            for (suffix in listOf("", "s", "ed", "ing")) put("smoulder" + suffix, "smolder" + suffix)
            for ((uk, us) in mapOf(
                "moustache" to "mustache", "favourite" to "favorite", "grey" to "gray", "blonde" to "blond",
                "defence" to "defense", "offence" to "offense", "licence" to "license", "practise" to "practice",
                "centre" to "center", "theatre" to "theater", "metre" to "meter",
                "catalogue" to "catalog", "dialogue" to "dialog",
            )) {
                put(uk, us)
                put(uk + "s", us + "s")
            }
            for (stem in listOf("reali", "recogni", "apologi", "organi")) {
                for (suffix in listOf("e", "ed", "es", "ing")) put(stem + "s" + suffix, stem + "z" + suffix)
            }
        }

        private fun matchKey(word: String) = variants[word] ?: word

        internal val functionWords = setOf(
            "the", "a", "an", "to", "of", "in", "and", "or", "it", "is", "was", "he", "she", "i",
            "at", "on", "as", "for", "by", "but", "with", "from", "that", "be", "are", "were", "had",
            "his", "her", "they", "we", "you", "its", "has", "have", "him", "their", "my", "me",
        )

        internal val dialogueTagWords = setOf(
            "said", "asked", "replied", "answered", "whispered", "snapped", "shouted",
            "muttered", "murmured", "yelled", "cried", "called", "added", "continued",
            "exclaimed", "groaned", "sighed", "grunted", "barked", "roared", "hissed",
            "laughed", "chuckled", "breathed", "gasped", "stammered", "interrupted",
            "finished", "saying",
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
