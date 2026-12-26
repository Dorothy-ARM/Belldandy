package moe.antimony.hoshi.features.english.statistics

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.ReadingStatistics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StatisticsRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun BookRepository.statisticsRepository() =
        AndroidStatisticsRepository(statisticsStore, Dispatchers.IO, MutableStateFlow(0))

    @Test
    fun aggregatesSameDateAcrossBooksWithBookContributions() = runBlocking {
        val bookRepository = BookRepository(tempFolder.newFolder("app"))
        val alpha = bookRepository.createStoredBook(
            id = AlphaId,
            folder = "alpha",
            title = "Alpha",
            statistics = listOf(ReadingStatistics("Alpha", "2026-06-30", charactersRead = 1_000, readingTime = 600.0)),
        )
        bookRepository.createStoredBook(
            id = BetaId,
            folder = "beta",
            title = "Beta",
            statistics = listOf(ReadingStatistics("Beta", "2026-06-30", charactersRead = 2_000, readingTime = 900.0)),
        )

        val snapshot = bookRepository.statisticsRepository().loadSnapshot()
        val day = snapshot.days.single()

        assertEquals(alpha.name, "alpha")
        assertEquals(LocalDateString, day.date.toString())
        assertEquals(3_000, day.totalCharacters)
        assertEquals(1_500.0, day.readingSeconds, 0.0)
        assertEquals(2, day.activeBookCount)
        assertEquals(listOf(AlphaId, BetaId).sorted(), day.bookContributions.map { it.bookId }.sorted())
        assertEquals(listOf("Alpha", "Beta"), day.bookContributions.map { it.title }.sorted())
    }

    @Test
    fun deduplicatesPerBookDateKeyUsingLatestModifiedStatistic() = runBlocking {
        val bookRepository = BookRepository(tempFolder.newFolder("app"))
        val root = bookRepository.createStoredBook(
            id = "book-id",
            folder = "book",
            title = "Book",
            statistics = emptyList(),
        )
        root.resolve("statistics.json").writeText(
            """
            [
              {"title":"Book","dateKey":"2026-06-30","charactersRead":100,"readingTime":10.0,"lastStatisticModified":100},
              {"title":"Book","dateKey":"2026-06-30","charactersRead":300,"readingTime":30.0,"lastStatisticModified":300}
            ]
            """.trimIndent(),
        )

        val day = bookRepository.statisticsRepository().loadSnapshot().days.single()

        assertEquals(300, day.totalCharacters)
        assertEquals(30.0, day.readingSeconds, 0.0)
    }

    @Test
    fun skipsInvalidAndMissingStatisticsWithoutThrowing() = runBlocking {
        val bookRepository = BookRepository(tempFolder.newFolder("app"))
        bookRepository.createStoredBook(
            id = "valid-id",
            folder = "valid",
            title = "Valid",
            statistics = listOf(ReadingStatistics("Valid", "2025-12-31", charactersRead = 1_000, readingTime = 600.0)),
        )
        val invalid = bookRepository.createStoredBook(
            id = InvalidId,
            folder = "invalid",
            title = "Invalid",
            statistics = emptyList(),
        )
        invalid.resolve("statistics.json").writeText("{ broken")
        bookRepository.createStoredBook(
            id = "missing-id",
            folder = "missing",
            title = "Missing",
            statistics = emptyList(),
        ).resolve("statistics.json").delete()

        val snapshot = bookRepository.statisticsRepository().loadSnapshot()

        assertEquals(listOf("2025-12-31"), snapshot.days.map { it.date.toString() })
        assertEquals(setOf(InvalidId), snapshot.skippedCorruptBookIds)
    }

    @Test
    fun availableYearsComeFromValidStatisticsRecordsDescending() = runBlocking {
        val bookRepository = BookRepository(tempFolder.newFolder("app"))
        bookRepository.createStoredBook(
            id = "book-id",
            folder = "book",
            title = "Book",
            statistics = listOf(
                ReadingStatistics("Book", "2024-05-01", charactersRead = 100),
                ReadingStatistics("Book", "2026-06-30", charactersRead = 100),
                ReadingStatistics("Book", "2025-01-01", charactersRead = 100),
            ),
        )

        val snapshot = bookRepository.statisticsRepository().loadSnapshot()

        assertEquals(listOf(2026, 2025, 2024), snapshot.availableYears)
    }

    @Test
    fun malformedLegacyDateMarksTheBookCorruptWithoutRewritingHistory() = runBlocking {
        val bookRepository = BookRepository(tempFolder.newFolder("app"))
        val root = bookRepository.createStoredBook(
            id = "book-id",
            folder = "book",
            title = "Book",
            statistics = emptyList(),
        )
        root.resolve("statistics.json").writeText(
            """
            [
              {"title":"Book","dateKey":"","charactersRead":100,"readingTime":10.0,"lastStatisticModified":100},
              {"title":"Book","dateKey":"not-a-date","charactersRead":100,"readingTime":10.0,"lastStatisticModified":100},
              {"title":"Book","dateKey":"2026-06-29","charactersRead":0,"readingTime":0.0,"lastStatisticModified":100},
              {"title":"Book","dateKey":"2026-06-30","charactersRead":100,"readingTime":10.0,"lastStatisticModified":100}
            ]
            """.trimIndent(),
        )

        val snapshot = bookRepository.statisticsRepository().loadSnapshot()

        assertTrue(snapshot.days.isEmpty())
        assertEquals(setOf("book-id"), snapshot.skippedCorruptBookIds)
    }

    @Test
    fun archiveAndActiveDuplicateAreCoalescedUsingActiveIdentity() = runBlocking {
        val files = tempFolder.newFolder("app")
        val books = BookRepository(files)
        val active = books.createStoredBook("active-id", "book", "Current title", listOf(ReadingStatistics("Book", "2026-06-30", charactersRead = 20, lastStatisticModified = 10)))
        val archive = files.resolve("Books/statistics_archive/book").apply { mkdirs() }
        books.saveMetadata(archive, BookMetadata("archive-id", "Old title", null, "book", 0.0))
        books.statisticsStore.importHistory(archive, listOf(
            ReadingStatistics("Book", "2026-06-30", charactersRead = 99, lastStatisticModified = 10),
            ReadingStatistics("Book", "2026-06-29", charactersRead = 5),
        ))
        val repository = books.statisticsRepository()
        val snapshot = repository.loadSnapshot()
        assertEquals(listOf(5, 20), snapshot.days.map { it.totalCharacters })
        assertTrue(snapshot.days.all { it.activeBookCount == 1 })
        assertTrue(snapshot.days.flatMap { it.bookContributions }.all { it.bookId == "active-id" && it.folder == "book" && !it.isArchived })
        repository.deleteSessions("book", listOf(moe.antimony.hoshi.features.sync.TtuStatistics.legacyId("book", "2026-06-30")))
        assertEquals(listOf("2026-06-29"), books.loadStatistics(active).map { it.dateKey })
        assertTrue(!archive.exists())
    }

    @Test
    fun archivedBooksAreEditableAndCorruptArchiveDoesNotHideOtherBooks() = runBlocking {
        val files = tempFolder.newFolder("app")
        val books = BookRepository(files)
        val root = books.createStoredBook("active-id", "book", "Archived title", listOf(ReadingStatistics("Book", "2026-06-30", charactersRead = 20)))
        books.deleteBook(root)
        val repository = books.statisticsRepository()
        assertEquals(1, repository.loadArchiveSummary().bookCount)
        val corrupt = files.resolve("Books/statistics_archive/corrupt").apply { mkdirs() }
        corrupt.resolve("statistics.json").writeText("broken")
        val archiveSummary = repository.loadArchiveSummary()
        assertEquals(1, archiveSummary.bookCount)
        assertEquals(setOf("corrupt"), archiveSummary.readErrors.keys)
        assertTrue(archiveSummary.hasArchivedData)
        val snapshot = repository.loadSnapshot()
        assertEquals(setOf("corrupt"), snapshot.skippedCorruptBookIds)
        assertTrue(snapshot.readErrors.getValue("corrupt").message.orEmpty().isNotBlank())
        assertTrue(repository.loadBookStatistics("book")!!.isArchived)
        repository.editSession("book", moe.antimony.hoshi.features.sync.TtuStatistics.legacyId("book", "2026-06-30"), 60, 120.0)
        assertEquals(120.0, repository.loadBookStatistics("book")!!.sessions.values.single().value!!.readingTime, 0.0)
        repository.deleteSessions("book", repository.loadBookStatistics("book")!!.sessions.keys)
        assertTrue(repository.loadBookStatistics("book")!!.sessions.values.all { it.value == null })
        repository.clearArchive()
        assertEquals(0, repository.loadArchiveSummary().bookCount)
    }

    @Test
    fun resolvesLanguageFromProfileAndMetadataPreservesArchiveAndInvalidatesOnChange() = runBlocking {
        val files = tempFolder.newFolder("app")
        val books = BookRepository(files)
        val profiles = moe.antimony.hoshi.profiles.ProfileRepository(files, ioDispatcher = Dispatchers.IO)
        val englishProfile = profiles.createProfile("English", moe.antimony.hoshi.content.ContentLanguageProfile.EnglishLanguageId)

        val enRoot = books.createBookDirectory("en-book")
        books.saveMetadata(
            enRoot,
            BookMetadata(
                id = "en-id",
                title = "English Novel",
                cover = null,
                folder = "en-book",
                lastAccess = 0.0,
                bookLanguage = "en-US",
            ),
        )
        books.statisticsStore.importHistory(
            enRoot,
            listOf(ReadingStatistics("English Novel", "2026-06-30", charactersRead = 1_000, readingTime = 300.0)),
        )

        val overrideRoot = books.createBookDirectory("override-book")
        books.saveMetadata(
            overrideRoot,
            BookMetadata(
                id = "override-id",
                title = "Override Novel",
                cover = null,
                folder = "override-book",
                lastAccess = 0.0,
                bookLanguage = "ja",
                profileId = englishProfile.id,
            ),
        )
        books.statisticsStore.importHistory(
            overrideRoot,
            listOf(ReadingStatistics("Override Novel", "2026-06-30", charactersRead = 500, readingTime = 120.0)),
        )

        val syncStorage = moe.antimony.hoshi.features.sync.SyncStorage(files, books, Dispatchers.IO)
        val repository = AndroidStatisticsRepository(books.statisticsStore, Dispatchers.IO, syncStorage, profiles)
        val snapshot = repository.loadSnapshot()
        val contributions = snapshot.days.single().bookContributions.associateBy { it.folder }
        assertEquals("en", contributions.getValue("en-book").languageId)
        assertEquals("en", contributions.getValue("override-book").languageId)
        assertEquals("en", repository.loadBookStatistics("en-book")?.languageId)

        // Activating a book profile in the reader only updates loadedProfileId, not the profile->language mapping.
        val revisionBeforeActivate = repository.changes.current
        profiles.activateForBook(requireNotNull(books.loadMetadata(enRoot)))
        assertEquals(revisionBeforeActivate, repository.changes.current)
        profiles.clearLoadedProfile()
        assertEquals(revisionBeforeActivate, repository.changes.current)

        // Changing a book's profileId invalidates the statistics snapshot.
        val statsRevisionBefore = books.statisticsStore.changes.value
        val updatedMeta = requireNotNull(books.loadMetadata(overrideRoot)).copy(profileId = null)
        books.saveMetadata(overrideRoot, updatedMeta)
        assertTrue(books.statisticsStore.changes.value > statsRevisionBefore)
        assertEquals("ja", repository.loadBookStatistics("override-book")?.languageId)

        // Archiving preserves explicit profileId and bookLanguage.
        val archivedOverrideMeta = requireNotNull(books.loadMetadata(overrideRoot)).copy(profileId = englishProfile.id)
        books.saveMetadata(overrideRoot, archivedOverrideMeta)
        books.deleteBook(overrideRoot)
        val archivedOverride = requireNotNull(repository.loadBookStatistics("override-book"))
        assertTrue(archivedOverride.isArchived)
        assertEquals("en", archivedOverride.languageId)

        // Restoring into an active book with profileId = null (Automatic) must not re-enable an archived forced profile.
        val restoredActiveRoot = books.createBookDirectory("override-book")
        books.saveMetadata(
            restoredActiveRoot,
            BookMetadata(
                id = "restored-id",
                title = "Override Novel",
                cover = null,
                folder = "override-book",
                lastAccess = 0.0,
                bookLanguage = null,
                profileId = null,
            ),
        )
        books.statisticsStore.restore("override-book")
        val restoredMeta = requireNotNull(books.loadMetadata(restoredActiveRoot))
        assertEquals(null, restoredMeta.profileId)
        assertEquals("ja", restoredMeta.bookLanguage)

        // Archiving also preserves bookLanguage when no profileId is set.
        books.deleteBook(enRoot)
        val archived = requireNotNull(repository.loadBookStatistics("en-book"))
        assertTrue(archived.isArchived)
        assertEquals("en", archived.languageId)
    }

    @Test
    fun lazyOverridesStoreColdStartWritePreservesExistingDiskOverridesAndRefusesCorruptOverwrite() = runBlocking {
        val files = tempFolder.newFolder("lazy-overrides")
        val seedStore = StatisticsLanguageOverridesStore(files, Dispatchers.IO)
        seedStore.setOverride("book-a", "en", titleHints = listOf("Book A"), bookId = "id-a")

        // Cold-start instance: do NOT call ensureLoaded() before writing book-b.
        val coldStore = StatisticsLanguageOverridesStore(files, Dispatchers.IO)
        coldStore.setOverride("book-b", "ja", titleHints = listOf("Book B"), bookId = "id-b")

        val verifyStore = StatisticsLanguageOverridesStore(files, Dispatchers.IO)
        val loaded = verifyStore.ensureLoaded()
        assertEquals("en", loaded["book-a"]?.languageId)
        assertEquals("ja", loaded["book-b"]?.languageId)

        // Corrupt file on cold start must refuse writes instead of replacing with empty map.
        files.resolve("belldandy_statistics_language_overrides.json").writeText("{corrupt", Charsets.UTF_8)
        val corruptStore = StatisticsLanguageOverridesStore(files, Dispatchers.IO)
        var threw = false
        try {
            corruptStore.setOverride("book-c", "en", titleHints = listOf("Book C"), bookId = "id-c")
        } catch (_: java.io.IOException) {
            threw = true
        }
        assertTrue("Writing while overrides file is corrupt must fail closed", threw)
        assertEquals("{corrupt", files.resolve("belldandy_statistics_language_overrides.json").readText(Charsets.UTF_8))
    }

    private suspend fun BookRepository.createStoredBook(
        id: String,
        folder: String,
        title: String,
        statistics: List<ReadingStatistics>,
    ): File {
        val root = createBookDirectory(folder)
        saveMetadata(
            root,
            BookMetadata(
                id = id,
                title = title,
                cover = null,
                folder = folder,
                lastAccess = 0.0,
            ),
        )
        if (statistics.isNotEmpty()) {
            statisticsStore.importHistory(root, statistics)
        }
        return root
    }

    private companion object {
        const val AlphaId = "11111111-1111-4111-8111-111111111111"
        const val BetaId = "22222222-2222-4222-8222-222222222222"
        const val InvalidId = "33333333-3333-4333-8333-333333333333"
        const val LocalDateString = "2026-06-30"
    }
}
