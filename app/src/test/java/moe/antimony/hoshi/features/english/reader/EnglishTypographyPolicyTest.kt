package moe.antimony.hoshi.features.english.reader

import java.nio.file.Files
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.features.reader.ReaderFontManager
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.ReaderViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishTypographyPolicyTest {
    @Test
    fun enablesOnlyForHorizontalNonParagraphEnglishBooksWithDistinctCacheTags() {
        val enBook = EpubBook(title = "Wizard of Oz", language = "en-US", chapters = emptyList())
        val untaggedBook = EpubBook(title = "Untagged", language = null, chapters = emptyList())
        val jaBook = EpubBook(title = "狼と香辛料", language = "ja", chapters = emptyList())
        val horizontalJustified = ReaderSettings(verticalWriting = false, paragraphMode = false, justifyText = true)
        val horizontalRagged = ReaderSettings(verticalWriting = false, paragraphMode = false, justifyText = false)

        // Non-English profiles always remain disabled with null cacheTag.
        assertFalse(EnglishTypographyPolicy.resolve(enBook, horizontalJustified, ContentLanguageProfile.Japanese).enabled)
        assertNull(EnglishTypographyPolicy.resolve(enBook, horizontalJustified, ContentLanguageProfile.Japanese).cacheTag)
        assertFalse(EnglishTypographyPolicy.resolve(enBook, horizontalJustified, ContentLanguageProfile.Chinese).enabled)
        assertFalse(EnglishTypographyPolicy.resolve(enBook, horizontalJustified, ContentLanguageProfile.Korean).enabled)

        // English horizontal justified enables hyphenation.
        val justifiedPolicy = EnglishTypographyPolicy.resolve(enBook, horizontalJustified, ContentLanguageProfile.English)
        assertTrue(justifiedPolicy.enabled)
        assertTrue(justifiedPolicy.automaticHyphenation)
        assertFalse(justifiedPolicy.paragraphTextWrapPretty)
        assertNotNull(justifiedPolicy.cacheTag)

        // English horizontal ragged-right enables pretty wrap without hyphens and uses a distinct cacheTag.
        val raggedPolicy = EnglishTypographyPolicy.resolve(untaggedBook, horizontalRagged, ContentLanguageProfile.English)
        assertTrue(raggedPolicy.enabled)
        assertFalse(raggedPolicy.automaticHyphenation)
        assertTrue(raggedPolicy.paragraphTextWrapPretty)
        assertNotNull(raggedPolicy.cacheTag)
        assertNotEquals(justifiedPolicy.cacheTag, raggedPolicy.cacheTag)

        // Vertical writing, paginated paragraph mode, and explicitly non-English books stay disabled.
        assertFalse(
            EnglishTypographyPolicy.resolve(
                enBook,
                horizontalJustified.copy(verticalWriting = true),
                ContentLanguageProfile.English,
            ).enabled,
        )
        assertFalse(
            EnglishTypographyPolicy.resolve(
                enBook,
                horizontalJustified.copy(viewMode = ReaderViewMode.Paginated, paragraphMode = true),
                ContentLanguageProfile.English,
            ).enabled,
        )
        // Continuous mode keeps English typography enabled even if stale paragraphMode flag is true.
        assertTrue(
            EnglishTypographyPolicy.resolve(
                enBook,
                horizontalJustified.copy(viewMode = ReaderViewMode.Continuous, paragraphMode = true),
                ContentLanguageProfile.English,
            ).enabled,
        )
        assertFalse(
            EnglishTypographyPolicy.resolve(jaBook, horizontalJustified, ContentLanguageProfile.English).enabled,
        )
    }

    @Test
    fun detectsInheritedJapaneseFontsAndAppliesCleanEnglishPreset() {
        val inheritedSettings = ReaderSettings(
            verticalWriting = false,
            selectedFont = "Klee One",
            selectedFontFamilyId = "recommended:kleeone",
            selectedFontVariantId = "wght-400-normal",
            fontSize = 25,
            justifyText = true,
            lineHeight = 1.65,
            paragraphSpacing = 0.0,
            horizontalPadding = 7,
        )
        assertTrue(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.English, inheritedSettings, "en-US"))
        assertTrue(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.English, inheritedSettings, null))
        assertFalse(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.English, inheritedSettings, "ja"))
        assertFalse(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.Japanese, inheritedSettings, "en"))

        val applied = EnglishTypographyPresets.applyEnglishLayoutPreset(inheritedSettings)
        assertFalse(applied.verticalWriting)
        assertEquals(ReaderFontManager.defaultMinchoFont, applied.selectedFont)
        assertNull(applied.selectedFontFamilyId)
        assertNull(applied.selectedFontVariantId)
        assertEquals(20, applied.fontSize)
        assertFalse(applied.justifyText)
        assertTrue(applied.layoutAdvanced)
        assertEquals(1.6, applied.lineHeight, 1e-6)
        assertEquals(0.3, applied.paragraphSpacing, 1e-6)
        assertEquals(7, applied.horizontalPadding) // Preserves user margin

        // Default tight Japanese margins (5) + large default font (22) get upgraded to comfortable English margins (10) & size (20).
        val legacyDefault = ReaderSettings(
            verticalWriting = false,
            selectedFont = ReaderFontManager.defaultMinchoFont,
            fontSize = 22,
            horizontalPadding = 5,
        )
        assertTrue(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.English, legacyDefault, "en"))
        val upgraded = EnglishTypographyPresets.applyEnglishLayoutPreset(legacyDefault)
        assertEquals(20, upgraded.fontSize)
        assertEquals(10, upgraded.horizontalPadding)
        assertFalse(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.English, upgraded, "en"))

        // Once switched to System Serif or a custom imported English font with comfortable size/margin, never suggests again.
        assertFalse(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.English, applied))
        val customEnglishFont = applied.copy(selectedFont = "Literata", selectedFontFamilyId = "custom:literata")
        assertFalse(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(ContentLanguageProfile.English, customEnglishFont))
        // Applying preset on a custom English font preserves the custom font choice while fixing size/margins.
        val customLarge = customEnglishFont.copy(fontSize = 24, horizontalPadding = 5)
        val customApplied = EnglishTypographyPresets.applyEnglishLayoutPreset(customLarge)
        assertEquals("Literata", customApplied.selectedFont)
        assertEquals("custom:literata", customApplied.selectedFontFamilyId)
        assertEquals(20, customApplied.fontSize)
        assertEquals(10, customApplied.horizontalPadding)
    }

    @Test
    fun promptStoreTracksDismissalPerProfile() {
        val dir = Files.createTempDirectory("en-typo-prompt-test").toFile()
        try {
            val store = EnglishTypographyPromptStore(dir)
            assertFalse(store.isDismissed("profile-en-1"))
            store.markDismissed("profile-en-1")
            assertTrue(store.isDismissed("profile-en-1"))
            assertFalse(store.isDismissed("profile-en-2"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
