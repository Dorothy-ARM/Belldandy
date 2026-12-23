package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.util.Log
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sasayaki.SasayakiFailureKind
import moe.antimony.hoshi.features.sasayaki.SasayakiOperationFailure
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiDownloadFailure
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

internal enum class EnglishTranscriptionFailureKind {
    AudioSource,
    ModelResources,
    UnsupportedAbi,
    Recognition,
    BookMatch,
    Storage,
    Unknown,
}

internal class EnglishTranscriptionException(
    val kind: EnglishTranscriptionFailureKind,
    cause: Throwable,
) : Exception(cause.localizedMessage, cause)

internal fun Throwable.asEnglishTranscriptionFailure(
    kind: EnglishTranscriptionFailureKind,
): EnglishTranscriptionException {
    if (this is CancellationException) throw this
    return this as? EnglishTranscriptionException ?: EnglishTranscriptionException(kind, this)
}

internal fun englishFailureText(kind: EnglishTranscriptionFailureKind): UiText.Resource = UiText.Resource(
    when (kind) {
        EnglishTranscriptionFailureKind.AudioSource -> R.string.sasayaki_transcription_error_audio
        EnglishTranscriptionFailureKind.ModelResources -> R.string.sasayaki_transcription_error_resources
        EnglishTranscriptionFailureKind.UnsupportedAbi -> R.string.sasayaki_english_transcription_unsupported_abi
        EnglishTranscriptionFailureKind.Recognition -> R.string.sasayaki_english_transcription_error_recognition
        EnglishTranscriptionFailureKind.BookMatch -> R.string.sasayaki_transcription_error_match
        EnglishTranscriptionFailureKind.Storage -> R.string.sasayaki_transcription_error_storage
        EnglishTranscriptionFailureKind.Unknown -> R.string.sasayaki_transcription_error_unknown
    },
)

internal fun Throwable.toEnglishFailureText(fallback: EnglishTranscriptionFailureKind): UiText {
    val kind = when (this) {
        is EnglishTranscriptionException -> this.kind
        is SasayakiOperationFailure -> mapSasayakiKind(this.kind)
        else -> fallback
    }
    val original = when (this) {
        is EnglishTranscriptionException -> this.cause ?: this
        is SasayakiOperationFailure -> this.cause ?: this
        else -> this
    }
    val operation = if (original is SasayakiDownloadFailure) {
        UiText.Joined(
            listOf(
                englishFailureText(kind),
                UiText.Resource(
                    R.string.sasayaki_transcription_download_details,
                    original.file.name,
                    original.file.url,
                    original.receivedBytes,
                    original.file.bytes,
                    original.attempts,
                ),
            ),
        )
    } else {
        englishFailureText(kind)
    }
    return operation.withErrorDetails(original)
}

internal fun reportEnglishTranscriptionFailure(
    stage: String,
    error: Throwable,
    fallback: EnglishTranscriptionFailureKind,
): UiText {
    val kind = (error as? EnglishTranscriptionException)?.kind ?: fallback
    val download = ((error as? EnglishTranscriptionException)?.cause ?: error) as? SasayakiDownloadFailure
    val context = download?.let {
        " file=${it.file.name} url=${it.file.url} receivedBytes=${it.receivedBytes}/${it.file.bytes} attempts=${it.attempts}"
    }.orEmpty()
    runCatching { Log.e(LOG_TAG, "stage=$stage category=${kind.name}$context", error) }
    return error.toEnglishFailureText(fallback)
}

private fun mapSasayakiKind(kind: SasayakiFailureKind): EnglishTranscriptionFailureKind = when (kind) {
    SasayakiFailureKind.AudioSource -> EnglishTranscriptionFailureKind.AudioSource
    SasayakiFailureKind.ModelResources -> EnglishTranscriptionFailureKind.ModelResources
    SasayakiFailureKind.NakuruUnavailable -> EnglishTranscriptionFailureKind.UnsupportedAbi
    SasayakiFailureKind.Recognition -> EnglishTranscriptionFailureKind.Recognition
    SasayakiFailureKind.BookMatch -> EnglishTranscriptionFailureKind.BookMatch
    SasayakiFailureKind.Storage -> EnglishTranscriptionFailureKind.Storage
    SasayakiFailureKind.Unknown -> EnglishTranscriptionFailureKind.Unknown
}

private const val LOG_TAG = "BelldandyEnglishAsr"
