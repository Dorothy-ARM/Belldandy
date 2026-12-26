package moe.antimony.hoshi.features.english.statistics

import java.time.LocalDate
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookStatisticsStore
import moe.antimony.hoshi.epub.ReadingSessions
import moe.antimony.hoshi.epub.StatisticsArchiveSummary
import moe.antimony.hoshi.features.sync.SyncStorage
import moe.antimony.hoshi.profiles.ProfileRepository

internal class StatisticsChanges(
    private val statistics: StateFlow<Int>,
    private val books: StateFlow<Int>,
    private val profileLanguages: Flow<Map<String, String>> = flowOf(emptyMap()),
    private val currentProfileLanguages: () -> Map<String, String> = { emptyMap() },
    private val languageOverrides: Flow<Map<String, StatisticsLanguageOverrideEntry>> = flowOf(emptyMap()),
    private val currentLanguageOverrides: () -> Map<String, StatisticsLanguageOverrideEntry> = { emptyMap() },
) {
    data class Revision(
        val statistics: Int,
        val books: Int,
        val profileLanguages: Map<String, String> = emptyMap(),
        val languageOverrides: Map<String, StatisticsLanguageOverrideEntry> = emptyMap(),
    )

    val current
        get() = Revision(
            statistics = statistics.value,
            books = books.value,
            profileLanguages = currentProfileLanguages(),
            languageOverrides = currentLanguageOverrides(),
        )
    val revisions = combine(
        statistics,
        books,
        profileLanguages.distinctUntilChanged(),
        languageOverrides.distinctUntilChanged(),
        ::Revision,
    )
}

internal interface StatisticsRepository {
    val changes: StatisticsChanges
    suspend fun ensureReady() {}
    suspend fun loadSnapshot(): StatisticsSnapshot
    suspend fun loadBookStatistics(folder: String): StatisticsBookRecords?
    suspend fun editSession(folder: String, id: String, characters: Int?, readingTime: Double?)
    suspend fun deleteSessions(folder: String, ids: Collection<String>)
    suspend fun loadArchiveSummary(): StatisticsArchiveSummary
    suspend fun clearArchive()
    suspend fun setBookLanguageOverride(
        folder: String,
        languageId: String?,
        titleHints: List<String> = emptyList(),
        bookId: String? = null,
    ) {}
    suspend fun setBookLanguageOverridesIfAbsent(entries: Map<String, StatisticsLanguageOverrideEntry>) {}
}

internal data class StatisticsBookRecords(
    val folder: String,
    val title: String,
    val isArchived: Boolean,
    val sessions: ReadingSessions,
    val languageId: String? = null,
    val languageSource: StatisticsLanguageSource = StatisticsLanguageSource.Unknown,
    val titleHints: List<String> = emptyList(),
    val bookId: String? = null,
)

internal data class StatisticsSnapshot(
    val days: List<StatisticsDayAggregate>,
    val availableYears: List<Int>,
    val skippedCorruptBookIds: Set<String> = emptySet(),
    val readErrors: Map<String, Throwable> = emptyMap(),
)

@Singleton
internal class AndroidStatisticsRepository(
    private val statisticsStore: BookStatisticsStore,
    private val ioDispatcher: CoroutineDispatcher,
    bookChanges: StateFlow<Int>,
    private val onSessionsDeleted: (String) -> Unit = {},
    profileLanguages: Flow<Map<String, String>> = flowOf(emptyMap()),
    private val currentProfileLanguages: () -> Map<String, String> = { emptyMap() },
    private val languageOverridesStore: StatisticsLanguageOverridesStore? = null,
) : StatisticsRepository {
    constructor(
        statisticsStore: BookStatisticsStore,
        ioDispatcher: CoroutineDispatcher,
        syncStorage: SyncStorage,
    ) : this(statisticsStore, ioDispatcher, syncStorage.booksChanged, syncStorage::notifySessionsDeleted)

    constructor(
        statisticsStore: BookStatisticsStore,
        ioDispatcher: CoroutineDispatcher,
        syncStorage: SyncStorage,
        profileRepository: ProfileRepository,
    ) : this(
        statisticsStore = statisticsStore,
        ioDispatcher = ioDispatcher,
        bookChanges = syncStorage.booksChanged,
        onSessionsDeleted = syncStorage::notifySessionsDeleted,
        profileLanguages = profileRepository.state.map { state ->
            state.profiles.associate { it.id to it.dictionaryLanguageId }
        },
        currentProfileLanguages = {
            profileRepository.state.value.profiles.associate { it.id to it.dictionaryLanguageId }
        },
        languageOverridesStore = null,
    )

    @Inject constructor(
        statisticsStore: BookStatisticsStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        syncStorage: SyncStorage,
        profileRepository: ProfileRepository,
        languageOverridesStore: StatisticsLanguageOverridesStore,
    ) : this(
        statisticsStore = statisticsStore,
        ioDispatcher = ioDispatcher,
        bookChanges = syncStorage.booksChanged,
        onSessionsDeleted = syncStorage::notifySessionsDeleted,
        profileLanguages = profileRepository.state.map { state ->
            state.profiles.associate { it.id to it.dictionaryLanguageId }
        },
        currentProfileLanguages = {
            profileRepository.state.value.profiles.associate { it.id to it.dictionaryLanguageId }
        },
        languageOverridesStore = languageOverridesStore,
    )

    override val changes = StatisticsChanges(
        statistics = statisticsStore.changes,
        books = bookChanges,
        profileLanguages = profileLanguages,
        currentProfileLanguages = currentProfileLanguages,
        languageOverrides = languageOverridesStore?.overrides ?: flowOf(emptyMap()),
        currentLanguageOverrides = { languageOverridesStore?.current().orEmpty() },
    )

    override suspend fun ensureReady() {
        languageOverridesStore?.ensureLoaded()
    }

    override suspend fun loadSnapshot(): StatisticsSnapshot = withContext(ioDispatcher) {
        languageOverridesStore?.ensureLoaded()
        val profileLanguagesById = currentProfileLanguages()
        val stored = statisticsStore.loadSnapshot()
        val contributionsByDate = linkedMapOf<LocalDate, MutableList<StatisticsBookContribution>>()
        val readErrors = stored.readErrors.toMutableMap()
        stored.books.forEach { book ->
            val manualOverride = languageOverridesStore?.entryForFolder(book.folder)
            val resolved = resolveStatisticsBookLanguage(book.metadata, profileLanguagesById, manualOverride)
            val titleHints = bookTitleHints(book.metadata)
            book.days.forEach { day ->
                val date = day.date
                val statistic = day.total
                contributionsByDate.getOrPut(date) { mutableListOf() } += StatisticsBookContribution(
                    bookId = book.metadata.id,
                    title = book.metadata.displayTitle.ifBlank { book.folder },
                    coverPath = book.coverPath,
                    characters = statistic.charactersRead,
                    readingSeconds = statistic.readingTime,
                    folder = book.folder,
                    isArchived = book.isArchived,
                    epubRemoved = book.metadata.epubRemoved,
                    languageId = resolved.languageId,
                    languageSource = resolved.source,
                    titleHints = titleHints,
                )
            }
        }
        val days = contributionsByDate.toSortedMap().map { (date, contributions) ->
            StatisticsDayAggregate(
                date = date,
                totalCharacters = contributions.sumOf { it.characters },
                readingSeconds = contributions.sumOf { it.readingSeconds },
                activeBookCount = contributions.size,
                bookContributions = contributions.sortedBy { it.title.lowercase(Locale.ROOT) },
            )
        }
        StatisticsSnapshot(
            days = days,
            availableYears = days.map { it.date.year }.distinct().sortedDescending(),
            skippedCorruptBookIds = stored.corruptBookIds + readErrors.keys,
            readErrors = readErrors,
        )
    }

    override suspend fun loadBookStatistics(folder: String): StatisticsBookRecords? = withContext(ioDispatcher) {
        languageOverridesStore?.ensureLoaded()
        statisticsStore.loadBook(folder)?.let { book ->
            val manualOverride = languageOverridesStore?.entryForFolder(book.folder)
            val resolved = resolveStatisticsBookLanguage(book.metadata, currentProfileLanguages(), manualOverride)
            StatisticsBookRecords(
                folder = book.folder,
                title = book.metadata.displayTitle.ifBlank { book.folder },
                isArchived = book.isArchived,
                sessions = book.sessions,
                languageId = resolved.languageId,
                languageSource = resolved.source,
                titleHints = bookTitleHints(book.metadata),
                bookId = book.metadata.id,
            )
        }
    }

    override suspend fun editSession(folder: String, id: String, characters: Int?, readingTime: Double?) =
        statisticsStore.edit(id, folder, characters, readingTime)

    override suspend fun deleteSessions(folder: String, ids: Collection<String>) {
        try {
            statisticsStore.delete(ids, folder)
        } finally {
            // The last live session can be the only reason the shelf offers Mark unread.
            // The write can also succeed before sync bookkeeping reports an error.
            onSessionsDeleted(folder)
        }
    }

    override suspend fun loadArchiveSummary(): StatisticsArchiveSummary = statisticsStore.loadArchiveSummary()
    override suspend fun clearArchive() = statisticsStore.clearArchive()

    override suspend fun setBookLanguageOverride(
        folder: String,
        languageId: String?,
        titleHints: List<String>,
        bookId: String?,
    ) {
        languageOverridesStore?.setOverride(folder, languageId, titleHints, bookId)
    }

    override suspend fun setBookLanguageOverridesIfAbsent(entries: Map<String, StatisticsLanguageOverrideEntry>) {
        languageOverridesStore?.setOverridesIfAbsent(entries)
    }

    private fun bookTitleHints(metadata: BookMetadata): List<String> = listOfNotNull(
        metadata.title?.trim()?.takeIf { it.isNotEmpty() },
        metadata.renamedTitle?.trim()?.takeIf { it.isNotEmpty() },
    ).distinct()
}

internal fun resolveStatisticsBookLanguageId(
    metadata: BookMetadata,
    profileLanguagesById: Map<String, String>,
): String = resolveStatisticsBookLanguage(metadata, profileLanguagesById).languageId
