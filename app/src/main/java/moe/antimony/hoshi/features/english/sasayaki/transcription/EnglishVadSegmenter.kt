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
        val threshold = computeThresholdDb()
        lastThresholdDb = threshold
        return DoubleArray(windows.size) { i ->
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
        sortScratch.sort(0, ringCount)
        val idx = ((ringCount - 1) * floorPercentile / 100.0).roundToInt().coerceIn(0, ringCount - 1)
        val floor = sortScratch[idx]
        lastNoiseFloorDb = floor
        val raw = floor + marginDb
        return raw.coerceIn(minThresholdDb, maxThresholdDb)
    }

    companion object {
        const val SILENCE_FLOOR_DB = -100.0

        fun windowDb(window: FloatArray): Double {
            if (window.isEmpty()) return SILENCE_FLOOR_DB
            var sumSq = 0.0
            for (v in window) {
                if (!v.isFinite()) continue
                val d = v.toDouble()
                sumSq += d * d
            }
            if (!sumSq.isFinite() || sumSq <= 0.0) return SILENCE_FLOOR_DB
            val rms = sqrt(sumSq / window.size)
            val db = 20.0 * log10(rms)
            return if (!db.isFinite() || db < SILENCE_FLOOR_DB) SILENCE_FLOOR_DB else db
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
        val windows = ArrayList<FloatArray>((samples.size - offset + pendingLen) / windowSize + 1)
        if (pendingLen > 0) {
            val need = windowSize - pendingLen
            if (samples.size - offset < need) {
                samples.copyInto(pending, destinationOffset = pendingLen, startIndex = offset, endIndex = samples.size)
                pendingLen += samples.size - offset
                return emptyList()
            }
            samples.copyInto(pending, destinationOffset = pendingLen, startIndex = offset, endIndex = offset + need)
            offset += need
            windows.add(pending.copyOf())
            pendingLen = 0
        }
        while (offset + windowSize <= samples.size) {
            windows.add(samples.copyOfRange(offset, offset + windowSize))
            offset += windowSize
        }
        if (offset < samples.size) {
            val rem = samples.size - offset
            samples.copyInto(pending, destinationOffset = 0, startIndex = offset, endIndex = samples.size)
            pendingLen = rem
        }
        if (windows.isEmpty()) return emptyList()

        val scores = scorer.score(windows)
        check(scores.size == windows.size) {
            "VAD scorer returned ${scores.size} probabilities for ${windows.size} windows"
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
