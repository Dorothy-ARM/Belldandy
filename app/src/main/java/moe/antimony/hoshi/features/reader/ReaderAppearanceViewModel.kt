package moe.antimony.hoshi.features.reader

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

data class ReaderFontDownloadUiState(
    val familyId: String,
    val variantId: String,
    val origin: ReaderFontDownloadOrigin,
    val progress: ReaderFontDownloadProgress,
)

enum class ReaderFontDownloadOrigin {
    FAMILY,
    VARIANT,
}

data class ReaderFontSelectionRequest(
    val familyId: String,
    val variantId: String,
    val origin: ReaderFontDownloadOrigin,
)

data class ReaderAppearanceFontUiState(
    val library: ReaderFontLibraryState,
    val download: ReaderFontDownloadUiState? = null,
    val isImporting: Boolean = false,
    val error: UiText? = null,
    val failedSelection: ReaderFontSelectionRequest? = null,
    val selectionToApply: ReaderFontSelection? = null,
)

@HiltViewModel
internal class ReaderAppearanceViewModel @Inject constructor(
    private val fontManager: ReaderFontManager,
    private val downloaderFactory: ReaderFontDownloaderFactory,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val downloadState = MutableStateFlow<ReaderFontDownloadUiState?>(null)
    private val importing = MutableStateFlow(false)
    private val error = MutableStateFlow<UiText?>(null)
    private val failedSelection = MutableStateFlow<ReaderFontSelectionRequest?>(null)
    private val selectionToApply = MutableStateFlow<ReaderFontSelection?>(null)
    private var downloadJob: Job? = null
    private var activeProfileId: String = ""
    private var pendingSelectionProfileId: String = ""

    private val baseUiState = combine(
        fontManager.libraryState,
        downloadState,
        importing,
        error,
        failedSelection,
    ) { library, download, isImporting, currentError, failed ->
        ReaderAppearanceFontUiState(library, download, isImporting, currentError, failed)
    }
    val uiState: StateFlow<ReaderAppearanceFontUiState> = combine(
        baseUiState,
        selectionToApply,
    ) { state, pendingSelection ->
        state.copy(selectionToApply = pendingSelection)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ReaderAppearanceFontUiState(fontManager.libraryState.value),
    )

    fun bindProfile(profileId: String) {
        if (profileId.isEmpty()) return
        if (activeProfileId.isNotEmpty() && activeProfileId != profileId) {
            cancelDownload()
            clearError()
            selectionToApply.value = null
            pendingSelectionProfileId = ""
        }
        activeProfileId = profileId
    }

    fun matchesSelectionProfile(profileId: String): Boolean =
        profileId.isEmpty() || pendingSelectionProfileId == profileId

    fun selectVariant(
        familyId: String,
        variantId: String,
        origin: ReaderFontDownloadOrigin,
        profileId: String = "",
    ) {
        if (downloadJob?.isActive == true) return
        if (profileId.isNotEmpty()) activeProfileId = profileId
        error.value = null
        failedSelection.value = null
        val family = fontManager.findFamily(familyId) ?: return
        val variant = family.variants.firstOrNull { it.id == variantId } ?: return
        val remote = variant.remoteFile
        if (remote == null || variant.localFile != null) {
            pendingSelectionProfileId = profileId
            selectionToApply.value = ReaderFontSelection(familyId, variantId)
            return
        }
        downloadState.value = ReaderFontDownloadUiState(
            familyId,
            variantId,
            origin,
            ReaderFontDownloadProgress(0, remote.expectedSize),
        )
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                downloaderFactory.create(fontManager.managedFontsDirectory()).download(remote) { progress ->
                    downloadState.value = ReaderFontDownloadUiState(familyId, variantId, origin, progress)
                }
                withContext(ioDispatcher) { fontManager.refresh() }
                if (profileId.isEmpty() || activeProfileId.isEmpty() || activeProfileId == profileId) {
                    pendingSelectionProfileId = profileId
                    selectionToApply.value = ReaderFontSelection(familyId, variantId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (profileId.isEmpty() || activeProfileId.isEmpty() || activeProfileId == profileId) {
                    error.value = UiText.Resource(R.string.reader_appearance_font_download_failed).withErrorDetails(failure)
                    failedSelection.value = ReaderFontSelectionRequest(familyId, variantId, origin)
                }
            } finally {
                downloadState.value = null
                if (downloadJob === currentCoroutineContext()[Job]) downloadJob = null
            }
        }
        downloadJob = job
        job.start()
    }

    fun acknowledgeSelection(selection: ReaderFontSelection) {
        if (selectionToApply.compareAndSet(selection, null)) {
            pendingSelectionProfileId = ""
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    fun importFont(contentResolver: ContentResolver, uri: Uri) {
        if (importing.value) return
        viewModelScope.launch {
            importing.value = true
            error.value = null
            failedSelection.value = null
            try {
                withContext(ioDispatcher) { fontManager.importFont(contentResolver, uri) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error.value = UiText.Resource(R.string.reader_appearance_font_import_failed).withErrorDetails(failure)
            } finally {
                importing.value = false
            }
        }
    }

    fun deleteFamily(familyId: String) {
        viewModelScope.launch {
            error.value = null
            failedSelection.value = null
            try {
                withContext(ioDispatcher) { fontManager.deleteFamily(familyId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error.value = UiText.Resource(R.string.reader_appearance_font_delete_failed).withErrorDetails(failure)
            }
        }
    }

    fun clearError() {
        error.value = null
        failedSelection.value = null
    }
}
