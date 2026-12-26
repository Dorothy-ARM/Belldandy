package moe.antimony.hoshi.features.english.sasayaki.transcription

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Scores sequential 512-sample (32 ms at 16 kHz) windows with speech probability in `[0, 1]`. */
internal interface EnglishVadScorer {
    fun score(windows: List<FloatArray>): DoubleArray

    /**
     * Zero-copy window scoring over a contiguous PCM chunk with optional leading [pendingWindow].
     * Defaults to materializing windows and delegating to [score] for custom scorers/tests.
     */
    fun scoreContiguous(
        pendingWindow: FloatArray?,
        samples: FloatArray,
        firstOffset: Int,
        windowSize: Int,
        chunkWindowCount: Int,
    ): DoubleArray {
        val total = (if (pendingWindow != null) 1 else 0) + chunkWindowCount
        val windows = ArrayList<FloatArray>(total)
        if (pendingWindow != null) windows.add(pendingWindow.copyOf())
        var offset = firstOffset
        repeat(chunkWindowCount) {
            windows.add(samples.copyOfRange(offset, offset + windowSize))
            offset += windowSize
        }
        return score(windows)
    }

    fun reset()
}

/**
 * Adaptive noise-floor energy VAD scorer for clean English audiobooks (zero neural overhead).
 *
 * Estimates the background floor as the [floorPercentile]-th percentile RMS level (dBFS) over
 * the trailing [historySeconds] window, sets threshold to `clamp(floor + marginDb, min, max)`,
 * and maps window energy through a logistic curve centered at 0.5.
 */
internal class EnglishEnergyVadScorer(
    private val historySeconds: Int = 30,
    private val floorPercentile: Int = 10,
    private val marginDb: Double = 12.0,
    private val minThresholdDb: Double = -55.0,
    private val maxThresholdDb: Double = -30.0,
    private val softnessDb: Double = 2.0,
    private val initialNoiseFloorDb: Double? = null,
) : EnglishVadScorer {
    private val historyCapacity = historySeconds * EnglishAsrConstants.SAMPLE_RATE / EnglishAsrConstants.VAD_WINDOW_SAMPLES
    private val initialSeedCount = (historyCapacity / 2).coerceAtLeast(1)
    private val ring = DoubleArray(historyCapacity)
    private var ringCount = 0
    private var ringCursor = 0
    private var sortScratch = DoubleArray(0)

    private val sanitizedInitialNoiseFloorDb: Double? =
        initialNoiseFloorDb?.takeIf { it.isFinite() }?.coerceAtLeast(SILENCE_FLOOR_DB)

    var lastThresholdDb: Double? = null
        private set

    var lastNoiseFloorDb: Double? = sanitizedInitialNoiseFloorDb
        private set

    init {
        require(historySeconds > 0) { "historySeconds must be positive" }
        require(floorPercentile in 0..100) { "floorPercentile must be in 0..100" }
        require(softnessDb > 0.0) { "softnessDb must be positive" }
        seedInitialFloor()
    }

    override fun score(windows: List<FloatArray>): DoubleArray {
        val dbs = DoubleArray(windows.size)
        for (i in windows.indices) {
            val db = windowDb(windows[i])
            dbs[i] = db
            ring[ringCursor] = db
            ringCursor = (ringCursor + 1) % historyCapacity
            if (ringCount < historyCapacity) ringCount += 1
        }
        return probabilitiesForDbs(dbs)
    }

    override fun scoreContiguous(
        pendingWindow: FloatArray?,
        samples: FloatArray,
        firstOffset: Int,
        windowSize: Int,
        chunkWindowCount: Int,
    ): DoubleArray {
        val total = (if (pendingWindow != null) 1 else 0) + chunkWindowCount
        val dbs = DoubleArray(total)
        var outIdx = 0
        if (pendingWindow != null) {
            val db = windowDb(pendingWindow, 0, pendingWindow.size)
            dbs[outIdx++] = db
            ring[ringCursor] = db
            ringCursor = (ringCursor + 1) % historyCapacity
            if (ringCount < historyCapacity) ringCount += 1
        }
        var offset = firstOffset
        repeat(chunkWindowCount) {
            val db = windowDb(samples, offset, windowSize)
            dbs[outIdx++] = db
            ring[ringCursor] = db
            ringCursor = (ringCursor + 1) % historyCapacity
            if (ringCount < historyCapacity) ringCount += 1
            offset += windowSize
        }
        return probabilitiesForDbs(dbs)
    }

    private fun probabilitiesForDbs(dbs: DoubleArray): DoubleArray {
        val threshold = computeThresholdDb()
        lastThresholdDb = threshold
        return DoubleArray(dbs.size) { i ->
            1.0 / (1.0 + exp(-(dbs[i] - threshold) / softnessDb))
        }
    }

    override fun reset() {
        ringCount = 0
        ringCursor = 0
        lastThresholdDb = null
        lastNoiseFloorDb = sanitizedInitialNoiseFloorDb
        seedInitialFloor()
    }

    private fun seedInitialFloor() {
        val seed = sanitizedInitialNoiseFloorDb ?: return
        ring.fill(seed, 0, initialSeedCount)
        ringCount = initialSeedCount
        ringCursor = initialSeedCount % historyCapacity
    }

    private fun computeThresholdDb(): Double {
        if (ringCount == 0) {
            val base = sanitizedInitialNoiseFloorDb ?: return minThresholdDb
            lastNoiseFloorDb = base
            return (base + marginDb).coerceIn(minThresholdDb, maxThresholdDb)
        }
        if (sortScratch.size < ringCount) {
            sortScratch = DoubleArray(ringCount)
        }
        ring.copyInto(sortScratch, destinationOffset = 0, startIndex = 0, endIndex = ringCount)
        val idx = ((ringCount - 1) * floorPercentile / 100.0).roundToInt().coerceIn(0, ringCount - 1)
        val floor = nthElement(sortScratch, 0, ringCount - 1, idx)
        lastNoiseFloorDb = floor
        val raw = floor + marginDb
        return raw.coerceIn(minThresholdDb, maxThresholdDb)
    }

    companion object {
        const val SILENCE_FLOOR_DB = -100.0

        fun windowDb(window: FloatArray): Double = windowDb(window, 0, window.size)

        fun windowDb(samples: FloatArray, start: Int, length: Int): Double {
            if (length <= 0) return SILENCE_FLOOR_DB
            var sumSq = 0.0
            val end = start + length
            for (i in start until end) {
                val v = samples[i]
                if (!v.isFinite()) continue
                val d = v.toDouble()
                sumSq += d * d
            }
            if (!sumSq.isFinite() || sumSq <= 0.0) return SILENCE_FLOOR_DB
            val rms = sqrt(sumSq / length)
            val db = 20.0 * log10(rms)
            return if (!db.isFinite() || db < SILENCE_FLOOR_DB) SILENCE_FLOOR_DB else db
        }

        /** O(N) quickselect returning the exact [k]-th smallest element in `arr[lo..hi]`. */
        internal fun nthElement(arr: DoubleArray, loInit: Int, hiInit: Int, k: Int): Double {
            var lo = loInit
            var hi = hiInit
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                // Median-of-three pivot avoids quadratic worst case on monotonic/constant audio.
                if (arr[mid] < arr[lo]) { val t = arr[lo]; arr[lo] = arr[mid]; arr[mid] = t }
                if (arr[hi] < arr[lo]) { val t = arr[lo]; arr[lo] = arr[hi]; arr[hi] = t }
                if (arr[mid] < arr[hi]) { val t = arr[mid]; arr[mid] = arr[hi]; arr[hi] = t }
                val pivot = arr[hi]
                var lt = lo
                var i = lo
                var gt = hi
                // 3-way Dutch National Flag partition handles large runs of identical silence floors in O(N).
                while (i <= gt) {
                    val v = arr[i]
                    when {
                        v < pivot -> {
                            arr[i] = arr[lt]; arr[lt] = v
                            lt++; i++
                        }
                        v > pivot -> {
                            arr[i] = arr[gt]; arr[gt] = v
                            gt--
                        }
                        else -> i++
                    }
                }
                when {
                    k < lt -> hi = lt - 1
                    k > gt -> lo = gt + 1
                    else -> return pivot
                }
            }
            return arr[lo]
        }
    }
}

/**
 * Streaming single-threshold VAD segmenter aligned to the absolute 512-sample file grid so
 * pause/resume from [inProgressSpeechStartSample] reproduces identical segment boundaries.
 *
 * Retains only the active speech window plus leading pad in memory (~1.3 MB max).
 */
internal class EnglishVadSegmenter(
    private val scorer: EnglishVadScorer = EnglishEnergyVadScorer(),
    val threshold: Double = 0.5,
    val minSilenceMs: Int = 500,
    val minSpeechMs: Int = 200,
    val speechPadMs: Int = 500,
    val maxSegmentMs: Int = 20_000,
) {
    private val minSilenceSamples = msToSamples(minSilenceMs)
    private val minSpeechSamples = msToSamples(minSpeechMs)
    private val speechPadSamples = msToSamples(speechPadMs)
    private val maxSegmentSamples = msToSamples(maxSegmentMs)
    private val forceSplitLookbackSamples = msToSamples(FORCE_SPLIT_LOOKBACK_MS)

    private val pending = FloatArray(EnglishAsrConstants.VAD_WINDOW_SAMPLES)
    private var pendingLen = 0
    private var totalSamples = -1L
    private var vadSamples = 0L
    private var skipRemaining = 0L
    private val retained = SampleWindow()

    private var speechStart = -1L
    private var silenceStart = -1L
    private val probs = ArrayList<Double>(640)
    private var lastPaddedEnd = 0L

    init {
        require(threshold > 0.0 && threshold < 1.0) { "threshold must be in (0, 1)" }
        require(minSilenceMs >= 0 && minSpeechMs >= 0 && speechPadMs >= 0) { "durations must be non-negative" }
        require(maxSegmentMs > FORCE_SPLIT_LOOKBACK_MS) {
            "maxSegmentMs must exceed force-split lookback ($FORCE_SPLIT_LOOKBACK_MS ms)"
        }
    }

    /**
     * Exact absolute sample to resume from if paused after the latest chunk:
     * returns the padded start of any in-progress speech segment, or `null` when currently silent.
     */
    val inProgressSpeechStartSample: Long?
        get() = if (speechStart < 0L) null else max(lastPaddedEnd, speechStart - speechPadSamples)

    fun feed(chunk: EnglishPcmChunk): List<EnglishSpeechSegment> {
        if (totalSamples < 0L) {
            require(chunk.startSample >= 0L) { "chunk.startSample must be non-negative" }
            totalSamples = chunk.startSample
            val w = EnglishAsrConstants.VAD_WINDOW_SAMPLES.toLong()
            vadSamples = ((chunk.startSample + w - 1L) / w) * w
            skipRemaining = vadSamples - chunk.startSample
            lastPaddedEnd = chunk.startSample
            retained.resetTo(chunk.startSample)
        } else {
            require(chunk.startSample == totalSamples) {
                "Non-contiguous PCM chunk: expected startSample=$totalSamples, got ${chunk.startSample}"
            }
        }

        val samples = chunk.samples
        if (samples.isEmpty()) return emptyList()

        totalSamples += samples.size
        retained.append(samples)

        var offset = 0
        if (skipRemaining > 0L) {
            val skip = min(skipRemaining, samples.size.toLong()).toInt()
            offset += skip
            skipRemaining -= skip
        }

        val windowSize = EnglishAsrConstants.VAD_WINDOW_SAMPLES
        var pendingReady: FloatArray? = null
        if (pendingLen > 0) {
            val need = windowSize - pendingLen
            if (samples.size - offset < need) {
                samples.copyInto(pending, destinationOffset = pendingLen, startIndex = offset, endIndex = samples.size)
                pendingLen += samples.size - offset
                return emptyList()
            }
            samples.copyInto(pending, destinationOffset = pendingLen, startIndex = offset, endIndex = offset + need)
            offset += need
            pendingReady = pending
            pendingLen = 0
        }
        val firstChunkOffset = offset
        val chunkWindowCount = (samples.size - offset) / windowSize
        offset += chunkWindowCount * windowSize
        val totalWindows = (if (pendingReady != null) 1 else 0) + chunkWindowCount
        val remOffset = offset
        val remLen = samples.size - remOffset
        if (totalWindows == 0) {
            if (remLen > 0) {
                samples.copyInto(pending, destinationOffset = 0, startIndex = remOffset, endIndex = samples.size)
                pendingLen = remLen
            }
            return emptyList()
        }

        val scores = scorer.scoreContiguous(
            pendingWindow = pendingReady,
            samples = samples,
            firstOffset = firstChunkOffset,
            windowSize = windowSize,
            chunkWindowCount = chunkWindowCount,
        )
        if (remLen > 0) {
            samples.copyInto(pending, destinationOffset = 0, startIndex = remOffset, endIndex = samples.size)
            pendingLen = remLen
        }
        check(scores.size == totalWindows) {
            "VAD scorer returned ${scores.size} probabilities for $totalWindows windows"
        }

        val out = ArrayList<EnglishSpeechSegment>()
        for (p in scores) {
            processWindow(p, out)
        }
        return out
    }

    fun flush(): List<EnglishSpeechSegment> {
        val out = ArrayList<EnglishSpeechSegment>()
        if (speechStart >= 0L) {
            val end = if (silenceStart >= 0L) silenceStart else vadSamples
            finalizeSegment(end, out, contiguousNext = false)
        }
        pendingLen = 0
        if (totalSamples >= 0L) retained.dropBefore(totalSamples)
        return out
    }

    fun reset() {
        scorer.reset()
        pendingLen = 0
        totalSamples = -1L
        vadSamples = 0L
        skipRemaining = 0L
        retained.resetTo(0L)
        speechStart = -1L
        silenceStart = -1L
        probs.clear()
        lastPaddedEnd = 0L
    }

    private fun processWindow(prob: Double, out: MutableList<EnglishSpeechSegment>) {
        val windowStart = vadSamples
        vadSamples += EnglishAsrConstants.VAD_WINDOW_SAMPLES
        val windowEnd = vadSamples

        if (prob >= threshold) {
            if (speechStart < 0L) {
                speechStart = windowStart
                probs.clear()
            }
            silenceStart = -1L
            probs.add(prob)
        } else if (speechStart >= 0L) {
            if (silenceStart < 0L) silenceStart = windowStart
            probs.add(prob)
            if (windowEnd - silenceStart >= minSilenceSamples) {
                finalizeSegment(silenceStart, out, contiguousNext = false)
            }
        } else {
            retained.dropBefore(max(lastPaddedEnd, windowEnd - speechPadSamples))
            return
        }

        if (speechStart >= 0L && windowEnd - speechStart >= maxSegmentSamples) {
            forceSplit(out)
        }
    }

    private fun finalizeSegment(
        end: Long,
        out: MutableList<EnglishSpeechSegment>,
        contiguousNext: Boolean,
    ) {
        val start = speechStart
        if (end - start >= minSpeechSamples && end > start) {
            val paddedStart = max(lastPaddedEnd, start - speechPadSamples)
            val endPad = if (contiguousNext) 0L else min(speechPadSamples, minSilenceSamples / 2L)
            val paddedEnd = min(totalSamples, end + endPad)
            out.add(
                EnglishSpeechSegment(
                    startSample = paddedStart,
                    samples = retained.slice(paddedStart, paddedEnd),
                    rawStartMs = start * 1000L / EnglishAsrConstants.SAMPLE_RATE,
                    rawEndMs = end * 1000L / EnglishAsrConstants.SAMPLE_RATE,
                ),
            )
            lastPaddedEnd = paddedEnd
        } else if (contiguousNext) {
            lastPaddedEnd = max(lastPaddedEnd, end)
        }
        speechStart = -1L
        silenceStart = -1L
        probs.clear()
        if (!contiguousNext) {
            retained.dropBefore(max(lastPaddedEnd, vadSamples - speechPadSamples))
        }
    }

    private fun forceSplit(out: MutableList<EnglishSpeechSegment>) {
        val windowCount = probs.size
        val lookbackWindows = min(
            windowCount,
            (forceSplitLookbackSamples / EnglishAsrConstants.VAD_WINDOW_SAMPLES).toInt(),
        )
        var bestIndex = windowCount - lookbackWindows
        for (i in bestIndex until windowCount) {
            if (probs[i] < probs[bestIndex]) bestIndex = i
        }
        if (bestIndex == 0 && windowCount > 1) {
            bestIndex = 1
        }
        val cut = speechStart + bestIndex.toLong() * EnglishAsrConstants.VAD_WINDOW_SAMPLES
        val tail = ArrayList<Double>(windowCount - bestIndex)
        for (i in bestIndex until windowCount) tail.add(probs[i])
        finalizeSegment(cut, out, contiguousNext = true)

        speechStart = cut
        probs.addAll(tail)
        var silenceFrom = tail.size
        while (silenceFrom > 0 && tail[silenceFrom - 1] < threshold) {
            silenceFrom -= 1
        }
        silenceStart = if (silenceFrom == tail.size) {
            -1L
        } else {
            cut + silenceFrom.toLong() * EnglishAsrConstants.VAD_WINDOW_SAMPLES
        }
        lastPaddedEnd = max(lastPaddedEnd, cut)
        retained.dropBefore(cut)
    }

    private class SampleWindow {
        private var buffer = FloatArray(EnglishAsrConstants.SAMPLE_RATE * 4)
        private var start = 0L
        private var head = 0
        private var length = 0

        val end: Long get() = start + length

        fun append(samples: FloatArray) {
            ensureCapacity(samples.size)
            samples.copyInto(buffer, destinationOffset = head + length)
            length += samples.size
        }

        fun dropBefore(absolute: Long) {
            if (absolute <= start) return
            val drop = min(absolute - start, length.toLong()).toInt()
            head += drop
            length -= drop
            start += drop
            if (length == 0) {
                head = 0
                start = absolute
            }
        }

        fun slice(from: Long, to: Long): FloatArray {
            check(from >= start && to <= end && from <= to) {
                "Slice [$from, $to) out of retained bounds [$start, $end)"
            }
            val startIdx = head + (from - start).toInt()
            val endIdx = head + (to - start).toInt()
            return buffer.copyOfRange(startIdx, endIdx)
        }

        fun resetTo(absolute: Long) {
            start = absolute
            head = 0
            length = 0
        }

        private fun ensureCapacity(extra: Int) {
            val needed = length + extra
            if (head + needed <= buffer.size) return
            if (needed <= buffer.size && head > 0) {
                buffer.copyInto(buffer, destinationOffset = 0, startIndex = head, endIndex = head + length)
                head = 0
                return
            }
            var capacity = buffer.size.coerceAtLeast(1024)
            while (capacity < needed) capacity = capacity shl 1
            val grown = FloatArray(capacity)
            buffer.copyInto(grown, destinationOffset = 0, startIndex = head, endIndex = head + length)
            buffer = grown
            head = 0
        }
    }

    companion object {
        private const val FORCE_SPLIT_LOOKBACK_MS = 5_000

        private fun msToSamples(ms: Int): Long = ms.toLong() * EnglishAsrConstants.SAMPLE_RATE / 1000L
    }
}
