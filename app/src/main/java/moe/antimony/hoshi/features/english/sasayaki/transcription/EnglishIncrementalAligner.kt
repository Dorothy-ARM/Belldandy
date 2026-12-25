package moe.antimony.hoshi.features.english.sasayaki.transcription

import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource

/**
 * Stateful aligner session for live and final English audiobook transcription.
 *
 * Delegates directly to [EnglishTranscriptTokenAligner] so both live incremental updates and
 * final full-book alignment share the exact same reversible EPUB projection, global unique
 * phrase LIS anchoring (handling intro credits and arbitrarily large chapter skips), bounded
 * Myers word-diff, omitted-passage protection, and publication-clean EPUB subtitle text.
 */
internal class EnglishIncrementalAligner(
    book: EpubBook,
    @Suppress("UNUSED_PARAMETER") cueBuilder: EnglishAsrCueBuilder = EnglishAsrCueBuilder(),
    @Suppress("UNUSED_PARAMETER") mutableTailCues: Int = DEFAULT_MUTABLE_TAIL_CUES,
    @Suppress("UNUSED_PARAMETER") chapterSkipResyncThreshold: Int = DEFAULT_SKIP_RESYNC_CUES,
    checkCancellation: () -> Unit = {},
) {
    private val tokenAligner = EnglishTranscriptTokenAligner(book, checkCancellation)

    fun alignIncremental(
        segments: List<EnglishTranscribedSegment>,
        checkCancellation: () -> Unit = {},
    ): SasayakiMatchData {
        checkCancellation()
        if (segments.isEmpty() || tokenAligner.isEmpty) {
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }
        return tokenAligner.align(
            segments = segments,
            finalPass = false,
            checkCancellation = checkCancellation,
        )
    }

    fun alignFinal(
        segments: List<EnglishTranscribedSegment>,
        acousticRefiner: EnglishAcousticGapRefiner? = null,
        checkCancellation: () -> Unit = {},
    ): SasayakiMatchData {
        checkCancellation()
        if (segments.isEmpty() || tokenAligner.isEmpty) {
            return SasayakiMatchData(emptyList(), 0, SasayakiMatchSource.Transcription)
        }
        return tokenAligner.align(
            segments = segments,
            finalPass = true,
            acousticRefiner = acousticRefiner,
            checkCancellation = checkCancellation,
        )
    }

    companion object {
        private const val DEFAULT_MUTABLE_TAIL_CUES = 40
        private const val DEFAULT_SKIP_RESYNC_CUES = 24
    }
}
