package moe.antimony.hoshi.features.english.sasayaki.transcription

import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.features.sasayaki.SasayakiCue
import moe.antimony.hoshi.features.sasayaki.SasayakiEnglishAligner

/**
 * Stateful incremental aligner for live English audiobook transcription.
 *
 * - Projects the EPUB once on open.
 * - Incrementally builds cues only for newly appended segments (no full-history cue rebuild).
 * - Locks a stable prefix of matched cues so live updates during multi-hour books stay O(tail).
 * - Falls back to global remaining-book cluster re-anchoring if a large chapter skip exceeds the
 *   local 16,384-character resync window.
 * - Performs one final full-book alignment pass when transcription finishes.
 */
internal class EnglishIncrementalAligner(
    book: EpubBook,
    private val cueBuilder: EnglishAsrCueBuilder = EnglishAsrCueBuilder(),
    private val mutableTailCues: Int = DEFAULT_MUTABLE_TAIL_CUES,
    private val chapterSkipResyncThreshold: Int = DEFAULT_SKIP_RESYNC_CUES,
    checkCancellation: () -> Unit = {},
) {
    private val prepared = SasayakiEnglishAligner.prepareBook(book, checkCancellation)

    private var cachedSegmentCount: Int = 0
    private var lastCachedSegmentEndMs: Long = Long.MIN_VALUE
    private val cachedCues = ArrayList<SasayakiCue>()

    private var lockedCueCount: Int = 0
    private var lockedBookCursor: Int = 0
    private val lockedMatches = ArrayList<SasayakiMatch>()
    private var lockedUnmatched: Int = 0
    private var anchored: Boolean = false

    fun alignIncremental(
        segments: List<EnglishTranscribedSegment>,
        checkCancellation: () -> Unit = {},
    ): SasayakiMatchData {
        checkCancellation()
        val cues = updateCachedCues(segments)
        if (cues.isEmpty()) {
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }
        if (prepared.isEmpty) {
            return SasayakiMatchData(emptyList(), cues.size, SasayakiMatchSource.Transcription)
        }

        if (cues.size < lockedCueCount) {
            resetPrefix()
        }

        if (!anchored || lockedCueCount == 0) {
            val full = SasayakiEnglishAligner.alignPrepared(
                prepared = prepared,
                cues = cues,
                initialBookCursor = 0,
                skipStartCluster = false,
                source = SasayakiMatchSource.Transcription,
                useChapterOffsetIds = true,
                checkCancellation = checkCancellation,
            )
            if (full.anchored && full.data.matches.isNotEmpty()) {
                anchored = true
                advancePrefix(full, baseCueOffset = 0, totalCues = cues.size)
            }
            return full.data
        }

        val tailCues = cues.subList(lockedCueCount, cues.size)
        var tailResult = SasayakiEnglishAligner.alignPrepared(
            prepared = prepared,
            cues = tailCues,
            initialBookCursor = lockedBookCursor,
            skipStartCluster = true,
            source = SasayakiMatchSource.Transcription,
            useChapterOffsetIds = true,
            checkCancellation = checkCancellation,
        )

        // If the audiobook skipped a long chapter (>16,384 chars), local Stage 1 resync cannot
        // reach the resumed chapter; trigger a global cluster re-anchor on the unmatched tail.
        val lastMatchedLocalCue = tailResult.matchedCueIndices.lastOrNull() ?: -1
        val trailingStart = lastMatchedLocalCue + 1
        val unmatchedTrailingCount = tailCues.size - trailingStart
        if (unmatchedTrailingCount >= chapterSkipResyncThreshold) {
            val trailingCues = tailCues.subList(trailingStart, tailCues.size)
            val trailingBookCursor = tailResult.matchedAbsEnds.lastOrNull() ?: lockedBookCursor
            val reanchored = SasayakiEnglishAligner.alignPrepared(
                prepared = prepared,
                cues = trailingCues,
                initialBookCursor = trailingBookCursor,
                skipStartCluster = false,
                source = SasayakiMatchSource.Transcription,
                useChapterOffsetIds = true,
                checkCancellation = checkCancellation,
            )
            if (reanchored.anchored && reanchored.data.matches.isNotEmpty()) {
                val mergedMatches = ArrayList<SasayakiMatch>(
                    tailResult.data.matches.size + reanchored.data.matches.size,
                )
                mergedMatches.addAll(tailResult.data.matches)
                mergedMatches.addAll(reanchored.data.matches)
                val mergedCueIndices = IntArray(mergedMatches.size)
                val mergedAbsEnds = IntArray(mergedMatches.size)
                tailResult.matchedCueIndices.copyInto(mergedCueIndices, destinationOffset = 0)
                tailResult.matchedAbsEnds.copyInto(mergedAbsEnds, destinationOffset = 0)
                val prefixMatchCount = tailResult.data.matches.size
                for (i in reanchored.matchedCueIndices.indices) {
                    mergedCueIndices[prefixMatchCount + i] = trailingStart + reanchored.matchedCueIndices[i]
                    mergedAbsEnds[prefixMatchCount + i] = reanchored.matchedAbsEnds[i]
                }
                val prefixUnmatched = (trailingStart - prefixMatchCount).coerceAtLeast(0)
                tailResult = SasayakiEnglishAligner.AlignmentRunResult(
                    data = SasayakiMatchData(
                        matches = mergedMatches,
                        unmatched = prefixUnmatched + reanchored.data.unmatched,
                        source = SasayakiMatchSource.Transcription,
                    ),
                    matchedCueIndices = mergedCueIndices,
                    matchedAbsEnds = mergedAbsEnds,
                    anchored = true,
                )
            }
        }

        val combined = ArrayList<SasayakiMatch>(lockedMatches.size + tailResult.data.matches.size)
        combined.addAll(lockedMatches)
        combined.addAll(tailResult.data.matches)
        val combinedUnmatched = lockedUnmatched + tailResult.data.unmatched

        if (tailResult.data.matches.isNotEmpty()) {
            advancePrefix(tailResult, baseCueOffset = lockedCueCount, totalCues = cues.size)
        }

        return SasayakiMatchData(
            matches = combined,
            unmatched = combinedUnmatched,
            source = SasayakiMatchSource.Transcription,
        )
    }

    fun alignFinal(
        segments: List<EnglishTranscribedSegment>,
        checkCancellation: () -> Unit = {},
    ): SasayakiMatchData {
        checkCancellation()
        resetPrefix()
        val cues = rebuildAllCues(segments)
        if (cues.isEmpty()) {
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }
        return SasayakiEnglishAligner.matchPrepared(
            prepared = prepared,
            cues = cues,
            source = SasayakiMatchSource.Transcription,
            useChapterOffsetIds = true,
            checkCancellation = checkCancellation,
        )
    }

    private fun updateCachedCues(segments: List<EnglishTranscribedSegment>): List<SasayakiCue> {
        if (segments.isEmpty()) {
            cachedSegmentCount = 0
            lastCachedSegmentEndMs = Long.MIN_VALUE
            cachedCues.clear()
            return emptyList()
        }
        val canAppend = segments.size >= cachedSegmentCount &&
            cachedSegmentCount > 0 &&
            segments[cachedSegmentCount - 1].endMs == lastCachedSegmentEndMs &&
            (segments.size == cachedSegmentCount || segments[cachedSegmentCount].startMs >= lastCachedSegmentEndMs)

        if (!canAppend) {
            return rebuildAllCues(segments)
        }
        if (segments.size == cachedSegmentCount) {
            return cachedCues
        }

        val newSegs = segments.subList(cachedSegmentCount, segments.size)
        val newAsrCues = cueBuilder.build(newSegs)
        var nextId = cachedCues.size
        for (asrCue in newAsrCues) {
            var nextCue = asrCue.toSasayakiCue(nextId++)
            if (cachedCues.isNotEmpty()) {
                val prev = cachedCues.last()
                if (nextCue.startTime < prev.endTime) {
                    val clampedEnd = if (nextCue.startTime > prev.startTime) nextCue.startTime else prev.endTime
                    cachedCues[cachedCues.lastIndex] = prev.copy(endTime = clampedEnd)
                    if (nextCue.startTime < clampedEnd) {
                        nextCue = nextCue.copy(startTime = clampedEnd, endTime = maxOf(clampedEnd + 0.04, nextCue.endTime))
                    }
                }
            }
            cachedCues.add(nextCue)
        }
        cachedSegmentCount = segments.size
        lastCachedSegmentEndMs = segments.last().endMs
        return cachedCues
    }

    private fun rebuildAllCues(segments: List<EnglishTranscribedSegment>): List<SasayakiCue> {
        cachedCues.clear()
        val asrCues = cueBuilder.build(segments)
        for (i in asrCues.indices) {
            cachedCues.add(asrCues[i].toSasayakiCue(i))
        }
        cachedSegmentCount = segments.size
        lastCachedSegmentEndMs = segments.lastOrNull()?.endMs ?: Long.MIN_VALUE
        return cachedCues
    }

    private fun advancePrefix(
        result: SasayakiEnglishAligner.AlignmentRunResult,
        baseCueOffset: Int,
        totalCues: Int,
    ) {
        val lockCeiling = totalCues - mutableTailCues
        if (lockCeiling <= baseCueOffset) return

        val matches = result.data.matches
        val cueIndices = result.matchedCueIndices
        val absEnds = result.matchedAbsEnds
        var lastLockableMatchIdx = -1
        for (i in matches.indices) {
            val globalCueIdx = baseCueOffset + cueIndices[i]
            if (globalCueIdx < lockCeiling) {
                lastLockableMatchIdx = i
            } else {
                break
            }
        }
        if (lastLockableMatchIdx < 0) return

        val newLockedCueCount = baseCueOffset + cueIndices[lastLockableMatchIdx] + 1
        val addedMatched = lastLockableMatchIdx + 1
        val coveredCues = newLockedCueCount - baseCueOffset
        for (i in 0..lastLockableMatchIdx) {
            lockedMatches.add(matches[i])
        }
        lockedUnmatched += (coveredCues - addedMatched).coerceAtLeast(0)
        lockedCueCount = newLockedCueCount
        lockedBookCursor = absEnds[lastLockableMatchIdx]
    }

    private fun resetPrefix() {
        lockedCueCount = 0
        lockedBookCursor = 0
        lockedMatches.clear()
        lockedUnmatched = 0
        anchored = false
    }

    companion object {
        private const val DEFAULT_MUTABLE_TAIL_CUES = 40
        private const val DEFAULT_SKIP_RESYNC_CUES = 24
    }
}
