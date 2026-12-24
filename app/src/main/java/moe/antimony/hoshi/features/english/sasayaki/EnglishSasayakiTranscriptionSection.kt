package moe.antimony.hoshi.features.sasayaki

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.english.sasayaki.transcription.EnglishTranscriptionUiState
import moe.antimony.hoshi.features.reader.ReaderSheetErrorMessage
import moe.antimony.hoshi.ui.HoshiAlertDialog as AlertDialog
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.HoshiChoiceButtonGroup
import moe.antimony.hoshi.ui.HoshiDestructiveButton
import moe.antimony.hoshi.ui.HoshiDestructiveDialog
import moe.antimony.hoshi.ui.HoshiLinearProgressIndicator
import moe.antimony.hoshi.ui.asString

@Composable
internal fun EnglishSasayakiTranscriptionSection(
    state: EnglishTranscriptionUiState,
    enabled: Boolean,
    preset: SasayakiTranscriptionPreset,
    onPresetChange: (SasayakiTranscriptionPreset) -> Unit,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onConfirmDownload: () -> Unit,
    onRequestClear: () -> Unit,
    onDismissClear: () -> Unit,
    onConfirmClear: () -> Unit,
    onRequestDeleteModel: () -> Unit,
    onDismissDeleteModel: () -> Unit,
    onConfirmDeleteModel: () -> Unit,
    onRestorePreviousSubtitles: () -> Unit,
    onOpenSubtitles: () -> Unit,
    modifier: Modifier = Modifier,
    showDialogs: Boolean = true,
) {
    if (!state.abiSupported) {
        SasayakiResourceCard {
            Column(
                modifier = modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.sasayaki_english_transcription_unsupported_abi_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(R.string.sasayaki_english_transcription_unsupported_abi),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HoshiButton(
                    onClick = onOpenSubtitles,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.sasayaki_english_transcription_use_subtitles))
                }
            }
        }
        return
    }

    val currentTranscript = state.hasTranscript && state.transcriptMatchesSource
    val showAudioProgress = state.duration > 0.0 && (state.running || currentTranscript) &&
        state.stage != SasayakiTranscriptionStage.Downloading && state.stage != SasayakiTranscriptionStage.AwaitingDownload

    SasayakiResourceCard {
        Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = stringResource(R.string.sasayaki_english_transcription_model_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!currentTranscript || !state.transcriptComplete) {
                Text(
                    stringResource(R.string.sasayaki_transcription_performance),
                    style = MaterialTheme.typography.labelLarge,
                )
                HoshiChoiceButtonGroup(
                    labels = SasayakiTranscriptionPreset.entries.map {
                        stringResource(
                            when (it) {
                                SasayakiTranscriptionPreset.Light -> R.string.sasayaki_transcription_light
                                SasayakiTranscriptionPreset.Balanced -> R.string.sasayaki_transcription_balanced
                                SasayakiTranscriptionPreset.Fast -> R.string.sasayaki_transcription_fast
                            },
                        )
                    },
                    selectedIndex = preset.ordinal,
                    onSelected = { onPresetChange(SasayakiTranscriptionPreset.entries[it]) },
                    enabled = enabled && !state.controlsLocked,
                )
                Text(
                    stringResource(
                        when (preset) {
                            SasayakiTranscriptionPreset.Light -> R.string.sasayaki_transcription_light_description
                            SasayakiTranscriptionPreset.Balanced -> R.string.sasayaki_transcription_balanced_description
                            SasayakiTranscriptionPreset.Fast -> R.string.sasayaki_transcription_fast_description
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    englishTranscriptionStatusLabel(state),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                state.remainingSeconds?.takeIf {
                    state.stage == SasayakiTranscriptionStage.Transcribing && it.isFinite() && it >= 0.0
                }?.let { seconds ->
                    val remaining = if (seconds < 60.0) {
                        stringResource(R.string.sasayaki_transcription_remaining_under_minute)
                    } else {
                        stringResource(R.string.sasayaki_transcription_remaining, ceil(seconds / 60.0).toInt())
                    }
                    Text(
                        remaining,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.running || showAudioProgress) {
                val progress = when (state.stage) {
                    SasayakiTranscriptionStage.Downloading -> state.download.toFloat().coerceIn(0f, 1f)
                    SasayakiTranscriptionStage.Transcribing, SasayakiTranscriptionStage.Idle ->
                        if (showAudioProgress) (state.through / state.duration).toFloat().coerceIn(0f, 1f) else null
                    else -> null
                }
                if (state.stage != SasayakiTranscriptionStage.AwaitingDownload) {
                    HoshiLinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        progress = progress?.let { value -> { value } },
                        active = state.running,
                    )
                }
                if (showAudioProgress) {
                    Text(
                        stringResource(
                            R.string.sasayaki_transcription_saved_progress,
                            formatSasayakiTranscriptionTime(state.through),
                            formatSasayakiTranscriptionTime(state.duration),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            state.error?.let { error ->
                ReaderSheetErrorMessage(error.asString())
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.running) {
                    HoshiButton(onClick = onPause, enabled = state.canPause, modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(
                                if (state.stage == SasayakiTranscriptionStage.AwaitingDownload) {
                                    R.string.action_cancel
                                } else {
                                    R.string.sasayaki_transcription_pause
                                },
                            ),
                        )
                    }
                } else {
                    HoshiButton(onClick = onStart, enabled = enabled && state.canStart, modifier = Modifier.weight(1f)) {
                        Text(stringResource(state.actionLabelRes))
                    }
                    if (state.hasTranscript) {
                        HoshiDestructiveButton(
                            onClick = onRequestClear,
                            enabled = enabled && !state.controlsLocked,
                            label = stringResource(R.string.sasayaki_transcription_clear),
                        )
                    }
                }
            }
            if (!state.running && (state.hasPreviousSubtitleBackup || state.downloadedModelBytes > 0L)) {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (state.hasPreviousSubtitleBackup) {
                        TextButton(
                            onClick = onRestorePreviousSubtitles,
                            enabled = enabled && !state.controlsLocked,
                        ) {
                            Text(stringResource(R.string.sasayaki_english_transcription_restore_subtitles))
                        }
                    }
                    if (state.downloadedModelBytes > 0L) {
                        val sizeMib = ceil(state.downloadedModelBytes / (1024.0 * 1024.0)).toLong().coerceAtLeast(1L)
                        TextButton(
                            onClick = onRequestDeleteModel,
                            enabled = enabled && !state.controlsLocked,
                        ) {
                            Text(stringResource(R.string.sasayaki_english_transcription_delete_model, sizeMib))
                        }
                    }
                }
            }
        }
    }

    if (showDialogs && state.stage == SasayakiTranscriptionStage.AwaitingDownload) {
        AlertDialog(
            onDismissRequest = onPause,
            title = { Text(stringResource(R.string.sasayaki_transcription_download_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.sasayaki_english_transcription_download_message,
                        ceil(state.downloadBytes / (1024.0 * 1024.0)).toLong().coerceAtLeast(1L),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmDownload) {
                    Text(stringResource(R.string.sasayaki_transcription_download_action))
                }
            },
            dismissButton = {
                TextButton(onClick = onPause) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }

    if (showDialogs && state.showClearConfirmation) {
        HoshiDestructiveDialog(
            title = stringResource(R.string.sasayaki_transcription_clear_confirmation),
            message = stringResource(R.string.sasayaki_transcription_clear_message),
            label = stringResource(R.string.action_clear),
            onDismiss = onDismissClear,
            enabled = !state.controlsLocked,
            onConfirm = onConfirmClear,
        )
    }

    if (showDialogs && state.showDeleteModelConfirmation) {
        HoshiDestructiveDialog(
            title = stringResource(R.string.sasayaki_english_transcription_delete_model_title),
            message = stringResource(R.string.sasayaki_english_transcription_delete_model_message),
            label = stringResource(R.string.action_delete),
            onDismiss = onDismissDeleteModel,
            enabled = !state.controlsLocked,
            onConfirm = onConfirmDeleteModel,
        )
    }
}

@Composable
private fun englishTranscriptionStatusLabel(state: EnglishTranscriptionUiState): String = when (state.stage) {
    SasayakiTranscriptionStage.AwaitingDownload -> stringResource(R.string.sasayaki_transcription_awaiting_download)
    SasayakiTranscriptionStage.Downloading ->
        stringResource(R.string.sasayaki_transcription_downloading, (state.download * 100).toInt().coerceIn(0, 100))
    SasayakiTranscriptionStage.Transcribing -> stringResource(R.string.sasayaki_transcription_progress)
    SasayakiTranscriptionStage.Aligning -> stringResource(R.string.sasayaki_transcription_aligning)
    SasayakiTranscriptionStage.Pausing -> stringResource(R.string.sasayaki_transcription_pausing)
    SasayakiTranscriptionStage.Preparing -> stringResource(R.string.sasayaki_transcription_preparing)
    SasayakiTranscriptionStage.Idle -> stringResource(
        when {
            state.busyElsewhere -> R.string.sasayaki_transcription_busy
            !state.hasSource -> R.string.sasayaki_transcription_select_audio
            state.hasTranscript && state.transcriptMatchesSource && state.transcriptComplete ->
                R.string.sasayaki_transcription_complete
            state.hasTranscript && state.transcriptMatchesSource && state.through > 0.0 ->
                R.string.sasayaki_transcription_paused
            else -> R.string.sasayaki_english_transcription_description
        },
    )
}
