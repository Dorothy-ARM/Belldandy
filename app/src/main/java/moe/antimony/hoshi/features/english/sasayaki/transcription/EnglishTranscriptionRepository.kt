package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.DefaultDispatcher
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiRuntimeRepository

internal interface EnglishTranscriptionAlignmentSession {
    suspend fun alignIncremental(segments: List<EnglishTranscribedSegment>): SasayakiMatchData
    suspend fun alignFinal(segments: List<EnglishTranscribedSegment>, audioSource: String? = null): SasayakiMatchData
}

internal interface EnglishTranscriptionRepository {
    suspend fun bookFingerprint(root: File): String?
    suspend fun loadState(root: File): EnglishTranscriptCheckpointState?
    suspend fun loadTranscript(root: File): LoadedEnglishTranscript?
    suspend fun prepareLog(root: File, existing: EnglishTranscriptCheckpointState?): Long
    suspend fun commitBatch(
        root: File,
        appendedSegments: List<EnglishTranscribedSegment>,
        previousCommittedBytes: Long,
        nextStateWithoutBytes: EnglishTranscriptCheckpointState,
    ): EnglishTranscriptCheckpointState
    suspend fun clearTranscript(root: File)
    suspend fun clearAllBookData(root: File)
    suspend fun saveMatch(root: File, match: SasayakiMatchData, isFinalPass: Boolean = true)
    suspend fun hasRestorablePreviousSubtitles(root: File): Boolean
    suspend fun restorePreviousMatch(root: File): SasayakiMatchData?
    suspend fun openAlignment(root: File): EnglishTranscriptionAlignmentSession
    suspend fun downloadedModelBytes(): Long
    suspend fun deleteDownloadedModels(): Boolean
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

    override suspend fun bookFingerprint(root: File): String? = withContext(ioDispatcher) {
        if (!root.isDirectory) return@withContext null
        val metadataId = runCatching { books.loadMetadata(root)?.id }.getOrNull().orEmpty()
        val epub = runCatching { books.epubFile(root) }.getOrNull()
        val epubKey = epub?.let { "${it.name}:${it.length()}:${it.lastModified()}" }.orEmpty()
        val combined = "$metadataId|$epubKey"
        combined.takeIf { it != "|" }
    }

    override suspend fun loadState(root: File): EnglishTranscriptCheckpointState? = withContext(ioDispatcher) {
        val fp = bookFingerprint(root)
        store.loadState(root, expectedEpubFingerprint = fp)
    }

    override suspend fun loadTranscript(root: File): LoadedEnglishTranscript? = withContext(ioDispatcher) {
        val fp = bookFingerprint(root)
        store.load(root, expectedEpubFingerprint = fp)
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

    override suspend fun saveMatch(root: File, match: SasayakiMatchData, isFinalPass: Boolean) = withContext(ioDispatcher) {
        val fp = bookFingerprint(root)
        books.storageLock.withLock {
            try {
                check(root.isDirectory) { "Book directory no longer exists" }
                val existing = books.loadSasayakiMatch(root)
                // Never clobber an existing non-empty match (external SRT or completed prior-engine
                // transcription) with an incomplete partial match when the user pauses mid-run.
                if (!isFinalPass && existing != null && existing.matches.isNotEmpty()) {
                    return@withLock
                }
                // Atomically back up any existing external SRT match under storageLock before overwriting.
                // If backup fails, abort so external subtitles are never lost silently.
                if (match.source == SasayakiMatchSource.Transcription &&
                    existing != null &&
                    existing.source == SasayakiMatchSource.Subtitles &&
                    existing.matches.isNotEmpty()
                ) {
                    store.savePreviousMatchBackup(root, existing, epubFingerprint = fp)
                }
                if (existing != match) {
                    books.saveSasayakiMatch(root, match)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
            }
        }
    }

    override suspend fun hasRestorablePreviousSubtitles(root: File): Boolean = withContext(ioDispatcher) {
        val fp = bookFingerprint(root)
        val backup = store.loadPreviousMatchBackup(root, expectedEpubFingerprint = fp) ?: return@withContext false
        if (backup.matches.isEmpty()) return@withContext false
        books.storageLock.withLock {
            if (!root.isDirectory) return@withLock false
            val current = books.loadSasayakiMatch(root)
            if (current != null && current.source != SasayakiMatchSource.Transcription) {
                // User already imported fresh external subtitles; retire stale backup.
                runCatching { store.clearPreviousMatchBackup(root) }
                return@withLock false
            }
            current?.source == SasayakiMatchSource.Transcription
        }
    }

    override suspend fun restorePreviousMatch(root: File): SasayakiMatchData? = withContext(ioDispatcher) {
        val fp = bookFingerprint(root)
        books.storageLock.withLock {
            try {
                if (!root.isDirectory) return@withLock null
                val current = books.loadSasayakiMatch(root)
                if (current == null || current.source != SasayakiMatchSource.Transcription) {
                    runCatching { store.clearPreviousMatchBackup(root) }
                    return@withLock null
                }
                val backup = store.loadPreviousMatchBackup(root, expectedEpubFingerprint = fp) ?: return@withLock null
                books.saveSasayakiMatch(root, backup)
                store.clearPreviousMatchBackup(root)
                backup
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw error.asEnglishTranscriptionFailure(EnglishTranscriptionFailureKind.Storage)
            }
        }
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
