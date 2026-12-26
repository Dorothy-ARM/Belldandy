package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.SasayakiMatchData

@Serializable
internal data class EnglishTranscriptCheckpointState(
    val schemaVersion: Int = SCHEMA_VERSION,
    val modelId: String,
    val source: String,
    val durationSeconds: Double,
    val resumeSample: Long,
    val throughSeconds: Double,
    val committedSegments: Int,
    val committedBytes: Long,
    val complete: Boolean,
    val epubFingerprint: String? = null,
    val vadNoiseFloorDb: Double? = null,
    val logFileName: String = DEFAULT_LOG_FILE,
    val effectiveDurationSeconds: Double? = null,
) {
    val effectiveLimitSeconds: Double
        get() = maxOf(durationSeconds, effectiveDurationSeconds ?: 0.0)

    companion object {
        const val SCHEMA_VERSION = 1
        const val DEFAULT_LOG_FILE = "segments.jsonl"
    }
}

internal data class PreviousMatchBackup(
    val match: SasayakiMatchData,
    val replacedMatchSha256: String? = null,
    val pendingReplacedMatchSha256: String? = null,
) {
    val hasOwnershipHash: Boolean
        get() = replacedMatchSha256 != null || pendingReplacedMatchSha256 != null

    fun matchesCurrent(currentSha256: String): Boolean =
        (replacedMatchSha256 != null && currentSha256 == replacedMatchSha256) ||
            (pendingReplacedMatchSha256 != null && currentSha256 == pendingReplacedMatchSha256)
}

@Serializable
private data class PreviousMatchBackupEnvelope(
    val epubFingerprint: String? = null,
    val replacedMatchSha256: String? = null,
    val pendingReplacedMatchSha256: String? = null,
    val match: SasayakiMatchData,
)

@Serializable
private data class PersistedEnglishSegment(
    @SerialName("s") val startMs: Long,
    @SerialName("e") val endMs: Long,
    @SerialName("rs") val rawStartMs: Long,
    @SerialName("re") val rawEndMs: Long,
    @SerialName("t") val tokens: List<String>,
    @SerialName("m") val tokenTimesMs: List<Long>,
    @SerialName("me") val tokenEndTimesMs: List<Long>? = null,
) {
    fun toDomain(): EnglishTranscribedSegment = EnglishTranscribedSegment(
        startMs = startMs,
        endMs = endMs,
        rawStartMs = rawStartMs,
        rawEndMs = rawEndMs,
        tokens = tokens,
        tokenTimesMs = tokenTimesMs,
        tokenEndTimesMs = tokenEndTimesMs,
    )

    companion object {
        fun fromDomain(segment: EnglishTranscribedSegment): PersistedEnglishSegment = PersistedEnglishSegment(
            startMs = segment.startMs,
            endMs = segment.endMs,
            rawStartMs = segment.rawStartMs,
            rawEndMs = segment.rawEndMs,
            tokens = segment.tokens,
            tokenTimesMs = segment.tokenTimesMs,
            tokenEndTimesMs = segment.tokenEndTimesMs,
        )
    }
}

internal data class LoadedEnglishTranscript(
    val state: EnglishTranscriptCheckpointState,
    val segments: List<EnglishTranscribedSegment>,
) {
    val isComplete: Boolean get() = state.complete
    val throughSeconds: Double get() = state.throughSeconds
    val durationSeconds: Double get() = state.durationSeconds
    val resumeSample: Long get() = state.resumeSample
}

/**
 * Isolated crash-safe checkpoint store under `noBackupFilesDir/BelldandyEnglishAsr/transcripts/`.
 *
 * Never touches upstream `sasayaki_transcript.json` or `SasayakiRuntime/`. Uses append-only
 * `segments.jsonl` paired with an atomically replaced `state.json` carrying `committedBytes`,
 * so process death mid-write cleanly truncates any partial trailing line on recovery.
 */
internal class EnglishTranscriptStore(
    private val transcriptsRoot: File,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun bookDirectory(bookRoot: File): File = File(transcriptsRoot, bookKey(bookRoot))

    fun loadState(bookRoot: File, expectedEpubFingerprint: String? = null): EnglishTranscriptCheckpointState? {
        val stateFile = File(bookDirectory(bookRoot), STATE_FILE)
        if (!stateFile.isFile) return null
        val parsed = runCatching {
            json.decodeFromString<EnglishTranscriptCheckpointState>(stateFile.readText(Charsets.UTF_8))
                .also(::validateState)
        }.getOrNull() ?: return null
        if (expectedEpubFingerprint != null && parsed.epubFingerprint != expectedEpubFingerprint) {
            return null
        }
        return parsed
    }

    fun load(bookRoot: File, expectedEpubFingerprint: String? = null): LoadedEnglishTranscript? {
        val dir = bookDirectory(bookRoot)
        val state = loadState(bookRoot, expectedEpubFingerprint) ?: return null
        val segFile = File(dir, state.logFileName)
        if (state.committedSegments == 0) {
            return LoadedEnglishTranscript(state, emptyList())
        }
        if (!segFile.isFile || segFile.length() < state.committedBytes) return null
        val segments = ArrayList<EnglishTranscribedSegment>(state.committedSegments)
        val limitSeconds = state.effectiveLimitSeconds
        val ok = try {
            FileInputStream(segFile).use { fis ->
                val bounded = BoundedInputStream(fis, state.committedBytes)
                BufferedReader(InputStreamReader(bounded, Charsets.UTF_8), 32_768).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val parsed = runCatching {
                            json.decodeFromString<PersistedEnglishSegment>(line).toDomain()
                        }.getOrNull() ?: return@use false
                        if (!isValidSegment(parsed, limitSeconds)) return@use false
                        segments.add(parsed)
                    }
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
        if (!ok || segments.size != state.committedSegments) return null
        return LoadedEnglishTranscript(state, segments)
    }

    /**
     * Prepares the append log at `committedBytes` (truncating any uncommitted crash tail)
     * or starts fresh when no compatible checkpoint exists.
     */
    fun prepareLog(bookRoot: File, existing: EnglishTranscriptCheckpointState?): Long {
        val dir = bookDirectory(bookRoot)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Cannot create English transcript directory: ${dir.absolutePath}")
        }
        val keepBytes = existing?.committedBytes ?: 0L
        if (keepBytes == 0L) {
            // Do not touch any prior generation log until commitBatch atomically publishes
            // the replacement generation file and state.json.
            return 0L
        }
        val segFile = File(dir, existing!!.logFileName)
        if (!segFile.isFile || segFile.length() < keepBytes) {
            throw IOException("English transcript log is shorter than committed checkpoint")
        }
        if (segFile.length() > keepBytes) {
            RandomAccessFile(segFile, "rw").use { raf ->
                raf.setLength(keepBytes)
                raf.fd.sync()
            }
        }
        return keepBytes
    }

    /** Appends newly recognized segments, fsyncs the log, and atomically commits `state.json`. */
    fun commitBatch(
        bookRoot: File,
        appendedSegments: List<EnglishTranscribedSegment>,
        previousCommittedBytes: Long,
        nextStateWithoutBytes: EnglishTranscriptCheckpointState,
    ): EnglishTranscriptCheckpointState {
        val dir = bookDirectory(bookRoot)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Cannot create English transcript directory: ${dir.absolutePath}")
        }
        val maxAppendedEndSec = appendedSegments.maxOfOrNull { seg ->
            val maxTokStart = seg.tokenTimesMs.maxOrNull() ?: 0L
            val maxTokEnd = seg.tokenEndTimesMs?.maxOrNull() ?: 0L
            maxOf(seg.endMs, maxTokStart, maxTokEnd) / 1000.0
        } ?: 0.0
        val effectiveDuration = maxOf(
            nextStateWithoutBytes.durationSeconds,
            nextStateWithoutBytes.effectiveDurationSeconds ?: 0.0,
            maxAppendedEndSec,
        )
        val effectiveDurationField = effectiveDuration.takeIf { it > nextStateWithoutBytes.durationSeconds }
        val limitSeconds = maxOf(nextStateWithoutBytes.durationSeconds, effectiveDuration)
        for (segment in appendedSegments) {
            require(isValidSegment(segment, limitSeconds)) {
                "Invalid English transcript segment [${segment.startMs}, ${segment.endMs}] for limit ${limitSeconds}s"
            }
        }

        var newCommittedBytes = previousCommittedBytes
        if (previousCommittedBytes == 0L) {
            val targetLogName = if (appendedSegments.isNotEmpty()) {
                "segments-${UUID.randomUUID()}.jsonl"
            } else {
                SEGMENTS_FILE
            }
            val segFile = File(dir, targetLogName)
            if (appendedSegments.isNotEmpty()) {
                val payload = encodeSegmentsPayload(appendedSegments)
                atomicWriteBytes(segFile, payload)
                newCommittedBytes = payload.size.toLong()
            }
            val committed = nextStateWithoutBytes.copy(
                committedBytes = newCommittedBytes,
                logFileName = targetLogName,
                effectiveDurationSeconds = effectiveDurationField,
            )
            validateState(committed)
            atomicWriteText(File(dir, STATE_FILE), json.encodeToString(committed))
            // Only remove superseded generation logs after state.json atomically flipped.
            val keepFileName = if (appendedSegments.isNotEmpty()) targetLogName else null
            pruneStaleLogFiles(dir, keepFileName)
            return committed
        }

        val currentLogName = nextStateWithoutBytes.logFileName
        require(isSafeLogFileName(currentLogName)) { "Unsafe transcript log file name: $currentLogName" }
        val segFile = File(dir, currentLogName)
        if (appendedSegments.isNotEmpty()) {
            val payload = encodeSegmentsPayload(appendedSegments)
            RandomAccessFile(segFile, "rw").use { raf ->
                if (raf.length() != previousCommittedBytes) {
                    raf.setLength(previousCommittedBytes)
                }
                raf.seek(previousCommittedBytes)
                raf.write(payload)
                raf.fd.sync()
                newCommittedBytes = raf.filePointer
            }
        }
        val committed = nextStateWithoutBytes.copy(
            committedBytes = newCommittedBytes,
            effectiveDurationSeconds = effectiveDurationField,
        )
        validateState(committed)
        atomicWriteText(File(dir, STATE_FILE), json.encodeToString(committed))
        return committed
    }

    private fun pruneStaleLogFiles(dir: File, keepFileName: String?) {
        dir.listFiles()?.forEach { child ->
            if (child.isFile && isSafeLogFileName(child.name) && child.name != keepFileName) {
                runCatching { Files.deleteIfExists(child.toPath()) }
            }
        }
    }

    private fun encodeSegmentsPayload(segments: List<EnglishTranscribedSegment>): ByteArray =
        buildString {
            for (segment in segments) {
                append(json.encodeToString(PersistedEnglishSegment.fromDomain(segment)))
                append('\n')
            }
        }.toByteArray(Charsets.UTF_8)

    fun matchSha256(match: SasayakiMatchData): String {
        val canonical = json.encodeToString(SasayakiMatchData.serializer(), match)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    fun savePreviousMatchBackup(
        bookRoot: File,
        match: SasayakiMatchData,
        epubFingerprint: String? = null,
        replacedMatchSha256: String? = null,
        pendingReplacedMatchSha256: String? = null,
    ) {
        val dir = bookDirectory(bookRoot)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Cannot create English transcript directory")
        }
        val envelope = PreviousMatchBackupEnvelope(
            epubFingerprint = epubFingerprint,
            replacedMatchSha256 = replacedMatchSha256,
            pendingReplacedMatchSha256 = pendingReplacedMatchSha256,
            match = match,
        )
        atomicWriteText(File(dir, PREVIOUS_MATCH_FILE), json.encodeToString(envelope))
    }

    fun loadPreviousMatchBackupEntry(
        bookRoot: File,
        expectedEpubFingerprint: String? = null,
    ): PreviousMatchBackup? {
        val file = File(bookDirectory(bookRoot), PREVIOUS_MATCH_FILE)
        if (!file.isFile) return null
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val envelope = runCatching { json.decodeFromString<PreviousMatchBackupEnvelope>(text) }.getOrNull()
        if (envelope != null) {
            if (expectedEpubFingerprint != null && envelope.epubFingerprint != expectedEpubFingerprint) {
                return null
            }
            return PreviousMatchBackup(
                match = envelope.match,
                replacedMatchSha256 = envelope.replacedMatchSha256,
                pendingReplacedMatchSha256 = envelope.pendingReplacedMatchSha256,
            )
        }
        if (expectedEpubFingerprint != null) return null
        val legacy = runCatching { json.decodeFromString<SasayakiMatchData>(text) }.getOrNull() ?: return null
        return PreviousMatchBackup(match = legacy, replacedMatchSha256 = null, pendingReplacedMatchSha256 = null)
    }

    fun loadPreviousMatchBackup(bookRoot: File, expectedEpubFingerprint: String? = null): SasayakiMatchData? =
        loadPreviousMatchBackupEntry(bookRoot, expectedEpubFingerprint)?.match

    fun clearPreviousMatchBackup(bookRoot: File) {
        Files.deleteIfExists(File(bookDirectory(bookRoot), PREVIOUS_MATCH_FILE).toPath())
    }

    fun clearAllBookData(bookRoot: File) {
        bookDirectory(bookRoot).deleteRecursively()
    }

    fun clear(bookRoot: File) {
        val dir = bookDirectory(bookRoot)
        Files.deleteIfExists(File(dir, STATE_FILE).toPath())
        pruneStaleLogFiles(dir, keepFileName = null)
        if (dir.isDirectory && dir.list().isNullOrEmpty()) {
            dir.delete()
        }
    }

    private fun atomicWriteText(target: File, text: String) {
        atomicWriteBytes(target, text.toByteArray(Charsets.UTF_8))
    }

    private fun atomicWriteBytes(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.name}")
        val temp = File.createTempFile(".${target.name}-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun validateState(state: EnglishTranscriptCheckpointState) {
        require(state.schemaVersion == EnglishTranscriptCheckpointState.SCHEMA_VERSION)
        require(state.modelId.isNotBlank() && state.source.isNotBlank())
        require(state.durationSeconds.isFinite() && state.durationSeconds > 0.0)
        state.effectiveDurationSeconds?.let { effective ->
            require(effective.isFinite() && effective >= state.durationSeconds)
        }
        state.vadNoiseFloorDb?.let { floor ->
            require(floor.isFinite())
        }
        require(isSafeLogFileName(state.logFileName))
        require(state.resumeSample >= 0L)
        require(state.throughSeconds.isFinite() && state.throughSeconds in 0.0..(state.effectiveLimitSeconds + 1.5))
        require(state.committedSegments >= 0 && state.committedBytes >= 0L)
    }

    private fun isSafeLogFileName(name: String): Boolean =
        name == SEGMENTS_FILE || GENERATION_LOG_REGEX.matches(name)

    private fun isValidSegment(segment: EnglishTranscribedSegment, durationSeconds: Double): Boolean {
        val limitMs = ((durationSeconds + 2.0) * 1000.0).toLong()
        if (segment.startMs < 0L || segment.endMs < segment.startMs || segment.endMs > limitMs) return false
        if (segment.tokens.size != segment.tokenTimesMs.size) return false
        val endTimes = segment.tokenEndTimesMs
        if (endTimes != null && endTimes.size != segment.tokens.size) return false
        var prev = -1L
        for (i in segment.tokenTimesMs.indices) {
            val t = segment.tokenTimesMs[i]
            if (t < 0L || t < prev || t > limitMs) return false
            if (endTimes != null) {
                val e = endTimes[i]
                if (e < t || e > limitMs) return false
            }
            prev = t
        }
        return true
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b >= 0) remaining -= 1L
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n.toLong()
            return n
        }
    }

    companion object {
        private const val STATE_FILE = "state.json"
        private const val SEGMENTS_FILE = EnglishTranscriptCheckpointState.DEFAULT_LOG_FILE
        private const val PREVIOUS_MATCH_FILE = "previous-match.json"
        private val GENERATION_LOG_REGEX = Regex("^segments-[0-9a-fA-F-]+\\.jsonl$")

        fun bookKey(bookRoot: File): String {
            val canonical = runCatching { bookRoot.canonicalPath }.getOrDefault(bookRoot.absolutePath)
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { String.format(Locale.US, "%02x", it) }
        }
    }
}
