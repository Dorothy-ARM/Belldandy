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
import moe.antimony.hoshi.content.ContentLanguageProfile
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
) {
    data class Revision(
        val statistics: Int,
        val books: Int,
        val profileLanguages: Map<String, String> = emptyMap(),
    )

    val current get() = Revision(statistics.value, books.value, currentProfileLanguages())
    val revisions = combine(statistics, books, profileLanguages.distinctUntilChanged(), ::Revision)
}

internal interface StatisticsRepository {
    val changes: StatisticsChanges
    suspend fun loadSnapshot(): StatisticsSnapshot
    suspend fun loadBookStatistics(folder: String): StatisticsBookRecords?
    suspend fun editSession(folder: String, id: String, characters: Int?, readingTime: Double?)
    suspend fun deleteSessions(folder: String, ids: Collection<String>)
    suspend fun loadArchiveSummary(): StatisticsArchiveSummary
    suspend fun clearArchive()
}

internal data class StatisticsBookRecords(
    val folder: String,
    val title: String,
    val isArchived: Boolean,
    val sessions: ReadingSessions,
    val languageId: String? = null,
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
) : StatisticsRepository {
    constructor(
        statisticsStore: BookStatisticsStore,
        ioDispatcher: CoroutineDispatcher,
        syncStorage: SyncStorage,
    ) : this(statisticsStore, ioDispatcher, syncStorage.booksChanged, syncStorage::notifySessionsDeleted)

    @Inject constructor(
        statisticsStore: BookStatisticsStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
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
    )

    override val changes = StatisticsChanges(
        statistics = statisticsStore.changes,
        books = bookChanges,
        profileLanguages = profileLanguages,
        currentProfileLanguages = currentProfileLanguages,
    )

    override suspend fun loadSnapshot(): StatisticsSnapshot = withContext(ioDispatcher) {
        val profileLanguagesById = currentProfileLanguages()
        val stored = statisticsStore.loadSnapshot()
        val contributionsByDate = linkedMapOf<LocalDate, MutableList<StatisticsBookContribution>>()
        val readErrors = stored.readErrors.toMutableMap()
        stored.books.forEach { book ->
            val languageId = resolveStatisticsBookLanguageId(book.metadata, profileLanguagesById)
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
                    languageId = languageId,
                )
            }
        }
        val days = contributionsByDate.toSortedMap().map { (date, contributions) ->
            StatisticsDayAggregate(
                date = date,
                totalCharacters = contributions.sumOf { it.characters },
                readingSeconds = contributions.sumOf { it.readingSeconds },
                activeBookCount = contributions.size,
                bookContributions = contributions.sortedBy { it.title.lowercase() },
            )
        }
        StatisticsSnapshot(days, days.map { it.date.year }.distinct().sortedDescending(), stored.corruptBookIds + readErrors.keys, readErrors)
    }

    override suspend fun loadBookStatistics(folder: String): StatisticsBookRecords? =
        statisticsStore.loadBook(folder)?.let { book ->
            val languageId = resolveStatisticsBookLanguageId(book.metadata, currentProfileLanguages())
            StatisticsBookRecords(
                folder = book.folder,
                title = book.metadata.displayTitle.ifBlank { book.folder },
                isArchived = book.isArchived,
                sessions = book.sessions,
                languageId = languageId,
            )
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
}

internal fun resolveStatisticsBookLanguageId(
    metadata: BookMetadata,
    profileLanguagesById: Map<String, String>,
): String? {
    val explicitProfileLanguage = metadata.profileId
        ?.let { profileLanguagesById[it] }
        ?.let { ContentLanguageProfile.fromDictionaryLanguageId(it)?.id }
    if (explicitProfileLanguage != null) return explicitProfileLanguage
    return metadata.bookLanguage
        ?.substringBefore('-')
        ?.substringBefore('_')
        ?.lowercase(Locale.ROOT)
        ?.let { ContentLanguageProfile.fromDictionaryLanguageId(it)?.id }
}
