package moe.antimony.hoshi.features.english.reader

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.features.reader.ReaderFontManager
import moe.antimony.hoshi.features.reader.ReaderRecommendedFontCatalog
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.ReaderViewMode
import moe.antimony.hoshi.ui.HoshiAlertDialog

internal const val ENGLISH_TYPOGRAPHY_VERSION = 2

/**
 * Renderer-agnostic typography policy for English reading profiles.
 *
 * Currently translated to profile-scoped CSS in [EnglishWebAssets], and designed so a future
 * native reader renderer can consume the exact same semantic flags without WebView coupling.
 */
internal data class EnglishTypographyPolicy(
    val enabled: Boolean = false,
    val automaticHyphenation: Boolean = false,
    val emergencyWordWrapping: Boolean = false,
    val paragraphTextWrapPretty: Boolean = false,
    val version: Int = ENGLISH_TYPOGRAPHY_VERSION,
) {
    val cacheTag: String?
        get() = if (!enabled) {
            null
        } else {
            val mode = if (automaticHyphenation) "justify" else "ragged"
            "english-typography-v$version-$mode"
        }

    companion object {
        val Disabled = EnglishTypographyPolicy()

        fun resolve(
            book: EpubBook,
            settings: ReaderSettings,
            profile: ContentLanguageProfile,
        ): EnglishTypographyPolicy {
            if (profile.dictionaryLanguageId != ContentLanguageProfile.EnglishLanguageId) return Disabled
            val paragraphModeActive = settings.viewMode == ReaderViewMode.Paginated && settings.paragraphMode
            if (settings.verticalWriting || paragraphModeActive) return Disabled
            if (!isEnglishCompatibleBookLanguage(book.language)) return Disabled
            return EnglishTypographyPolicy(
                enabled = true,
                automaticHyphenation = settings.justifyText,
                emergencyWordWrapping = true,
                paragraphTextWrapPretty = !settings.justifyText,
                version = ENGLISH_TYPOGRAPHY_VERSION,
            )
        }

        internal fun isEnglishCompatibleBookLanguage(bookLanguage: String?): Boolean {
            val trimmed = bookLanguage?.trim()?.takeIf { it.isNotEmpty() } ?: return true
            val primary = trimmed
                .substringBefore(',')
                .substringBefore(';')
                .trim()
                .substringBefore('-')
                .substringBefore('_')
                .lowercase(Locale.ROOT)
            return primary.isEmpty() ||
                primary == "en" ||
                primary == "eng" ||
                primary == "und" ||
                primary == "mul" ||
                primary == "zxx"
        }
    }
}

internal object EnglishTypographyPresets {
    private val japaneseRecommendedFontNames: Set<String> by lazy {
        ReaderRecommendedFontCatalog.families.map { it.displayName.lowercase(Locale.ROOT) }.toSet()
    }

    private val japaneseRecommendedFamilyIds: Set<String> by lazy {
        ReaderRecommendedFontCatalog.families.map { it.id.lowercase(Locale.ROOT) }.toSet()
    }

    fun isJapaneseRecommendedFont(selectedFont: String, selectedFontFamilyId: String?): Boolean {
        val familyId = selectedFontFamilyId?.trim()?.lowercase(Locale.ROOT)
        if (familyId != null && familyId in japaneseRecommendedFamilyIds) return true
        val fontName = selectedFont.trim().lowercase(Locale.ROOT)
        return fontName in japaneseRecommendedFontNames
    }

    fun shouldSuggestEnglishLayoutPreset(
        profile: ContentLanguageProfile,
        settings: ReaderSettings,
        bookLanguage: String? = null,
    ): Boolean {
        if (profile.dictionaryLanguageId != ContentLanguageProfile.EnglishLanguageId) return false
        if (!EnglishTypographyPolicy.isEnglishCompatibleBookLanguage(bookLanguage)) return false
        return settings.verticalWriting ||
            isJapaneseRecommendedFont(settings.selectedFont, settings.selectedFontFamilyId) ||
            (settings.fontSize >= 22 && settings.horizontalPadding <= 5)
    }

    fun applyEnglishLayoutPreset(current: ReaderSettings): ReaderSettings {
        val resetFont = isJapaneseRecommendedFont(current.selectedFont, current.selectedFontFamilyId) ||
            current.verticalWriting
        return current.copy(
            verticalWriting = false,
            selectedFont = if (resetFont) ReaderFontManager.defaultMinchoFont else current.selectedFont,
            selectedFontFamilyId = if (resetFont) null else current.selectedFontFamilyId,
            selectedFontVariantId = if (resetFont) null else current.selectedFontVariantId,
            fontSize = current.fontSize.coerceAtMost(20),
            horizontalPadding = if (current.horizontalPadding <= 5) 10 else current.horizontalPadding,
            justifyText = false,
            layoutAdvanced = true,
            lineHeight = 1.6,
            characterSpacing = 0.0,
            paragraphSpacing = if (current.paragraphSpacing > 0.0) current.paragraphSpacing else 0.3,
        )
    }
}

internal class EnglishTypographyPromptStore(private val storageDir: File) {
    private val dismissedFile: File get() = File(storageDir, "typography-prompt-dismissed.txt")

    private fun dismissKey(profileId: String): String = "$profileId:v$ENGLISH_TYPOGRAPHY_VERSION"

    fun isDismissed(profileId: String): Boolean {
        if (!dismissedFile.isFile) return false
        val key = dismissKey(profileId)
        return runCatching {
            dismissedFile.readLines(Charsets.UTF_8).any { it.trim() == key }
        }.getOrDefault(false)
    }

    fun markDismissed(profileId: String) {
        runCatching {
            if (!storageDir.isDirectory) storageDir.mkdirs()
            val existing = if (dismissedFile.isFile) {
                dismissedFile.readLines(Charsets.UTF_8).map(String::trim).filter(String::isNotEmpty).toMutableSet()
            } else {
                linkedSetOf()
            }
            if (existing.add(dismissKey(profileId))) {
                dismissedFile.writeText(existing.joinToString("\n") + "\n", Charsets.UTF_8)
            }
        }
    }

    companion object {
        fun forContext(context: Context): EnglishTypographyPromptStore =
            EnglishTypographyPromptStore(File(context.noBackupFilesDir, "BelldandyEnglishReader"))
    }
}

@Composable
internal fun EnglishTypographyRecommendationHost(
    context: Context,
    profileId: String,
    profile: ContentLanguageProfile,
    bookLanguage: String?,
    settings: ReaderSettings,
    onApplyPreset: ((ReaderSettings) -> ReaderSettings) -> Unit,
) {
    val store = remember(context) { EnglishTypographyPromptStore.forContext(context) }
    val scope = rememberCoroutineScope()
    var showPrompt by remember(profileId) { mutableStateOf(false) }

    val shouldSuggest = EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(profile, settings, bookLanguage)
    LaunchedEffect(profileId, shouldSuggest) {
        if (!shouldSuggest) {
            showPrompt = false
            return@LaunchedEffect
        }
        val dismissed = withContext(Dispatchers.IO) { store.isDismissed(profileId) }
        showPrompt = !dismissed
    }

    if (!showPrompt) return

    HoshiAlertDialog(
        onDismissRequest = {
            showPrompt = false
            scope.launch(Dispatchers.IO) { store.markDismissed(profileId) }
        },
        title = { Text(stringResource(R.string.english_typography_prompt_title)) },
        text = { Text(stringResource(R.string.english_typography_prompt_message)) },
        confirmButton = {
            TextButton(
                onClick = {
                    showPrompt = false
                    scope.launch(Dispatchers.IO) { store.markDismissed(profileId) }
                    onApplyPreset(EnglishTypographyPresets::applyEnglishLayoutPreset)
                },
            ) {
                Text(stringResource(R.string.english_typography_prompt_apply))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    showPrompt = false
                    scope.launch(Dispatchers.IO) { store.markDismissed(profileId) }
                },
            ) {
                Text(stringResource(R.string.english_typography_prompt_keep))
            }
        },
    )
}
