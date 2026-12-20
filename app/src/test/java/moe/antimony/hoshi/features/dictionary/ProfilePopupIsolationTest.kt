package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.anki.AnkiUiState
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
}
