package moe.antimony.hoshi.features.english.sasayaki.transcription

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device Zipformer2 RNN-T offline recognizer backed by Microsoft ONNX Runtime (`ai.onnxruntime`).
 *
 * Uses the exact same Kotlin code on Android (`onnxruntime-android`) and desktop JVM tests
 * (`onnxruntime`). Every native `OnnxTensor` and `OrtSession.Result` is explicitly closed
 * deterministically to keep memory bounded during multi-hour audiobook transcription.
 */
internal class OnnxEnglishZipformerEngine private constructor(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val encoderOptions: OrtSession.SessionOptions,
    private val decoder: OrtSession,
    private val decoderOptions: OrtSession.SessionOptions,
    private val joiner: OrtSession,
    private val joinerOptions: OrtSession.SessionOptions,
    private val tokens: EnglishTokenTable,
    private val contextSize: Int,
) : EnglishAsrEngine {
    private val closed = AtomicBoolean(false)
    private val statsLock = Any()
    private var cumulativeStats = EnglishAsrDecodeStats()

    private val encoderDim: Int
    private val decoderDim: Int
    private val vocabSize: Int

    init {
        validateIo(encoder, setOf(ENCODER_IN_X, ENCODER_IN_X_LENS), setOf(ENCODER_OUT, ENCODER_OUT_LENS), "encoder")
        validateIo(decoder, setOf(DECODER_IN_Y), setOf(DECODER_OUT), "decoder")
        validateIo(joiner, setOf(JOINER_IN_ENC, JOINER_IN_DEC), setOf(JOINER_OUT_LOGIT), "joiner")

        // Probe decoder/joiner dimensions once with initial [blank, blank] context.
        val probeY = LongArray(contextSize) { tokens.blankId.toLong() }
        val probeDec = runDecoder(probeY, rows = 1)
        decoderDim = probeDec.size
        encoderDim = probeDec.size // Zipformer joiner projects encoder & decoder to matching dim
        vocabSize = tokens.size
    }

    override fun decode(
        segment: EnglishSpeechSegment,
        checkCancellation: () -> Unit,
    ): EnglishDecodedSegment {
        check(!closed.get()) { "English ASR engine has been closed" }
        checkCancellation()
        if (segment.samples.isEmpty()) return EnglishDecodedSegment.Empty

        val t0 = System.nanoTime()
        val features = EnglishKaldiFbank.compute(segment.samples)
        val t1 = System.nanoTime()
        val frameCount = features.size / EnglishAsrConstants.FEATURE_DIM
        if (frameCount == 0) {
            recordStats(EnglishAsrDecodeStats(segments = 1, fbankNanos = t1 - t0))
            return EnglishDecodedSegment.Empty
        }

        checkCancellation()

        // 1. Run Zipformer2 encoder: x[1, T, 80], x_lens[1] -> encoder_out[1, T', D], encoder_out_lens[1]
        val encOut: FloatArray
        val encFrames: Int
        val encDim: Int
        val encValidFrames: Int
        var xTensor: OnnxTensor? = null
        var xLensTensor: OnnxTensor? = null
        try {
            xTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(features),
                longArrayOf(1L, frameCount.toLong(), EnglishAsrConstants.FEATURE_DIM.toLong()),
            )
            xLensTensor = OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(longArrayOf(frameCount.toLong())),
                longArrayOf(1L),
            )
            encoder.run(mapOf(ENCODER_IN_X to xTensor, ENCODER_IN_X_LENS to xLensTensor)).use { result ->
                val outTensor = result.get(ENCODER_OUT).orElseThrow {
                    IllegalStateException("Encoder output '$ENCODER_OUT' is missing")
                } as OnnxTensor
                val lensTensor = result.get(ENCODER_OUT_LENS).orElseThrow {
                    IllegalStateException("Encoder output '$ENCODER_OUT_LENS' is missing")
                } as OnnxTensor
                val shape = outTensor.info.shape
                check(shape.size == 3 && shape[0] == 1L) {
                    "Unexpected encoder_out shape: ${shape.contentToString()}"
                }
                encFrames = shape[1].toInt()
                encDim = shape[2].toInt()
                encValidFrames = readIndexValue(lensTensor, 0).coerceIn(0, encFrames)
                val totalFloats = encFrames * encDim
                encOut = FloatArray(totalFloats)
                outTensor.floatBuffer.get(encOut, 0, totalFloats)
            }
        } finally {
            runCatching { xLensTensor?.close() }
            runCatching { xTensor?.close() }
        }
        val t2 = System.nanoTime()

        if (encValidFrames == 0) {
            recordStats(
                EnglishAsrDecodeStats(
                    segments = 1,
                    frames = frameCount.toLong(),
                    fbankNanos = t1 - t0,
                    encoderNanos = t2 - t1,
                ),
            )
            return EnglishDecodedSegment.Empty
        }

        // 2. Greedy RNN-T decoding (1 symbol per frame max, decoder cached across blank frames).
        val blankId = tokens.blankId
        val unkId = tokens.unkId
        val context = LongArray(contextSize) { blankId.toLong() }
        var decoderOut = runDecoder(context, rows = 1)
        var decoderCalls = 1L
        var joinerCalls = 0L

        val emittedIds = IntArray(encValidFrames)
        val emittedTimesMs = LongArray(encValidFrames)
        var emittedCount = 0

        val encFrameBuf = allocateDirectFloatBuffer(encDim)
        val decFrameBuf = allocateDirectFloatBuffer(decoderOut.size)
        val encShape = longArrayOf(1L, encDim.toLong())
        val decShape = longArrayOf(1L, decoderOut.size.toLong())
        var decTensor: OnnxTensor? = createDirectFloatTensor(decFrameBuf, decoderOut, decShape)

        try {
            for (t in 0 until encValidFrames) {
                if ((t and 15) == 0) checkCancellation()
                encFrameBuf.clear()
                encFrameBuf.put(encOut, t * encDim, encDim)
                encFrameBuf.flip()
                val encTensor = OnnxTensor.createTensor(env, encFrameBuf, encShape)
                val tokenId: Int
                try {
                    val activeDecTensor = checkNotNull(decTensor)
                    joiner.run(mapOf(JOINER_IN_ENC to encTensor, JOINER_IN_DEC to activeDecTensor)).use { result ->
                        val logitTensor = result.get(JOINER_OUT_LOGIT).orElseThrow {
                            IllegalStateException("Joiner output '$JOINER_OUT_LOGIT' is missing")
                        } as OnnxTensor
                        val logitBuf = logitTensor.floatBuffer
                        val vocab = logitTensor.info.shape.last().toInt()
                        tokenId = argmax(logitBuf, vocab)
                    }
                    joinerCalls += 1
                } finally {
                    encTensor.close()
                }

                if (tokenId == blankId || tokenId == unkId) continue

                emittedIds[emittedCount] = tokenId
                emittedTimesMs[emittedCount] = t.toLong() * EnglishAsrConstants.ENCODER_FRAME_MS
                emittedCount += 1

                for (k in 0 until contextSize - 1) {
                    context[k] = context[k + 1]
                }
                context[contextSize - 1] = tokenId.toLong()

                decoderOut = runDecoder(context, rows = 1)
                decoderCalls += 1
                val previousDec = decTensor
                decTensor = null
                previousDec.close()
                decTensor = createDirectFloatTensor(decFrameBuf, decoderOut, decShape)
            }
        } finally {
            runCatching { decTensor?.close() }
        }
        val t3 = System.nanoTime()

        recordStats(
            EnglishAsrDecodeStats(
                segments = 1,
                frames = frameCount.toLong(),
                fbankNanos = t1 - t0,
                encoderNanos = t2 - t1,
                searchNanos = t3 - t2,
                joinerCalls = joinerCalls,
                decoderCalls = decoderCalls,
            ),
        )

        if (emittedCount == 0) return EnglishDecodedSegment.Empty
        return tokens.materialize(
            ids = emittedIds.copyOf(emittedCount),
            timesMs = emittedTimesMs.copyOf(emittedCount),
        )
    }

    override fun stats(): EnglishAsrDecodeStats = synchronized(statsLock) { cumulativeStats }

    private fun recordStats(delta: EnglishAsrDecodeStats) {
        synchronized(statsLock) {
            cumulativeStats += delta
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            // ORT Java API requires SessionOptions to outlive the OrtSession created from it.
            runCatching { joiner.close() }
            runCatching { decoder.close() }
            runCatching { encoder.close() }
            runCatching { joinerOptions.close() }
            runCatching { decoderOptions.close() }
            runCatching { encoderOptions.close() }
        }
    }

    private fun runDecoder(context: LongArray, rows: Int): FloatArray {
        val yTensor = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(context),
            longArrayOf(rows.toLong(), contextSize.toLong()),
        )
        try {
            decoder.run(mapOf(DECODER_IN_Y to yTensor)).use { result ->
                val outTensor = result.get(DECODER_OUT).orElseThrow {
                    IllegalStateException("Decoder output '$DECODER_OUT' is missing")
                } as OnnxTensor
                val buf = outTensor.floatBuffer
                val count = buf.remaining()
                val out = FloatArray(count)
                buf.get(out)
                return out
            }
        } finally {
            yTensor.close()
        }
    }

    private fun createDirectFloatTensor(
        buffer: FloatBuffer,
        values: FloatArray,
        shape: LongArray,
    ): OnnxTensor {
        buffer.clear()
        buffer.put(values)
        buffer.flip()
        return OnnxTensor.createTensor(env, buffer, shape)
    }

    private fun allocateDirectFloatBuffer(count: Int): FloatBuffer =
        ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun readIndexValue(tensor: OnnxTensor, index: Int): Int =
        when (tensor.info.type) {
            OnnxJavaType.INT64 -> tensor.longBuffer.get(index).toInt()
            OnnxJavaType.INT32 -> tensor.intBuffer.get(index)
            else -> error("Unexpected index tensor type: ${tensor.info.type}")
        }

    private fun argmax(buffer: FloatBuffer, length: Int): Int {
        var bestIdx = 0
        var bestVal = buffer.get(0)
        for (i in 1 until length) {
            val v = buffer.get(i)
            if (v > bestVal) {
                bestVal = v
                bestIdx = i
            }
        }
        return bestIdx
    }

    companion object {
        private const val ENCODER_IN_X = "x"
        private const val ENCODER_IN_X_LENS = "x_lens"
        private const val ENCODER_OUT = "encoder_out"
        private const val ENCODER_OUT_LENS = "encoder_out_lens"
        private const val DECODER_IN_Y = "y"
        private const val DECODER_OUT = "decoder_out"
        private const val JOINER_IN_ENC = "encoder_out"
        private const val JOINER_IN_DEC = "decoder_out"
        private const val JOINER_OUT_LOGIT = "logit"

        fun open(
            encoderFile: File,
            decoderFile: File,
            joinerFile: File,
            tokensFile: File,
            intraOpThreads: Int = 2,
            contextSize: Int = EnglishAsrConstants.DECODER_CONTEXT_SIZE,
            disableKleidiAi: Boolean = false,
        ): OnnxEnglishZipformerEngine {
            require(encoderFile.isFile) { "Missing encoder model: ${encoderFile.absolutePath}" }
            require(decoderFile.isFile) { "Missing decoder model: ${decoderFile.absolutePath}" }
            require(joinerFile.isFile) { "Missing joiner model: ${joinerFile.absolutePath}" }
            require(tokensFile.isFile) { "Missing tokens file: ${tokensFile.absolutePath}" }

            val tokens = EnglishTokenTable.parse(tokensFile.readText(Charsets.UTF_8))
            val env = OrtEnvironment.getEnvironment()
            val encoderThreads = intraOpThreads.coerceIn(1, 8)
            val smallSessionThreads = 1

            var encoderSession: OrtSession? = null
            var encoderOptions: OrtSession.SessionOptions? = null
            var decoderSession: OrtSession? = null
            var decoderOptions: OrtSession.SessionOptions? = null
            var joinerSession: OrtSession? = null
            var joinerOptions: OrtSession.SessionOptions? = null
            try {
                val (enc, encOpts) = createSession(
                    env = env,
                    modelFile = encoderFile,
                    intraOpThreads = encoderThreads,
                    disableKleidiAi = disableKleidiAi,
                    dynamicShapeMemorySafe = true,
                )
                encoderSession = enc
                encoderOptions = encOpts
                val (dec, decOpts) = createSession(
                    env = env,
                    modelFile = decoderFile,
                    intraOpThreads = smallSessionThreads,
                    disableKleidiAi = disableKleidiAi,
                    dynamicShapeMemorySafe = false,
                )
                decoderSession = dec
                decoderOptions = decOpts
                val (join, joinOpts) = createSession(
                    env = env,
                    modelFile = joinerFile,
                    intraOpThreads = smallSessionThreads,
                    disableKleidiAi = disableKleidiAi,
                    dynamicShapeMemorySafe = false,
                )
                joinerSession = join
                joinerOptions = joinOpts
                return OnnxEnglishZipformerEngine(
                    env = env,
                    encoder = enc,
                    encoderOptions = encOpts,
                    decoder = dec,
                    decoderOptions = decOpts,
                    joiner = join,
                    joinerOptions = joinOpts,
                    tokens = tokens,
                    contextSize = contextSize,
                )
            } catch (error: Throwable) {
                runCatching { joinerSession?.close() }
                runCatching { decoderSession?.close() }
                runCatching { encoderSession?.close() }
                runCatching { joinerOptions?.close() }
                runCatching { decoderOptions?.close() }
                runCatching { encoderOptions?.close() }
                throw error
            }
        }

        private fun createSession(
            env: OrtEnvironment,
            modelFile: File,
            intraOpThreads: Int,
            disableKleidiAi: Boolean,
            dynamicShapeMemorySafe: Boolean,
        ): Pair<OrtSession, OrtSession.SessionOptions> {
            val options = OrtSession.SessionOptions()
            try {
                options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                options.setIntraOpNumThreads(intraOpThreads)
                options.setInterOpNumThreads(1)
                options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                if (dynamicShapeMemorySafe) {
                    // Variable-length audio segments cause ORT's memory pattern cache and CPU
                    // BFC arena to grow past 1 GB PSS over multi-hour books without shrinking.
                    options.setMemoryPatternOptimization(false)
                    options.setCPUArenaAllocator(false)
                }
                if (disableKleidiAi) {
                    options.addConfigEntry("mlas.disable_kleidiai", "1")
                }
                val session = env.createSession(modelFile.absolutePath, options)
                return session to options
            } catch (error: Throwable) {
                runCatching { options.close() }
                throw error
            }
        }

        private fun validateIo(
            session: OrtSession,
            expectedInputs: Set<String>,
            expectedOutputs: Set<String>,
            role: String,
        ) {
            val actualInputs = session.inputNames
            val actualOutputs = session.outputNames
            require(expectedInputs.all { it in actualInputs }) {
                "ONNX $role missing required inputs $expectedInputs; actual=$actualInputs"
            }
            require(expectedOutputs.all { it in actualOutputs }) {
                "ONNX $role missing required outputs $expectedOutputs; actual=$actualOutputs"
            }
        }
    }
}
