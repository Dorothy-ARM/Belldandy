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
        EnglishScripts.load(context).readerAssetsFor(this, typographyPolicy)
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
        EnglishScripts.load(context).popupAssetsFor(this)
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

    private enum class ReaderVariant { Disabled, Ragged, Justify }

    private val cacheLock = Any()
    private var cachedReaderBase: ReaderWebAssets? = null
    private val cachedReaderVariants = arrayOfNulls<ReaderWebAssets>(ReaderVariant.entries.size)
    private var cachedPopupBase: LookupPopupAssets? = null
    private var cachedPopupSnapshot: LookupPopupAssets? = null

    /**
     * Memoizes immutable English [ReaderWebAssets] snapshots per base instance identity so
     * [ReaderWebAssets.paginationSource] stays compiled once per process just like upstream HSA.
     */
    fun readerAssetsFor(base: ReaderWebAssets, typographyPolicy: EnglishTypographyPolicy): ReaderWebAssets {
        val variant = when {
            !typographyPolicy.enabled -> ReaderVariant.Disabled
            typographyPolicy.automaticHyphenation -> ReaderVariant.Justify
            typographyPolicy.paragraphTextWrapPretty -> ReaderVariant.Ragged
            else -> ReaderVariant.Disabled
        }
        synchronized(cacheLock) {
            if (cachedReaderBase !== base) {
                cachedReaderBase = base
                cachedReaderVariants.fill(null)
            }
            cachedReaderVariants[variant.ordinal]?.let { return it }
            val extraCss = when (variant) {
                ReaderVariant.Disabled -> null
                ReaderVariant.Justify -> typographyJustifyCss
                ReaderVariant.Ragged -> typographyRaggedCss
            }
            return base.copy(
                languageAssets = languages,
                selectionJs = selection,
                readerCss = if (extraCss != null) "${base.readerCss}\n$extraCss" else base.readerCss,
            ).also { cachedReaderVariants[variant.ordinal] = it }
        }
    }

    fun popupAssetsFor(base: LookupPopupAssets): LookupPopupAssets = synchronized(cacheLock) {
        if (cachedPopupBase === base) {
            cachedPopupSnapshot?.let { return it }
        }
        cachedPopupBase = base
        base.copy(
            languageAssets = languages,
            selectionJs = selection,
            popupJs = popup,
            popupCss = css,
        ).also { cachedPopupSnapshot = it }
    }

    companion object {
        @Volatile private var instance: EnglishScripts? = null

        fun load(context: Context): EnglishScripts = instance ?: synchronized(this) {
            instance ?: EnglishScripts(context).also { instance = it }
        }
    }
}
