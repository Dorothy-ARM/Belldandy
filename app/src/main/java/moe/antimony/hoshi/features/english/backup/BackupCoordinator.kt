package moe.antimony.hoshi.features.english.backup

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.StringRes
import androidx.work.WorkManager
import androidx.work.await
import dagger.Lazy
import java.io.File
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.CacheDir
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.dictionary.DictionaryRepository
import moe.antimony.hoshi.features.backup.HoshiBackupRepository
import moe.antimony.hoshi.features.dictionary.DictionaryMutationCoordinator
import moe.antimony.hoshi.features.dictionary.DictionaryMutationOperation
import moe.antimony.hoshi.features.dictionary.DictionarySettingsRepository
import moe.antimony.hoshi.features.english.sasayaki.transcription.EnglishTranscriptionCoordinator
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackController
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackServiceRuntime
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionCoordinator
import moe.antimony.hoshi.features.sync.GoogleDriveSyncLifecycle
import moe.antimony.hoshi.features.sync.GoogleDriveSyncManager
import moe.antimony.hoshi.features.sync.syncKey
import moe.antimony.hoshi.features.tts.TtsPlaybackController
import moe.antimony.hoshi.features.sync.SyncSettingsRepository
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.importing.UnsupportedImportFileTypeException
import moe.antimony.hoshi.importing.validateImportFile
import moe.antimony.hoshi.ui.ErrorDiagnosticEvents
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

internal enum class BackupOperation(@param:StringRes val labelRes: Int) {
    Exporting(R.string.backup_archiving),
    Restoring(R.string.backup_restoring),
    ExportingTtu(R.string.backup_exporting),
    ImportingTtu(R.string.backup_importing),
}

internal data class BackupSnackbarMessage(val id: Long, val text: UiText)

internal data class BackupUiState(
    val activeOperation: BackupOperation? = null,
    val error: UiText? = null,
    val snackbarMessage: BackupSnackbarMessage? = null,
) {
    val isBusy: Boolean get() = activeOperation != null
}

@Singleton
internal class BackupCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val validate: suspend (Uri, ImportFileType) -> Unit,
    private val writeBooks: suspend (Uri) -> Unit,
    private val writeDictionaries: suspend (Uri) -> Unit,
    private val writeTtu: suspend (Uri) -> Unit,
    private val cacheDir: File,
    private val openArchive: (Uri) -> InputStream,
    private val readBooks: suspend (File) -> Unit,
    private val readDictionaries: suspend (File) -> Unit,
    private val lifecycleGate: BackupSyncLifecycleGate,
    private val cancelBackgroundSync: suspend () -> Unit,
    private val stopReaders: suspend () -> Unit,
    private val stopPlayback: suspend () -> Unit,
    private val stopTranscriptions: suspend () -> Unit,
    private val dictionaryMutationCoordinator: DictionaryMutationCoordinator,
    private val invalidateDictionarySettings: suspend () -> Unit,
    private val readTtu: suspend (Uri) -> Int,
    private val stopSync: suspend () -> Unit,
    private val resetSyncConnection: suspend () -> Unit,
    private val disableSync: suspend () -> Unit,
    private val startSync: suspend () -> Unit,
    private val rebuildDictionaries: suspend () -> Unit,
) {
    @Inject constructor(
        resolver: ContentResolver,
        repository: HoshiBackupRepository,
        sync: GoogleDriveSyncManager,
        settings: SyncSettingsRepository,
        dictionaries: DictionaryRepository,
        dictionaryMutations: DictionaryMutationCoordinator,
        dictionarySettings: DictionarySettingsRepository,
        @CacheDir cacheDir: File,
        lifecycleGate: BackupSyncLifecycleGate,
        workManager: Lazy<WorkManager>,
        books: BookRepository,
        playback: Lazy<SasayakiPlaybackServiceRuntime>,
        tts: Lazy<TtsPlaybackController>,
        english: Lazy<EnglishTranscriptionCoordinator>,
        japanese: Lazy<SasayakiTranscriptionCoordinator>,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        scope = scope,
        ioDispatcher = ioDispatcher,
        validate = { uri, type -> resolver.validateImportFile(uri, type) },
        writeBooks = { repository.exportBooks(resolver, it) },
        writeDictionaries = { repository.exportDictionaries(resolver, it) },
        writeTtu = { repository.exportTtuBookData(resolver, it) },
        cacheDir = cacheDir,
        openArchive = { resolver.openInputStream(it) ?: error("Unable to open backup file.") },
        readBooks = { file -> withContext(ioDispatcher) { file.inputStream().use { repository.restoreBooks(it) } } },
        readDictionaries = { file -> withContext(ioDispatcher) { file.inputStream().use { repository.restoreDictionaries(it) } } },
        lifecycleGate = lifecycleGate,
        cancelBackgroundSync = { workManager.get().cancelUniqueWork(GoogleDriveSyncLifecycle.BackgroundWork).await() },
        stopReaders = {
            val roots = withContext(ioDispatcher) { books.loadAllBooks() }
            for (root in roots) sync.stopReader?.invoke(root.name.syncKey())
        },
        stopPlayback = {
            playback.get().stopPlayback()
            tts.get().stopAndJoinForBackup()
            SasayakiPlaybackController.flushReleasedSaves()
        },
        stopTranscriptions = {
            english.get().cancelAndJoinForBackup()
            val task = japanese.get().state.value
            if (task.running) task.root?.let { books.workRegistry.delete(it) {} }
        },
        dictionaryMutationCoordinator = dictionaryMutations,
        invalidateDictionarySettings = dictionarySettings::invalidateCache,
        readTtu = { repository.restoreTtuBookData(resolver, it) },
        stopSync = sync::stop,
        resetSyncConnection = { sync.resetConnection(restoringBackup = true) },
        disableSync = { settings.update { it.copy(enabled = false) } },
        startSync = sync::start,
        rebuildDictionaries = { dictionaries.rebuildLookupQuery() },
    )

    private val mutableState = MutableStateFlow(BackupUiState())
    val state = mutableState.asStateFlow()
    private var nextMessageId = 0L

    // ApplicationScope and the shell both run on Main.immediate.
    val isRestoringBooks = lifecycleGate.isRestoringBooks
    private val readerHosts = mutableSetOf<suspend () -> Unit>()

    fun registerReaderHost(closeActiveReaders: suspend () -> Unit): AutoCloseable {
        readerHosts.add(closeActiveReaders)
        return AutoCloseable { readerHosts.remove(closeActiveReaders) }
    }

    fun exportBooks(uri: Uri) = perform(BackupOperation.Exporting, R.string.backup_books_save_failed) {
        writeBooks(uri)
        success(R.string.backup_books_saved)
    }

    fun exportDictionaries(uri: Uri) = perform(BackupOperation.Exporting, R.string.backup_dictionaries_save_failed) {
        dictionaryMutationCoordinator.runExclusiveQueued(DictionaryMutationOperation.Edit) {
            writeDictionaries(uri)
        }
        success(R.string.backup_dictionaries_saved)
    }

    fun exportTtuBookData(uri: Uri) = perform(BackupOperation.ExportingTtu, R.string.backup_ttu_save_failed) {
        writeTtu(uri)
        success(R.string.backup_ttu_saved)
    }

    fun restoreBooks(uri: Uri) = perform(BackupOperation.Restoring, R.string.backup_books_restore_failed) {
        restoreArchive(uri, BackupArchive.Books, ::restoreLibrary)
        success(R.string.backup_books_restored)
    }

    fun restoreDictionaries(uri: Uri) = perform(BackupOperation.Restoring, R.string.backup_dictionaries_restore_failed) {
        restoreArchive(uri, BackupArchive.Dictionaries) { file ->
            dictionaryMutationCoordinator.runExclusiveQueued(DictionaryMutationOperation.Edit) {
                readDictionaries(file)
                markDictionariesChanged()
                invalidateDictionarySettings()
                withContext(ioDispatcher) { rebuildDictionaries() }
            }
        }
        success(R.string.backup_dictionaries_restored)
    }

    fun restoreTtuBookData(uri: Uri) = perform(BackupOperation.ImportingTtu, R.string.backup_ttu_restore_failed) {
        withContext(ioDispatcher) { validate(uri, ImportFileType.TtuBookDataBackup) }
        if (readTtu(uri) > 0) {
            success(R.string.backup_ttu_restored)
        } else {
            BackupUiState(error = UiText.Resource(R.string.backup_ttu_restore_failed))
        }
    }

    private suspend fun restoreArchive(uri: Uri, expected: BackupArchive, restore: suspend (File) -> Unit) {
        withContext(ioDispatcher) { validate(uri, ImportFileType.HoshiBackup) }
        withInspectedBackup(cacheDir, ioDispatcher, expected, { openArchive(uri) }, restore)
    }

    private suspend fun restoreLibrary(file: File) {
        val owner = currentCoroutineContext()
        var syncTouched = false
        var restoreCompleted = false
        lifecycleGate.enterBooksRestore()
        try {
            cancelBackgroundSync()
            owner.ensureActive()
            // stop can suspend after marking the manager stopped.
            syncTouched = true
            stopSync()
            owner.ensureActive()
            stopReaders()
            readerHosts.toList().forEach { closeActiveReaders -> closeActiveReaders() }
            stopPlayback()
            stopTranscriptions()
            owner.ensureActive()
            readBooks(file)
            owner.ensureActive()
            resetSyncConnection()
            owner.ensureActive()
            restoreCompleted = true
        } finally {
            withContext(NonCancellable) {
                try {
                    if (syncTouched) restartSync(restoreCompleted, owner)
                } finally {
                    lifecycleGate.exitBooksRestore()
                }
            }
        }
    }

    private suspend fun restartSync(restoreCompleted: Boolean, owner: kotlin.coroutines.CoroutineContext) {
        val summary = UiText.Resource(R.string.backup_books_restore_failed)
        try {
            if (!restoreCompleted) disableSync()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            ErrorDiagnosticEvents.buffer.record(summary, error)
        } finally {
            try {
                startSync()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (restoreCompleted && owner.isActive) throw error
                ErrorDiagnosticEvents.buffer.record(summary, error)
            }
        }
    }

    private fun success(@StringRes message: Int) =
        BackupUiState(snackbarMessage = BackupSnackbarMessage(++nextMessageId, UiText.Resource(message)))

    @OptIn(DelicateCoroutinesApi::class)
    private fun perform(
        operation: BackupOperation,
        @StringRes failure: Int,
        action: suspend () -> BackupUiState,
    ): Boolean {
        val previous = mutableState.getAndUpdate { if (it.isBusy) it else BackupUiState(activeOperation = operation) }
        if (previous.isBusy) return false

        // ATOMIC guarantees entry into finally even if the job is cancelled before its first dispatch.
        scope.launch(start = CoroutineStart.ATOMIC) {
            var result = BackupUiState()
            try {
                ensureActive()
                val completed = action()
                ensureActive()
                result = completed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                ensureActive()
                val summary = when {
                    error is BackupArchiveException -> error.reason
                    error is UnsupportedImportFileTypeException &&
                        (operation == BackupOperation.Restoring || operation == BackupOperation.ImportingTtu) -> error.messageRes
                    else -> failure
                }
                result = BackupUiState(error = UiText.Resource(summary).withErrorDetails(error))
            } finally {
                mutableState.value = result
            }
        }
        return true
    }

    fun dismissError() {
        mutableState.update { it.copy(error = null) }
    }

    fun consumeSnackbar(id: Long) {
        mutableState.update { if (it.snackbarMessage?.id == id) it.copy(snackbarMessage = null) else it }
    }
}
