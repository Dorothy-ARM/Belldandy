package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.epub.SasayakiPlaybackData
import moe.antimony.hoshi.features.sasayaki.SasayakiAudioRepository
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackSource

/**
 * Binds [EnglishTranscriptionViewModel] for the active reader book and returns only the coarse
 * `running` flag so background transcription progress ticks never recompose the reader while the
 * audiobook sheet is closed.
 */
@Composable
internal fun rememberEnglishTranscriptionRunning(
    enabled: Boolean,
    root: File?,
    audioRepository: SasayakiAudioRepository?,
    playback: SasayakiPlaybackData?,
    viewModel: EnglishTranscriptionViewModel,
    onMatchUpdated: (SasayakiMatchData?) -> Unit,
    matchSource: SasayakiMatchSource? = null,
): Boolean {
    BindEnglishTranscription(
        enabled = enabled,
        root = root,
        audioRepository = audioRepository,
        playback = playback,
        viewModel = viewModel,
        onMatchUpdated = onMatchUpdated,
        matchSource = matchSource,
    )
    val running by viewModel.isRunning.collectAsStateWithLifecycle()
    return running
}

/** Reader owns this binding for English books even when the audiobook sheet is closed. */
@Composable
internal fun rememberEnglishTranscriptionState(
    enabled: Boolean,
    root: File?,
    audioRepository: SasayakiAudioRepository?,
    playback: SasayakiPlaybackData?,
    viewModel: EnglishTranscriptionViewModel,
    onMatchUpdated: (SasayakiMatchData?) -> Unit,
    matchSource: SasayakiMatchSource? = null,
): EnglishTranscriptionUiState {
    BindEnglishTranscription(
        enabled = enabled,
        root = root,
        audioRepository = audioRepository,
        playback = playback,
        viewModel = viewModel,
        onMatchUpdated = onMatchUpdated,
        matchSource = matchSource,
    )
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    return state
}

@Composable
private fun BindEnglishTranscription(
    enabled: Boolean,
    root: File?,
    audioRepository: SasayakiAudioRepository?,
    playback: SasayakiPlaybackData?,
    viewModel: EnglishTranscriptionViewModel,
    onMatchUpdated: (SasayakiMatchData?) -> Unit,
    matchSource: SasayakiMatchSource?,
) {
    val currentOnMatchUpdated by rememberUpdatedState(onMatchUpdated)
    LaunchedEffect(enabled, root, audioRepository, playback?.audioUri, playback?.audioFileName, viewModel, matchSource) {
        if (!enabled || root == null) {
            viewModel.bind(null, null, null) {}
            return@LaunchedEffect
        }
        viewModel.bind(root, null, matchSource) { currentOnMatchUpdated(it) }
        val source = withContext(Dispatchers.IO) {
            when (val resolved = playback?.let { audioRepository?.playbackSource(it) }) {
                is SasayakiPlaybackSource.ExternalUri -> resolved.uri.toString()
                is SasayakiPlaybackSource.PrivateFile -> Uri.fromFile(resolved.file).toString()
                null -> null
            }
        }
        viewModel.bind(root, source, matchSource) { currentOnMatchUpdated(it) }
    }
}
