package moe.antimony.hoshi.features.english.sasayaki.transcription

internal object EnglishAsrConstants {
    const val SAMPLE_RATE = 16_000
    const val FRAME_LENGTH_MS = 25
    const val FRAME_SHIFT_MS = 10
    const val SUBSAMPLING_FACTOR = 2
    const val ENCODER_FRAME_MS = FRAME_SHIFT_MS * SUBSAMPLING_FACTOR
    const val FEATURE_DIM = 80
    const val VAD_WINDOW_SAMPLES = 512
    const val DECODER_CONTEXT_SIZE = 2

    /** Matches sherpa-onnx PadSequence value: ln(1e-10). */
    const val FEATURE_PAD_VALUE = -23.025851f
}

internal class EnglishPcmChunk(
    val startSample: Long,
    val samples: FloatArray,
) {
    val endSample: Long get() = startSample + samples.size
}

internal class EnglishSpeechSegment(
    val startSample: Long,
    val samples: FloatArray,
    val rawStartMs: Long,
    val rawEndMs: Long,
) {
    val endSample: Long get() = startSample + samples.size
    val startMs: Long get() = startSample * 1000L / EnglishAsrConstants.SAMPLE_RATE
    val endMs: Long get() = endSample * 1000L / EnglishAsrConstants.SAMPLE_RATE
    val lengthMs: Long get() = samples.size.toLong() * 1000L / EnglishAsrConstants.SAMPLE_RATE
}

internal class EnglishDecodedSegment(
    val tokens: List<String>,
    val tokenOffsetsMs: LongArray,
    val tokenEndOffsetsMs: LongArray? = null,
) {
    init {
        require(tokens.size == tokenOffsetsMs.size) {
            "Token count (${tokens.size}) must match offset count (${tokenOffsetsMs.size})"
        }
        require(tokenEndOffsetsMs == null || tokenEndOffsetsMs.size == tokens.size) {
            "Token end offset count (${tokenEndOffsetsMs?.size}) must match token count (${tokens.size})"
        }
    }

    val text: String get() = tokens.joinToString(separator = "")
    val isEmpty: Boolean get() = tokens.isEmpty()

    companion object {
        val Empty = EnglishDecodedSegment(emptyList(), LongArray(0))
    }
}

internal data class EnglishTranscribedSegment(
    val startMs: Long,
    val endMs: Long,
    val rawStartMs: Long,
    val rawEndMs: Long,
    val tokens: List<String>,
    val tokenTimesMs: List<Long>,
    val tokenEndTimesMs: List<Long>? = null,
) {
    init {
        require(tokens.size == tokenTimesMs.size) {
            "Token count (${tokens.size}) must match timestamp count (${tokenTimesMs.size})"
        }
        require(tokenEndTimesMs == null || tokenEndTimesMs.size == tokens.size) {
            "Token end timestamp count (${tokenEndTimesMs?.size}) must match token count (${tokens.size})"
        }
    }

    val text: String get() = tokens.joinToString(separator = "")

    companion object {
        fun fromDecoded(
            speech: EnglishSpeechSegment,
            decoded: EnglishDecodedSegment,
        ): EnglishTranscribedSegment {
            val baseMs = speech.startMs
            val endOffsets = decoded.tokenEndOffsetsMs
            return EnglishTranscribedSegment(
                startMs = baseMs,
                endMs = speech.endMs,
                rawStartMs = speech.rawStartMs,
                rawEndMs = speech.rawEndMs,
                tokens = decoded.tokens,
                tokenTimesMs = List(decoded.tokenOffsetsMs.size) { i -> baseMs + decoded.tokenOffsetsMs[i] },
                tokenEndTimesMs = endOffsets?.let { ends -> List(ends.size) { i -> baseMs + ends[i] } },
            )
        }
    }
}

internal data class EnglishAsrDecodeStats(
    val segments: Int = 0,
    val frames: Long = 0L,
    val fbankNanos: Long = 0L,
    val encoderNanos: Long = 0L,
    val searchNanos: Long = 0L,
    val joinerCalls: Long = 0L,
    val decoderCalls: Long = 0L,
) {
    operator fun plus(other: EnglishAsrDecodeStats): EnglishAsrDecodeStats = EnglishAsrDecodeStats(
        segments = segments + other.segments,
        frames = frames + other.frames,
        fbankNanos = fbankNanos + other.fbankNanos,
        encoderNanos = encoderNanos + other.encoderNanos,
        searchNanos = searchNanos + other.searchNanos,
        joinerCalls = joinerCalls + other.joinerCalls,
        decoderCalls = decoderCalls + other.decoderCalls,
    )
}

internal interface EnglishAsrEngine : AutoCloseable {
    fun decode(
        segment: EnglishSpeechSegment,
        checkCancellation: () -> Unit = {},
    ): EnglishDecodedSegment

    fun decodeBatch(
        segments: List<EnglishSpeechSegment>,
        checkCancellation: () -> Unit = {},
    ): List<EnglishDecodedSegment> = segments.map { decode(it, checkCancellation) }

    fun stats(): EnglishAsrDecodeStats = EnglishAsrDecodeStats()
}
