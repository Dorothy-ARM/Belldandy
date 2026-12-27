package moe.antimony.hoshi.features.reader

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import androidx.lifecycle.viewModelScope
import moe.antimony.hoshi.features.english.reader.EnglishTypographyPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishRecommendedFontCatalogTest {
    @Test
    fun englishCatalogExposesCuratedSerifAndSansFamiliesWithValidIntegrityAndUnfrozenVariation() {
        val families = EnglishRecommendedFontCatalog.families
        assertEquals(
            listOf(
                "Literata",
                "Source Serif 4",
                "Newsreader",
                "EB Garamond",
                "Inter",
                "Atkinson Hyperlegible Next",
            ),
            families.map(ReaderFontFamily::displayName),
        )
        val fileNames = mutableSetOf<String>()
        val upstreamFileNames = ReaderRecommendedFontCatalog.families
            .flatMap(ReaderFontFamily::variants)
            .mapNotNull { it.remoteFile?.fileName }
            .toSet()

        for (family in families) {
            assertTrue(family.id.startsWith("recommended:en-"))
            assertTrue(family.cssFamily.startsWith("hoshi-font-recommended-en-"))
            assertEquals(ReaderFontSource.RECOMMENDED, family.source)
            assertTrue(family.category in setOf(ReaderFontCategory.SERIF, ReaderFontCategory.SANS_SERIF))
            assertTrue(family.variants.isNotEmpty())
            val sharedRemote = requireNotNull(family.variants.first().remoteFile)
            assertTrue("Unique fileName required: ${sharedRemote.fileName}", fileNames.add(sharedRemote.fileName))
            assertFalse("Must not collide with upstream fileName: ${sharedRemote.fileName}", sharedRemote.fileName in upstreamFileNames)
            assertTrue(sharedRemote.expectedSize > 0)
            assertTrue(sharedRemote.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(sharedRemote.url.contains(ReaderRemoteFontFile.GOOGLE_FONTS_COMMIT))
            assertNotNull("Variable weight range required for ${family.displayName}", sharedRemote.variableWeightRange)

            for (variant in family.variants) {
                assertSame(sharedRemote, variant.remoteFile)
                // Keep variationSettings empty so CSS font-weight & bold/opsz inheritance stay intact.
                assertTrue(
                    "variationSettings should stay empty for ${family.displayName}/${variant.displayName}",
                    variant.variationSettings.isEmpty(),
                )
            }
        }
    }

    @Test
    fun englishFontsStayStrictlyIsolatedFromJapanesePickerAndDictionaryFontNames() {
        val root = createTempDirectory().toFile()
        val manager = ReaderFontManager(root)

        val japanesePicker = manager.pickerFamilies(isEnglish = false)
        assertEquals(manager.fontFamilies(), japanesePicker)
        assertTrue(japanesePicker.none { it.id.startsWith("recommended:en-") })

        val englishPicker = manager.pickerFamilies(isEnglish = true)
        val englishRecommended = englishPicker.filter { it.source == ReaderFontSource.RECOMMENDED }
        assertEquals(
            EnglishRecommendedFontCatalog.families.map(ReaderFontFamily::id),
            englishRecommended.map(ReaderFontFamily::id),
        )
        assertTrue(englishPicker.any { it.id == ReaderFontManager.publisherFamilyId })
        assertTrue(englishPicker.any { it.id == ReaderFontManager.systemMinchoFamilyId })

        // findFamily resolves both Japanese and English recommended families.
        val literata = manager.findFamily("recommended:en-literata")
        assertNotNull(literata)
        assertEquals("Literata", literata?.displayName)
        assertNotNull(manager.findFamily("recommended:notoserifjp"))

        // Non-English dictionary CSS font list never exposes English recommended fonts.
        assertFalse("Literata" in manager.allFontNames())
        assertFalse("Inter" in manager.allFontNames())

        // Cloned non-English profile inheriting recommended:en-literata falls back cleanly to System Mincho.
        val jpResolved = manager.resolveFont(
            selectedFont = "Literata",
            familyId = "recommended:en-literata",
            variantId = "wght-400-normal",
            allowEnglishRecommended = false,
        )
        assertEquals(ReaderFontManager.systemMinchoFamilyId, jpResolved.first.id)
        val jpSpec = manager.resolveRenderSpec(
            selectedFont = "Literata",
            familyId = "recommended:en-literata",
            variantId = "wght-400-normal",
            allowEnglishRecommended = false,
        )
        assertEquals(ReaderFontManager.systemMinchoFamilyId, jpSpec.familyId)

        // English profile resolves the same recommended:en-literata family cleanly.
        val enResolved = manager.resolveFont(
            selectedFont = "Literata",
            familyId = "recommended:en-literata",
            variantId = "wght-400-normal",
            allowEnglishRecommended = true,
        )
        assertEquals("recommended:en-literata", enResolved.first.id)
    }

    @Test
    fun installedVerificationRejectsCorruptFilesAndNeverLeaksIntoUpstreamFontFamilies() {
        val root = createTempDirectory().toFile()
        val systemDir = File(root, "Fonts/System").apply { mkdirs() }
        // Place a corrupt file with the exact English recommended filename; integrity check must reject it.
        val literataRemote = requireNotNull(EnglishRecommendedFontCatalog.families.first().variants.first().remoteFile)
        File(systemDir, literataRemote.fileName).writeBytes(ByteArray(128) { 0x42 })

        val manager = ReaderFontManager(root)
        manager.refresh()
        val literata = requireNotNull(manager.findFamily("recommended:en-literata"))
        assertTrue(literata.variants.none(ReaderFontVariant::isInstalled))
        // Upstream fontFamilies(), allFontNames(), cssFontName(), and popupFontFaceCss() remain strictly isolated.
        assertTrue(manager.fontFamilies().none { it.id.startsWith("recommended:en-") })
        assertFalse("Literata" in manager.allFontNames())
        assertEquals("Literata", manager.cssFontName("Literata"))
        assertFalse(manager.popupFontFaceCss().contains("hoshi-font-recommended-en-"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun viewModelProfileBindingIsolatesPendingSelectionAndDownloadAcrossProfileSwitches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val root = createTempDirectory().toFile()
        val manager = ReaderFontManager(root)
        val downloadStarted = CompletableDeferred<Unit>()
        val releaseDownload = CompletableDeferred<Unit>()
        val viewModel = ReaderAppearanceViewModel(
            fontManager = manager,
            downloaderFactory = ReaderFontDownloaderFactory(
                remoteDataSource = object : ReaderFontRemoteDataSource {
                    override suspend fun open(remoteFile: ReaderRemoteFontFile): ReaderFontRemoteResponse {
                        downloadStarted.complete(Unit)
                        releaseDownload.await()
                        error("Should have been cancelled on profile switch.")
                    }
                },
                ioDispatcher = dispatcher,
            ),
            ioDispatcher = dispatcher,
        )
        try {
            viewModel.bindProfile("profile-en")
            val literata = requireNotNull(manager.findFamily("recommended:en-literata"))
            val regular = literata.variants.first { it.weight == 400 }

            viewModel.selectVariant(literata.id, regular.id, ReaderFontDownloadOrigin.FAMILY, profileId = "profile-en")
            downloadStarted.await()
            runCurrent()
            assertNotNull(viewModel.uiState.value.download)

            // Same-profile rebind (e.g. rotation / Loading rebuild) preserves active download.
            viewModel.bindProfile("profile-en")
            runCurrent()
            assertNotNull(viewModel.uiState.value.download)

            // Switching to a different profile cancels active download and clears stale state.
            viewModel.bindProfile("profile-ja")
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.download)
            assertNull(viewModel.uiState.value.error)
            assertNull(viewModel.uiState.value.selectionToApply)

            // Immediate selection on profile-en must never match profile-ja even if not yet acknowledged.
            val system = manager.fontFamilies().first { it.source == ReaderFontSource.SYSTEM }
            val sysVariant = system.variants.first()
            viewModel.bindProfile("profile-en")
            viewModel.selectVariant(system.id, sysVariant.id, ReaderFontDownloadOrigin.FAMILY, profileId = "profile-en")
            runCurrent()
            assertTrue(viewModel.matchesSelectionProfile("profile-en"))
            assertFalse(viewModel.matchesSelectionProfile("profile-ja"))

            viewModel.bindProfile("profile-ja")
            runCurrent()
            assertNull(viewModel.uiState.value.selectionToApply)
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun userImportedFontWithSameDisplayNameWinsOverEnglishRecommendedFont() {
        val root = createTempDirectory().toFile()
        val manager = ReaderFontManager(root)
        val userInter = File(root, "Inter.woff2").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        manager.importFont(userInter)

        // Legacy displayName resolution without familyId must keep user-imported Inter ahead of recommended:en-inter.
        val resolvedByName = manager.resolveFont(selectedFont = "Inter", familyId = null, variantId = null)
        assertEquals(ReaderFontSource.USER, resolvedByName.first.source)
        assertTrue(manager.cssFontName("Inter").startsWith("hoshi-font-user-"))

        // Explicit English recommended familyId resolves cleanly on English profiles.
        val resolvedById = manager.resolveFont(
            selectedFont = "Inter",
            familyId = "recommended:en-inter",
            variantId = "wght-500-normal",
            allowEnglishRecommended = true,
        )
        assertEquals("recommended:en-inter", resolvedById.first.id)
        assertEquals(500, resolvedById.second.weight)
        assertNotEquals(resolvedByName.first.id, resolvedById.first.id)
    }

    @Test
    fun englishRecommendedFontDoesNotTriggerJapaneseTypographyPresetSuggestion() {
        val englishProfile = moe.antimony.hoshi.content.ContentLanguageProfile.English
        val settings = ReaderSettings(
            verticalWriting = false,
            selectedFont = "Literata",
            selectedFontFamilyId = "recommended:en-literata",
            selectedFontVariantId = "wght-400-normal",
            fontSize = 18,
            horizontalPadding = 10,
        )
        assertFalse(EnglishTypographyPresets.isJapaneseRecommendedFont(settings.selectedFont, settings.selectedFontFamilyId))
        assertFalse(EnglishTypographyPresets.shouldSuggestEnglishLayoutPreset(englishProfile, settings, "en"))
        val afterPreset = EnglishTypographyPresets.applyEnglishLayoutPreset(settings)
        assertEquals("recommended:en-literata", afterPreset.selectedFontFamilyId)
        assertEquals("Literata", afterPreset.selectedFont)

        // Switching from an uninstalled Japanese recommended font still resets to safe system serif, never an uninstalled English font.
        val jpSettings = ReaderSettings(
            verticalWriting = false,
            selectedFont = "Noto Serif JP",
            selectedFontFamilyId = "recommended:notoserifjp",
        )
        val reset = EnglishTypographyPresets.applyEnglishLayoutPreset(jpSettings)
        assertEquals(ReaderFontManager.defaultMinchoFont, reset.selectedFont)
        assertNull(reset.selectedFontFamilyId)
    }
}
