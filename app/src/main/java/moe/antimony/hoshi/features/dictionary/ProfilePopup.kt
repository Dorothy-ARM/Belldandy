package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.LookupResult
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.anki.AnkiUiState
import moe.antimony.hoshi.features.anki.EnglishAnkiPopupSettings
import moe.antimony.hoshi.features.anki.englishPopupSettings
import moe.antimony.hoshi.features.audio.AudioSettings

internal object ProfilePopup {
    fun entryJsonString(result: LookupResult, language: String): String =
        if (language == ContentLanguageProfile.EnglishLanguageId) EnglishPopupHtml.entryJsonString(result)
        else LookupPopupHtml.entryJsonString(result)

    fun renderIframeDocument(
        assets: LookupPopupAssets? = null,
        assetVersion: Int = 0,
        dictionaryStyles: Map<String, String> = emptyMap(),
        settings: DictionarySettings = DictionarySettings(),
        swipeToDismiss: Boolean = false,
        swipeThreshold: Int = 40,
        reducedMotionScrolling: Boolean = false,
        reducedMotionScrollPercent: Int = 100,
        reducedMotionSwipeThreshold: Int = 40,
        darkMode: Boolean = false,
        eInkMode: Boolean = false,
        audioSettings: AudioSettings = AudioSettings(),
        noAudioFoundText: String = "No audio found",
        audioLoadingText: String = "Loading...",
        ankiState: AnkiUiState,
        englishAnkiSettings: EnglishAnkiPopupSettings? = null,
        fontFaceCss: String = "",
        popupScale: Double = 1.0,
        contentLanguageProfile: ContentLanguageProfile = ContentLanguageProfile.Default,
    ): String {
        return if (contentLanguageProfile.dictionaryLanguageId == ContentLanguageProfile.EnglishLanguageId) {
            EnglishPopupHtml.renderIframeDocument(
                assets = assets,
                assetVersion = assetVersion,
                dictionaryStyles = dictionaryStyles,
                settings = settings,
                swipeToDismiss = swipeToDismiss,
                swipeThreshold = swipeThreshold,
                reducedMotionScrolling = reducedMotionScrolling,
                reducedMotionScrollPercent = reducedMotionScrollPercent,
                reducedMotionSwipeThreshold = reducedMotionSwipeThreshold,
                darkMode = darkMode,
                eInkMode = eInkMode,
                audioSettings = audioSettings,
                noAudioFoundText = noAudioFoundText,
                audioLoadingText = audioLoadingText,
                ankiSettings = englishAnkiSettings ?: ankiState.englishPopupSettings,
                fontFaceCss = fontFaceCss,
                popupScale = popupScale,
                contentLanguageProfile = contentLanguageProfile,
            )
        } else {
            LookupPopupHtml.renderIframeDocument(
                assets = assets,
                assetVersion = assetVersion,
                dictionaryStyles = dictionaryStyles,
                settings = settings,
                swipeToDismiss = swipeToDismiss,
                swipeThreshold = swipeThreshold,
                reducedMotionScrolling = reducedMotionScrolling,
                reducedMotionScrollPercent = reducedMotionScrollPercent,
                reducedMotionSwipeThreshold = reducedMotionSwipeThreshold,
                darkMode = darkMode,
                eInkMode = eInkMode,
                audioSettings = audioSettings,
                noAudioFoundText = noAudioFoundText,
                audioLoadingText = audioLoadingText,
                ankiSettings = ankiState.popupSettings,
                fontFaceCss = fontFaceCss,
                popupScale = popupScale,
                contentLanguageProfile = contentLanguageProfile,
            )
        }
    }
}
