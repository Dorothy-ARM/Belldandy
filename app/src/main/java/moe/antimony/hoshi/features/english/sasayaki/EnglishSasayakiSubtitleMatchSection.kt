package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.ui.withErrorDetails

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.importing.FileImportContent
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.importing.localizedImportMessage
import moe.antimony.hoshi.importing.validateImportFile

internal suspend fun commitSubtitleMatch(save: suspend () -> Unit, notify: () -> Unit) {
    currentCoroutineContext().ensureActive()
    // A dispatcher hop back to a cancelled panel must not discard a successful commit.
    withContext(NonCancellable + Dispatchers.IO) {
        save()
        withContext(NonCancellable + Dispatchers.Main.immediate) { notify() }
    }
}

@Composable
internal fun EnglishSasayakiSubtitleMatchSection(
    dependencies: SasayakiMatchDependencies?,
    onMatchUpdated: (SasayakiMatchData) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onMatchingChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var matchUiState by remember { mutableStateOf(SasayakiSubtitleMatchUiState()) }
    var isValidating by remember { mutableStateOf(false) }
    val selectSrtMessage = stringResource(R.string.sasayaki_select_srt_file)
    val selectedSrtFallback = stringResource(R.string.sasayaki_selected_srt)
    val matchFailedMessage = stringResource(R.string.sasayaki_match_failed)

    SideEffect { onMatchingChange(matchUiState.isMatching || isValidating) }
    val currentMatchingChange by rememberUpdatedState(onMatchingChange)
    val currentOnMatchUpdated by rememberUpdatedState(onMatchUpdated)
    val currentRoot by rememberUpdatedState(dependencies?.bookEntry?.root)
    DisposableEffect(Unit) {
        onDispose { currentMatchingChange(false) }
    }

    fun startMatching(uri: Uri) {
        val activeDependencies = dependencies
        if (activeDependencies == null) {
            matchUiState = matchUiState.finishMatching(matchFailedMessage)
            return
        }
        scope.launch {
            runCatching {
                val (book, cues) = withContext(Dispatchers.IO) {
                    val srtBytes = context.contentResolver.openInputStream(uri).use { input ->
                        requireNotNull(input) { resources.getString(R.string.sasayaki_open_srt_failed) }.readBytes()
                    }
                    val parsedCues = EnglishSasayakiParser.parseEnglishCues(srtBytes)
                    require(parsedCues.isNotEmpty()) {
                        resources.getString(R.string.sasayaki_no_valid_subtitles)
                    }
                    val parsedBook = activeDependencies.epubBookParser.parse(activeDependencies.bookEntry)
                    parsedBook to parsedCues
                }
                val nextMatch = withContext(Dispatchers.Default) {
                    val matchContext = currentCoroutineContext()
                    EnglishSasayakiMatcher.match(
                        book = book,
                        cues = cues,
                        checkCancellation = { matchContext.ensureActive() },
                    )
                }
                require(nextMatch.matches.isNotEmpty()) {
                    resources.getString(R.string.sasayaki_no_matched_subtitles)
                }
                val targetBookRoot = activeDependencies.bookEntry.root
                if (currentRoot != targetBookRoot) return@launch
                commitSubtitleMatch(
                    save = { activeDependencies.bookRepository.saveSasayakiMatch(targetBookRoot, nextMatch) },
                    notify = { if (currentRoot == targetBookRoot) currentOnMatchUpdated(nextMatch) },
                )
            }.onSuccess {
                matchUiState = matchUiState.finishMatching(errorMessage = null)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                matchUiState = matchUiState.finishMatching(
                    errorMessage = matchFailedMessage.withErrorDetails(error),
                )
            }
        }
    }

    val importer = rememberLauncherForActivityResult(FileImportContent()) { uri ->
        if (uri == null || !enabled || matchUiState.isMatching || isValidating) return@rememberLauncherForActivityResult
        isValidating = true
        scope.launch {
            val validatedName = try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.validateImportFile(uri, ImportFileType.SasayakiSubtitle)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                matchUiState = matchUiState.finishMatching(
                    errorMessage = error.localizedImportMessage(context, selectSrtMessage),
                )
                return@launch
            } finally {
                isValidating = false
            }
            val transition = matchUiState.acceptFile(validatedName.ifBlank { selectedSrtFallback })
            matchUiState = transition.state
            if (transition.shouldStartMatching) startMatching(uri)
        }
    }

    SasayakiResourceCard {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SasayakiInlineActionRow(
                label = stringResource(R.string.sasayaki_file),
                value = matchUiState.selectedFileName ?: stringResource(R.string.sasayaki_no_file_selected),
                action = if (matchUiState.isMatching || isValidating) {
                    stringResource(R.string.sasayaki_matching)
                } else {
                    stringResource(R.string.action_open)
                },
                actionEnabled = enabled && dependencies != null && !matchUiState.isMatching && !isValidating,
                onAction = { importer.launch(ImportFileType.SasayakiSubtitle.mimeTypes) },
            )
        }
        matchUiState.errorMessage?.let { message ->
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}
