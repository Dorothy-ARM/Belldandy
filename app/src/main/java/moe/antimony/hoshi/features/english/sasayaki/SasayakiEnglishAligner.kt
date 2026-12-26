package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Clean-room English/Latin subtitle aligner with DOM-consistent HTML entity projection,
 * English word-boundary protection, bounded local fuzzy matching, and dual-anchor gap alignment.
 *
 * Output coordinates strictly use each chapter's DOM matchable Unicode code-point offsets and
 * record the matched book span length (not the subtitle length), preserving full compatibility
 * with `sasayaki_match.json`, WebView highlighting, and cross-device sync.
 */
internal object SasayakiEnglishAligner {
    private const val startCueScanLimit = 48
    private const val startExactProbeAttempts = 24
    private const val startMinProbeLen = 12
    private const val startSingleAnchorMinLen = 24
    private const val startFuzzyMinProbeLen = 16
    private const val startMaxFuzzyProbes = 8
    private const val startMaxExactHitsPerProbe = 8
    private const val startClusterSpan = 6_000
    private const val startMinRemainingRatio = 0.40
    private const val coherentCloseLinkMaxGap = 320

    private const val shortCueStrictMaxLen = 2
    private const val shortCueMaxLen = 5
    private const val mediumCueMaxLen = 11
    private const val shortCueStrictMaxAdvance = 16
    private const val shortCueMediumBaseAdvance = 24
    private const val shortCueMissedCap = 96

    private const val minLocalSearchWindow = 256
    private const val maxLocalSearchWindow = 1_024
    private const val localFuzzyMinLen = 12
    private const val maxFuzzyCueLen = 512
    private const val maxSingleDpCells = 250_000L
    private const val localFuzzyWindow = 320
    private const val localFuzzyDicePrefilter = 0.65
    private const val localFuzzyEditSimLong = 0.78
    private const val localFuzzyEditSimMedium = 0.82
    private const val localFuzzyAmbiguityMargin = 0.04
    private const val tailOverlapBacktrack = 4
    private const val lowConfidenceMaxAdvance = 24

    private const val resyncInitialMissTrigger = 4
    private const val resyncMaxMissTrigger = 16
    private const val resyncScanLimit = 48
    private const val resyncExactProbeAttempts = 16
    private const val resyncSourceWindow = 16_384
    private const val resyncClusterSpan = 6_000
    private const val resyncMaxFuzzyPerAttempt = 4
    private const val resyncTotalFuzzyBudget = 48
    private const val resyncTotalExactProbeBudget = 1_024
    private const val maxSplitWordRemainder = 16

    private const val maxGapRegionChars = 2_400
    private const val maxGapRunCues = 96
    private const val maxSingleGapWork = 140_000L
    private const val maxTotalGapWork = 4_000_000L
    private const val maxEdgeBackfillChars = 1_200
    private const val maxEdgeBackfillCues = 24
    private const val trailingBackfillChars = 320
    private const val trailingBackfillCues = 4
    private const val edgeShortMaxAnchorDistance = 16
    private const val headingSliceWindow = 640
    private const val maxSnapOffset = 8
    private const val snapTolerance = 0.12

    private const val gapMinLenForFuzzy = 8
    private const val gapFuzzySimLong = 0.72
    private const val gapFuzzySimMedium = 0.78
    private const val gapFuzzySimTightShort = 0.80
    private const val edgeFuzzyMinSim = 0.82

    private const val exactNotFound = -1
    private const val exactAmbiguous = -2

    private enum class EdgeKind { None, Leading, Trailing }

    internal data class ChapterRange(
        val chapterIndex: Int,
        val listIndex: Int,
        val start: Int,
        val length: Int,
    ) {
        val end: Int get() = start + length
    }

    private data class SpanMatch(
        val start: Int,
        val end: Int,
        val chapter: ChapterRange,
        val score: Double,
        val exact: Boolean,
    )

    private data class DicePeaks(
        val bestPos: Int,
        val bestScore: Double,
        val secondPos: Int,
        val secondScore: Double,
    )

    private data class EditSpan(
        val start: Int,
        val end: Int,
        val similarity: Double,
    )

    private data class AnchorHit(
        val cueIndex: Int,
        val pos: Int,
        val length: Int,
        val chapter: ChapterRange,
        val exact: Boolean,
        val score: Double,
    )

    private data class ClusterResult(
        val chain: List<AnchorHit>,
        val support: Int,
        val hittingProbes: Int,
        val allExactUnique: Boolean,
    )

    private class AlignScratch {
        var prevD = IntArray(256)
        var currD = IntArray(256)
        var prevS = IntArray(256)
        var currS = IntArray(256)
        var endDist = IntArray(512)
        var endStart = IntArray(512)
        var revPrev = IntArray(512)
        var revCurr = IntArray(512)

        private var gramKeys = IntArray(256)
        private var gramStamps = IntArray(256)
        private var gramNeedle = IntArray(256)
        private var gramWinStamps = IntArray(256)
        private var gramWin = IntArray(256)
        private var gramMask = 255
        private var gramStamp = 0
        private var winStamp = 0

        fun ensureRow(size: Int) {
            if (prevD.size < size) {
                val cap = nextCapacity(prevD.size, size)
                prevD = IntArray(cap)
                currD = IntArray(cap)
                prevS = IntArray(cap)
                currS = IntArray(cap)
            }
        }

        fun ensureWidth(size: Int) {
            if (endDist.size < size) {
                val cap = nextCapacity(endDist.size, size)
                endDist = IntArray(cap)
                endStart = IntArray(cap)
            }
        }

        fun ensureRev(size: Int) {
            if (revPrev.size < size) {
                val cap = nextCapacity(revPrev.size, size)
                revPrev = IntArray(cap)
                revCurr = IntArray(cap)
            }
        }

        fun prepareNeedleGrams(needle: IntArray, n: Int) {
            val gramCount = (needle.size - n + 1).coerceAtLeast(0)
            var cap = 16
            while (cap < gramCount * 2 + 4) cap = cap shl 1
            if (gramKeys.size < cap) {
                gramKeys = IntArray(cap)
                gramStamps = IntArray(cap)
                gramNeedle = IntArray(cap)
                gramWinStamps = IntArray(cap)
                gramWin = IntArray(cap)
                gramStamp = 0
                winStamp = 0
            }
            gramMask = gramKeys.size - 1
            gramStamp += 1
            if (gramStamp == Int.MAX_VALUE) {
                gramStamps.fill(0)
                gramStamp = 1
            }
            val stamp = gramStamp
            for (i in 0 until gramCount) {
                val key = gramKey(needle, i, n)
                var slot = hashKey(key) and gramMask
                while (true) {
                    if (gramStamps[slot] != stamp) {
                        gramStamps[slot] = stamp
                        gramKeys[slot] = key
                        gramNeedle[slot] = 1
                        break
                    }
                    if (gramKeys[slot] == key) {
                        gramNeedle[slot] += 1
                        break
                    }
                    slot = (slot + 1) and gramMask
                }
            }
        }

        fun resetWindowGrams() {
            winStamp += 1
            if (winStamp == Int.MAX_VALUE) {
                gramWinStamps.fill(0)
                winStamp = 1
            }
        }

        fun findGramSlot(key: Int): Int {
            val stamp = gramStamp
            var slot = hashKey(key) and gramMask
            while (true) {
                if (gramStamps[slot] != stamp) return -1
                if (gramKeys[slot] == key) return slot
                slot = (slot + 1) and gramMask
            }
        }

        fun incrementWindowSlot(slot: Int): Int {
            val ws = winStamp
            val old = if (gramWinStamps[slot] == ws) gramWin[slot] else 0
            gramWinStamps[slot] = ws
            gramWin[slot] = old + 1
            return if (old < gramNeedle[slot]) 1 else 0
        }

        fun decrementWindowSlot(slot: Int): Int {
            val ws = winStamp
            val old = if (gramWinStamps[slot] == ws) gramWin[slot] else 0
            gramWinStamps[slot] = ws
            gramWin[slot] = old - 1
            return if (old <= gramNeedle[slot]) -1 else 0
        }

        private fun hashKey(key: Int): Int = (key * -0x61c88647) ushr 7

        private fun nextCapacity(current: Int, required: Int): Int {
            var cap = current.coerceAtLeast(64)
            while (cap < required) cap = cap shl 1
            return cap
        }
    }

    internal class PreparedBook internal constructor(
        internal val index: BookIndex?,
    ) {
        val isEmpty: Boolean get() = index == null || index.source.isEmpty()
    }

    internal class AlignmentRunResult(
        val data: SasayakiMatchData,
        val matchedCueIndices: IntArray,
        val matchedAbsEnds: IntArray,
        val anchored: Boolean,
    )

    internal class BookIndex(
        val source: IntArray,
        val wordStart: BooleanArray,
        val wordEnd: BooleanArray,
        val blockStart: BooleanArray,
        val chapters: List<ChapterRange>,
    ) {
        fun findChapter(pos: Int, length: Int): ChapterRange? {
            if (length <= 0 || pos < 0 || pos + length > source.size) return null
            var low = 0
            var high = chapters.lastIndex
            while (low <= high) {
                val mid = (low + high) ushr 1
                val chapter = chapters[mid]
                when {
                    pos < chapter.start -> high = mid - 1
                    pos >= chapter.end -> low = mid + 1
                    pos + length <= chapter.end -> return chapter
                    else -> return null
                }
            }
            return null
        }

        fun chapterContaining(pos: Int): ChapterRange? {
            if (pos < 0 || pos >= source.size) return null
            var low = 0
            var high = chapters.lastIndex
            while (low <= high) {
                val mid = (low + high) ushr 1
                val chapter = chapters[mid]
                when {
                    pos < chapter.start -> high = mid - 1
                    pos >= chapter.end -> low = mid + 1
                    else -> return chapter
                }
            }
            return null
        }

        fun isWordBounded(start: Int, endExclusive: Int): Boolean =
            start >= 0 && endExclusive > start && endExclusive <= source.size &&
                wordStart[start] && wordEnd[endExclusive - 1]
    }

    fun prepareBook(
        book: EpubBook,
        checkCancellation: () -> Unit = {},
    ): PreparedBook {
        checkCancellation()
        val projectedChapters = SasayakiEnglishProjection.projectChapters(book, checkCancellation)
        val totalSourceLength = projectedChapters.sumOf { it.text.size }
        if (totalSourceLength == 0) return PreparedBook(null)

        val source = IntArray(totalSourceLength)
        val wordStart = BooleanArray(totalSourceLength)
        val wordEnd = BooleanArray(totalSourceLength)
        val blockStart = BooleanArray(totalSourceLength)
        val chapters = ArrayList<ChapterRange>(projectedChapters.size)
        var offset = 0
        for (projected in projectedChapters) {
            val len = projected.text.size
            chapters += ChapterRange(
                chapterIndex = projected.chapterIndex,
                listIndex = chapters.size,
                start = offset,
                length = len,
            )
            projected.text.copyInto(source, destinationOffset = offset)
            projected.wordStart.copyInto(wordStart, destinationOffset = offset)
            projected.wordEnd.copyInto(wordEnd, destinationOffset = offset)
            projected.blockStart.copyInto(blockStart, destinationOffset = offset)
            offset += len
        }
        return PreparedBook(
            BookIndex(
                source = source,
                wordStart = wordStart,
                wordEnd = wordEnd,
                blockStart = blockStart,
                chapters = chapters,
            ),
        )
    }

    fun match(
        book: EpubBook,
        cues: List<SasayakiCue>,
        checkCancellation: () -> Unit = {},
    ): SasayakiMatchData {
        checkCancellation()
        if (cues.isEmpty()) {
            return SasayakiMatchData(matches = emptyList(), unmatched = 0, source = SasayakiMatchSource.Subtitles)
        }
        return matchPrepared(
            prepared = prepareBook(book, checkCancellation),
            cues = cues,
            source = SasayakiMatchSource.Subtitles,
            useChapterOffsetIds = false,
            checkCancellation = checkCancellation,
        )
    }

    fun matchPrepared(
        prepared: PreparedBook,
        cues: List<SasayakiCue>,
        source: SasayakiMatchSource = SasayakiMatchSource.Subtitles,
        useChapterOffsetIds: Boolean = false,
        checkCancellation: () -> Unit = {},
    ): SasayakiMatchData = alignPrepared(
        prepared = prepared,
        cues = cues,
        initialBookCursor = 0,
        skipStartCluster = false,
        source = source,
        useChapterOffsetIds = useChapterOffsetIds,
        checkCancellation = checkCancellation,
    ).data

    fun alignPrepared(
        prepared: PreparedBook,
        cues: List<SasayakiCue>,
        initialBookCursor: Int = 0,
        skipStartCluster: Boolean = false,
        source: SasayakiMatchSource = SasayakiMatchSource.Subtitles,
        useChapterOffsetIds: Boolean = false,
        checkCancellation: () -> Unit = {},
    ): AlignmentRunResult {
        checkCancellation()
        if (cues.isEmpty()) {
            return AlignmentRunResult(
                data = SasayakiMatchData(matches = emptyList(), unmatched = 0, source = source),
                matchedCueIndices = IntArray(0),
                matchedAbsEnds = IntArray(0),
                anchored = skipStartCluster,
            )
        }
        val index = prepared.index
        if (index == null || index.source.isEmpty()) {
            return AlignmentRunResult(
                data = SasayakiMatchData(matches = emptyList(), unmatched = cues.size, source = source),
                matchedCueIndices = IntArray(0),
                matchedAbsEnds = IntArray(0),
                anchored = false,
            )
        }
        val bookSource = index.source
        val projectedCues = ArrayList<SasayakiEnglishProjection.ProjectedCue>(cues.size)
        for (i in cues.indices) {
            if ((i and 63) == 0) checkCancellation()
            projectedCues += SasayakiEnglishProjection.projectCue(cues[i])
        }
        val scratch = AlignScratch()
        val placements = arrayOfNulls<SpanMatch>(projectedCues.size)

        // Stage 0: Cluster-anchored start alignment.
        val startCluster = if (skipStartCluster) {
            null
        } else {
            val startExactBudget = intArrayOf(startExactProbeAttempts)
            val startFuzzyBudget = intArrayOf(startMaxFuzzyProbes)
            findClusterAnchor(
                index = index,
                cues = projectedCues,
                scratch = scratch,
                fromCue = 0,
                cueScanLimit = startCueScanLimit,
                maxExactAttempts = startExactProbeAttempts,
                exactBudget = startExactBudget,
                sourceStart = initialBookCursor.coerceIn(0, bookSource.size),
                sourceEnd = bookSource.size,
                clusterSpan = startClusterSpan,
                minRemainingRatio = startMinRemainingRatio,
                maxFuzzyProbes = startMaxFuzzyProbes,
                fuzzyBudget = startFuzzyBudget,
                checkCancellation = checkCancellation,
            )
        }

        var cueIndex = 0
        var cursor = initialBookCursor.coerceIn(0, bookSource.size)
        var lastMatchedCue = -1
        var lastMatchedStart = cursor - 1

        if (startCluster != null && startCluster.chain.isNotEmpty()) {
            val firstAnchor = startCluster.chain.first()
            placements[firstAnchor.cueIndex] = SpanMatch(
                start = firstAnchor.pos,
                end = firstAnchor.pos + firstAnchor.length,
                chapter = firstAnchor.chapter,
                score = firstAnchor.score,
                exact = firstAnchor.exact,
            )
            // Backfill leading cues strictly before the first trusted anchor within the same chapter.
            if (firstAnchor.cueIndex > 0) {
                val regionStart = maxOf(firstAnchor.chapter.start, firstAnchor.pos - maxEdgeBackfillChars)
                val backfillFrom = maxOf(0, firstAnchor.cueIndex - maxEdgeBackfillCues)
                val edgeWork = longArrayOf(0L)
                fillSingleChapterGap(
                    index = index,
                    cues = projectedCues,
                    placements = placements,
                    scratch = scratch,
                    runStart = backfillFrom,
                    runEndExclusive = firstAnchor.cueIndex,
                    regionStart = regionStart,
                    regionEnd = firstAnchor.pos,
                    chapter = firstAnchor.chapter,
                    edgeKind = EdgeKind.Leading,
                    totalWork = edgeWork,
                    checkCancellation = checkCancellation,
                )
            }
            cueIndex = firstAnchor.cueIndex + 1
            cursor = firstAnchor.pos + firstAnchor.length
            lastMatchedCue = firstAnchor.cueIndex
            lastMatchedStart = firstAnchor.pos
        }

        // Stage 1: Forward pass (exact fast path + tail overlap + bounded local fuzzy + cluster resync).
        var unresolvedStart = -1
        var consecutiveMisses = 0
        var missedCharsSinceHit = 0
        var currentMissTrigger = resyncInitialMissTrigger
        val recoveryExactBudget = intArrayOf(resyncTotalExactProbeBudget)
        val recoveryFuzzyBudget = intArrayOf(resyncTotalFuzzyBudget)

        while (cueIndex < projectedCues.size) {
            if ((cueIndex and 31) == 0) checkCancellation()
            val projected = projectedCues[cueIndex]
            val chars = projected.text
            if (!projected.isSearchable) {
                if (unresolvedStart < 0) unresolvedStart = cueIndex
                cueIndex += 1
                continue
            }

            val searchFrom = if (lastMatchedCue >= 0 && chars.size >= 6) {
                val prevSpan = placements[lastMatchedCue]
                val maxBacktrack = if (prevSpan != null && cursor < prevSpan.chapter.end) {
                    minOf(tailOverlapBacktrack, (prevSpan.end - prevSpan.start) / 3)
                } else {
                    0
                }
                maxOf(lastMatchedStart + 1, cursor - maxBacktrack)
            } else {
                cursor
            }
            val localWindow = (chars.size * 2 + 128).coerceIn(minLocalSearchWindow, maxLocalSearchWindow)
            val windowEnd = minOf(bookSource.size, cursor + chars.size + localWindow)
            val nextSearchableChars = nextSearchableCueText(projectedCues, cueIndex + 1)

            var matched: SpanMatch? = findLocalExactMatch(
                index = index,
                chars = chars,
                cursor = cursor,
                searchFrom = searchFrom,
                windowEnd = windowEnd,
                missedCharsSinceHit = missedCharsSinceHit,
                isLowConfidence = projected.isLowConfidence,
                hasPreviousMatch = lastMatchedCue >= 0 || skipStartCluster,
                nextCueText = nextSearchableChars,
            )

            if (matched == null && !projected.isLowConfidence &&
                (projected.canonicalText != null || projected.hasHeadingKeyword)
            ) {
                matched = findLocalCanonicalExactMatch(
                    index = index,
                    projected = projected,
                    cursor = cursor,
                    searchFrom = searchFrom,
                    windowEnd = windowEnd,
                    missedCharsSinceHit = missedCharsSinceHit,
                )
            }

            if (matched == null && !projected.isLowConfidence &&
                chars.size in localFuzzyMinLen..maxFuzzyCueLen
            ) {
                val fuzzyEnd = minOf(bookSource.size, cursor + chars.size + localFuzzyWindow)
                matched = findLocalFuzzyMatch(
                    index = index,
                    chars = chars,
                    cursor = cursor,
                    searchFrom = searchFrom,
                    windowEnd = fuzzyEnd,
                    scratch = scratch,
                )
            }

            if (matched == null && !projected.isLowConfidence && !projected.hasHeadingKeyword) {
                val canonical = projected.canonicalText
                if (canonical != null && canonical.size in localFuzzyMinLen..maxFuzzyCueLen) {
                    val fuzzyEnd = minOf(bookSource.size, cursor + canonical.size + localFuzzyWindow)
                    val candidate = findLocalFuzzyMatch(
                        index = index,
                        chars = canonical,
                        cursor = cursor,
                        searchFrom = searchFrom,
                        windowEnd = fuzzyEnd,
                        scratch = scratch,
                    )
                    if (candidate != null && sameAsciiDigits(canonical, index.source, candidate.start, candidate.end)) {
                        matched = candidate
                    }
                }
            }

            if (matched != null) {
                if (lastMatchedCue >= 0 && matched.start < cursor) {
                    val prev = placements[lastMatchedCue]
                    if (prev != null && prev.chapter == matched.chapter && matched.start > prev.start) {
                        placements[lastMatchedCue] = prev.copy(end = matched.start)
                    }
                }
                placements[cueIndex] = matched
                cursor = matched.end
                lastMatchedCue = cueIndex
                lastMatchedStart = matched.start
                unresolvedStart = -1
                consecutiveMisses = 0
                missedCharsSinceHit = 0
                currentMissTrigger = resyncInitialMissTrigger
                cueIndex += 1
                continue
            }

            if (unresolvedStart < 0) unresolvedStart = cueIndex
            consecutiveMisses += 1
            missedCharsSinceHit += chars.size
            cueIndex += 1

            val reachedEndWithUnresolved = cueIndex == projectedCues.size && consecutiveMisses >= 2
            if (consecutiveMisses >= currentMissTrigger || reachedEndWithUnresolved) {
                // Probe from the most recent eligible cues in the missed window so backoff never
                // creates an unprobed blind spot when real book text resumes mid-run or near EOF.
                val resyncStart = selectResyncProbeStart(
                    cues = projectedCues,
                    windowStart = unresolvedStart,
                    windowEndExclusive = cueIndex,
                    maxEligible = resyncExactProbeAttempts,
                )
                val resyncEnd = minOf(bookSource.size, cursor + resyncSourceWindow)
                val cluster = if (recoveryExactBudget[0] > 0) {
                    findClusterAnchor(
                        index = index,
                        cues = projectedCues,
                        scratch = scratch,
                        fromCue = resyncStart,
                        cueScanLimit = resyncScanLimit,
                        maxExactAttempts = resyncExactProbeAttempts,
                        exactBudget = recoveryExactBudget,
                        sourceStart = cursor,
                        sourceEnd = resyncEnd,
                        clusterSpan = resyncClusterSpan,
                        minRemainingRatio = 0.0,
                        maxFuzzyProbes = resyncMaxFuzzyPerAttempt,
                        fuzzyBudget = recoveryFuzzyBudget,
                        checkCancellation = checkCancellation,
                    )
                } else {
                    null
                }
                val accepted = cluster != null && (
                    cluster.support >= 3 ||
                        (cluster.hittingProbes >= 2 && cluster.support == cluster.hittingProbes && cluster.allExactUnique)
                    )
                if (accepted && cluster.chain.isNotEmpty() && cluster.chain.first().pos >= cursor) {
                    val lastHit = cluster.chain.last()
                    for (hit in cluster.chain) {
                        placements[hit.cueIndex] = SpanMatch(
                            start = hit.pos,
                            end = hit.pos + hit.length,
                            chapter = hit.chapter,
                            score = hit.score,
                            exact = hit.exact,
                        )
                    }
                    cursor = lastHit.pos + lastHit.length
                    lastMatchedCue = lastHit.cueIndex
                    lastMatchedStart = lastHit.pos
                    cueIndex = lastHit.cueIndex + 1
                    currentMissTrigger = resyncInitialMissTrigger
                } else {
                    currentMissTrigger = (currentMissTrigger * 2).coerceAtMost(resyncMaxMissTrigger)
                }
                unresolvedStart = -1
                consecutiveMisses = 0
            }
        }

        // Stage 2: Bounded dual-anchor gap refinement (no blind proportional fill).
        fillAnchoredGaps(
            index = index,
            cues = projectedCues,
            placements = placements,
            scratch = scratch,
            checkCancellation = checkCancellation,
        )

        // Stage 2b: Conservative trailing same-chapter backfill after last matched cue.
        val finalMatchedIndex = placements.indexOfLast { it != null }
        if (finalMatchedIndex in 0 until projectedCues.lastIndex) {
            val anchor = placements[finalMatchedIndex]!!
            val tailEnd = minOf(anchor.chapter.end, anchor.end + trailingBackfillChars)
            val tailCueEnd = minOf(projectedCues.size, finalMatchedIndex + 1 + trailingBackfillCues)
            if (tailEnd > anchor.end) {
                val tailWork = longArrayOf(0L)
                fillSingleChapterGap(
                    index = index,
                    cues = projectedCues,
                    placements = placements,
                    scratch = scratch,
                    runStart = finalMatchedIndex + 1,
                    runEndExclusive = tailCueEnd,
                    regionStart = anchor.end,
                    regionEnd = tailEnd,
                    chapter = anchor.chapter,
                    edgeKind = EdgeKind.Trailing,
                    totalWork = tailWork,
                    checkCancellation = checkCancellation,
                )
            }
        }

        // Final invariant enforcement: strictly ordered, non-overlapping, in-bounds chapter
        // coordinates AND strictly increasing startTime so CueTimeline binary search & nextCue
        // always advance cleanly.
        val matches = ArrayList<SasayakiMatch>(projectedCues.size)
        val matchedCueIndices = ArrayList<Int>(projectedCues.size)
        val matchedAbsEnds = ArrayList<Int>(projectedCues.size)
        var prevAbsEnd = initialBookCursor.coerceIn(0, bookSource.size)
        var prevRawStartTime = Double.NEGATIVE_INFINITY
        var prevEmittedStartTime = Double.NEGATIVE_INFINITY
        for (i in projectedCues.indices) {
            val span = placements[i] ?: continue
            val len = span.end - span.start
            if (len <= 0 || span.start < span.chapter.start || span.end > span.chapter.end) continue
            if (span.start < prevAbsEnd) continue
            val cue = projectedCues[i].cue
            if (!cue.startTime.isFinite() || !cue.endTime.isFinite() || cue.startTime < prevRawStartTime) continue
            val adjustedStartTime = if (cue.startTime <= prevEmittedStartTime) prevEmittedStartTime + 0.001 else cue.startTime
            if (adjustedStartTime >= cue.endTime) continue
            prevAbsEnd = span.end
            prevRawStartTime = cue.startTime
            prevEmittedStartTime = adjustedStartTime
            val chapterLocalStart = span.start - span.chapter.start
            matches += SasayakiMatch(
                id = if (useChapterOffsetIds) "${span.chapter.chapterIndex}-$chapterLocalStart" else cue.id,
                startTime = adjustedStartTime,
                endTime = cue.endTime,
                text = cue.text,
                chapterIndex = span.chapter.chapterIndex,
                start = chapterLocalStart,
                length = len,
            )
            matchedCueIndices += i
            matchedAbsEnds += span.end
        }

        // Guard against wrong-book SRTs accidentally colliding on a few stray short common words
        // when Stage 0 found no trusted start cluster. Legitimate short-dialogue books still pass
        // via adjacent consecutive cue coherence or strong overall match ratio.
        if (!skipStartCluster && startCluster == null && projectedCues.size >= 6 && matches.isNotEmpty() &&
            !hasUnanchoredCoherence(matches, matchedCueIndices)
        ) {
            return AlignmentRunResult(
                data = SasayakiMatchData(
                    matches = emptyList(),
                    unmatched = cues.size,
                    source = source,
                ),
                matchedCueIndices = IntArray(0),
                matchedAbsEnds = IntArray(0),
                anchored = false,
            )
        }

        return AlignmentRunResult(
            data = SasayakiMatchData(
                matches = matches,
                unmatched = cues.size - matches.size,
                source = source,
            ),
            matchedCueIndices = IntArray(matchedCueIndices.size) { matchedCueIndices[it] },
            matchedAbsEnds = IntArray(matchedAbsEnds.size) { matchedAbsEnds[it] },
            anchored = skipStartCluster || startCluster != null,
        )
    }

    private fun hasUnanchoredCoherence(
        matches: List<SasayakiMatch>,
        cueIndices: List<Int>,
    ): Boolean {
        if (matches.any { it.length >= startSingleAnchorMinLen }) return true
        for (i in 1 until matches.size) {
            if (cueIndices[i] == cueIndices[i - 1] + 1) {
                val prev = matches[i - 1]
                val cur = matches[i]
                if (prev.chapterIndex == cur.chapterIndex &&
                    cur.start - (prev.start + prev.length) in 0..2 &&
                    prev.length + cur.length >= startMinProbeLen
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun nextSearchableCueText(
        cues: List<SasayakiEnglishProjection.ProjectedCue>,
        fromIndex: Int,
    ): IntArray? {
        for (i in fromIndex until minOf(cues.size, fromIndex + 3)) {
            if (cues[i].isSearchable) return cues[i].text
        }
        return null
    }

    private fun findLocalExactMatch(
        index: BookIndex,
        chars: IntArray,
        cursor: Int,
        searchFrom: Int,
        windowEnd: Int,
        missedCharsSinceHit: Int,
        isLowConfidence: Boolean,
        hasPreviousMatch: Boolean,
        nextCueText: IntArray?,
    ): SpanMatch? {
        val len = chars.size
        if (len == 0 || windowEnd - searchFrom < len) return null

        val maxEnd = when {
            isLowConfidence -> minOf(windowEnd, cursor + len + lowConfidenceMaxAdvance)
            len <= shortCueStrictMaxLen -> minOf(windowEnd, cursor + len + shortCueStrictMaxAdvance)
            len <= shortCueMaxLen -> minOf(
                windowEnd,
                cursor + len + shortCueMediumBaseAdvance + minOf(missedCharsSinceHit, shortCueMissedCap),
            )
            else -> windowEnd
        }
        val effectiveStart = if (len <= shortCueMaxLen || isLowConfidence) cursor else searchFrom
        if (maxEnd - effectiveStart < len) return null

        var scan = effectiveStart
        var fallbackUnbounded = -1
        var fallbackChapter: ChapterRange? = null
        while (scan + len <= maxEnd) {
            val pos = findExact(index.source, chars, scan, maxEnd)
            if (pos < 0) break
            val chapter = index.findChapter(pos, len)
            if (chapter != null) {
                if (index.isWordBounded(pos, pos + len)) {
                    return SpanMatch(start = pos, end = pos + len, chapter = chapter, score = 1.0, exact = true)
                }
                if (fallbackUnbounded < 0) {
                    val allowUnbounded = when {
                        isLowConfidence -> false
                        len <= shortCueMaxLen -> allowShortMidWordAtCursor(
                            index = index,
                            pos = pos,
                            len = len,
                            cursor = cursor,
                            chapter = chapter,
                            hasPreviousMatch = hasPreviousMatch,
                            nextCueText = nextCueText,
                        )
                        len <= mediumCueMaxLen -> pos in (cursor - 4)..(cursor + 4)
                        else -> true
                    }
                    if (allowUnbounded) {
                        fallbackUnbounded = pos
                        fallbackChapter = chapter
                    }
                }
            }
            scan = pos + 1
        }
        return if (fallbackUnbounded >= 0 && fallbackChapter != null) {
            SpanMatch(
                start = fallbackUnbounded,
                end = fallbackUnbounded + len,
                chapter = fallbackChapter,
                score = 1.0,
                exact = true,
            )
        } else {
            null
        }
    }

    private fun findLocalCanonicalExactMatch(
        index: BookIndex,
        projected: SasayakiEnglishProjection.ProjectedCue,
        cursor: Int,
        searchFrom: Int,
        windowEnd: Int,
        missedCharsSinceHit: Int,
    ): SpanMatch? {
        val canonical = projected.canonicalText
        if (projected.hasHeadingKeyword) {
            val query = canonical ?: projected.text
            if (query.isNotEmpty()) {
                val effectiveStart = if (query.size <= shortCueMaxLen) cursor else searchFrom
                val headingEnd = minOf(windowEnd, effectiveStart + query.size + headingSliceWindow)
                if (headingEnd > effectiveStart) {
                    val startChapter = index.chapterContaining(effectiveStart.coerceIn(0, index.source.lastIndex))
                    if (startChapter != null) {
                        var inspectedNonEmpty = 0
                        for (ci in startChapter.listIndex until index.chapters.size) {
                            val ch = index.chapters[ci]
                            if (ch.length == 0) continue
                            if (ch.start >= headingEnd) break
                            val chLb = maxOf(ch.start, effectiveStart)
                            val chUb = minOf(ch.end, headingEnd)
                            if (chUb > chLb) {
                                val slice = SasayakiEnglishProjection.canonicalizeProjectedHeadingSlice(
                                    source = index.source,
                                    wordStart = index.wordStart,
                                    wordEnd = index.wordEnd,
                                    blockStart = index.blockStart,
                                    lb = chLb,
                                    ub = chUb,
                                )
                                if (slice != null) {
                                    var scan = 0
                                    while (scan + query.size <= slice.text.size) {
                                        val pos = findExact(slice.text, query, scan, slice.text.size)
                                        if (pos < 0) break
                                        if (slice.wordStart[pos] && slice.wordEnd[pos + query.size - 1]) {
                                            val origStart = slice.origStart[pos]
                                            val origEnd = slice.origEnd[pos + query.size - 1]
                                            if (origEnd > origStart && index.findChapter(origStart, origEnd - origStart) == ch) {
                                                return SpanMatch(
                                                    start = origStart,
                                                    end = origEnd,
                                                    chapter = ch,
                                                    score = 1.0,
                                                    exact = true,
                                                )
                                            }
                                        }
                                        scan = pos + 1
                                    }
                                }
                            }
                            inspectedNonEmpty += 1
                            if (inspectedNonEmpty >= 2) break
                        }
                    }
                }
            }
        }
        if (canonical != null) {
            val direct = findLocalExactMatch(
                index = index,
                chars = canonical,
                cursor = cursor,
                searchFrom = searchFrom,
                windowEnd = windowEnd,
                missedCharsSinceHit = missedCharsSinceHit,
                isLowConfidence = false,
                hasPreviousMatch = false,
                nextCueText = null,
            )
            if (direct != null && index.isWordBounded(direct.start, direct.end)) {
                return direct
            }
        }
        return null
    }

    private fun selectResyncProbeStart(
        cues: List<SasayakiEnglishProjection.ProjectedCue>,
        windowStart: Int,
        windowEndExclusive: Int,
        maxEligible: Int,
    ): Int {
        var eligible = 0
        var chosen = windowStart
        for (i in windowEndExclusive - 1 downTo windowStart) {
            val cue = cues[i]
            if (!cue.isLowConfidence && cue.text.size >= startMinProbeLen) {
                eligible += 1
                chosen = i
                if (eligible >= maxEligible) break
            }
        }
        return chosen
    }

    /**
     * Permits a short cue to split inside a word ONLY at the exact cursor:
     * - Second half of an already-split word (`!wordStart[pos] && wordEnd[end-1]`, e.g. `T FLY!”`, `s.”`), or
     * - First half of a split word (`wordStart[pos] && !wordEnd[end-1]`, e.g. `DON’`) ONLY when the next
     *   cue immediately completes the remainder of that split word at `pos + len`. This allows spelling
     *   differences later in the next cue while blocking stray `Ha!` from stealing the prefix of `Harry.`.
     */
    private fun allowShortMidWordAtCursor(
        index: BookIndex,
        pos: Int,
        len: Int,
        cursor: Int,
        chapter: ChapterRange,
        hasPreviousMatch: Boolean,
        nextCueText: IntArray?,
    ): Boolean {
        if (!hasPreviousMatch || pos != cursor) return false
        val ws = index.wordStart[pos]
        val we = index.wordEnd[pos + len - 1]
        if (!ws && we) return true
        if (ws && !we && nextCueText != null && nextCueText.isNotEmpty()) {
            val contPos = pos + len
            val limitExclusive = minOf(chapter.end, contPos + minOf(nextCueText.size, maxSplitWordRemainder))
            val wordFinish = findNearestWordEnd(index.wordEnd, contPos, limitExclusive, 1)
            if (wordFinish <= contPos) return false
            val remainderLen = wordFinish - contPos
            if (nextCueText.size < remainderLen) return false
            for (k in 0 until remainderLen) {
                if (index.source[contPos + k] != nextCueText[k]) return false
            }
            return true
        }
        return false
    }

    private fun findLocalFuzzyMatch(
        index: BookIndex,
        chars: IntArray,
        cursor: Int,
        searchFrom: Int,
        windowEnd: Int,
        scratch: AlignScratch,
    ): SpanMatch? {
        val n = chars.size
        if (n !in localFuzzyMinLen..maxFuzzyCueLen || windowEnd - searchFrom < (n + 1) / 2) return null

        val startChapter = index.chapterContaining(cursor.coerceIn(0, index.source.lastIndex))
        val clampedEnd = if (startChapter != null) {
            var limit = startChapter.end
            for (ci in (startChapter.listIndex + 1) until index.chapters.size) {
                val nextChapter = index.chapters[ci]
                if (nextChapter.length > 0) {
                    limit = nextChapter.end
                    break
                }
            }
            minOf(windowEnd, limit)
        } else {
            windowEnd
        }
        if (clampedEnd - searchFrom < (n + 1) / 2) return null

        val peaks = slidingDicePeaks(chars, index.source, searchFrom, clampedEnd, scratch)
        if (peaks.bestPos < 0 || peaks.bestScore < localFuzzyDicePrefilter) return null

        val minSim = if (n >= 20) localFuzzyEditSimLong else localFuzzyEditSimMedium
        val bestCandidate = refineDicePeak(
            index = index,
            chars = chars,
            peakPos = peaks.bestPos,
            windowStart = searchFrom,
            windowEnd = clampedEnd,
            cursor = cursor,
            minSim = minSim,
            scratch = scratch,
        ) ?: return null

        if (bestCandidate.score < minSim) return null

        if (peaks.secondPos >= 0 && peaks.secondScore >= localFuzzyDicePrefilter &&
            peaks.secondScore >= peaks.bestScore - 0.08
        ) {
            val secondCandidate = refineDicePeak(
                index = index,
                chars = chars,
                peakPos = peaks.secondPos,
                windowStart = searchFrom,
                windowEnd = clampedEnd,
                cursor = cursor,
                minSim = minSim,
                scratch = scratch,
            )
            if (secondCandidate != null && secondCandidate.score >= bestCandidate.score - localFuzzyAmbiguityMargin) {
                return null
            }
        }
        return bestCandidate
    }

    private fun refineDicePeak(
        index: BookIndex,
        chars: IntArray,
        peakPos: Int,
        windowStart: Int,
        windowEnd: Int,
        cursor: Int,
        minSim: Double,
        scratch: AlignScratch,
    ): SpanMatch? {
        val n = chars.size
        if (n > maxFuzzyCueLen) return null
        val midPos = (peakPos + n / 2).coerceIn(windowStart, (windowEnd - 1).coerceAtLeast(windowStart))
        val chapter = index.chapterContaining(midPos) ?: index.chapterContaining(peakPos) ?: return null
        val margin = maxOf(14, n / 4)
        val lb = maxOf(chapter.start, maxOf(windowStart, peakPos - margin))
        val ub = minOf(chapter.end, minOf(windowEnd, peakPos + n + margin))
        if (ub - lb < (n + 1) / 2) return null
        if (n.toLong() * (ub - lb).toLong() > maxSingleDpCells) return null

        val rawSpan = bestEditSpan(chars, index.source, index.wordStart, lb, ub, scratch) ?: return null
        val snapped = snapSpanToWordBoundaries(chars, index, rawSpan, lb, ub, minSim, scratch)
        val spanLen = snapped.end - snapped.start
        if (spanLen * 100 < n * 75 || spanLen * 100 > n * 130) return null
        val startOk = index.wordStart[snapped.start] || abs(snapped.start - cursor) <= 2
        val endOk = index.wordEnd[snapped.end - 1]
        if (!startOk || !endOk) return null
        return SpanMatch(
            start = snapped.start,
            end = snapped.end,
            chapter = chapter,
            score = snapped.similarity,
            exact = false,
        )
    }

    private fun findClusterAnchor(
        index: BookIndex,
        cues: List<SasayakiEnglishProjection.ProjectedCue>,
        scratch: AlignScratch,
        fromCue: Int,
        cueScanLimit: Int,
        maxExactAttempts: Int,
        exactBudget: IntArray,
        sourceStart: Int,
        sourceEnd: Int,
        clusterSpan: Int,
        minRemainingRatio: Double,
        maxFuzzyProbes: Int,
        fuzzyBudget: IntArray,
        checkCancellation: () -> Unit = {},
    ): ClusterResult? {
        if (sourceStart >= sourceEnd || exactBudget[0] <= 0) return null
        val perProbeHits = ArrayList<List<AnchorHit>>(maxExactAttempts)
        val perProbeUnique = ArrayList<Boolean>(maxExactAttempts)
        var exactAttempted = 0
        var fuzzyUsed = 0
        val scanEnd = minOf(cues.size, fromCue + cueScanLimit)
        var i = fromCue
        while (i < scanEnd && exactAttempted < maxExactAttempts && exactBudget[0] > 0) {
            checkCancellation()
            val projected = cues[i]
            val idx = i
            i += 1
            if (projected.isLowConfidence || projected.text.size < startMinProbeLen) continue
            val chars = projected.text
            exactAttempted += 1
            exactBudget[0] -= 1
            val hits = ArrayList<AnchorHit>(startMaxExactHitsPerProbe)
            var scan = sourceStart
            while (hits.size < startMaxExactHitsPerProbe && scan + chars.size <= sourceEnd) {
                val pos = findExact(index.source, chars, scan, sourceEnd)
                if (pos < 0) break
                val ch = index.findChapter(pos, chars.size)
                if (ch != null && index.isWordBounded(pos, pos + chars.size)) {
                    hits += AnchorHit(idx, pos, chars.size, ch, exact = true, score = 1.0)
                }
                scan = pos + 1
            }
            val exactUnique = hits.size == 1
            if (hits.isEmpty() && chars.size in startFuzzyMinProbeLen..maxFuzzyCueLen &&
                fuzzyUsed < maxFuzzyProbes && fuzzyBudget[0] > 0
            ) {
                fuzzyUsed += 1
                fuzzyBudget[0] -= 1
                val peaks = slidingDicePeaks(chars, index.source, sourceStart, sourceEnd, scratch)
                if (peaks.bestPos >= 0 && peaks.bestScore >= 0.80) {
                    val refined = refineDicePeak(
                        index = index,
                        chars = chars,
                        peakPos = peaks.bestPos,
                        windowStart = sourceStart,
                        windowEnd = sourceEnd,
                        cursor = peaks.bestPos,
                        minSim = 0.82,
                        scratch = scratch,
                    )
                    if (refined != null && refined.score >= 0.82) {
                        hits += AnchorHit(
                            cueIndex = idx,
                            pos = refined.start,
                            length = refined.end - refined.start,
                            chapter = refined.chapter,
                            exact = false,
                            score = refined.score,
                        )
                    }
                }
            }
            if (hits.isNotEmpty()) {
                perProbeHits += hits
                perProbeUnique += exactUnique
            }
        }
        if (perProbeHits.isEmpty()) return null

        var minRemaining = 0
        if (minRemainingRatio > 0.0) {
            var remainingCueChars = 0L
            for (k in fromCue until cues.size) {
                remainingCueChars += cues[k].text.size
            }
            val cappedRemaining = minOf(remainingCueChars, (sourceEnd - sourceStart).toLong())
            minRemaining = ceil(cappedRemaining * minRemainingRatio).toInt()
        }

        val kept = ArrayList<List<AnchorHit>>(perProbeHits.size)
        val keptUnique = ArrayList<Boolean>(perProbeHits.size)
        for (p in perProbeHits.indices) {
            val filtered = perProbeHits[p].filter { sourceEnd - it.pos >= minRemaining }
            if (filtered.isNotEmpty()) {
                kept += filtered
                keptUnique += perProbeUnique[p]
            }
        }
        if (kept.isEmpty()) return null

        val candidatePositions = ArrayList<Int>()
        for (list in kept) {
            for (hit in list) candidatePositions += hit.pos
        }
        candidatePositions.sort()

        var bestChain = emptyList<AnchorHit>()
        var bestCloseLinks = -1
        var bestSpan = Int.MAX_VALUE
        var lastEvaluatedPos = Int.MIN_VALUE
        for (cand in candidatePositions) {
            if (cand == lastEvaluatedPos) continue
            lastEvaluatedPos = cand
            val chain = longestMonotoneChain(kept, cand, cand + clusterSpan)
            if (chain.isEmpty()) continue
            val closeLinks = countCloseLinks(chain)
            val span = (chain.last().pos + chain.last().length) - chain.first().pos
            val better = when {
                chain.size != bestChain.size -> chain.size > bestChain.size
                closeLinks != bestCloseLinks -> closeLinks > bestCloseLinks
                span != bestSpan -> span < bestSpan
                else -> false
            }
            if (better) {
                bestChain = chain
                bestCloseLinks = closeLinks
                bestSpan = span
            }
        }
        if (bestChain.isEmpty()) return null

        if (minRemainingRatio > 0.0) {
            if (kept.size == 1) {
                val only = bestChain.singleOrNull() ?: return null
                if (!only.exact || !keptUnique[0] || only.length < startSingleAnchorMinLen) return null
            } else {
                val requiredStartSupport = minOf(3, kept.size)
                if (bestChain.size < requiredStartSupport) {
                    val allUnique = keptUnique.all { it }
                    if (!(bestChain.size >= 2 && allUnique)) return null
                }
            }
        }

        return ClusterResult(
            chain = bestChain,
            support = bestChain.size,
            hittingProbes = kept.size,
            allExactUnique = keptUnique.all { it },
        )
    }

    private fun countCloseLinks(chain: List<AnchorHit>): Int {
        var close = 0
        for (i in 0 until chain.lastIndex) {
            val a = chain[i]
            val b = chain[i + 1]
            val gap = b.pos - (a.pos + a.length)
            if (gap in 0..coherentCloseLinkMaxGap) close += 1
        }
        return close
    }

    /**
     * Finds the best strictly monotone chain within [fromPos, toPos], maximizing:
     * (1) number of chained anchors, (2) number of tightly adjacent links (avoiding distant epigraphs),
     * (3) smallest total book span from head to tail.
     */
    private fun longestMonotoneChain(
        kept: List<List<AnchorHit>>,
        fromPos: Int,
        toPos: Int,
    ): List<AnchorHit> {
        val items = ArrayList<AnchorHit>()
        for (list in kept) {
            for (hit in list) {
                if (hit.pos in fromPos..toPos) items += hit
            }
        }
        if (items.isEmpty()) return emptyList()
        items.sortWith(compareBy<AnchorHit>({ it.cueIndex }, { it.pos }))

        val n = items.size
        val dpLen = IntArray(n) { 1 }
        val dpClose = IntArray(n)
        val dpHeadPos = IntArray(n) { items[it].pos }
        val prev = IntArray(n) { -1 }

        var bestEnd = 0
        for (j in 0 until n) {
            val hj = items[j]
            for (i in 0 until j) {
                val hi = items[i]
                if (hi.cueIndex < hj.cueIndex && hi.pos + hi.length <= hj.pos) {
                    val candLen = dpLen[i] + 1
                    val gap = hj.pos - (hi.pos + hi.length)
                    val candClose = dpClose[i] + if (gap <= coherentCloseLinkMaxGap) 1 else 0
                    val candSpan = (hj.pos + hj.length) - dpHeadPos[i]
                    val curSpan = (hj.pos + hj.length) - dpHeadPos[j]
                    val better = when {
                        candLen != dpLen[j] -> candLen > dpLen[j]
                        candClose != dpClose[j] -> candClose > dpClose[j]
                        candSpan != curSpan -> candSpan < curSpan
                        else -> false
                    }
                    if (better) {
                        dpLen[j] = candLen
                        dpClose[j] = candClose
                        dpHeadPos[j] = dpHeadPos[i]
                        prev[j] = i
                    }
                }
            }
            val bestSpan = (items[bestEnd].pos + items[bestEnd].length) - dpHeadPos[bestEnd]
            val jSpan = (hj.pos + hj.length) - dpHeadPos[j]
            val betterBest = when {
                dpLen[j] != dpLen[bestEnd] -> dpLen[j] > dpLen[bestEnd]
                dpClose[j] != dpClose[bestEnd] -> dpClose[j] > dpClose[bestEnd]
                jSpan != bestSpan -> jSpan < bestSpan
                else -> false
            }
            if (betterBest) bestEnd = j
        }

        val chain = ArrayList<AnchorHit>(dpLen[bestEnd])
        var cur = bestEnd
        while (cur >= 0) {
            chain += items[cur]
            cur = prev[cur]
        }
        chain.reverse()
        return chain
    }

    private fun fillAnchoredGaps(
        index: BookIndex,
        cues: List<SasayakiEnglishProjection.ProjectedCue>,
        placements: Array<SpanMatch?>,
        scratch: AlignScratch,
        checkCancellation: () -> Unit = {},
    ) {
        val totalWork = longArrayOf(0L)
        var i = 0
        while (i < cues.size) {
            checkCancellation()
            if (placements[i] != null) {
                i += 1
                continue
            }
            var j = i
            while (j < cues.size && placements[j] == null) j += 1
            if (i > 0 && j < cues.size) {
                val left = placements[i - 1]!!
                val right = placements[j]!!
                if (left.chapter == right.chapter) {
                    fillSingleChapterGap(
                        index = index,
                        cues = cues,
                        placements = placements,
                        scratch = scratch,
                        runStart = i,
                        runEndExclusive = j,
                        regionStart = left.end,
                        regionEnd = right.start,
                        chapter = left.chapter,
                        edgeKind = EdgeKind.None,
                        totalWork = totalWork,
                        checkCancellation = checkCancellation,
                    )
                } else if (right.chapter.start > left.chapter.start) {
                    val leftTailEnd = left.chapter.end
                    val rightHeadStart = right.chapter.start
                    var splitCue = i
                    if (leftTailEnd > left.end && leftTailEnd - left.end <= maxGapRegionChars) {
                        fillSingleChapterGap(
                            index = index,
                            cues = cues,
                            placements = placements,
                            scratch = scratch,
                            runStart = i,
                            runEndExclusive = j,
                            regionStart = left.end,
                            regionEnd = leftTailEnd,
                            chapter = left.chapter,
                            edgeKind = EdgeKind.Trailing,
                            totalWork = totalWork,
                            checkCancellation = checkCancellation,
                        )
                        for (k in j - 1 downTo i) {
                            if (placements[k] != null) {
                                splitCue = k + 1
                                break
                            }
                        }
                    }
                    if (splitCue < j && right.start > rightHeadStart && right.start - rightHeadStart <= maxGapRegionChars) {
                        fillSingleChapterGap(
                            index = index,
                            cues = cues,
                            placements = placements,
                            scratch = scratch,
                            runStart = splitCue,
                            runEndExclusive = j,
                            regionStart = rightHeadStart,
                            regionEnd = right.start,
                            chapter = right.chapter,
                            edgeKind = EdgeKind.Leading,
                            totalWork = totalWork,
                            checkCancellation = checkCancellation,
                        )
                    }
                }
            }
            i = j
        }
    }

    private fun fillSingleChapterGap(
        index: BookIndex,
        cues: List<SasayakiEnglishProjection.ProjectedCue>,
        placements: Array<SpanMatch?>,
        scratch: AlignScratch,
        runStart: Int,
        runEndExclusive: Int,
        regionStart: Int,
        regionEnd: Int,
        chapter: ChapterRange,
        edgeKind: EdgeKind,
        totalWork: LongArray,
        checkCancellation: () -> Unit = {},
    ) {
        val runCount = runEndExclusive - runStart
        val regionLen = regionEnd - regionStart
        if (runCount <= 0 || runCount > maxGapRunCues || regionLen <= 0 || regionLen > maxGapRegionChars) return
        val estimatedWork = runCount.toLong() * regionLen.toLong()
        if (estimatedWork > maxSingleGapWork || totalWork[0] + estimatedWork > maxTotalGapWork) return

        val order = IntArray(runCount) { runStart + it }
        for (a in 1 until runCount) {
            val key = order[a]
            val keyLen = cues[key].text.size
            var b = a - 1
            while (b >= 0 && cues[order[b]].text.size < keyLen) {
                order[b + 1] = order[b]
                b -= 1
            }
            order[b + 1] = key
        }

        val local = arrayOfNulls<SpanMatch>(runCount)
        var processed = 0
        for (cueIdx in order) {
            if ((processed and 7) == 0) checkCancellation()
            processed += 1
            val projected = cues[cueIdx]
            if (!projected.isSearchable) continue
            val offsetInRun = cueIdx - runStart

            var lb = regionStart
            for (q in offsetInRun - 1 downTo 0) {
                val prev = local[q]
                if (prev != null) {
                    lb = prev.end
                    break
                }
            }
            var ub = regionEnd
            for (q in offsetInRun + 1 until runCount) {
                val next = local[q]
                if (next != null) {
                    ub = next.start
                    break
                }
            }
            if (ub <= lb) continue

            val placed = matchGapCue(
                index = index,
                projected = projected,
                lb = lb,
                ub = ub,
                chapter = chapter,
                edgeKind = edgeKind,
                scratch = scratch,
                totalWork = totalWork,
            )
            if (placed != null) {
                local[offsetInRun] = placed
            }
        }

        for (o in 0 until runCount) {
            val placed = local[o]
            if (placed != null) {
                placements[runStart + o] = placed
            }
        }
    }

    private fun matchGapCue(
        index: BookIndex,
        projected: SasayakiEnglishProjection.ProjectedCue,
        lb: Int,
        ub: Int,
        chapter: ChapterRange,
        edgeKind: EdgeKind,
        scratch: AlignScratch,
        totalWork: LongArray,
    ): SpanMatch? {
        val chars = projected.text
        val n = chars.size
        val gapLen = ub - lb
        if (n == 0 || gapLen <= 0) return null
        val isEdgeRegion = edgeKind != EdgeKind.None

        // 1. Unique word-bounded exact match inside [lb, ub). If ambiguous (>= 2 exact hits),
        // reject immediately so fuzzy matching cannot bypass the ambiguity guard.
        if (gapLen >= n) {
            val exactPos = findUniqueWordBoundedExact(index, chars, lb, ub)
            if (exactPos == exactAmbiguous) return null
            if (exactPos >= 0) {
                val allowShort = when {
                    n <= shortCueStrictMaxLen -> when (edgeKind) {
                        EdgeKind.None -> gapLen <= 8
                        EdgeKind.Leading -> exactPos + n == ub
                        EdgeKind.Trailing -> exactPos == lb
                    }
                    n <= shortCueMaxLen -> when (edgeKind) {
                        EdgeKind.None -> gapLen <= 48
                        EdgeKind.Leading -> ub - (exactPos + n) <= edgeShortMaxAnchorDistance
                        EdgeKind.Trailing -> exactPos - lb <= edgeShortMaxAnchorDistance
                    }
                    else -> true
                }
                if (allowShort) {
                    return SpanMatch(
                        start = exactPos,
                        end = exactPos + n,
                        chapter = chapter,
                        score = 1.0,
                        exact = true,
                    )
                }
            }
        }

        // Low-confidence cues (`＊`) only recover via exact unique match, never fuzzy guess.
        if (projected.isLowConfidence) return null

        // 1b. Deterministic spoken-year & chapter-heading canonical exact match inside [lb, ub).
        // Check CanonicalSlice first for headings so mixed forms (e.g. `Chapter 1` + `Chapter I`)
        // are both normalized and properly caught as ambiguous.
        val canonical = projected.canonicalText
        if (projected.hasHeadingKeyword && gapLen <= headingSliceWindow) {
            val query = canonical ?: chars
            val slice = SasayakiEnglishProjection.canonicalizeProjectedHeadingSlice(
                source = index.source,
                wordStart = index.wordStart,
                wordEnd = index.wordEnd,
                blockStart = index.blockStart,
                lb = lb,
                ub = ub,
            )
            if (slice != null) {
                if (slice.text.size >= query.size) {
                    var scan = 0
                    var foundStart = exactNotFound
                    var foundEnd = exactNotFound
                    while (scan + query.size <= slice.text.size) {
                        val pos = findExact(slice.text, query, scan, slice.text.size)
                        if (pos < 0) break
                        if (slice.wordStart[pos] && slice.wordEnd[pos + query.size - 1]) {
                            if (foundStart >= 0) {
                                foundStart = exactAmbiguous
                                break
                            }
                            foundStart = slice.origStart[pos]
                            foundEnd = slice.origEnd[pos + query.size - 1]
                        }
                        scan = pos + 1
                    }
                    if (foundStart == exactAmbiguous) return null
                    if (foundStart >= 0 && foundEnd > foundStart &&
                        isShortGapExactAllowed(foundEnd - foundStart, foundStart, lb, ub, edgeKind)
                    ) {
                        return SpanMatch(
                            start = foundStart,
                            end = foundEnd,
                            chapter = chapter,
                            score = 1.0,
                            exact = true,
                        )
                    }
                }
            } else if (canonical != null && gapLen >= canonical.size) {
                val canonPos = findUniqueWordBoundedExact(index, canonical, lb, ub)
                if (canonPos == exactAmbiguous) return null
                if (canonPos >= 0 && isShortGapExactAllowed(canonical.size, canonPos, lb, ub, edgeKind)) {
                    return SpanMatch(
                        start = canonPos,
                        end = canonPos + canonical.size,
                        chapter = chapter,
                        score = 1.0,
                        exact = true,
                    )
                }
            }
        } else if (canonical != null && gapLen >= canonical.size) {
            val canonPos = findUniqueWordBoundedExact(index, canonical, lb, ub)
            if (canonPos == exactAmbiguous) return null
            if (canonPos >= 0 && isShortGapExactAllowed(canonical.size, canonPos, lb, ub, edgeKind)) {
                return SpanMatch(
                    start = canonPos,
                    end = canonPos + canonical.size,
                    chapter = chapter,
                    score = 1.0,
                    exact = true,
                )
            }
        }

        // 2. Sellers semi-global edit-distance match for cues with enough textual evidence.
        matchGapCueFuzzy(
            index = index,
            chars = chars,
            lb = lb,
            ub = ub,
            chapter = chapter,
            isEdgeRegion = isEdgeRegion,
            scratch = scratch,
            totalWork = totalWork,
        )?.let { return it }

        if (canonical != null && !projected.hasHeadingKeyword) {
            matchGapCueFuzzy(
                index = index,
                chars = canonical,
                lb = lb,
                ub = ub,
                chapter = chapter,
                isEdgeRegion = isEdgeRegion,
                scratch = scratch,
                totalWork = totalWork,
            )?.takeIf { sameAsciiDigits(canonical, index.source, it.start, it.end) }?.let { return it }
        }
        return null
    }

    /** Ensures canonicalized fuzzy fallbacks never substitute a different year or chapter number. */
    private fun sameAsciiDigits(
        needle: IntArray,
        source: IntArray,
        start: Int,
        end: Int,
    ): Boolean {
        var ni = 0
        var si = start
        while (true) {
            while (ni < needle.size && needle[ni] !in '0'.code..'9'.code) ni += 1
            while (si < end && source[si] !in '0'.code..'9'.code) si += 1
            val nDone = ni >= needle.size
            val sDone = si >= end
            if (nDone || sDone) return nDone == sDone
            if (needle[ni] != source[si]) return false
            ni += 1
            si += 1
        }
    }

    private fun isShortGapExactAllowed(
        len: Int,
        exactPos: Int,
        lb: Int,
        ub: Int,
        edgeKind: EdgeKind,
    ): Boolean {
        val gapLen = ub - lb
        return when {
            len <= shortCueStrictMaxLen -> when (edgeKind) {
                EdgeKind.None -> gapLen <= 8
                EdgeKind.Leading -> exactPos + len == ub
                EdgeKind.Trailing -> exactPos == lb
            }
            len <= shortCueMaxLen -> when (edgeKind) {
                EdgeKind.None -> gapLen <= 48
                EdgeKind.Leading -> ub - (exactPos + len) <= edgeShortMaxAnchorDistance
                EdgeKind.Trailing -> exactPos - lb <= edgeShortMaxAnchorDistance
            }
            else -> true
        }
    }

    private fun matchGapCueFuzzy(
        index: BookIndex,
        chars: IntArray,
        lb: Int,
        ub: Int,
        chapter: ChapterRange,
        isEdgeRegion: Boolean,
        scratch: AlignScratch,
        totalWork: LongArray,
    ): SpanMatch? {
        val n = chars.size
        val gapLen = ub - lb
        if (n > maxFuzzyCueLen) return null
        val allowTightShortFuzzy = !isEdgeRegion && n in 5 until gapMinLenForFuzzy && gapLen <= n * 2 + 12
        if (n < gapMinLenForFuzzy && !allowTightShortFuzzy) return null
        if (gapLen < (n + 1) / 2) return null

        val work = gapLen.toLong() * n.toLong()
        if (work > maxSingleDpCells || totalWork[0] + work > maxTotalGapWork) return null
        totalWork[0] += work

        val minSim = when {
            isEdgeRegion -> edgeFuzzyMinSim
            allowTightShortFuzzy -> gapFuzzySimTightShort
            n >= 16 -> gapFuzzySimLong
            else -> gapFuzzySimMedium
        }

        val rawSpan = bestEditSpan(chars, index.source, index.wordStart, lb, ub, scratch) ?: return null
        val snapped = snapSpanToWordBoundaries(chars, index, rawSpan, lb, ub, minSim, scratch)
        val spanLen = snapped.end - snapped.start
        if (spanLen * 100 < n * 65 || spanLen * 100 > n * 145) return null
        if (snapped.similarity < minSim) return null

        val startBounded = index.wordStart[snapped.start] || snapped.start == lb
        val endBounded = index.wordEnd[snapped.end - 1] || snapped.end == ub
        if (!startBounded || !endBounded) return null

        return SpanMatch(
            start = snapped.start,
            end = snapped.end,
            chapter = chapter,
            score = snapped.similarity,
            exact = false,
        )
    }

    private fun findUniqueWordBoundedExact(
        index: BookIndex,
        chars: IntArray,
        lb: Int,
        ub: Int,
    ): Int {
        val len = chars.size
        var scan = lb
        var found = exactNotFound
        while (scan + len <= ub) {
            val pos = findExact(index.source, chars, scan, ub)
            if (pos < 0) break
            if (index.isWordBounded(pos, pos + len)) {
                if (found >= 0) return exactAmbiguous
                found = pos
            }
            scan = pos + 1
        }
        return found
    }

    private fun slidingDicePeaks(
        needle: IntArray,
        hay: IntArray,
        start: Int,
        end: Int,
        scratch: AlignScratch,
    ): DicePeaks {
        val nLen = needle.size
        val n = 2
        if (nLen < n || end - start < n) return DicePeaks(-1, 0.0, -1, 0.0)

        scratch.prepareNeedleGrams(needle, n)
        val delta = maxOf(1, nLen / 12)
        val tryLengths = if (nLen >= 16) intArrayOf(nLen, nLen - delta, nLen + delta) else intArrayOf(nLen)
        val minSeparation = maxOf(8, nLen / 2)

        var bestPos = -1
        var bestScore = 0.0
        var secondPos = -1
        var secondScore = 0.0

        for (tryLen in tryLengths) {
            if (tryLen < n || end - start < tryLen) continue
            val scanEnd = end - tryLen + 1
            val needleGrams = nLen - n + 1
            val candGrams = tryLen - n + 1
            val denom = (needleGrams + candGrams).toDouble()

            scratch.resetWindowGrams()
            var matches = 0
            val initialLimit = start + tryLen - n
            for (i in start..initialLimit) {
                val slot = scratch.findGramSlot(gramKey(hay, i, n))
                if (slot >= 0) matches += scratch.incrementWindowSlot(slot)
            }
            var sim = (matches * 2).toDouble() / denom
            if (sim > bestScore) {
                if (bestPos >= 0 && abs(start - bestPos) >= minSeparation && bestScore > secondScore) {
                    secondPos = bestPos
                    secondScore = bestScore
                }
                bestPos = start
                bestScore = sim
            } else if (bestPos >= 0 && abs(start - bestPos) >= minSeparation && sim > secondScore) {
                secondPos = start
                secondScore = sim
            }
            if (bestScore >= 1.0 && secondScore >= 1.0) break

            for (pos in (start + 1) until scanEnd) {
                val outSlot = scratch.findGramSlot(gramKey(hay, pos - 1, n))
                if (outSlot >= 0) matches += scratch.decrementWindowSlot(outSlot)
                val inSlot = scratch.findGramSlot(gramKey(hay, pos + tryLen - n, n))
                if (inSlot >= 0) matches += scratch.incrementWindowSlot(inSlot)

                sim = (matches * 2).toDouble() / denom
                if (sim > bestScore) {
                    if (bestPos >= 0 && abs(pos - bestPos) >= minSeparation && bestScore > secondScore) {
                        secondPos = bestPos
                        secondScore = bestScore
                    }
                    bestPos = pos
                    bestScore = sim
                } else if (bestPos >= 0 && abs(pos - bestPos) >= minSeparation && sim > secondScore) {
                    secondPos = pos
                    secondScore = sim
                }
            }
            if (bestScore >= 0.96) break
        }
        return DicePeaks(bestPos, bestScore, secondPos, secondScore)
    }

    private fun bestEditSpan(
        needle: IntArray,
        text: IntArray,
        wordStart: BooleanArray,
        lb: Int,
        ub: Int,
        scratch: AlignScratch,
    ): EditSpan? {
        val n = needle.size
        val width = ub - lb
        val minLen = maxOf(1, (n + 1) / 2)
        if (n == 0 || n > maxFuzzyCueLen || width < minLen) return null
        if (n.toLong() * width.toLong() > maxSingleDpCells) return null
        val maxLen = minOf(width, n * 2)

        scratch.ensureRow(n + 1)
        scratch.ensureWidth(width + 1)

        var prevD = scratch.prevD
        var currD = scratch.currD
        var prevS = scratch.prevS
        var currS = scratch.currS
        val endDist = scratch.endDist
        val endStart = scratch.endStart

        for (i in 0..n) {
            prevD[i] = i
            prevS[i] = lb
        }
        endDist[0] = n
        endStart[0] = lb

        for (j in (lb + 1)..ub) {
            val cj = text[j - 1]
            currD[0] = 0
            currS[0] = j
            for (i in 1..n) {
                var d = prevD[i - 1] + if (needle[i - 1] == cj) 0 else 1
                var s = prevS[i - 1]
                var rank = spanLengthTieRank(i, j - s)

                val dl = prevD[i] + 1
                if (dl <= d) {
                    val rl = spanLengthTieRank(i, j - prevS[i])
                    if (dl < d || rl < rank) {
                        d = dl
                        s = prevS[i]
                        rank = rl
                    }
                }
                val du = currD[i - 1] + 1
                if (du <= d) {
                    val ru = spanLengthTieRank(i, j - currS[i - 1])
                    if (du < d || ru < rank) {
                        d = du
                        s = currS[i - 1]
                    }
                }
                currD[i] = d
                currS[i] = s
            }
            endDist[j - lb] = currD[n]
            endStart[j - lb] = currS[n]
            val td = prevD; prevD = currD; currD = td
            val ts = prevS; prevS = currS; currS = ts
        }
        scratch.prevD = prevD
        scratch.currD = currD
        scratch.prevS = prevS
        scratch.currS = currS

        var bestEnd = -1
        var bestLen = 0
        var bestSim = -1.0
        for (j in (lb + minLen)..ub) {
            val len = j - endStart[j - lb]
            if (len < minLen || len > maxLen) continue
            val sim = 1.0 - endDist[j - lb].toDouble() / maxOf(n, len)
            if (sim > bestSim + 1e-9 ||
                (sim > bestSim - 1e-9 && spanLengthTieRank(n, len) < spanLengthTieRank(n, bestLen))
            ) {
                bestSim = sim
                bestEnd = j
                bestLen = len
            }
        }
        if (bestEnd < 0) return null

        val revMaxLen = minOf(maxLen, bestEnd - lb)
        scratch.ensureRev(revMaxLen + 1)
        var revPrev = scratch.revPrev
        var revCurr = scratch.revCurr
        for (k in 0..revMaxLen) revPrev[k] = k

        for (a in 1..n) {
            revCurr[0] = a
            val ca = needle[n - a]
            for (k in 1..revMaxLen) {
                val sub = revPrev[k - 1] + if (ca == text[bestEnd - k]) 0 else 1
                val del = revPrev[k] + 1
                val ins = revCurr[k - 1] + 1
                revCurr[k] = minOf(sub, minOf(del, ins))
            }
            val tmp = revPrev; revPrev = revCurr; revCurr = tmp
        }
        scratch.revPrev = revPrev
        scratch.revCurr = revCurr

        var chosenLen = minLen
        var chosenSim = -1.0
        var chosenWordStart = false
        for (len in minLen..revMaxLen) {
            val sim = 1.0 - revPrev[len].toDouble() / maxOf(n, len)
            val isWs = wordStart[bestEnd - len]
            val better = when {
                sim > chosenSim + 1e-9 -> true
                sim < chosenSim - 1e-9 -> false
                isWs != chosenWordStart -> isWs
                else -> spanLengthTieRank(n, len) < spanLengthTieRank(n, chosenLen)
            }
            if (better) {
                chosenSim = sim
                chosenLen = len
                chosenWordStart = isWs
            }
        }
        return EditSpan(start = bestEnd - chosenLen, end = bestEnd, similarity = chosenSim)
    }

    private fun snapSpanToWordBoundaries(
        needle: IntArray,
        index: BookIndex,
        span: EditSpan,
        lb: Int,
        ub: Int,
        minSim: Double,
        scratch: AlignScratch,
    ): EditSpan {
        if (index.wordStart[span.start] && index.wordEnd[span.end - 1]) return span

        val startCandidates = IntArray(3)
        var startCount = 0
        if (index.wordStart[span.start]) {
            startCandidates[startCount++] = span.start
        } else {
            val leftWs = findNearestWordStart(index.wordStart, span.start, maxOf(lb, span.start - maxSnapOffset), -1)
            val rightWs = findNearestWordStart(index.wordStart, span.start, minOf(span.end - 1, span.start + maxSnapOffset), 1)
            if (leftWs >= 0) startCandidates[startCount++] = leftWs
            if (rightWs >= 0 && rightWs != leftWs) startCandidates[startCount++] = rightWs
            if (startCount == 0) startCandidates[startCount++] = span.start
        }

        val endCandidates = IntArray(3)
        var endCount = 0
        if (index.wordEnd[span.end - 1]) {
            endCandidates[endCount++] = span.end
        } else {
            val leftWe = findNearestWordEnd(index.wordEnd, span.end, maxOf(lb + 1, span.end - maxSnapOffset), -1)
            val rightWe = findNearestWordEnd(index.wordEnd, span.end, minOf(ub, span.end + maxSnapOffset), 1)
            if (leftWe >= 0) endCandidates[endCount++] = leftWe
            if (rightWe >= 0 && rightWe != leftWe) endCandidates[endCount++] = rightWe
            if (endCount == 0) endCandidates[endCount++] = span.end
        }

        var best = span
        var bestBounded = index.wordStart[span.start] && index.wordEnd[span.end - 1]
        for (si in 0 until startCount) {
            val s = startCandidates[si]
            for (ei in 0 until endCount) {
                val e = endCandidates[ei]
                if (e <= s) continue
                val sim = exactEditSimilarity(needle, index.source, s, e, scratch)
                val bounded = index.wordStart[s] && index.wordEnd[e - 1]
                val better = when {
                    bounded && !bestBounded && sim >= minSim && sim >= span.similarity - snapTolerance -> true
                    bounded == bestBounded && sim > best.similarity + 1e-9 -> true
                    else -> false
                }
                if (better) {
                    best = EditSpan(s, e, sim)
                    bestBounded = bounded
                }
            }
        }
        return best
    }

    private fun findNearestWordStart(wordStart: BooleanArray, from: Int, limit: Int, step: Int): Int {
        var pos = from + step
        while (if (step > 0) pos <= limit else pos >= limit) {
            if (wordStart[pos]) return pos
            pos += step
        }
        return -1
    }

    private fun findNearestWordEnd(wordEnd: BooleanArray, fromExclusive: Int, limitExclusive: Int, step: Int): Int {
        var end = fromExclusive + step
        while (if (step > 0) end <= limitExclusive else end >= limitExclusive) {
            if (end > 0 && wordEnd[end - 1]) return end
            end += step
        }
        return -1
    }

    private fun exactEditSimilarity(
        needle: IntArray,
        source: IntArray,
        start: Int,
        end: Int,
        scratch: AlignScratch,
    ): Double {
        val n = needle.size
        val m = end - start
        if (n == 0 && m == 0) return 1.0
        if (n == 0 || m == 0) return 0.0
        if (n.toLong() * m.toLong() > maxSingleDpCells) return 0.0
        scratch.ensureRev(m + 1)
        var prev = scratch.revPrev
        var curr = scratch.revCurr
        for (j in 0..m) prev[j] = j
        for (i in 1..n) {
            curr[0] = i
            val ca = needle[i - 1]
            for (j in 1..m) {
                val sub = prev[j - 1] + if (ca == source[start + j - 1]) 0 else 1
                val del = prev[j] + 1
                val ins = curr[j - 1] + 1
                curr[j] = minOf(sub, minOf(del, ins))
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        scratch.revPrev = prev
        scratch.revCurr = curr
        return 1.0 - prev[m].toDouble() / maxOf(n, m)
    }

    private fun spanLengthTieRank(needleLen: Int, candidateLen: Int): Int {
        val diff = abs(candidateLen - needleLen)
        return diff * 2 + if (candidateLen > needleLen) 1 else 0
    }

    private fun findExact(source: IntArray, text: IntArray, start: Int, end: Int): Int {
        val len = text.size
        if (len == 0) return -1
        val first = text[0]
        val last = end - len
        var index = start
        while (index <= last) {
            if (source[index] == first) {
                var matched = true
                for (i in 1 until len) {
                    if (source[index + i] != text[i]) {
                        matched = false
                        break
                    }
                }
                if (matched) return index
            }
            index += 1
        }
        return -1
    }

    private fun gramKey(array: IntArray, index: Int, n: Int): Int =
        if (n == 1) array[index] else ((array[index] and 0xFFFF) shl 16) or (array[index + 1] and 0xFFFF)
}
