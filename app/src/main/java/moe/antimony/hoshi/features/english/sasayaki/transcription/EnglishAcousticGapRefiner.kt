package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import kotlin.math.min
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.features.english.sasayaki.transcription.EnglishAsrConstants.SAMPLE_RATE
import moe.antimony.hoshi.features.english.sasayaki.transcription.EnglishTranscriptTokenAligner.Companion.dialogueTagWords
import moe.antimony.hoshi.features.english.sasayaki.transcription.EnglishTranscriptTokenAligner.Companion.functionWords
import moe.antimony.hoshi.features.sasayaki.transcription.NativeSasayakiAudio
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelStore
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiRuntimeRepository
import moe.antimony.hoshi.features.sasayaki.transcription.prepareSasayakiResources

internal data class AcousticGapCandidate(
    val firstBookIndex: Int,
    val words: List<String>,
    val startSec: Double,
    val endSec: Double,
    val untimedCount: Int = words.size,
) {
    val duration get() = endSec - startSec
}

internal data class AcousticWordHit(val bookIndex: Int, val startSec: Double, val endSec: Double, val llr: Double)

internal fun interface EnglishAcousticGapRefiner {
    fun refine(plans: List<AcousticPlan>, checkCancellation: () -> Unit): List<AcousticWordHit>
}

internal inline fun <T> optionalAcousticPass(block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
} catch (_: LinkageError) {
    null
}

private val small = ("zero one two three four five six seven eight nine ten eleven twelve thirteen " +
    "fourteen fifteen sixteen seventeen eighteen nineteen").split(' ')
private val tens = "zero ten twenty thirty forty fifty sixty seventy eighty ninety".split(' ')

private fun pronounce(n: Int): String {
    fun remainder(base: Int) = if (n % base == 0) "" else " " + pronounce(n % base)
    return when {
        n < 20 -> small[n]
        n < 100 -> tens[n / 10] + remainder(10)
        n < 1000 -> small[n / 100] + " hundred" + remainder(100)
        n in 1100..1999 -> pronounce(n / 100) + when (n % 100) {
            0 -> " hundred"
            in 1..9 -> " oh" + remainder(100)
            else -> remainder(100)
        }
        else -> small[n / 1000] + " thousand" + remainder(1000)
    }
}

internal data class AcousticWordRange(val bookIndex: Int, val key: String, val tokStart: Int, val tokEnd: Int) {
    val content get() = key !in functionWords && key !in dialogueTagWords
}

internal data class AcousticTarget(val text: String, val ranges: List<AcousticWordRange>)

internal fun AcousticGapCandidate.target(): AcousticTarget? {
    val text = StringBuilder()
    val ranges = words.mapIndexed { i, raw ->
        val key = raw.lowercase().trimEnd('.').replace('’', '\'').replace('ʼ', '\'')
        val spoken = when (key) {
            "mr" -> "mister"
            "mrs" -> "missus"
            "dr" -> "doctor"
            "st" -> "saint"
            else -> when {
                key.isEmpty() -> return null
                key.length <= 4 && key.all { it in '0'..'9' } -> pronounce(key.toInt())
                key.all { it in 'a'..'z' || it == '\'' } -> key
                else -> return null
            }
        }
        if (i > 0) text.append(' ')
        val start = text.length
        text.append(spoken)
        AcousticWordRange(firstBookIndex + i, key.replace("'", ""), start, text.length)
    }
    return AcousticTarget(text.toString(), ranges)
}

internal fun AcousticTarget.aggregate(
    alignment: VerdandiForceAlignResult,
    originSec: Double,
    frameShiftMs: Long,
    timeOffsetMs: Long,
): List<AcousticWordHit> {
    fun time(frame: Int) = originSec + (timeOffsetMs + frame * frameShiftMs) / 1000.0
    return ranges.map { word ->
        var sum = 0.0
        var count = 0
        for (i in word.tokStart until word.tokEnd) {
            if (text[i] == ' ') continue
            sum += alignment.llr[i]
            count++
        }
        AcousticWordHit(
            word.bookIndex,
            time(alignment.startFrames[word.tokStart]),
            time(alignment.endFrames[word.tokEnd - 1]),
            sum / count,
        )
    }
}

internal fun AcousticGapCandidate.confirmed(
    target: AcousticTarget,
    hits: List<AcousticWordHit>,
): List<AcousticWordHit> {
    val ranges = target.ranges
    if (hits.size != ranges.size) return emptyList()
    val valid = BooleanArray(hits.size) { i ->
        val h = hits[i]
        val length = ranges[i].key.length
        h.bookIndex == ranges[i].bookIndex && h.llr.isFinite() &&
            h.startSec >= startSec - 0.15 && h.endSec <= endSec + 0.15 &&
            h.endSec - h.startSec in (0.02 * min(6, length) - 1e-9)..2.5
    }
    fun accepted(i: Int): Boolean {
        if (!valid[i]) return false
        if (hits[i].llr >= -1.85) return true
        if (hits[i].llr < -2.60 || i == 0 || i == hits.lastIndex) return false
        val left = hits[i - 1]
        val right = hits[i + 1]
        return valid[i - 1] && valid[i + 1] && left.llr >= -1.30 && right.llr >= -1.30 &&
            right.startSec - left.endSec <= 0.5
    }

    val result = ArrayList<AcousticWordHit>()
    fun addRun(from: Int, to: Int) {
        var lo = from
        var hi = to
        fun weakEdge(i: Int) = !ranges[i].content && hits[i].llr < -1.30
        while (lo < hi && weakEdge(lo)) lo++
        while (lo < hi && weakEdge(hi - 1)) hi--
        if (lo == hi) return
        val indices = lo until hi
        val duration = hits[hi - 1].endSec - hits[lo].startSec
        val content = indices.filter { ranges[it].content }
        if (content.isEmpty()) return
        if (hi - lo == 1 && (ranges[lo].key.length < 6 || hits[lo].llr < -0.75 || duration < 0.25)) return
        val mean = indices.sumOf { hits[it].llr } / (hi - lo)
        if (mean < -1.45 || content.sumOf { hits[it].llr } / content.size < -1.45) return
        if (indices.sumOf { ranges[it].key.length } / duration !in 2.5..45.0) return
        if (hi - lo <= 4 && (from until to).any { ranges[it].key in dialogueTagWords } &&
            (mean < -0.85 || (from until to).any { hits[it].llr < -1.0 })
        ) return
        result.addAll(hits.subList(lo, hi))
    }

    var from = 0
    for (i in hits.indices) {
        if (!accepted(i)) {
            addRun(from, i)
            from = i + 1
        } else if (i > from && hits[i].startSec < hits[i - 1].endSec) {
            return emptyList()
        }
    }
    addRun(from, hits.size)
    return result
}

internal data class AcousticWindow(val startSample: Long, val sampleCount: Int) {
    val originSec get() = startSample.toDouble() / SAMPLE_RATE
}

internal data class AcousticPlan(val gap: AcousticGapCandidate, val target: AcousticTarget, val windows: List<AcousticWindow>)

internal fun planAcousticGaps(gaps: List<AcousticGapCandidate>, checkCancellation: () -> Unit): List<AcousticPlan> {
    val plans = ArrayList<AcousticPlan>()
    var budget = 420 * SAMPLE_RATE
    val pad = 3 * SAMPLE_RATE / 10
    val frame = EnglishAsrConstants.ENCODER_FRAME_MS * SAMPLE_RATE / 1000
    val candidates = gaps.filter {
        it.duration in 0.45..24.0 && it.untimedCount > 0 &&
            !(it.duration < 1.2 && it.untimedCount > it.duration * 7.5)
    }.sortedByDescending { min(it.untimedCount.toDouble(), it.duration * 4.5) }
    for (gap in candidates) {
        checkCancellation()
        if (plans.size == 150) break
        val start = ((gap.startSec * SAMPLE_RATE).roundToLong() - pad).coerceAtLeast(0)
        val length = ((gap.endSec * SAMPLE_RATE).roundToLong() + pad - start).toInt()
        val windows = if (length <= 155 * SAMPLE_RATE / 10) {
            listOf(AcousticWindow(start, length))
        } else {
            val middle = length / (2 * frame) * frame
            listOf(
                AcousticWindow(start, middle + pad),
                AcousticWindow(start + middle - pad, length - middle + pad),
            )
        }
        val cost = windows.sumOf { it.sampleCount }
        if (cost > budget) continue
        val target = gap.target() ?: continue
        if (target.ranges.none { it.content } || (target.ranges.size == 1 && target.ranges.first().key.length < 6)) continue
        // Adjacent identical labels require an intervening blank.
        val repeats = (1 until target.text.length).count { target.text[it] == target.text[it - 1] }
        if (target.text.length + repeats > length / frame) continue
        plans.add(AcousticPlan(gap, target, windows))
        budget -= cost
    }
    return plans
}

internal suspend fun verifiedAcousticDirectories(stores: List<SasayakiModelStore>): List<File>? =
    optionalAcousticPass {
        prepareSasayakiResources(
            stores = stores,
            onDownloadRequired = { throw IOException("Local transcription resources unavailable") },
            onProgress = {},
        )
    }

internal suspend fun localAcousticRefiner(
    context: Context,
    source: String,
    resources: EnglishTranscriptionResources,
    runtime: SasayakiRuntimeRepository,
): EnglishAcousticGapRefiner? = optionalAcousticPass {
    val uri = source.toUri()
    if (uri.scheme !in setOf("file", "content") || !resources.isAbiSupported()) return null
    val manifest = resources.loadManifest()
    val (models, decoder) = verifiedAcousticDirectories(listOf(resources.modelStore(manifest), runtime.store()))
        ?: return null
    runtime.load(decoder)
    EnglishAcousticGapRefiner { plans, checkCancellation ->
        checkCancellation()
        VerdandiEngine.open(File(models, manifest.packFile), manifest.frameShiftMs, manifest.timeOffsetMs).use { engine ->
            val hits = ArrayList<AcousticWordHit>()
            for ((gap, target, windows) in plans) {
                checkCancellation()
                optionalAcousticPass {
                    val tokens = engine.tokenIds(target.text) ?: return@optionalAcousticPass
                    val (probs, frames) = encodeWindows(windows, engine.vocabSize, manifest.frameShiftMs) { window ->
                        checkCancellation()
                        val pcm = context.readWindow(uri, window, checkCancellation)
                        engine.encodePcmToLogProbs(pcm, checkCancellation)
                    } ?: return@optionalAcousticPass
                    checkCancellation()
                    val result = engine.forceAlign(probs, frames, tokens) ?: return@optionalAcousticPass
                    checkCancellation()
                    val words = target.aggregate(result, windows.first().originSec, manifest.frameShiftMs, manifest.timeOffsetMs)
                    hits.addAll(gap.confirmed(target, words))
                }
            }
            hits
        }
    }
}

// Join at the centre of the overlap, so no guessed text split can cut a spoken word.
internal fun encodeWindows(
    windows: List<AcousticWindow>,
    vocabSize: Int,
    frameShiftMs: Long,
    encode: (AcousticWindow) -> Pair<FloatArray, Int>?,
): Pair<FloatArray, Int>? {
    val first = encode(windows.first()) ?: return null
    if (windows.size == 1) return first
    val (second, secondFrames) = encode(windows.last()) ?: return null
    val delta = windows.last().startSample - windows.first().startSample
    val shift = SAMPLE_RATE * frameShiftMs / 1000
    require(delta % shift == 0L)
    val offset = (delta / shift).toInt()
    if (first.second < offset) return null
    val skip = (first.second - offset) / 2
    if (skip >= secondFrames) return null
    val frames = offset + secondFrames
    val joined = FloatArray(frames * vocabSize)
    val cut = (offset + skip) * vocabSize
    first.first.copyInto(joined, endIndex = cut)
    second.copyInto(joined, cut, skip * vocabSize, secondFrames * vocabSize)
    return joined to frames
}

private fun Context.readWindow(uri: Uri, window: AcousticWindow, checkCancellation: () -> Unit): FloatArray =
    contentResolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
        val handle = NativeSasayakiAudio.open(
            asset.parcelFileDescriptor.fd, asset.startOffset, asset.declaredLength, window.originSec,
        )
        try {
            val samples = FloatArray(window.sampleCount)
            var offset = 0
            while (offset < samples.size) {
                checkCancellation()
                val chunk = NativeSasayakiAudio.read(handle) ?: break
                if (chunk.isEmpty()) break
                val n = min(samples.size - offset, chunk.size)
                chunk.copyInto(samples, offset, 0, n)
                offset += n
            }
            if (offset == samples.size) samples else samples.copyOf(offset)
        } finally {
            NativeSasayakiAudio.close(handle)
        }
    } ?: throw IOException("Audio descriptor unavailable")
