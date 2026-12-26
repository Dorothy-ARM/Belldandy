package moe.antimony.hoshi.features.english.sasayaki.transcription

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.features.sasayaki.SasayakiMatchMode
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionCoordinator
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionPreset
import moe.antimony.hoshi.features.sasayaki.SasayakiTranscriptionStage
import moe.antimony.hoshi.ui.UiText

internal data class EnglishTranscriptionUiState(
    val mode: SasayakiMatchMode = SasayakiMatchMode.Subtitles,
    val stage: SasayakiTranscriptionStage = SasayakiTranscriptionStage.Idle,
    val through: Double = 0.0,
    val duration: Double = 0.0,
    val download: Double = 0.0,
    val downloadBytes: Long = 0L,
    val remainingSeconds: Double? = null,
    val hasTranscript: Boolean = false,
    val transcriptComplete: Boolean = false,
    val hasSource: Boolean = false,
    val transcriptMatchesSource: Boolean = true,
    val isLoading: Boolean = false,
    val isUpdating: Boolean = false,
    val busyElsewhere: Boolean = false,
    val anyEnglishRunning: Boolean = false,
    val abiSupported: Boolean = true,
    val hasPreviousSubtitleBackup: Boolean = false,
    val downloadedModelBytes: Long = 0L,
    val showClearConfirmation: Boolean = false,
    val showDeleteModelConfirmation: Boolean = false,
    val error: UiText? = null,
) {
    val running: Boolean get() = stage != SasayakiTranscriptionStage.Idle
    val controlsLocked: Boolean get() = running || isLoading || isUpdating || busyElsewhere
    val canStart: Boolean get() = abiSupported && hasSource && !controlsLocked
    val canPause: Boolean get() = running && stage != SasayakiTranscriptionStage.Pausing && stage != SasayakiTranscriptionStage.Aligning
    val actionLabelRes: Int
        @StringRes get() = when {
            !hasTranscript || !transcriptMatchesSource -> R.string.sasayaki_transcription_start
            transcriptComplete -> R.string.sasayaki_transcription_realign
            through > 0.0 -> R.string.sasayaki_transcription_resume
            else -> R.string.sasayaki_transcription_start
        }
}

@HiltViewModel
internal class EnglishTranscriptionViewModel internal constructor(
    private val coordinator: EnglishTranscriptionCoordinator,
    private val repository: EnglishTranscriptionRepository,
    japaneseRunningFlow: Flow<Boolean>,
    private val isJapaneseRunning: () -> Boolean,
    private val coroutineScope: CoroutineScope?,
) : ViewModel() {
    @Inject
    constructor(
        coordinator: EnglishTranscriptionCoordinator,
        repository: EnglishTranscriptionRepository,
        japaneseCoordinator: SasayakiTranscriptionCoordinator,
    ) : this(
        coordinator = coordinator,
        repository = repository,
        japaneseRunningFlow = japaneseCoordinator.state.map { it.running }.distinctUntilChanged(),
        isJapaneseRunning = { japaneseCoordinator.state.value.running },
        coroutineScope = null,
    )

    private val scope get() = coroutineScope ?: viewModelScope
    private val _uiState = MutableStateFlow(EnglishTranscriptionUiState(abiSupported = coordinator.isAbiSupported))
    val uiState = _uiState.asStateFlow()
    private val _isRunning = MutableStateFlow(false)
    val isRunning = _isRunning.asStateFlow()

    private var root: File? = null
    private var source: String? = null
    private var hasSelectedMode = false
    private var transcript: TranscriptSummary? = null
    private var hasOnDiskTranscriptFiles = false
    private var hasPreviousBackup = false
    private var downloadedModelBytes = 0L
    private var onMatchUpdated: ((SasayakiMatchData?) -> Unit)? = null
    private var observedRevision = 0L
    private var observedCompletionRevision = 0L
    private var wasRunning = false
    private var pushedIncrementalMatch = false
    private var loadJob: Job? = null
    private var startJob: Job? = null
    private var loadGeneration = 0
    private var localError: UiText? = null

    init {
        scope.launch {
            combine(coordinator.state, japaneseRunningFlow) { task, jpRunning ->
                task to jpRunning
            }.collect { (task, jpRunning) ->
                handleCoordinatorUpdate(task, jpRunning)
            }
        }
    }

    private fun handleCoordinatorUpdate(task: EnglishTranscriptionTaskState, japaneseRunning: Boolean) {
        val ownTask = task.root == root && root != null
        val completed = ownTask && !task.running && (wasRunning || task.completionRevision > observedCompletionRevision)
        wasRunning = ownTask && task.running
        if (ownTask && task.revision > observedRevision) {
            observedRevision = task.revision
            task.match?.let {
                pushedIncrementalMatch = task.running
                onMatchUpdated?.invoke(it)
            }
        }
        if (completed) {
            observedCompletionRevision = task.completionRevision
            val revertMatchToPersisted = task.match == null && pushedIncrementalMatch
            pushedIncrementalMatch = false
            root?.let { loadBookState(it, revertMatchToPersisted = revertMatchToPersisted) }
        }
        render(task, japaneseRunning)
    }

    fun bind(
        root: File?,
        source: String?,
        matchSource: SasayakiMatchSource? = null,
        onMatchUpdated: (SasayakiMatchData?) -> Unit,
    ) {
        this.onMatchUpdated = onMatchUpdated
        this.source = source
        if (this.root != root) {
            this.root?.let(coordinator::pause)
            startJob?.cancel()
            loadJob?.cancel()
            ++loadGeneration
            this.root = root
            hasSelectedMode = false
            transcript = null
            hasOnDiskTranscriptFiles = false
            hasPreviousBackup = false
            localError = null
            observedRevision = coordinator.state.value.revision
            observedCompletionRevision = coordinator.state.value.completionRevision
            wasRunning = false
            pushedIncrementalMatch = false
            _uiState.value = EnglishTranscriptionUiState(abiSupported = coordinator.isAbiSupported)
            _isRunning.value = false
            if (root != null) {
                loadBookState(root)
                coordinator.state.value.takeIf { it.root == root && it.running }?.match?.let {
                    pushedIncrementalMatch = true
                    onMatchUpdated(it)
                }
            }
        }
        if (!hasSelectedMode && matchSource != null) {
            _uiState.value = _uiState.value.copy(
                mode = when (matchSource) {
                    SasayakiMatchSource.Subtitles -> SasayakiMatchMode.Subtitles
                    SasayakiMatchSource.Transcription -> SasayakiMatchMode.Transcription
                },
            )
        }
        if (matchSource == SasayakiMatchSource.Subtitles && hasPreviousBackup) {
            // Fresh external subtitles replaced transcription; hide stale restore button.
            hasPreviousBackup = false
        }
        render(coordinator.state.value, isJapaneseRunning())
    }

    fun selectMode(mode: SasayakiMatchMode) {
        if (!_uiState.value.controlsLocked) {
            hasSelectedMode = true
            _uiState.value = _uiState.value.copy(mode = mode)
        }
    }

    fun matchForReader(root: File, savedMatch: SasayakiMatchData?): SasayakiMatchData? =
        coordinator.state.value.takeIf { it.root == root && it.running }?.match ?: savedMatch

    fun start(preset: SasayakiTranscriptionPreset = SasayakiTranscriptionPreset.Balanced) {
        if (!_uiState.value.canStart) return
        val activeRoot = root ?: return
        val activeSource = source ?: return
        localError = null
        _uiState.value = _uiState.value.copy(
            isUpdating = true,
            error = null,
            showClearConfirmation = false,
            showDeleteModelConfirmation = false,
        )
        startJob = scope.launch {
            try {
                coordinator.start(activeRoot, activeSource, preset)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showError(error, EnglishTranscriptionFailureKind.Unknown, "viewmodel_start")
            } finally {
                if (root == activeRoot) {
                    _uiState.value = _uiState.value.copy(isUpdating = false)
                    render(coordinator.state.value, isJapaneseRunning())
                }
            }
        }
    }

    fun pause() {
        if (startJob?.isActive == true) {
            startJob?.cancel()
            _uiState.value = _uiState.value.copy(isUpdating = false)
        }
        root?.let(coordinator::pause)
    }

    fun confirmDownload() {
        root?.let(coordinator::confirmDownload)
    }

    fun requestClear() {
        if (_uiState.value.hasTranscript && !_uiState.value.controlsLocked) {
            _uiState.value = _uiState.value.copy(showClearConfirmation = true)
        }
    }

    fun dismissClear() {
        _uiState.value = _uiState.value.copy(showClearConfirmation = false)
    }

    fun confirmClear() {
        if (!_uiState.value.showClearConfirmation || _uiState.value.controlsLocked) return
        val activeRoot = root ?: return
        localError = null
        _uiState.value = _uiState.value.copy(isUpdating = true, error = null, showClearConfirmation = false)
        scope.launch {
            try {
                if (coordinator.clear(activeRoot) && root == activeRoot) {
                    transcript = null
                    hasOnDiskTranscriptFiles = false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (root == activeRoot) {
                    showError(error, EnglishTranscriptionFailureKind.Storage, "clear_transcript")
                }
            } finally {
                if (root == activeRoot) {
                    _uiState.value = _uiState.value.copy(isUpdating = false)
                    render(coordinator.state.value, isJapaneseRunning())
                }
            }
        }
    }

    fun requestDeleteModel() {
        if (_uiState.value.downloadedModelBytes > 0L && !_uiState.value.controlsLocked) {
            _uiState.value = _uiState.value.copy(showDeleteModelConfirmation = true)
        }
    }

    fun dismissDeleteModel() {
        _uiState.value = _uiState.value.copy(showDeleteModelConfirmation = false)
    }

    fun confirmDeleteModel() {
        if (!_uiState.value.showDeleteModelConfirmation || _uiState.value.controlsLocked) return
        val activeRoot = root
        localError = null
        _uiState.value = _uiState.value.copy(isUpdating = true, error = null, showDeleteModelConfirmation = false)
        scope.launch {
            try {
                val deleteResult = coordinator.deleteDownloadedModels()
                downloadedModelBytes = repository.downloadedModelBytes()
                if (deleteResult == EnglishModelDeleteResult.Failed && root == activeRoot) {
                    showError(
                        IOException("Unable to delete downloaded English speech model files."),
                        EnglishTranscriptionFailureKind.Storage,
                        "delete_model",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (root == activeRoot) {
                    showError(error, EnglishTranscriptionFailureKind.Storage, "delete_model")
                }
            } finally {
                if (root == activeRoot) {
                    _uiState.value = _uiState.value.copy(isUpdating = false)
                    render(coordinator.state.value, isJapaneseRunning())
                }
            }
        }
    }

    fun restorePreviousSubtitles() {
        if (_uiState.value.controlsLocked || !_uiState.value.hasPreviousSubtitleBackup) return
        val activeRoot = root ?: return
        localError = null
        _uiState.value = _uiState.value.copy(isUpdating = true, error = null)
        scope.launch {
            try {
                val restored = coordinator.restorePreviousMatch(activeRoot)
                if (restored != null && root == activeRoot) {
                    hasPreviousBackup = false
                    onMatchUpdated?.invoke(restored)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (root == activeRoot) {
                    showError(error, EnglishTranscriptionFailureKind.Storage, "restore_previous_match")
                }
            } finally {
                if (root == activeRoot) {
                    _uiState.value = _uiState.value.copy(isUpdating = false)
                    render(coordinator.state.value, isJapaneseRunning())
                }
            }
        }
    }

    private fun loadBookState(activeRoot: File, revertMatchToPersisted: Boolean = false) {
        val generation = ++loadGeneration
        loadJob?.cancel()
        _uiState.value = _uiState.value.copy(isLoading = true)
        loadJob = scope.launch {
            try {
                val loaded = repository.loadState(activeRoot)
                val hasDiskFiles = loaded != null || repository.hasAnyTranscriptFiles(activeRoot)
                val usable = loaded?.takeIf { coordinator.matchesCurrentAudio(it) }
                val canRestoreBackup = repository.hasRestorablePreviousSubtitles(activeRoot)
                val modelBytes = repository.downloadedModelBytes()
                val persistedMatch = if (revertMatchToPersisted) {
                    repository.loadCurrentMatch(activeRoot)
                } else {
                    null
                }
                if (generation == loadGeneration) {
                    transcript = usable?.let {
                        TranscriptSummary(
                            through = it.throughSeconds,
                            duration = it.durationSeconds,
                            source = it.source,
                            modelId = it.modelId,
                            isComplete = it.complete,
                        )
                    }
                    hasOnDiskTranscriptFiles = hasDiskFiles
                    hasPreviousBackup = canRestoreBackup
                    downloadedModelBytes = modelBytes
                    if (revertMatchToPersisted && root == activeRoot) {
                        onMatchUpdated?.invoke(persistedMatch)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation == loadGeneration) {
                    showError(error, EnglishTranscriptionFailureKind.Storage, "load_transcript")
                }
            } finally {
                if (generation == loadGeneration) {
                    _uiState.value = _uiState.value.copy(isLoading = false)
                    render(coordinator.state.value, isJapaneseRunning())
                }
            }
        }
    }

    private fun render(task: EnglishTranscriptionTaskState, japaneseRunning: Boolean) {
        val ownTask = task.takeIf { it.root == root && root != null }
        val runningTask = ownTask?.takeIf { it.running }
        val progress = runningTask?.takeIf { it.duration > 0.0 }
        val savedProgress = transcript?.takeIf {
            it.source == source && it.modelId == coordinator.modelId
        }
        val mode = when {
            runningTask != null -> SasayakiMatchMode.Transcription
            !hasSelectedMode && savedProgress != null -> SasayakiMatchMode.Transcription
            else -> _uiState.value.mode
        }
        val nextState = _uiState.value.copy(
            mode = mode,
            stage = runningTask?.stage ?: SasayakiTranscriptionStage.Idle,
            through = progress?.through ?: savedProgress?.through ?: 0.0,
            duration = progress?.duration ?: savedProgress?.duration ?: 0.0,
            download = runningTask?.download ?: 0.0,
            downloadBytes = runningTask?.downloadBytes ?: 0L,
            remainingSeconds = runningTask?.remainingSeconds,
            hasTranscript = runningTask?.hasTranscript == true || transcript != null || hasOnDiskTranscriptFiles,
            transcriptComplete = savedProgress?.isComplete == true,
            hasSource = source != null,
            transcriptMatchesSource = if (transcript != null) {
                transcript?.source == source && transcript?.modelId == coordinator.modelId
            } else {
                !hasOnDiskTranscriptFiles
            },
            busyElsewhere = japaneseRunning || (task.running && ownTask == null),
            anyEnglishRunning = task.running,
            abiSupported = coordinator.isAbiSupported,
            hasPreviousSubtitleBackup = hasPreviousBackup,
            downloadedModelBytes = downloadedModelBytes,
            error = localError ?: ownTask?.error,
        )
        _uiState.value = nextState
        _isRunning.value = nextState.running
    }

    private fun showError(error: Throwable, kind: EnglishTranscriptionFailureKind, stage: String) {
        localError = reportEnglishTranscriptionFailure(stage, error, kind)
    }

    override fun onCleared() {
        root?.let(coordinator::pause)
        onMatchUpdated = null
        super.onCleared()
    }

    private data class TranscriptSummary(
        val through: Double,
        val duration: Double,
        val source: String,
        val modelId: String,
        val isComplete: Boolean,
    )
}
