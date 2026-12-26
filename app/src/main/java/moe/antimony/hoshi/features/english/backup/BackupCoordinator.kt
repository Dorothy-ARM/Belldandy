package moe.antimony.hoshi.features.english.backup

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.StringRes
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
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.dictionary.DictionaryRepository
import moe.antimony.hoshi.features.backup.HoshiBackupRepository
import moe.antimony.hoshi.features.sync.GoogleDriveSyncManager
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
    private val readBooks: suspend (Uri) -> Unit,
    private val readDictionaries: suspend (Uri) -> Unit,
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
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        scope = scope,
        ioDispatcher = ioDispatcher,
        validate = { uri, type -> resolver.validateImportFile(uri, type) },
        writeBooks = { repository.exportBooks(resolver, it) },
        writeDictionaries = { repository.exportDictionaries(resolver, it) },
        writeTtu = { repository.exportTtuBookData(resolver, it) },
        readBooks = { repository.restoreBooks(resolver, it) },
        readDictionaries = { repository.restoreDictionaries(resolver, it) },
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

    fun exportBooks(uri: Uri) = perform(BackupOperation.Exporting, R.string.backup_books_save_failed) {
        writeBooks(uri)
        success(R.string.backup_books_saved)
    }

    fun exportDictionaries(uri: Uri) = perform(BackupOperation.Exporting, R.string.backup_dictionaries_save_failed) {
        writeDictionaries(uri)
        success(R.string.backup_dictionaries_saved)
    }

    fun exportTtuBookData(uri: Uri) = perform(BackupOperation.ExportingTtu, R.string.backup_ttu_save_failed) {
        writeTtu(uri)
        success(R.string.backup_ttu_saved)
    }

    fun restoreBooks(uri: Uri) = perform(BackupOperation.Restoring, R.string.backup_books_restore_failed) {
        restoreLibrary(uri)
        success(R.string.backup_books_restored)
    }

    fun restoreDictionaries(uri: Uri) = perform(BackupOperation.Restoring, R.string.backup_dictionaries_restore_failed) {
        withContext(ioDispatcher) { validate(uri, ImportFileType.HoshiBackup) }
        readDictionaries(uri)
        withContext(ioDispatcher) { rebuildDictionaries() }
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

    private suspend fun restoreLibrary(uri: Uri) {
        val owner = currentCoroutineContext()
        var syncTouched = false
        var restoreCompleted = false
        try {
            withContext(ioDispatcher) { validate(uri, ImportFileType.HoshiBackup) }
            owner.ensureActive()
            // stop can suspend after marking the manager stopped.
            syncTouched = true
            stopSync()
            owner.ensureActive()
            readBooks(uri)
            owner.ensureActive()
            resetSyncConnection()
            owner.ensureActive()
            restoreCompleted = true
        } finally {
            if (syncTouched) withContext(NonCancellable) {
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
