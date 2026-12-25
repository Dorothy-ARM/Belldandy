package moe.antimony.hoshi.features.english.sasayaki.transcription

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer

/**
 * JNA binding to Belldandy's self-developed C++20 English ASR & CTC alignment engine (`libverdandi.so`).
 *
 * Kept explicitly in `proguard-rules.pro` (`VerdandiNative**`). Uses strictly NEON / DotProd / I8MM
 * on arm64-v8a (zero SME/SME2, zero ONNX Runtime).
 */
internal interface VerdandiNative : Library {
    fun verdandi_isa_name(): String
    fun verdandi_error(): String
    fun verdandi_create(packPath: String): Pointer?
    fun verdandi_destroy(handle: Pointer?)
    fun verdandi_vocab_size(handle: Pointer): Int
    fun verdandi_token(handle: Pointer, tokenId: Int): String
    fun verdandi_is_quantized(handle: Pointer): Int
    fun verdandi_compute_fbank(
        pcm: FloatArray?,
        numSamples: Int,
        outFbank: FloatArray?,
        maxFrames: Int,
    ): Int
    fun verdandi_output_frames(numFbankFrames: Int): Int
    fun verdandi_encode_fbank(
        handle: Pointer,
        fbank: FloatArray,
        numFrames: Int,
        outLogProbs: FloatArray,
        maxOutFrames: Int,
    ): Int
    fun verdandi_encode_pcm(
        handle: Pointer,
        pcm: FloatArray,
        numSamples: Int,
        outLogProbs: FloatArray,
        maxOutFrames: Int,
    ): Int
    fun verdandi_ctc_force_align(
        logProbs: FloatArray,
        numFrames: Int,
        vocabSize: Int,
        tokens: IntArray,
        numTokens: Int,
        blankId: Int,
        outStartFrame: IntArray,
        outEndFrame: IntArray,
        outLlr: FloatArray?,
    ): Int
    fun verdandi_ctc_force_align_u8(
        negLogProbsU8: ByteArray,
        quantScale: Float,
        numFrames: Int,
        vocabSize: Int,
        tokens: IntArray,
        numTokens: Int,
        blankId: Int,
        outStartFrame: IntArray,
        outEndFrame: IntArray,
        outLlr: FloatArray?,
    ): Int

    companion object {
        @Volatile
        private var cached: VerdandiNative? = null

        fun load(): VerdandiNative = cached ?: synchronized(this) {
            cached ?: Native.load(
                "verdandi", VerdandiNative::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"),
            ).also { cached = it }
        }
    }
}
