package moe.antimony.hoshi.features.english.sasayaki.transcription

import com.sun.jna.Pointer
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal data class VerdandiForceAlignResult(
    val startFrames: IntArray,
    val endFrames: IntArray,
    val llr: FloatArray,
)

/**
 * Thread-safe English ZipFA Zipformer2 CTC engine backed by Belldandy's native C++20 `libverdandi.so`.
 *
 * Weights are memory-mapped read-only from a single `verdandi.pack` (~10.4 MiB Q8), and each worker
 * acquires a pooled scratch workspace in native code so multiple coroutines can decode speech segments
 * concurrently with linear core scaling and bounded memory (< 200 MB peak).
 */
internal class VerdandiEngine private constructor(
    private val api: VerdandiNative,
    private var handle: Pointer?,
    private val vocab: Array<String>,
    private val frameShiftMs: Long,
    private val timeOffsetMs: Long,
) : EnglishAsrEngine {
    private val lock = ReentrantReadWriteLock()
    private val closed = AtomicBoolean(false)
    private val decodedSegments = AtomicLong(0L)
    private val decodedFrames = AtomicLong(0L)
    private val encodeNanos = AtomicLong(0L)

    val isaName: String get() = api.verdandi_isa_name()
    val vocabSize: Int get() = vocab.size
    val isQuantized: Boolean
        get() = lock.read {
            val h = handle ?: return false
            api.verdandi_is_quantized(h) != 0
        }

    override fun decode(
        segment: EnglishSpeechSegment,
        checkCancellation: () -> Unit,
    ): EnglishDecodedSegment {
        val (logProbs, numFrames) = encodePcmToLogProbs(segment.samples, checkCancellation)
            ?: return EnglishDecodedSegment.Empty
        return decodeCtcLogProbsToWords(logProbs, numFrames, vocab, frameShiftMs, timeOffsetMs)
    }

    fun encodePcmToLogProbs(samples: FloatArray, checkCancellation: () -> Unit): Pair<FloatArray, Int>? {
        checkCancellation()
        if (samples.size < MIN_PCM_SAMPLES) return null

        val numFbankFrames = 1 + (samples.size - FBANK_FRAME_LENGTH) / FBANK_FRAME_SHIFT
        val expectedOut = (numFbankFrames - 7) / 2
        if (expectedOut <= 0) return null

        val vocabSize = vocab.size
        val logProbs = FloatArray(expectedOut * vocabSize)

        val t0 = System.nanoTime()
        val actualOut = lock.read {
            check(!closed.get()) { "VerdandiEngine has been closed" }
            val h = handle ?: throw IllegalStateException("VerdandiEngine handle is null")
            api.verdandi_encode_pcm(h, samples, samples.size, logProbs, expectedOut)
        }
        val elapsedNs = System.nanoTime() - t0
        checkCancellation()

        if (actualOut < 0) {
            val detail = api.verdandi_error().ifBlank { "unknown native encoder error" }
            throw IOException("Verdandi encode failed: $detail")
        }
        if (actualOut == 0) return null

        decodedSegments.incrementAndGet()
        decodedFrames.addAndGet(actualOut.toLong())
        encodeNanos.addAndGet(elapsedNs)

        return logProbs to actualOut
    }

    fun tokenIds(text: String): IntArray? = IntArray(text.length) { i ->
        val piece = text[i].toString()
        val id = vocab.indexOfFirst { it == piece || (piece == " " && it == SPACE_PIECE) }
        if (id <= 0) return null
        id
    }

    fun forceAlign(
        logProbs: FloatArray,
        numFrames: Int,
        tokens: IntArray,
        blankId: Int = 0,
    ): VerdandiForceAlignResult? {
        if (numFrames <= 0 || tokens.isEmpty()) return null
        val requiredElems = numFrames.toLong() * vocab.size.toLong()
        if (requiredElems <= 0L || logProbs.size.toLong() < requiredElems) return null
        val starts = IntArray(tokens.size)
        val ends = IntArray(tokens.size)
        val llr = FloatArray(tokens.size)
        val ok = api.verdandi_ctc_force_align(
            logProbs = logProbs,
            numFrames = numFrames,
            vocabSize = vocab.size,
            tokens = tokens,
            numTokens = tokens.size,
            blankId = blankId,
            outStartFrame = starts,
            outEndFrame = ends,
            outLlr = llr,
        )
        if (ok != 1) return null
        return VerdandiForceAlignResult(starts, ends, llr)
    }

    override fun stats(): EnglishAsrDecodeStats = EnglishAsrDecodeStats(
        segments = decodedSegments.get().toInt(),
        frames = decodedFrames.get(),
        encoderNanos = encodeNanos.get(),
    )

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lock.write {
            val h = handle
            handle = null
            if (h != null) {
                api.verdandi_destroy(h)
            }
        }
    }

    companion object {
        private const val FBANK_FRAME_LENGTH = 400
        private const val FBANK_FRAME_SHIFT = 160
        private const val MIN_PCM_SAMPLES = FBANK_FRAME_LENGTH + 8 * FBANK_FRAME_SHIFT
        private const val SPACE_PIECE = "\u2581"

        fun open(
            packFile: File,
            frameShiftMs: Long = 20L,
            timeOffsetMs: Long = 30L,
            api: VerdandiNative = VerdandiNative.load(),
        ): VerdandiEngine {
            require(packFile.isFile) { "Missing Verdandi pack file: ${packFile.absolutePath}" }
            val handle = api.verdandi_create(packFile.absolutePath)
                ?: throw IOException("Failed to load Verdandi pack: ${api.verdandi_error().ifBlank { packFile.name }}")
            try {
                val vocabSize = api.verdandi_vocab_size(handle)
                if (vocabSize <= 1) {
                    throw IOException("Invalid Verdandi vocabulary size: $vocabSize")
                }
                val vocab = Array(vocabSize) { id -> api.verdandi_token(handle, id) }
                return VerdandiEngine(
                    api = api,
                    handle = handle,
                    vocab = vocab,
                    frameShiftMs = frameShiftMs,
                    timeOffsetMs = timeOffsetMs,
                )
            } catch (error: Throwable) {
                runCatching { api.verdandi_destroy(handle) }
                throw error
            }
        }

        /**
         * Collapses ZipFA character-level CTC `[numFrames, vocab.size]` log-probabilities into
         * space-prefixed word tokens with exact 20 ms acoustic start AND end timestamps.
         *
         * Pure Kotlin so it is directly unit-tested on JVM without requiring native libraries.
         */
        internal fun decodeCtcLogProbsToWords(
            logProbs: FloatArray,
            numFrames: Int,
            vocab: Array<String>,
            frameShiftMs: Long = 20L,
            timeOffsetMs: Long = 30L,
            blankId: Int = 0,
        ): EnglishDecodedSegment {
            val vocabSize = vocab.size
            if (numFrames <= 0 || vocabSize <= 1 || logProbs.size < numFrames * vocabSize) {
                return EnglishDecodedSegment.Empty
            }

            val words = ArrayList<String>(numFrames / 6 + 4)
            val starts = ArrayList<Long>(numFrames / 6 + 4)
            val ends = ArrayList<Long>(numFrames / 6 + 4)

            val buf = StringBuilder(24)
            var wordFirstFrame = -1
            var wordLastFrame = -1
            var pendingSpace = false
            var prevTokenId = -1
            var lastEmittedWordChar = false

            fun flushWord() {
                if (buf.isEmpty()) return
                val text = if (pendingSpace || words.isNotEmpty()) " $buf" else buf.toString()
                words.add(text)
                val startMs = (wordFirstFrame.toLong() * frameShiftMs + timeOffsetMs).coerceAtLeast(0L)
                val endMs = ((wordLastFrame + 1).toLong() * frameShiftMs + timeOffsetMs).coerceAtLeast(startMs + frameShiftMs)
                starts.add(startMs)
                ends.add(endMs)
                buf.setLength(0)
                wordFirstFrame = -1
                wordLastFrame = -1
                pendingSpace = false
                lastEmittedWordChar = false
            }

            for (t in 0 until numFrames) {
                val base = t * vocabSize
                var bestId = 0
                var bestScore = logProbs[base]
                for (v in 1 until vocabSize) {
                    val s = logProbs[base + v]
                    if (s > bestScore) {
                        bestScore = s
                        bestId = v
                    }
                }
                if (bestId == blankId) {
                    prevTokenId = blankId
                    lastEmittedWordChar = false
                    continue
                }
                if (bestId == prevTokenId) {
                    // Only sustained word-character emissions (never repeated <unk> or space)
                    // extend the active word's exact acoustic end frame.
                    if (lastEmittedWordChar && wordFirstFrame >= 0) {
                        wordLastFrame = t
                    }
                    continue
                }
                prevTokenId = bestId

                val piece = vocab[bestId]
                if (piece.isEmpty() || (piece.startsWith("<") && piece.endsWith(">"))) {
                    lastEmittedWordChar = false
                    continue
                }
                if (piece == SPACE_PIECE || piece == " ") {
                    flushWord()
                    pendingSpace = true
                } else {
                    if (wordFirstFrame < 0) wordFirstFrame = t
                    wordLastFrame = t
                    lastEmittedWordChar = true
                    buf.append(piece)
                }
            }
            flushWord()

            if (words.isEmpty()) return EnglishDecodedSegment.Empty
            return EnglishDecodedSegment(
                tokens = words,
                tokenOffsetsMs = LongArray(starts.size) { starts[it] },
                tokenEndOffsetsMs = LongArray(ends.size) { ends[it] },
            )
        }
    }
}
