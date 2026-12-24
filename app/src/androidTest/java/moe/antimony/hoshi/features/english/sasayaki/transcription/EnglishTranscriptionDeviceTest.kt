package moe.antimony.hoshi.features.english.sasayaki.transcription

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.transcription.AndroidSasayakiAudioDecoder
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiRuntimeRepository
import moe.antimony.hoshi.features.sasayaki.transcription.TRANSCRIPTION_SAMPLE_RATE
import moe.antimony.hoshi.features.sasayaki.transcription.transcriptionRuntimeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device ONNX Runtime + English Zipformer verification tests.
 *
 * Uses only test-owned temporary files in cacheDir and read-only reads of pre-installed model
 * weights (never invoking SasayakiModelStore.ensure() or mutating user books/preferences).
 */
@RunWith(AndroidJUnit4::class)
class EnglishTranscriptionDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val arguments = InstrumentationRegistry.getArguments()

    @Test
    fun dynamicQuantizeMatMulRunsWithoutSigillAndMatchesReference() {
        val m = 4
        val k = 128
        val n = 64
        val input = FloatArray(m * k) { i -> ((i % 29) - 14) * 0.125f }
        val weights = ByteArray(k * n) { i -> (((i * 7 + 13) % 121) - 60).toByte() }
        val weightScale = 0.025f
        val modelBytes = buildDynamicQuantizeMatMulOnnxModel(m, k, n, weights, weightScale)

        val expected = referenceDynamicQuantizeMatMul(input, m, k, n, weights, weightScale)

        val defaultOut = runSingleModel(modelBytes, input, m, k, disableKleidiAi = false)
        val fallbackOut = runSingleModel(modelBytes, input, m, k, disableKleidiAi = true)

        assertEquals(expected.size, defaultOut.size)
        assertEquals(expected.size, fallbackOut.size)
        var maxDiffVsRef = 0f
        var maxDiffBetweenPaths = 0f
        for (i in expected.indices) {
            assertTrue("Default ORT output[$i] must be finite", defaultOut[i].isFinite())
            assertTrue("Fallback ORT output[$i] must be finite", fallbackOut[i].isFinite())
            maxDiffVsRef = max(maxDiffVsRef, abs(defaultOut[i] - expected[i]))
            maxDiffBetweenPaths = max(maxDiffBetweenPaths, abs(defaultOut[i] - fallbackOut[i]))
        }
        Log.i(
            TAG,
            "DynamicQuantizeMatMul smoke OK: maxDiffVsRef=$maxDiffVsRef maxDiffKleidiVsFallback=$maxDiffBetweenPaths",
        )
        assertTrue("Default ORT output diverged from reference: maxDiff=$maxDiffVsRef", maxDiffVsRef < 0.05f)
        assertTrue(
            "Default vs mlas.disable_kleidiai=1 diverged: maxDiff=$maxDiffBetweenPaths",
            maxDiffBetweenPaths < 0.02f,
        )
    }

    @Test
    fun zipformerRealClipMatchesAcrossPresetsKleidiAiAndPauseResume() = runBlocking {
        val clipPath = arguments.getString("englishClip")
        assumeTrue("Pass -e englishClip /path/to/clip.wav to run real Zipformer device test", !clipPath.isNullOrBlank())
        val clipFile = File(clipPath!!)
        assertTrue("Missing englishClip: ${clipFile.absolutePath}", clipFile.isFile)

        val resources = EnglishTranscriptionResources(context, Dispatchers.IO)
        assertTrue("64-bit ABI required for English ASR", resources.isAbiSupported())
        val manifest = resources.loadManifest()
        val modelDir = resources.modelDirectory(manifest)
        val encoderFile = File(modelDir, manifest.encoderFile)
        val decoderFile = File(modelDir, manifest.decoderFile)
        val joinerFile = File(modelDir, manifest.joinerFile)
        val tokensFile = File(modelDir, manifest.tokensFile)
        assumeTrue(
            "Pre-installed English ASR model not present in ${modelDir.absolutePath}",
            encoderFile.isFile && decoderFile.isFile && joinerFile.isFile && tokensFile.isFile,
        )

        // Load verified audio decoder library strictly read-only without invoking SasayakiModelStore.ensure().
        val runtimeCatalog = transcriptionRuntimeCatalog(context)
        val supportedAbis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        val abi = supportedAbis.first { it in runtimeCatalog }
        val runtimeDir = File(context.noBackupFilesDir, "SasayakiRuntime/$abi")
        val runtimeSpec = runtimeCatalog.getValue(abi).single()
        val runtimeLib = File(runtimeDir, runtimeSpec.name)
        assumeTrue("Pre-installed audio runtime not present at ${runtimeLib.absolutePath}", runtimeLib.isFile)
        SasayakiRuntimeRepository(context, Dispatchers.IO).load(runtimeDir)

        val decoder = AndroidSasayakiAudioDecoder(context, Dispatchers.IO)
        val source = clipFile.toURI().toString()
        val duration = decoder.duration(source)
        assertTrue("Expected positive clip duration, got $duration", duration >= 5.0)

        // Decode clip once into speech segments to benchmark and verify engine parity directly.
        val speechSegments = ArrayList<EnglishSpeechSegment>()
        val vadScorer = EnglishEnergyVadScorer()
        val vad = EnglishVadSegmenter(vadScorer)
        decoder.decode(source, 0.0) { chunk ->
            if (chunk.samples.isNotEmpty()) {
                speechSegments.addAll(vad.feed(EnglishPcmChunk(chunk.startSample, chunk.samples)))
            }
        }
        speechSegments.addAll(vad.flush())
        assertTrue("Expected at least 2 speech segments from clip, got ${speechSegments.size}", speechSegments.size >= 2)

        val cores = Runtime.getRuntime().availableProcessors()

        suspend fun runPreset(
            preset: SasayakiTranscriptionPreset,
            disableKleidiAi: Boolean,
        ): Pair<List<EnglishTranscribedSegment>, Long> {
            val cfg = EnglishZipformerTranscriptionBackend.parallelismForPreset(preset, cores)
            val engine = OnnxEnglishZipformerEngine.open(
                encoderFile = encoderFile,
                decoderFile = decoderFile,
                joinerFile = joinerFile,
                tokensFile = tokensFile,
                intraOpThreads = cfg.intraOpThreads,
                contextSize = manifest.contextSize,
                disableKleidiAi = disableKleidiAi,
            )
            val results = ArrayList<EnglishTranscribedSegment>()
            val started = SystemClock.elapsedRealtime()
            try {
                runOrderedParallelPipeline<EnglishSpeechSegment, EnglishTranscribedSegment>(
                    workerCount = cfg.workerCount,
                    maxInFlight = (cfg.workerCount * 2).coerceAtLeast(2),
                    producerDispatcher = Dispatchers.IO,
                    workerDispatcher = Dispatchers.Default,
                    produce = { submit ->
                        for (seg in speechSegments) submit(seg)
                    },
                    process = { seg ->
                        val decoded = engine.decode(seg) {}
                        EnglishTranscribedSegment.fromDecoded(seg, decoded)
                    },
                    onReadyBatch = { ready -> results.addAll(ready) },
                )
            } finally {
                engine.close()
            }
            val elapsedMs = SystemClock.elapsedRealtime() - started
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            val rtf = (elapsedMs / 1000.0) / duration
            val speedX = duration / (elapsedMs / 1000.0).coerceAtLeast(0.001)
            Log.i(
                TAG,
                "preset=${preset.name} disableKleidiAi=$disableKleidiAi workers=${cfg.workerCount} " +
                    "intra=${cfg.intraOpThreads} duration=${"%.2f".format(duration)}s elapsed=${elapsedMs}ms " +
                    "speed=${"%.2f".format(speedX)}x rtf=${"%.4f".format(rtf)} " +
                    "nativeHeapMB=${Debug.getNativeHeapAllocatedSize() / (1024 * 1024)} " +
                    "totalPssMB=${memInfo.totalPss / 1024} segments=${results.size}",
            )
            return results to elapsedMs
        }

        val (lightSegs, _) = runPreset(SasayakiTranscriptionPreset.Light, disableKleidiAi = false)
        val (balancedSegs, _) = runPreset(SasayakiTranscriptionPreset.Balanced, disableKleidiAi = false)
        val (fastSegs, _) = runPreset(SasayakiTranscriptionPreset.Fast, disableKleidiAi = false)
        val (noKleidiSegs, _) = runPreset(SasayakiTranscriptionPreset.Light, disableKleidiAi = true)

        val fullText = lightSegs.joinToString(" ") { it.text.trim() }.trim()
        Log.i(TAG, "Recognized text (${fullText.length} chars): ${fullText.take(260)}")
        assertTrue("Expected substantial non-empty English recognition text, got: '$fullText'", fullText.length >= 100)
        assertEquals("Balanced preset must match Light preset exactly", lightSegs, balancedSegs)
        assertEquals("Fast preset must match Light preset exactly", lightSegs, fastSegs)

        val noKleidiText = noKleidiSegs.joinToString(" ") { it.text.trim() }.trim()
        val expectedWords = fullText.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        val fallbackWords = noKleidiText.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        val overlap = expectedWords.toSet().intersect(fallbackWords.toSet()).size.toDouble() /
            max(1, expectedWords.toSet().size)
        Log.i(TAG, "KleidiAI vs fallback word-set overlap=${"%.4f".format(overlap)} exactEqual=${fullText == noKleidiText}")
        assertTrue("Default KleidiAI and fallback text diverged sharply (overlap=$overlap)", overlap >= 0.90)

        // Verify mid-clip pause & resume using warm VAD noise floor on the real decoder + engine.
        val pauseSample = speechSegments.first().endSample
        val resumedSegs = ArrayList<EnglishSpeechSegment>()
        val resumeVad = EnglishVadSegmenter(EnglishEnergyVadScorer(initialNoiseFloorDb = vadScorer.lastNoiseFloorDb))
        decoder.decode(source, pauseSample.toDouble() / TRANSCRIPTION_SAMPLE_RATE) { chunk ->
            if (chunk.samples.isNotEmpty()) {
                resumedSegs.addAll(resumeVad.feed(EnglishPcmChunk(chunk.startSample, chunk.samples)))
            }
        }
        resumedSegs.addAll(resumeVad.flush())
        assertTrue("Resumed decode must produce remaining speech segments", resumedSegs.isNotEmpty())
        val resumeEngine = OnnxEnglishZipformerEngine.open(
            encoderFile = encoderFile,
            decoderFile = decoderFile,
            joinerFile = joinerFile,
            tokensFile = tokensFile,
            intraOpThreads = 2,
            contextSize = manifest.contextSize,
        )
        try {
            val decodedResumed = resumedSegs.map { seg ->
                EnglishTranscribedSegment.fromDecoded(seg, resumeEngine.decode(seg) {})
            }
            val resumedText = decodedResumed.joinToString(" ") { it.text.trim() }.trim()
            assertTrue("Resumed recognition must produce non-empty English text", resumedText.length >= 40)
            assertTrue(
                "Resumed timestamps must not regress before pause boundary",
                decodedResumed.all { it.startMs >= (pauseSample * 1000L / TRANSCRIPTION_SAMPLE_RATE) - 500L },
            )
            // Verify cooperative cancellation aborts cleanly inside decode.
            var cancelled = false
            try {
                resumeEngine.decode(resumedSegs.first()) { throw CancellationException("Test cancel") }
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("Cancellation callback must abort decode cleanly", cancelled)
        } finally {
            resumeEngine.close()
        }
    }

    private fun runSingleModel(
        modelBytes: ByteArray,
        input: FloatArray,
        m: Int,
        k: Int,
        disableKleidiAi: Boolean,
    ): FloatArray {
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions()
        var session: OrtSession? = null
        var xTensor: OnnxTensor? = null
        try {
            options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            if (disableKleidiAi) {
                options.addConfigEntry("mlas.disable_kleidiai", "1")
            }
            session = env.createSession(modelBytes, options)
            xTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(m.toLong(), k.toLong()))
            session.run(mapOf("x" to xTensor)).use { result ->
                val outTensor = result.get("y").orElseThrow { IllegalStateException("Missing y") } as OnnxTensor
                val buf = outTensor.floatBuffer
                val out = FloatArray(buf.remaining())
                buf.get(out)
                return out
            }
        } finally {
            runCatching { xTensor?.close() }
            runCatching { session?.close() }
            runCatching { options.close() }
        }
    }

    private fun referenceDynamicQuantizeMatMul(
        input: FloatArray,
        m: Int,
        k: Int,
        n: Int,
        weights: ByteArray,
        weightScale: Float,
    ): FloatArray {
        var minVal = 0f
        var maxVal = 0f
        for (v in input) {
            minVal = min(minVal, v)
            maxVal = max(maxVal, v)
        }
        val xScale = ((maxVal - minVal) / 255f).coerceAtLeast(1e-8f)
        val xZp = (-minVal / xScale).roundToInt().coerceIn(0, 255)
        val xQuant = IntArray(input.size) { i -> ((input[i] / xScale).roundToInt() + xZp).coerceIn(0, 255) }

        val out = FloatArray(m * n)
        val combinedScale = xScale * weightScale
        for (row in 0 until m) {
            for (col in 0 until n) {
                var acc = 0
                for (j in 0 until k) {
                    acc += (xQuant[row * k + j] - xZp) * weights[j * n + col].toInt()
                }
                out[row * n + col] = acc * combinedScale
            }
        }
        return out
    }

    /**
     * Constructs a minimal valid ONNX ModelProto (ir_version=7, opset=11) containing
     * `DynamicQuantizeLinear -> MatMulInteger -> Cast(FLOAT) -> Mul(x_scale * w_scale)` with
     * constant symmetric int8 weights and positive scalar scale so ORT fuses `DynamicQuantizeMatMul`.
     */
    private fun buildDynamicQuantizeMatMulOnnxModel(
        m: Int,
        k: Int,
        n: Int,
        weights: ByteArray,
        weightScale: Float,
    ): ByteArray {
        val nodeDql = protoMessage {
            writeString(1, "x")
            writeString(2, "x_q")
            writeString(2, "x_scale")
            writeString(2, "x_zp")
            writeString(3, "dql")
            writeString(4, "DynamicQuantizeLinear")
        }
        val nodeMmi = protoMessage {
            writeString(1, "x_q")
            writeString(1, "w_q")
            writeString(1, "x_zp")
            writeString(1, "w_zp")
            writeString(2, "mm_i32")
            writeString(3, "mmi")
            writeString(4, "MatMulInteger")
        }
        val attrCastToFloat = protoMessage {
            writeString(1, "to")
            writeVarint(3, 1L) // TensorProto.DataType.FLOAT = 1
            writeVarint(20, 2L) // AttributeProto.AttributeType.INT = 2
        }
        val nodeCast = protoMessage {
            writeString(1, "mm_i32")
            writeString(2, "mm_f32")
            writeString(3, "cast")
            writeString(4, "Cast")
            writeBytes(5, attrCastToFloat)
        }
        val nodeScaleMul = protoMessage {
            writeString(1, "x_scale")
            writeString(1, "w_scale")
            writeString(2, "combined_scale")
            writeString(3, "scale_mul")
            writeString(4, "Mul")
        }
        val nodeOutMul = protoMessage {
            writeString(1, "mm_f32")
            writeString(1, "combined_scale")
            writeString(2, "y")
            writeString(3, "out_mul")
            writeString(4, "Mul")
        }

        val initWq = protoMessage {
            writeVarint(1, k.toLong())
            writeVarint(1, n.toLong())
            writeVarint(2, 3L) // TensorProto.DataType.INT8 = 3
            writeString(8, "w_q")
            writeBytes(9, weights)
        }
        val initWScale = protoMessage {
            writeVarint(2, 1L) // FLOAT scalar
            writeString(8, "w_scale")
            writeBytes(9, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(weightScale).array())
        }
        val initWZp = protoMessage {
            writeVarint(2, 3L) // INT8 scalar zero point = 0
            writeString(8, "w_zp")
            writeBytes(9, byteArrayOf(0))
        }

        val inputX = valueInfoFloat("x", longArrayOf(m.toLong(), k.toLong()))
        val outputY = valueInfoFloat("y", longArrayOf(m.toLong(), n.toLong()))

        val graph = protoMessage {
            writeBytes(1, nodeDql)
            writeBytes(1, nodeMmi)
            writeBytes(1, nodeCast)
            writeBytes(1, nodeScaleMul)
            writeBytes(1, nodeOutMul)
            writeString(2, "dqm_smoke")
            writeBytes(5, initWq)
            writeBytes(5, initWScale)
            writeBytes(5, initWZp)
            writeBytes(11, inputX)
            writeBytes(12, outputY)
        }

        val opset = protoMessage {
            writeString(1, "")
            writeVarint(2, 11L)
        }

        return protoMessage {
            writeVarint(1, 7L) // ir_version = 7
            writeBytes(7, graph)
            writeBytes(8, opset)
        }
    }

    private fun valueInfoFloat(name: String, dims: LongArray): ByteArray {
        val shape = protoMessage {
            for (d in dims) {
                writeBytes(1, protoMessage { writeVarint(1, d) })
            }
        }
        val tensorType = protoMessage {
            writeVarint(1, 1L) // FLOAT
            writeBytes(2, shape)
        }
        val typeProto = protoMessage {
            writeBytes(1, tensorType)
        }
        return protoMessage {
            writeString(1, name)
            writeBytes(2, typeProto)
        }
    }

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarint(fieldNumber: Int, value: Long) {
            writeRawVarint(((fieldNumber shl 3) or 0).toLong())
            writeRawVarint(value)
        }

        fun writeBytes(fieldNumber: Int, data: ByteArray) {
            writeRawVarint(((fieldNumber shl 3) or 2).toLong())
            writeRawVarint(data.size.toLong())
            out.write(data)
        }

        fun writeString(fieldNumber: Int, text: String) {
            writeBytes(fieldNumber, text.toByteArray(Charsets.UTF_8))
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeRawVarint(initial: Long) {
            var v = initial
            while ((v and 0x7FL.inv()) != 0L) {
                out.write(((v and 0x7FL) or 0x80L).toInt())
                v = v ushr 7
            }
            out.write((v and 0x7FL).toInt())
        }
    }

    private fun protoMessage(block: ProtoWriter.() -> Unit): ByteArray =
        ProtoWriter().apply(block).toByteArray()

    companion object {
        private const val TAG = "EnglishAsrDeviceTest"
    }
}
