package moe.antimony.hoshi.features.english.reader

import android.content.Context
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.dictionary.LookupPopupAssets
import moe.antimony.hoshi.features.reader.ReaderWebAssets
import moe.antimony.hoshi.webview.SelectionLanguageAssets

// The original asset caches are immutable. No global "current language" is stored.
internal fun ReaderWebAssets.forProfile(
    context: Context,
    profile: ContentLanguageProfile,
    typographyPolicy: EnglishTypographyPolicy = EnglishTypographyPolicy.Disabled,
): ReaderWebAssets =
    if (profile.dictionaryLanguageId == ContentLanguageProfile.EnglishLanguageId) {
        val scripts = EnglishScripts.load(context)
        val extraCss = when {
            !typographyPolicy.enabled -> null
            typographyPolicy.automaticHyphenation -> scripts.typographyJustifyCss
            typographyPolicy.paragraphTextWrapPretty -> scripts.typographyRaggedCss
            else -> null
        }
        copy(
            languageAssets = scripts.languages,
            selectionJs = scripts.selection,
            readerCss = if (extraCss != null) "$readerCss\n$extraCss" else readerCss,
        )
    } else this

internal fun englishTypographyScript(
    context: Context,
    profile: ContentLanguageProfile,
    typographyPolicy: EnglishTypographyPolicy,
): String =
    if (profile.dictionaryLanguageId == ContentLanguageProfile.EnglishLanguageId && typographyPolicy.enabled) {
        EnglishScripts.load(context).typographyJs
    } else {
        ""
    }

internal fun LookupPopupAssets.forProfile(context: Context, profile: ContentLanguageProfile): LookupPopupAssets =
    if (profile.dictionaryLanguageId == ContentLanguageProfile.EnglishLanguageId) {
        val scripts = EnglishScripts.load(context)
        copy(
            languageAssets = scripts.languages,
            selectionJs = scripts.selection,
            popupJs = scripts.popup,
            popupCss = scripts.css,
        )
    } else this

private class EnglishScripts(context: Context) {
    private val assets = context.applicationContext.assets
    private fun read(path: String) = assets.open(path).bufferedReader().use { it.readText() }
    val selection by lazy { read("english/shared/selection.js") }
    val popup by lazy { read("english/popup/popup.js") }
    val css by lazy { read("english/popup/popup.css") }
    val typographyJustifyCss by lazy { read("english/reader/typography-justify.css") }
    val typographyRaggedCss by lazy { read("english/reader/typography-ragged.css") }
    val typographyJs by lazy { read("english/reader/typography.js") }
    val languages = SelectionLanguageAssets { name ->
        read(if (name == "selection-en.js") "english/shared/$name" else "hoshi-web/shared/$name")
    }

    companion object {
        @Volatile private var instance: EnglishScripts? = null

        fun load(context: Context): EnglishScripts = instance ?: synchronized(this) {
            instance ?: EnglishScripts(context).also { instance = it }
        }
    }
}
