package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.DefaultDispatcher
import moe.antimony.hoshi.di.FilesDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiRuntimeRepository
import moe.antimony.hoshi.features.sync.SyncStorage

internal interface EnglishTranscriptionAlignmentSession {
    suspend fun alignIncremental(segments: List<EnglishTranscribedSegment>): SasayakiMatchData
    suspend fun alignFinal(segments: List<EnglishTranscribedSegment>, audioSource: String? = null): SasayakiMatchData
}

internal interface EnglishTranscriptionRepository {
    suspend fun bookFingerprint(root: File): String?
    suspend fun strictBookFingerprint(root: File): String? = bookFingerprint(root)
    suspend fun loadState(root: File): EnglishTranscriptCheckpointState?
    suspend fun hasAnyTranscriptFiles(root: File): Boolean = false
    suspend fun loadTranscript(root: File): LoadedEnglishTranscript?
    suspend fun loadTranscript(root: File, expectedEpubFingerprint: String?): LoadedEnglishTranscript? = loadTranscript(root)
    suspend fun prepareLog(root: File, existing: EnglishTranscriptCheckpointState?): Long
    suspend fun commitBatch(
        root: File,
        appendedSegments: List<EnglishTranscribedSegment>,
        previousCommittedBytes: Long,
        nextStateWithoutBytes: EnglishTranscriptCheckpointState,
    ): EnglishTranscriptCheckpointState
    suspend fun clearTranscript(root: File)
    suspend fun clearAllBookData(root: File)
    suspend fun loadCurrentMatch(root: File): SasayakiMatchData? = null
    suspend fun saveMatch(
        root: File,
        match: SasayakiMatchData,
        expectedEpubFingerprint: String,
        isFinalPass: Boolean = true,
    ): Boolean
    suspend fun hasRestorablePreviousSubtitles(root: File): Boolean
    suspend fun restorePreviousMatch(root: File): SasayakiMatchData?
    suspend fun openAlignment(root: File): EnglishTranscriptionAlignmentSession
    suspend fun downloadedModelBytes(): Long
    suspend fun deleteDownloadedModels(): Boolean
}

internal object EnglishTranscriptionMatchStorage {
    private const val SASAYAKI_MATCH_FILE_NAME = "sasayaki_match.json"
    private val matchJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    internal fun readExistingMatchStrict(root: File): SasayakiMatchData? {
        val file = File(root, SASAYAKI_MATCH_FILE_NAME)
        val text = try {
            Files.readAllBytes(file.toPath()).toString(Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            return null
        } catch (error: Exception) {
            throw IOException("Failed to read existing match file at ${file.absolutePath}", error)
        }
        return matchJson.decodeFromString(SasayakiMatchData.serializer(), text)
    }

    suspend fun saveMatch(
        books: BookRepository,
        store: EnglishTranscriptStore,
        root: File,
        match: SasayakiMatchData,
        epubFingerprint: String?,
        isFinalPass: Boolean,
        currentFingerprint: suspend (File) -> String? = { epubFingerprint },
    ): Boolean = books.storageLock.withLock {
        try {
            if (!root.isDirectory || currentFingerprint(root) != epubFingerprint) return@withLock false
            val existing = readExistingMatchStrict(root)
            // Never clobber an existing non-empty match (external SRT or completed prior-engine
            // transcription) with an incomplete partial match when the user pauses mid-run.
            if (!isFinalPass && existing != null && existing.matches.isNotEmpty()) {
                return@withLock false
            }
            val nextSha = if (match.source == SasayakiMatchSource.Transcription) {
                store.matchSha256(match)
            } else {
                null
            }
            var backupToFinalize: SasayakiMatchData? = null
            if (match.source == SasayakiMatchSource.Transcription && existing != null) {
                if (existing.source == SasayakiMatchSource.Subtitles && existing.matches.isNotEmpty()) {
                    // Atomically back up external SRT under storageLock before overwriting.
                    // If backup fails, abort so external subtitles are never lost silently.
                    store.savePreviousMatchBackup(
                        bookRoot = root,
                        match = existing,
                        epubFingerprint = epubFingerprint,
                        replacedMatchSha256 = nextSha,
                        pendingReplacedMatchSha256 = null,
                    )
                } else if (existing.source == SasayakiMatchSource.Transcription && nextSha != null) {
                    val existingBackup = store.loadPreviousMatchBackupEntryStrict(root, expectedEpubFingerprint = epubFingerprint)
                    val existingSha = store.matchSha256(existing)
                    if (existingBackup != null && existingBackup.hasOwnershipHash && existingBackup.matchesCurrent(existingSha)) {
                        // Two-phase transition: accept both old and new English match hashes before writing
                        // sasayaki_match.json, so a crash between writes never misclassifies the new English match.
                        store.savePreviousMatchBackup(
                            bookRoot = root,
                            match = existingBackup.match,
                            epubFingerprint = epubFingerprint,
                            replacedMatchSha256 = existingSha,
                            pendingReplacedMatchSha256 = nextSha,
                        )
                        backupToFinalize = existingBackup.match
                    }
                }
            }
            if (existing != match) {
                books.saveSasayakiMatch(root, match)
            }
            if (backupToFinalize != null && nextSha != null) {
                runCatching {
                    store.savePreviousMatchBackup(
                        bookRoot = root,
                        match = backupToFinalize,
                        epubFingerprint = epubFingerprint,
                        replacedMatchSha256 = nextSha,
                        pendingReplacedMatchSha256 = null,
                    )
                }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
        }
    }

    suspend fun hasRestorablePreviousSubtitles(
        books: BookRepository,
        store: EnglishTranscriptStore,
        root: File,
        epubFingerprint: String?,
    ): Boolean = books.storageLock.withLock {
        if (!root.isDirectory) return@withLock false
        val entry = store.loadPreviousMatchBackupEntry(root, expectedEpubFingerprint = epubFingerprint)
            ?: return@withLock false
        if (entry.match.matches.isEmpty()) return@withLock false
        val current = try {
            readExistingMatchStrict(root)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Transient read error or unreadable match file: never delete a valid backup.
            return@withLock false
        }
        if (current == null) {
            return@withLock false
        }
        if (current.source != SasayakiMatchSource.Transcription) {
            // User explicitly imported external subtitles; retire stale backup.
            runCatching { store.clearPreviousMatchBackup(root) }
            return@withLock false
        }
        if (!entry.hasOwnershipHash || !entry.matchesCurrent(store.matchSha256(current))) {
            // Legacy un-hashed backup or match written by another engine (e.g., Nakuru):
            // fail closed without overwriting or deleting the backup file.
            return@withLock false
        }
        true
    }

    suspend fun restorePreviousMatch(
        books: BookRepository,
        store: EnglishTranscriptStore,
        root: File,
        epubFingerprint: String?,
    ): SasayakiMatchData? = books.storageLock.withLock {
        try {
            if (!root.isDirectory) return@withLock null
            val current = readExistingMatchStrict(root)
            val entry = store.loadPreviousMatchBackupEntry(root, expectedEpubFingerprint = epubFingerprint)
                ?: return@withLock null
            if (current == null) {
                return@withLock null
            }
            if (current.source != SasayakiMatchSource.Transcription) {
                runCatching { store.clearPreviousMatchBackup(root) }
                return@withLock null
            }
            if (!entry.hasOwnershipHash || !entry.matchesCurrent(store.matchSha256(current))) {
                return@withLock null
            }
            books.saveSasayakiMatch(root, entry.match)
            store.clearPreviousMatchBackup(root)
            entry.match
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
        }
    }
}

@Singleton
internal class AndroidEnglishTranscriptionRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val runtime: SasayakiRuntimeRepository,
    private val resources: EnglishTranscriptionResources,
    private val books: BookRepository,
    private val parser: EpubBookParser,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : EnglishTranscriptionRepository {
    private val store = EnglishTranscriptStore(resources.transcriptsRoot)

    override suspend fun strictBookFingerprint(root: File): String? = withContext(ioDispatcher) {
        if (!root.isDirectory) {
            throw IOException("Book directory unavailable: ${root.absolutePath}")
        }
        // Fail closed if metadata.json exists on disk but fails to read/parse.
        val hasMetadataFile = try {
            Files.readAttributes(File(root, "metadata.json").toPath(), BasicFileAttributes::class.java).isRegularFile
        } catch (_: NoSuchFileException) {
            false
        }
        val metadata = books.loadMetadata(root)
        if (hasMetadataFile && metadata == null) {
            throw IOException("Failed to read book metadata at ${root.absolutePath}")
        }
        val metadataId = metadata?.id.orEmpty()
        val epub = books.epubFile(root, metadata)
        if (epub == null) {
            // Confirm book directory is readable so a transient listFiles() failure never looks like "no EPUB".
            Files.newDirectoryStream(root.toPath()).use { }
        }
        val epubKey = epub?.let { file ->
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) {
                throw IOException("Expected regular EPUB file at ${file.absolutePath}")
            }
            "${file.name}:${attrs.size()}:${attrs.lastModifiedTime().toMillis()}"
        }.orEmpty()
        val combined = "$metadataId|$epubKey"
        combined.takeIf { it != "|" }
    }

    override suspend fun bookFingerprint(root: File): String? = withContext(ioDispatcher) {
        if (!root.isDirectory) return@withContext null
        runCatching { strictBookFingerprint(root) }.getOrNull()
    }

    override suspend fun loadState(root: File): EnglishTranscriptCheckpointState? = withContext(ioDispatcher) {
        val fp = bookFingerprint(root)
        store.loadState(root, expectedEpubFingerprint = fp)
    }

    override suspend fun hasAnyTranscriptFiles(root: File): Boolean = withContext(ioDispatcher) {
        store.hasAnyCheckpointFiles(root)
    }

    override suspend fun loadTranscript(root: File): LoadedEnglishTranscript? =
        loadTranscript(root, expectedEpubFingerprint = strictBookFingerprint(root))

    override suspend fun loadTranscript(
        root: File,
        expectedEpubFingerprint: String?,
    ): LoadedEnglishTranscript? = withContext(ioDispatcher) {
        runCatching { store.pruneOrphanedBookData(root.parentFile) }
        store.loadStrict(root, expectedEpubFingerprint = expectedEpubFingerprint)
    }

    override suspend fun prepareLog(root: File, existing: EnglishTranscriptCheckpointState?): Long =
        withContext(ioDispatcher) {
            store.prepareLog(root, existing)
        }

    override suspend fun commitBatch(
        root: File,
        appendedSegments: List<EnglishTranscribedSegment>,
        previousCommittedBytes: Long,
        nextStateWithoutBytes: EnglishTranscriptCheckpointState,
    ): EnglishTranscriptCheckpointState = withContext(ioDispatcher) {
        store.commitBatch(root, appendedSegments, previousCommittedBytes, nextStateWithoutBytes)
    }

    override suspend fun clearTranscript(root: File) = withContext(ioDispatcher) {
        store.clear(root)
    }

    override suspend fun clearAllBookData(root: File) = withContext(ioDispatcher) {
        store.clearAllBookData(root)
    }

    override suspend fun loadCurrentMatch(root: File): SasayakiMatchData? = withContext(ioDispatcher) {
        books.loadSasayakiMatch(root)
    }

    override suspend fun saveMatch(
        root: File,
        match: SasayakiMatchData,
        expectedEpubFingerprint: String,
        isFinalPass: Boolean,
    ): Boolean =
        withContext(ioDispatcher) {
            EnglishTranscriptionMatchStorage.saveMatch(
                books = books,
                store = store,
                root = root,
                match = match,
                epubFingerprint = expectedEpubFingerprint,
                currentFingerprint = ::strictBookFingerprint,
                isFinalPass = isFinalPass,
            )
        }

    override suspend fun hasRestorablePreviousSubtitles(root: File): Boolean = withContext(ioDispatcher) {
        EnglishTranscriptionMatchStorage.hasRestorablePreviousSubtitles(
            books = books,
            store = store,
            root = root,
            epubFingerprint = bookFingerprint(root),
        )
    }

    override suspend fun restorePreviousMatch(root: File): SasayakiMatchData? = withContext(ioDispatcher) {
        EnglishTranscriptionMatchStorage.restorePreviousMatch(
            books = books,
            store = store,
            root = root,
            epubFingerprint = bookFingerprint(root),
        )
    }

    override suspend fun openAlignment(root: File): EnglishTranscriptionAlignmentSession {
        val book = withContext(ioDispatcher) {
            parser.parsePacked(checkNotNull(books.epubFile(root)), fallbackTitle = root.name)
        }
        val aligner = withContext(defaultDispatcher) {
            val ctx = currentCoroutineContext()
            EnglishIncrementalAligner(book, checkCancellation = { ctx.ensureActive() })
        }
        return object : EnglishTranscriptionAlignmentSession {
            override suspend fun alignIncremental(segments: List<EnglishTranscribedSegment>): SasayakiMatchData =
                withContext(defaultDispatcher) {
                    val ctx = currentCoroutineContext()
                    aligner.alignIncremental(segments) { ctx.ensureActive() }
                }

            override suspend fun alignFinal(
                segments: List<EnglishTranscribedSegment>,
                audioSource: String?,
            ): SasayakiMatchData =
                withContext(ioDispatcher) {
                    val ctx = currentCoroutineContext()
                    val refiner = audioSource?.let { localAcousticRefiner(context, it, resources, runtime) }
                    aligner.alignFinal(segments, refiner) { ctx.ensureActive() }
                }
        }
    }

    override suspend fun downloadedModelBytes(): Long = resources.downloadedModelBytes()

    override suspend fun deleteDownloadedModels(): Boolean = resources.deleteDownloadedModels()
}

/**
 * Process-wide lifecycle observer that reclaims orphaned English transcript directories on app
 * startup and whenever books are permanently deleted (`SyncStorage.booksChanged`), even if the
 * user deletes their last transcribed book and never starts another English transcription.
 */
@Singleton
internal class EnglishTranscriptOrphanCleanup internal constructor(
    private val transcriptsRoot: File,
    private val booksDir: File,
    private val booksChanged: kotlinx.coroutines.flow.Flow<Int>,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        resources: EnglishTranscriptionResources,
        @FilesDir filesDir: File,
        syncStorage: SyncStorage,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        transcriptsRoot = resources.transcriptsRoot,
        booksDir = File(filesDir, "Books"),
        booksChanged = syncStorage.booksChanged,
        scope = scope,
        ioDispatcher = ioDispatcher,
    )

    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val store = EnglishTranscriptStore(transcriptsRoot)
        scope.launch(ioDispatcher) {
            booksChanged.collect {
                runCatching { store.pruneOrphanedBookData(booksDir) }
            }
        }
    }
}
