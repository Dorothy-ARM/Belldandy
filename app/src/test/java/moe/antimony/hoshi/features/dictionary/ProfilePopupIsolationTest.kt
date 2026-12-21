package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupOptions
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.anki.AnkiUiState
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.profiles.HoshiProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePopupIsolationTest {
    @Test
    fun alternatingLanguagesKeepTheOriginalPopupAndSerializedEntries() {
        val entries = arrayOf(
            GlossaryEntry("A", "move quickly", "", ""),
            GlossaryEntry("A", "manage", "", ""),
        )
        val result = LookupResult("run", TermResult("run", "", "", entries, emptyArray(), emptyArray()), emptyArray())
        val originalEntry = LookupPopupHtml.entryJsonString(result)
        val profiles = listOf(ContentLanguageProfile.English, ContentLanguageProfile.Japanese,
            ContentLanguageProfile.English, ContentLanguageProfile.Chinese, ContentLanguageProfile.Korean)
        repeat(500) { pass ->
            val profile = profiles[pass % profiles.size]
            val language = profile.dictionaryLanguageId
            val state = AnkiUiState(profileId = "fixture-$pass", dictionaryLanguageId = language)
            val dark = (pass / 2) % 2 == 0
            val html = ProfilePopup.renderIframeDocument(
                ankiState = state, contentLanguageProfile = profile, darkMode = dark, assetVersion = pass,
            )
            val entry = ProfilePopup.entryJsonString(result, language)
            if (profile == ContentLanguageProfile.English) {
                assertTrue(html.contains("/popup/english/selection.js"))
                assertTrue(html.contains("window.usesSelectedSense"))
                assertTrue(entry.contains("glossaryIndex"))
            } else {
                val expected = LookupPopupHtml.renderIframeDocument(
                    ankiSettings = state.popupSettings, contentLanguageProfile = profile, darkMode = dark, assetVersion = pass,
                )
                assertEquals(expected, html)
                assertEquals(originalEntry, entry)
                assertFalse(html.contains("/popup/english/"))
                assertFalse(html.contains("window.usesSelectedSense"))
            }
        }
    }

    @Test
    fun externalLookupProfileOverridesEffectiveProfileSerializationLanguage() {
        val entries = arrayOf(
            GlossaryEntry("A", "move quickly", "", ""),
            GlossaryEntry("A", "manage", "", ""),
        )
        val result = LookupResult("run", TermResult("run", "", "", entries, emptyArray(), emptyArray()), emptyArray())
        val originalEntry = LookupPopupHtml.entryJsonString(result)
        val englishProfile = HoshiProfile("en-profile", "English", ContentLanguageProfile.EnglishLanguageId)
        val japaneseProfile = HoshiProfile("ja-profile", "Japanese", ContentLanguageProfile.JapaneseLanguageId)
        val repository = object : DictionarySearchRepository {
            override val dictionarySettings: Flow<DictionarySettings> = flowOf(DictionarySettings())
            override val audioSettings: Flow<AudioSettings> = flowOf(AudioSettings())
            override suspend fun ensureLookupQueryReady() = Unit
            override fun lookup(query: String, maxResults: Int, scanLength: Int, options: LookupOptions): List<LookupResult> = listOf(result)
            override fun dictionaryStyles(): Map<String, String> = emptyMap()
            override fun forProfile(profile: HoshiProfile): DictionarySearchRepository =
                object : DictionarySearchRepository by this {}
        }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val history = DictionaryLookupHistoryRepository(HistoryMemoryStore(), scope, Dispatchers.Unconfined)
        val viewModel = DictionarySearchViewModel(repository, history, scope, Dispatchers.Unconfined)

        viewModel.onEffectiveProfileChanged(japaneseProfile.id, japaneseProfile.dictionaryLanguageId)
        viewModel.applyExternalLookup("run", englishProfile)
        val englishRoot = checkNotNull(viewModel.uiState.value.rootContent)
        assertTrue(checkNotNull(englishRoot.entryJson(0)).contains("glossaryIndex"))
        val englishRedirect = checkNotNull(viewModel.prepareRootRedirect("run"))
        assertTrue(checkNotNull(englishRedirect.entryJson(0)).contains("glossaryIndex"))

        viewModel.onEffectiveProfileChanged(englishProfile.id, englishProfile.dictionaryLanguageId)
        viewModel.applyExternalLookup("run", japaneseProfile)
        val japaneseRoot = checkNotNull(viewModel.uiState.value.rootContent)
        assertEquals(originalEntry, japaneseRoot.entryJson(0))
        assertFalse(checkNotNull(japaneseRoot.entryJson(0)).contains("glossaryIndex"))
        val japaneseRedirect = checkNotNull(viewModel.prepareRootRedirect("run"))
        assertEquals(originalEntry, japaneseRedirect.entryJson(0))
    }
}
