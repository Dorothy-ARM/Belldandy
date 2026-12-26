package moe.antimony.hoshi.features.english.statistics

import java.nio.file.Files
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.features.sync.SyncStorage
import moe.antimony.hoshi.profiles.ProfileRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatisticsLanguageResolverTest {
    @Test
    fun normalizesBcp47Iso639TwoAndFiltersUnspecifiedTags() {
        assertEquals("ja", normalizeStatisticsLanguageTag("ja-JP"))
        assertEquals("ja", normalizeStatisticsLanguageTag("jpn"))
        assertEquals("en", normalizeStatisticsLanguageTag(" EN_gb "))
        assertEquals("en", normalizeStatisticsLanguageTag("eng"))
        assertEquals("zh", normalizeStatisticsLanguageTag("zh-Hans"))
        assertEquals("zh", normalizeStatisticsLanguageTag("zho"))
        assertEquals("zh", normalizeStatisticsLanguageTag("chi"))
        assertEquals("ko", normalizeStatisticsLanguageTag("ko-KR"))
        assertEquals("ko", normalizeStatisticsLanguageTag("kor"))
        assertEquals(StatisticsOtherLanguageId, normalizeStatisticsLanguageTag("fr-FR"))
        assertEquals(StatisticsOtherLanguageId, normalizeStatisticsLanguageTag("de"))
        assertNull(normalizeStatisticsLanguageTag(""))
        assertNull(normalizeStatisticsLanguageTag("und"))
        assertNull(normalizeStatisticsLanguageTag("mul"))
        assertNull(normalizeStatisticsLanguageTag("zxx"))
    }

    @Test
    fun infersJapaneseAndKoreanTitlesConservativelyWithoutMisclassifyingKanjiOrNumeric() {
        assertEquals("ja", inferLanguageFromTitle("狼と香辛料"))
        assertEquals("ja", inferLanguageFromTitle("青春ブタ野郎はバニーガール先輩の夢を見ない"))
        assertEquals("ja", inferLanguageFromTitle("硝子の塔の殺人"))
        assertEquals("ko", inferLanguageFromTitle("마법사의 밤"))

        // Pure Kanji, Chinese middot names, numbers, Latin-only, and UUIDs stay unclassified.
        assertNull(inferLanguageFromTitle("三体"))
        assertNull(inferLanguageFromTitle("無職転生"))
        assertNull(inferLanguageFromTitle("哈利・波特"))
        assertNull(inferLanguageFromTitle("86"))
        assertNull(inferLanguageFromTitle("The Wonderful Wizard of Oz"))
        assertNull(inferLanguageFromTitle("550e8400-e29b-41d4-a716-446655440000"))
        assertNull(inferLanguageFromTitle("abcdef0123456789"))
    }

    @Test
    fun respectsResolutionPrecedenceAndTitleHintOnManualOverrides() {
        val profiles = mapOf("p-en" to ContentLanguageProfile.EnglishLanguageId)

        // Manual override beats explicit profile and metadata when titleHint matches.
        val overridden = resolveStatisticsBookLanguage(
            metadata = BookMetadata(id = "1", title = "86", lastAccess = 0.0, bookLanguage = "en", profileId = "p-en"),
            profileLanguagesById = profiles,
            manualOverride = StatisticsLanguageOverrideEntry(languageId = "ja", titleHint = "86"),
        )
        assertEquals("ja", overridden.languageId)
        assertEquals(StatisticsLanguageSource.UserOverride, overridden.source)

        // Stale override from a reused folder with an unrelated title is ignored.
        val reusedFolder = resolveStatisticsBookLanguage(
            metadata = BookMetadata(id = "2", title = "The Little Prince", lastAccess = 0.0, bookLanguage = "en"),
            profileLanguagesById = profiles,
            manualOverride = StatisticsLanguageOverrideEntry(languageId = "ja", titleHint = "86"),
        )
        assertEquals("en", reusedFolder.languageId)
        assertEquals(StatisticsLanguageSource.BookMetadata, reusedFolder.source)

        // Renamed-then-archived book retains its override because both title and renamedTitle hints are recorded.
        val renamedArchived = resolveStatisticsBookLanguage(
            metadata = BookMetadata(id = "2b", title = "Renamed B", lastAccess = 0.0, bookLanguage = null),
            profileLanguagesById = profiles,
            manualOverride = StatisticsLanguageOverrideEntry(
                languageId = "ja",
                titleHint = "Original A",
                titleHints = listOf("Original A", "Renamed B"),
            ),
        )
        assertEquals("ja", renamedArchived.languageId)
        assertEquals(StatisticsLanguageSource.UserOverride, renamedArchived.source)

        // Blank-title book reusing an old folder must not inherit a titled book's manual override.
        val blankReused = resolveStatisticsBookLanguage(
            metadata = BookMetadata(id = "2c", title = "", lastAccess = 0.0, bookLanguage = null),
            profileLanguagesById = profiles,
            manualOverride = StatisticsLanguageOverrideEntry(languageId = "ja", titleHint = "86", titleHints = listOf("86")),
        )
        assertEquals(StatisticsUnknownLanguageId, blankReused.languageId)
        assertEquals(StatisticsLanguageSource.Unknown, blankReused.source)

        // Explicit metadata beats title script inference (e.g. Chinese edition with kana in subtitle).
        val metaWins = resolveStatisticsBookLanguage(
            metadata = BookMetadata(id = "3", title = "の译本", lastAccess = 0.0, bookLanguage = "zh-CN"),
            profileLanguagesById = emptyMap(),
        )
        assertEquals("zh", metaWins.languageId)
        assertEquals(StatisticsLanguageSource.BookMetadata, metaWins.source)

        // Missing metadata falls back to Kana inference -> Japanese.
        val inferred = resolveStatisticsBookLanguage(
            metadata = BookMetadata(id = "4", title = "狼と香辛料", lastAccess = 0.0, bookLanguage = null),
            profileLanguagesById = emptyMap(),
        )
        assertEquals("ja", inferred.languageId)
        assertEquals(StatisticsLanguageSource.TitleInference, inferred.source)

        // Missing metadata with pure numeric title -> Unclassified (never silently dropped).
        val unknown = resolveStatisticsBookLanguage(
            metadata = BookMetadata(id = "5", title = "86", lastAccess = 0.0, bookLanguage = null),
            profileLanguagesById = emptyMap(),
        )
        assertEquals(StatisticsUnknownLanguageId, unknown.languageId)
        assertEquals(StatisticsLanguageSource.Unknown, unknown.source)
    }

    @Test
    fun repositoryRecoversLegacyKanaBooksExposesUnclassifiedAndAppliesLocalOverrides() = runBlocking {
        val tempDir = Files.createTempDirectory("en-stats-resolver-test").toFile()
        try {
            val books = BookRepository(tempDir)
            val profiles = ProfileRepository(tempDir, ioDispatcher = Dispatchers.IO)
            val syncStorage = SyncStorage(tempDir, books, Dispatchers.IO)
            val overridesStore = StatisticsLanguageOverridesStore(tempDir, Dispatchers.IO)
            val repo = AndroidStatisticsRepository(
                statisticsStore = books.statisticsStore,
                ioDispatcher = Dispatchers.IO,
                syncStorage = syncStorage,
                profileRepository = profiles,
                languageOverridesStore = overridesStore,
            )

            // Reconstruct screenshot scenario:
            // - Tagged Japanese book: 6,302 chars today, 55,799 on Sep 25
            // - Tagged English book: 48 chars today (10 words)
            // - Legacy untagged Kana book (e.g. archived before bookLanguage existed): 6,000 chars on Aug 8
            // - Legacy untagged numeric book ("86"): 1 char on Sep 25
            val jpRoot = books.createBookDirectory("jp-book")
            books.saveMetadata(jpRoot, BookMetadata(id = "jp", title = "日本語の本", folder = "jp-book", lastAccess = 0.0, bookLanguage = "ja"))
            books.statisticsStore.importHistory(
                jpRoot,
                listOf(
                    ReadingStatistics("日本語の本", "2026-12-23", charactersRead = 6_302, readingTime = 1_380.0),
                    ReadingStatistics("日本語の本", "2026-09-25", charactersRead = 55_799, readingTime = 7_200.0),
                ),
            )

            val enRoot = books.createBookDirectory("en-book")
            books.saveMetadata(enRoot, BookMetadata(id = "en", title = "Wizard of Oz", folder = "en-book", lastAccess = 0.0, bookLanguage = "en"))
            books.statisticsStore.importHistory(
                enRoot,
                listOf(ReadingStatistics("Wizard of Oz", "2026-12-23", charactersRead = 48, readingTime = 20.0)),
            )

            val legacyKanaRoot = books.createBookDirectory("legacy-kana")
            books.saveMetadata(legacyKanaRoot, BookMetadata(id = "lk", title = "狼と香辛料", folder = "legacy-kana", lastAccess = 0.0, bookLanguage = null))
            books.statisticsStore.importHistory(
                legacyKanaRoot,
                listOf(ReadingStatistics("狼と香辛料", "2026-08-08", charactersRead = 6_000, readingTime = 1_200.0)),
            )

            val legacyNumRoot = books.createBookDirectory("legacy-86")
            books.saveMetadata(legacyNumRoot, BookMetadata(id = "l86", title = "86", folder = "legacy-86", lastAccess = 0.0, bookLanguage = null))
            books.statisticsStore.importHistory(
                legacyNumRoot,
                listOf(ReadingStatistics("86", "2026-09-25", charactersRead = 1, readingTime = 5.0)),
            )

            val snap1 = repo.loadSnapshot()
            assertEquals(listOf("ja", "en", StatisticsUnknownLanguageId), availableStatisticsLanguages(snap1.days))

            // Today: All = 6,350, Japanese = 6,302, English = 48 (10 words).
            val dec23 = snap1.days.first { it.date == LocalDate.parse("2026-12-23") }
            assertEquals(6_350, dec23.totalCharacters)
            assertEquals(6_302, filterStatisticsDaysByLanguage(listOf(dec23), "ja").single().totalCharacters)
            val enDec23Chars = filterStatisticsDaysByLanguage(listOf(dec23), "en").single().totalCharacters
            assertEquals(48, enDec23Chars)
            assertEquals(10, statisticsDisplayCount(enDec23Chars, usesWords = true))

            // Legacy Kana book automatically restored to Japanese!
            val jaAug8 = filterStatisticsDaysByLanguage(snap1.days, "ja").firstOrNull { it.date == LocalDate.parse("2026-08-08") }
            assertEquals(6_000, jaAug8?.totalCharacters)

            // Sep 25: 55,799 in JP + 1 in Unclassified = 55,800 total (nothing lost!).
            val sep25All = snap1.days.first { it.date == LocalDate.parse("2026-09-25") }
            assertEquals(55_800, sep25All.totalCharacters)
            assertEquals(1, unclassifiedBooksInDays(snap1.days).size)

            // Bulk assign unclassified ("86") to Japanese -> revision advances & Sep 25 JP becomes 55,800!
            val revBefore = repo.changes.current
            repo.setBookLanguageOverridesIfAbsent(
                mapOf("legacy-86" to StatisticsLanguageOverrideEntry(languageId = "ja", titleHint = "86", titleHints = listOf("86"))),
            )
            assertTrue(repo.changes.current != revBefore)

            // Bulk assign-if-absent must not overwrite an existing manual override on the same folder.
            repo.setBookLanguageOverride("legacy-86", "en", listOf("86"))
            repo.setBookLanguageOverridesIfAbsent(
                mapOf("legacy-86" to StatisticsLanguageOverrideEntry(languageId = "ja", titleHint = "86", titleHints = listOf("86"))),
            )
            assertEquals("en", repo.loadBookStatistics("legacy-86")?.languageId)

            // Reset back to Japanese for final check.
            repo.setBookLanguageOverride("legacy-86", "ja", listOf("86"))

            val snap2 = repo.loadSnapshot()
            assertEquals(listOf("ja", "en"), availableStatisticsLanguages(snap2.days))
            val sep25Jp = filterStatisticsDaysByLanguage(snap2.days, "ja").first { it.date == LocalDate.parse("2026-09-25") }
            assertEquals(55_800, sep25Jp.totalCharacters)
            assertTrue(unclassifiedBooksInDays(snap2.days).isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun untitledBookManualOverrideAppliesViaBookIdAndDoesNotLeakToReusedFolder() = runBlocking {
        val tempDir = Files.createTempDirectory("en-stats-untitled-override").toFile()
        try {
            val books = BookRepository(tempDir)
            val profiles = ProfileRepository(tempDir, ioDispatcher = Dispatchers.IO)
            val syncStorage = SyncStorage(tempDir, books, Dispatchers.IO)
            val overridesStore = StatisticsLanguageOverridesStore(tempDir, Dispatchers.IO)
            val repo = AndroidStatisticsRepository(
                statisticsStore = books.statisticsStore,
                ioDispatcher = Dispatchers.IO,
                syncStorage = syncStorage,
                profileRepository = profiles,
                languageOverridesStore = overridesStore,
            )

            val untitledRoot = books.createBookDirectory("folder-untitled")
            books.saveMetadata(
                untitledRoot,
                BookMetadata(id = "untitled-1", title = "", folder = "folder-untitled", lastAccess = 0.0, bookLanguage = null),
            )
            books.statisticsStore.importHistory(
                untitledRoot,
                listOf(ReadingStatistics("", "2026-12-23", charactersRead = 500, readingTime = 120.0)),
            )

            val loaded = requireNotNull(repo.loadBookStatistics("folder-untitled"))
            assertTrue(loaded.titleHints.isEmpty())
            assertEquals("untitled-1", loaded.bookId)
            assertEquals(StatisticsUnknownLanguageId, loaded.languageId)

            // Setting an override through the book VM must not pollute titleHints with the fallback folder name.
            val bookVm = StatisticsBookViewModel(repo, this)
            bookVm.load("folder-untitled")
            withTimeout(5_000L) { bookVm.uiState.first { !it.isLoading && it.book != null } }
            bookVm.setLanguageOverride("en")
            withTimeout(5_000L) { bookVm.uiState.first { !it.isSaving && it.book?.languageId == "en" } }
            val storedEntry = requireNotNull(overridesStore.entryForFolder("folder-untitled"))
            assertTrue(storedEntry.effectiveTitleHints().isEmpty())
            assertEquals("untitled-1", storedEntry.bookId)

            val afterOverride = requireNotNull(repo.loadBookStatistics("folder-untitled"))
            assertEquals("en", afterOverride.languageId)
            assertEquals(StatisticsLanguageSource.UserOverride, afterOverride.languageSource)

            // Same book keeps its override even if later renamed, while a different book reusing the folder does not.
            val renamedSame = resolveStatisticsBookLanguage(
                metadata = BookMetadata(id = "untitled-1", title = "", renamedTitle = "My Notes", lastAccess = 0.0, bookLanguage = null),
                profileLanguagesById = emptyMap(),
                manualOverride = storedEntry,
            )
            assertEquals("en", renamedSame.languageId)
            assertEquals(StatisticsLanguageSource.UserOverride, renamedSame.source)

            val differentUntitledReused = resolveStatisticsBookLanguage(
                metadata = BookMetadata(id = "other-2", title = "", lastAccess = 0.0, bookLanguage = null),
                profileLanguagesById = emptyMap(),
                manualOverride = storedEntry,
            )
            assertEquals(StatisticsUnknownLanguageId, differentUntitledReused.languageId)
            assertEquals(StatisticsLanguageSource.Unknown, differentUntitledReused.source)

            // Bulk-assigning the SAME untitled book must preserve its existing manual override ("en").
            repo.setBookLanguageOverridesIfAbsent(
                mapOf(
                    "folder-untitled" to StatisticsLanguageOverrideEntry(
                        languageId = "ja",
                        titleHint = null,
                        titleHints = emptyList(),
                        bookId = "untitled-1",
                    ),
                ),
            )
            assertEquals("en", repo.loadBookStatistics("folder-untitled")?.languageId)

            // Reusing the folder for a NEW untitled book ("other-2") must allow bulk-assign to replace the stale entry.
            books.saveMetadata(
                untitledRoot,
                BookMetadata(id = "other-2", title = "", folder = "folder-untitled", lastAccess = 0.0, bookLanguage = null),
            )
            val snapReused = repo.loadSnapshot()
            val unclassifiedReused = unclassifiedBooksInDays(snapReused.days).single()
            assertTrue(unclassifiedReused.titleHints.isEmpty())
            assertEquals("other-2", unclassifiedReused.bookId)
            repo.setBookLanguageOverridesIfAbsent(
                mapOf(
                    unclassifiedReused.folder to StatisticsLanguageOverrideEntry(
                        languageId = "ja",
                        titleHint = null,
                        titleHints = emptyList(),
                        bookId = unclassifiedReused.bookId,
                    ),
                ),
            )
            val afterBulk = requireNotNull(repo.loadBookStatistics("folder-untitled"))
            assertEquals("ja", afterBulk.languageId)
            assertEquals(StatisticsLanguageSource.UserOverride, afterBulk.languageSource)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun overridesStorePreservesFolderCaseAndRefusesToWipeUnreadableFile() = runBlocking {
        val tempDir = Files.createTempDirectory("en-stats-override-safety").toFile()
        try {
            val store = StatisticsLanguageOverridesStore(tempDir, Dispatchers.IO)
            store.setOverride("Book", "ja", listOf("Book JP"))
            store.setOverride("book", "en", listOf("Book EN"))
            assertEquals("ja", store.entryForFolder("Book")?.languageId)
            assertEquals("en", store.entryForFolder("book")?.languageId)

            // Corrupt the persisted JSON and instantiate a fresh store; writing must fail instead of wiping.
            val file = java.io.File(tempDir, "belldandy_statistics_language_overrides.json")
            file.writeText("{ broken json", Charsets.UTF_8)
            val corruptStore = StatisticsLanguageOverridesStore(tempDir, Dispatchers.IO)
            var threw = false
            try {
                corruptStore.setOverride("Another", "ja", listOf("Another"))
            } catch (_: java.io.IOException) {
                threw = true
            }
            assertTrue("Store must throw IOException rather than overwriting an unreadable overrides file", threw)
            assertEquals("{ broken json", file.readText(Charsets.UTF_8))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
