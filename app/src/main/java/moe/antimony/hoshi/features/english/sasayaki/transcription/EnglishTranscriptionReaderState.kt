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
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    return state
}
