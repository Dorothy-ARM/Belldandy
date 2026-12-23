package moe.antimony.hoshi.features.english.sasayaki.transcription

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Kaldi-compatible 80-dim log-mel filterbank feature extractor aligned with
 * `kaldi-native-fbank` / `sherpa-onnx` default Zipformer settings:
 * - 16 kHz mono float32 PCM in `[-1, 1]` (no 32768 scaling)
 * - 25 ms frame length (400 samples), 10 ms frame shift (160 samples)
 * - `snip_edges = false` with reflection padding, DC removal, preemphasis 0.97
 * - Povey window, zero-padded to 512-point real FFT power spectrum
 * - 80 triangular mel bins across `[20, 7600]` Hz, `ln(max(energy, float_eps))`
 */
internal object EnglishKaldiFbank {
    const val FRAME_LENGTH = EnglishAsrConstants.SAMPLE_RATE * EnglishAsrConstants.FRAME_LENGTH_MS / 1000
    const val FRAME_SHIFT = EnglishAsrConstants.SAMPLE_RATE * EnglishAsrConstants.FRAME_SHIFT_MS / 1000
    const val PADDED_LENGTH = 512
    const val NUM_BINS = EnglishAsrConstants.FEATURE_DIM

    private const val PREEMPH_COEFF = 0.97
    private const val LOW_FREQ = 20.0
    private const val HIGH_FREQ = EnglishAsrConstants.SAMPLE_RATE / 2.0 - 400.0
    private const val FLOAT_EPSILON = 1.1920928955078125e-7

    private val poveyWindow: DoubleArray = buildPoveyWindow()
    private val melFirstIndex: IntArray
    private val melWeights: Array<DoubleArray>
    private val fftBitReverse: IntArray = buildBitReverse(PADDED_LENGTH)
    private val fftCos: DoubleArray
    private val fftSin: DoubleArray

    init {
        val numFftBins = PADDED_LENGTH / 2
        val fftBinWidth = EnglishAsrConstants.SAMPLE_RATE.toDouble() / PADDED_LENGTH
        val melLow = melScale(LOW_FREQ)
        val melHigh = melScale(HIGH_FREQ)
        val melDelta = (melHigh - melLow) / (NUM_BINS + 1)

        melFirstIndex = IntArray(NUM_BINS)
        melWeights = Array(NUM_BINS) { bin ->
            val leftMel = melLow + bin * melDelta
            val centerMel = melLow + (bin + 1) * melDelta
            val rightMel = melLow + (bin + 2) * melDelta
            val full = DoubleArray(numFftBins)
            var first = -1
            var last = -1
            for (i in 0 until numFftBins) {
                val mel = melScale(fftBinWidth * i)
                if (mel > leftMel && mel < rightMel) {
                    full[i] = if (mel <= centerMel) {
                        (mel - leftMel) / (centerMel - leftMel)
                    } else {
                        (rightMel - mel) / (rightMel - centerMel)
                    }
                    if (first == -1) first = i
                    last = i
                }
            }
            check(first >= 0) { "Mel bin $bin covers no FFT bins" }
            melFirstIndex[bin] = first
            full.copyOfRange(first, last + 1)
        }

        val half = PADDED_LENGTH / 2
        fftCos = DoubleArray(half)
        fftSin = DoubleArray(half)
        for (k in 0 until half) {
            val angle = -2.0 * PI * k / PADDED_LENGTH
            fftCos[k] = cos(angle)
            fftSin[k] = sin(angle)
        }
    }

    /** Matches kaldi `NumFrames` with `snip_edges = false` and end-of-stream flush. */
    fun frameCount(numSamples: Int): Int {
        if (numSamples <= 0) return 0
        return (numSamples + FRAME_SHIFT / 2) / FRAME_SHIFT
    }

    /**
     * Computes `[frames * 80]` row-major float32 log-mel features.
     * Stateless and safe to call concurrently from multiple threads.
     */
    fun compute(samples: FloatArray): FloatArray {
        val frames = frameCount(samples.size)
        if (frames == 0) return FloatArray(0)

        val out = FloatArray(frames * NUM_BINS)
        val frame = DoubleArray(PADDED_LENGTH)
        val re = DoubleArray(PADDED_LENGTH)
        val im = DoubleArray(PADDED_LENGTH)
        val power = DoubleArray(PADDED_LENGTH / 2 + 1)

        for (i in 0 until frames) {
            extractWindow(samples, i, frame)
            computePowerSpectrum(frame, re, im, power)
            val base = i * NUM_BINS
            for (bin in 0 until NUM_BINS) {
                val weights = melWeights[bin]
                val first = melFirstIndex[bin]
                var acc = 0.0
                for (k in weights.indices) {
                    acc += weights[k] * power[first + k]
                }
                out[base + bin] = ln(max(acc, FLOAT_EPSILON)).toFloat()
            }
        }
        return out
    }

    private fun extractWindow(samples: FloatArray, frameIndex: Int, frame: DoubleArray) {
        val numSamples = samples.size
        val start = frameIndex * FRAME_SHIFT + FRAME_SHIFT / 2 - FRAME_LENGTH / 2
        var sum = 0.0
        for (n in 0 until FRAME_LENGTH) {
            var s = start + n
            while (s < 0 || s >= numSamples) {
                s = if (s < 0) -s - 1 else 2 * numSamples - 1 - s
            }
            val v = samples[s].toDouble()
            frame[n] = v
            sum += v
        }
        val mean = sum / FRAME_LENGTH
        for (n in 0 until FRAME_LENGTH) {
            frame[n] -= mean
        }
        for (n in FRAME_LENGTH - 1 downTo 1) {
            frame[n] -= PREEMPH_COEFF * frame[n - 1]
        }
        frame[0] -= PREEMPH_COEFF * frame[0]
        for (n in 0 until FRAME_LENGTH) {
            frame[n] *= poveyWindow[n]
        }
        for (n in FRAME_LENGTH until PADDED_LENGTH) {
            frame[n] = 0.0
        }
    }

    private fun computePowerSpectrum(
        input: DoubleArray,
        re: DoubleArray,
        im: DoubleArray,
        power: DoubleArray,
    ) {
        val n = PADDED_LENGTH
        for (i in 0 until n) {
            re[fftBitReverse[i]] = input[i]
            im[i] = 0.0
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val step = n / len
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val a = start + k
                    val b = a + half
                    val wr = fftCos[k * step]
                    val wi = fftSin[k * step]
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                }
                start += len
            }
            len = len shl 1
        }
        for (k in 0..n / 2) {
            val rk = re[k]
            val ik = im[k]
            power[k] = rk * rk + ik * ik
        }
    }

    private fun buildPoveyWindow(): DoubleArray {
        val w = DoubleArray(FRAME_LENGTH)
        val a = 2.0 * PI / (FRAME_LENGTH - 1)
        for (n in 0 until FRAME_LENGTH) {
            w[n] = (0.5 - 0.5 * cos(a * n)).pow(0.85)
        }
        return w
    }

    private fun buildBitReverse(n: Int): IntArray {
        var bits = 0
        while ((1 shl bits) < n) bits++
        return IntArray(n) { i ->
            var r = 0
            for (b in 0 until bits) {
                r = (r shl 1) or ((i ushr b) and 1)
            }
            r
        }
    }

    internal fun melScale(freq: Double): Double = 1127.0 * ln(1.0 + freq / 700.0)
}
