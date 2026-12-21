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
    val tooLarge = error.isTooLargeFailure()
    if (!english || messageRes == R.string.anki_sync_failed || !tooLarge) {
        AnkiOperationErrorDialog(error, messageRes, onDismiss)
        return
    }
    HoshiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_error_title)) },
        text = {
            if (error is AnkiNoteTooLargeException) {
                Text(stringResource(R.string.anki_note_too_large))
            } else {
                ErrorDetailsText(UiText.Resource(R.string.anki_note_too_large).withErrorDetails(error).asString())
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_ok)) } },
    )
}

internal fun Throwable.isTooLargeFailure(): Boolean {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        if (current is AnkiNoteTooLargeException || current is android.os.TransactionTooLargeException) {
            return true
        }
        current = current.cause
    }
    return false
}
