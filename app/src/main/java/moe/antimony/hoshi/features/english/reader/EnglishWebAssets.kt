package moe.antimony.hoshi.features.english.reader

import android.content.Context
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.dictionary.LookupPopupAssets
import moe.antimony.hoshi.features.reader.ReaderWebAssets
import moe.antimony.hoshi.webview.SelectionLanguageAssets

// The original asset caches are immutable. No global "current language" is stored.
internal fun ReaderWebAssets.forProfile(context: Context, profile: ContentLanguageProfile): ReaderWebAssets =
    if (profile.dictionaryLanguageId == ContentLanguageProfile.EnglishLanguageId) {
        val scripts = EnglishScripts.load(context)
        copy(languageAssets = scripts.languages, selectionJs = scripts.selection)
    } else this

internal fun LookupPopupAssets.forProfile(context: Context, profile: ContentLanguageProfile): LookupPopupAssets =
    if (profile.dictionaryLanguageId == ContentLanguageProfile.EnglishLanguageId) {
        val scripts = EnglishScripts.load(context)
        copy(languageAssets = scripts.languages, selectionJs = scripts.selection,
            popupJs = scripts.popup, popupCss = scripts.css)
    } else this

private class EnglishScripts(context: Context) {
    private val assets = context.applicationContext.assets
    private fun read(path: String) = assets.open(path).bufferedReader().use { it.readText() }
    val selection by lazy { read("english/shared/selection.js") }
    val popup by lazy { read("english/popup/popup.js") }
    val css by lazy { read("english/popup/popup.css") }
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
