package moe.antimony.hoshi.features.english.statistics

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.di.FilesDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.normalizedBookFolder

@Serializable
internal data class StatisticsLanguageOverrideEntry(
    val languageId: String,
    val titleHint: String? = null,
    val titleHints: List<String> = emptyList(),
    val bookId: String? = null,
) {
    fun effectiveTitleHints(): List<String> =
        (listOfNotNull(titleHint) + titleHints)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
}

@Serializable
private data class StatisticsLanguageOverridesFile(
    val version: Int = 1,
    val overrides: Map<String, StatisticsLanguageOverrideEntry> = emptyMap(),
)

/**
 * Local-only statistics language overrides stored outside `filesDir/Books/` so Google Drive
 * and iOS sync payloads remain untouched.
 */
@Singleton
internal class StatisticsLanguageOverridesStore @Inject constructor(
    @FilesDir filesDir: File,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private enum class LoadState { Unloaded, Loaded, Failed }

    private val file: File = File(filesDir, OVERRIDES_FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val mutex = Mutex()

    @Volatile
    private var loadState: LoadState = LoadState.Unloaded
    private val _overrides = MutableStateFlow<Map<String, StatisticsLanguageOverrideEntry>>(emptyMap())
    val overrides: StateFlow<Map<String, StatisticsLanguageOverrideEntry>> = _overrides.asStateFlow()

    fun current(): Map<String, StatisticsLanguageOverrideEntry> = _overrides.value

    fun entryForFolder(folder: String): StatisticsLanguageOverrideEntry? =
        _overrides.value[normalizeFolderKey(folder)]

    /**
     * Loads persisted overrides off the main thread on first read.
     *
     * Never throws on transient I/O errors so reading statistics can still succeed, while leaving
     * [loadState] in [LoadState.Failed] so subsequent writes strictly retry reading disk and refuse
     * to overwrite an unreadable overrides file with an empty map.
     */
    suspend fun ensureLoaded(): Map<String, StatisticsLanguageOverrideEntry> {
        if (loadState == LoadState.Loaded) return _overrides.value
        return withContext(ioDispatcher) {
            mutex.withLock {
                if (loadState == LoadState.Loaded) return@withLock _overrides.value
                try {
                    val loaded = readFromDiskStrict()
                    // Publish the loaded map BEFORE flipping volatile loadState to Loaded
                    // so lock-free fast-path readers always observe the loaded overrides.
                    _overrides.value = loaded
                    loadState = LoadState.Loaded
                    loaded
                } catch (_: Exception) {
                    loadState = LoadState.Failed
                    _overrides.value
                }
            }
        }
    }

    suspend fun setOverride(
        folder: String,
        languageId: String?,
        titleHints: List<String> = emptyList(),
        bookId: String? = null,
    ) = withContext(ioDispatcher) {
        mutex.withLock {
            val currentMap = ensureLoadedBeforeWriteLocked()
            val key = normalizeFolderKey(folder)
            val updated = if (languageId == null) {
                currentMap - key
            } else {
                require(isValidStatisticsOverrideLanguageId(languageId)) {
                    "Unsupported statistics override language: $languageId"
                }
                val cleanedHints = titleHints.map(String::trim).filter(String::isNotEmpty).distinct()
                val cleanedBookId = bookId?.trim()?.takeIf { it.isNotEmpty() }
                currentMap + (
                    key to StatisticsLanguageOverrideEntry(
                        languageId = languageId,
                        titleHint = cleanedHints.firstOrNull(),
                        titleHints = cleanedHints,
                        bookId = cleanedBookId,
                    )
                )
            }
            if (updated != currentMap) {
                writeToDisk(updated)
                _overrides.value = updated
            }
        }
    }

    suspend fun setOverridesIfAbsent(
        entries: Map<String, StatisticsLanguageOverrideEntry>,
    ) = withContext(ioDispatcher) {
        if (entries.isEmpty()) return@withContext
        mutex.withLock {
            val currentMap = ensureLoadedBeforeWriteLocked()
            val next = currentMap.toMutableMap()
            entries.forEach { (folder, entry) ->
                val key = normalizeFolderKey(folder)
                val existing = next[key]
                val canWrite = existing == null || !isSameBookOverride(existing, entry)
                if (canWrite && isValidStatisticsOverrideLanguageId(entry.languageId)) {
                    val cleanedHints = entry.effectiveTitleHints()
                    val cleanedBookId = entry.bookId?.trim()?.takeIf { it.isNotEmpty() }
                    next[key] = StatisticsLanguageOverrideEntry(
                        languageId = entry.languageId,
                        titleHint = cleanedHints.firstOrNull(),
                        titleHints = cleanedHints,
                        bookId = cleanedBookId,
                    )
                }
            }
            if (next != currentMap) {
                writeToDisk(next)
                _overrides.value = next
            }
        }
    }

    private fun isSameBookOverride(
        existing: StatisticsLanguageOverrideEntry,
        incoming: StatisticsLanguageOverrideEntry,
    ): Boolean {
        val existingHints = existing.effectiveTitleHints()
        if (existingHints.isNotEmpty()) {
            val incomingHints = incoming.effectiveTitleHints()
            if (incomingHints.isEmpty()) return false
            return incomingHints.any { it in existingHints }
        }
        val existingBookId = existing.bookId?.trim()?.takeIf { it.isNotEmpty() }
        if (existingBookId != null) {
            val incomingBookId = incoming.bookId?.trim()?.takeIf { it.isNotEmpty() }
            return incomingBookId != null && existingBookId == incomingBookId
        }
        return true
    }

    /**
     * Prevents wiping existing saved overrides on cold-start writes (before any read) or when an
     * earlier read failed due to a transient I/O or corrupt-file error. Always loads from disk
     * before mutating; aborts if unreadable.
     */
    private fun ensureLoadedBeforeWriteLocked(): Map<String, StatisticsLanguageOverrideEntry> {
        if (loadState == LoadState.Loaded) return _overrides.value
        val reloaded = try {
            readFromDiskStrict()
        } catch (error: Exception) {
            loadState = LoadState.Failed
            throw IOException("Cannot modify statistics language overrides while existing overrides file is unreadable.", error)
        }
        _overrides.value = reloaded
        loadState = LoadState.Loaded
        return reloaded
    }

    private fun readFromDiskStrict(): Map<String, StatisticsLanguageOverrideEntry> {
        val text = try {
            Files.readAllBytes(file.toPath()).toString(Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            return emptyMap()
        } catch (error: Exception) {
            throw IOException("Failed to read statistics language overrides: ${file.absolutePath}", error)
        }
        val decoded = json.decodeFromString<StatisticsLanguageOverridesFile>(text)
        return decoded.overrides
            .entries
            .filter { (_, entry) -> isValidStatisticsOverrideLanguageId(entry.languageId) }
            .associate { (rawKey, entry) -> normalizeFolderKey(rawKey) to entry }
    }

    private fun writeToDisk(map: Map<String, StatisticsLanguageOverrideEntry>) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory) {
            parent.mkdirs()
        }
        val payload = json.encodeToString(StatisticsLanguageOverridesFile(overrides = map))
        val tmp = File.createTempFile(".en-stats-lang-", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private const val OVERRIDES_FILE_NAME = "belldandy_statistics_language_overrides.json"

        internal fun normalizeFolderKey(folder: String): String =
            folder.normalizedBookFolder()
    }
}
