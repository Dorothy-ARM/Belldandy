package moe.antimony.hoshi.features.english.backup

import android.net.Uri
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
internal class BackupSettingsViewModel @Inject constructor(
    private val coordinator: BackupCoordinator,
) : ViewModel() {
    val uiState: StateFlow<BackupUiState> = coordinator.state

    fun exportBooks(uri: Uri) = coordinator.exportBooks(uri)
    fun exportDictionaries(uri: Uri) = coordinator.exportDictionaries(uri)
    fun exportTtuBookData(uri: Uri) = coordinator.exportTtuBookData(uri)
    fun restoreBooks(uri: Uri) = coordinator.restoreBooks(uri)
    fun restoreDictionaries(uri: Uri) = coordinator.restoreDictionaries(uri)
    fun restoreTtuBookData(uri: Uri) = coordinator.restoreTtuBookData(uri)
    fun dismissError() = coordinator.dismissError()
    fun consumeSnackbar(id: Long) = coordinator.consumeSnackbar(id)
}
