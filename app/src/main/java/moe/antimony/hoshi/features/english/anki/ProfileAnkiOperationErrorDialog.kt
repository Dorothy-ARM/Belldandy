package moe.antimony.hoshi.features.anki

import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.ErrorDetailsText
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.withErrorDetails

@Composable
internal fun ProfileAnkiOperationErrorDialog(
    error: Throwable?,
    @StringRes messageRes: Int = R.string.anki_operation_failed,
    english: Boolean = false,
    onDismiss: () -> Unit,
) {
    if (error == null) return
    if (!english) {
        AnkiOperationErrorDialog(error, messageRes, onDismiss)
        return
    }
    val reduced = error as? AnkiReducedNote
    val message = when {
        reduced != null -> if (reduced.focusedOnly) R.string.anki_note_focus_only else R.string.anki_note_without_glossary
        error is AnkiNoteTooLargeException || error is android.os.TransactionTooLargeException -> R.string.anki_note_too_large
        else -> messageRes
    }
    HoshiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (reduced == null) R.string.dialog_error_title else R.string.settings_anki)) },
        text = {
            when {
                reduced != null -> {
                    val failure = reduced.cause
                    val warning = stringResource(message)
                    if (failure == null) Text(warning)
                    else ErrorDetailsText(warning + "\n" + UiText.Resource(messageRes).withErrorDetails(failure).asString())
                }
                error is AnkiNoteTooLargeException -> Text(stringResource(message))
                else -> ErrorDetailsText(UiText.Resource(message).withErrorDetails(error).asString())
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_ok)) } },
    )
}
