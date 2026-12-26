package moe.antimony.hoshi.features.english.statistics

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import moe.antimony.hoshi.ui.UiText

internal enum class StatisticsRangeMode {
    Week,
    Month,
    Year,
    All,
}

internal enum class DailyTargetType {
    Characters,
    Duration,
}

internal sealed interface StatisticsLanguageScope {
    data object FollowProfile : StatisticsLanguageScope
    data object All : StatisticsLanguageScope
    data class Language(val languageId: String) : StatisticsLanguageScope
}

internal enum class StatisticsDisplayMetric {
    Characters,
    Words,
    Duration,
}

internal data class StatisticsDateRange(
    val start: LocalDate,
    val end: LocalDate,
) {
    init {
        require(!end.isBefore(start)) { "Statistics range end must be on or after start." }
    }

    val dayCount: Int
        get() = ChronoUnit.DAYS.between(start, end).toInt() + 1

    fun contains(date: LocalDate): Boolean = !date.isBefore(start) && !date.isAfter(end)
}

internal data class StatisticsTargetSettings(
    val dailyTargetType: DailyTargetType = DailyTargetType.Characters,
    val dailyCharacterTarget: Int = StatisticsTargetDefaults.DailyCharacterTarget,
    val dailyDurationTargetMinutes: Int = StatisticsTargetDefaults.DailyDurationTargetMinutes,
    val dailyWordTargetType: DailyTargetType = DailyTargetType.Characters,
    val dailyWordTarget: Int = StatisticsTargetDefaults.DailyWordTarget,
) {
    fun effectiveDailyTargetType(usesWords: Boolean): DailyTargetType =
        if (usesWords) dailyWordTargetType else dailyTargetType

    fun effectiveDailyCountTarget(usesWords: Boolean): Int =
        if (usesWords) dailyWordTarget else dailyCharacterTarget
}

internal object StatisticsTargetDefaults {
    const val DailyCharacterTarget = 5_000
    const val MinDailyCharacterTarget = 500
    const val MaxDailyCharacterTarget = 200_000
    const val DailyCharacterTargetStep = 500
    const val DailyWordTarget = 1_000
    const val MinDailyWordTarget = 100
    const val MaxDailyWordTarget = 40_000
    const val DailyWordTargetStep = 100
    const val DailyDurationTargetMinutes = 30
    const val MinDailyDurationTargetMinutes = 5
    const val MaxDailyDurationTargetMinutes = 720
    const val DailyDurationTargetStepMinutes = 5
}

internal data class StatisticsLanguageShare(
    val languageId: String,
    val characters: Int,
    val readingSeconds: Double,
)

internal data class UnclassifiedStatisticsBook(
    val folder: String,
    val title: String,
    val titleHints: List<String> = emptyList(),
    val bookId: String? = null,
)

internal data class StatisticsBookContribution(
    val bookId: String,
    val folder: String = bookId,
    val isArchived: Boolean = false,
    val title: String,
    val coverPath: String?,
    val characters: Int,
    val readingSeconds: Double,
    val epubRemoved: Boolean = false,
    val languageId: String? = null,
    val languageSource: StatisticsLanguageSource = StatisticsLanguageSource.Unknown,
    val titleHints: List<String> = emptyList(),
)

internal data class StatisticsDayAggregate(
    val date: LocalDate,
    val totalCharacters: Int,
    val readingSeconds: Double,
    val activeBookCount: Int,
    val bookContributions: List<StatisticsBookContribution>,
)

internal data class StatisticsRangeSummary(
    val totalCharacters: Int,
    val readingSeconds: Double,
    val averageSpeedPerHour: Int,
    val targetDays: Int,
    val targetProgressPercent: Int,
    val averageReadingSecondsPerBucket: Double = 0.0,
    val averageReadingTimeChangePercent: Double? = null,
    val languageShares: List<StatisticsLanguageShare> = emptyList(),
)

internal data class TodayStatisticsUi(
    val date: LocalDate,
    val targetPercent: Int,
    val totalCharacters: Int,
    val readingSeconds: Double,
    val averageSpeedPerHour: Int,
    val dailyStreakDays: Int,
    val languageShares: List<StatisticsLanguageShare> = emptyList(),
)

internal data class StatisticsTrendPoint(
    val key: String,
    val characters: Int,
    val readingSeconds: Double,
)

internal data class BookDistributionRow(
    val bookId: String,
    val folder: String = bookId,
    val isArchived: Boolean = false,
    val title: String,
    val coverPath: String?,
    val characters: Int,
    val readingSeconds: Double,
    val timeFraction: Float,
    val epubRemoved: Boolean = false,
    val languageId: String? = null,
    val languageSource: StatisticsLanguageSource = StatisticsLanguageSource.Unknown,
)

internal data class StatisticsHeatmapDayUi(
    val date: LocalDate,
    val heatLevel: Int,
)

internal data class StatisticsHeatmapUi(
    val windowRange: StatisticsDateRange,
    val days: List<StatisticsHeatmapDayUi> = emptyList(),
)

internal data class StatisticsChartPage(
    val range: StatisticsDateRange,
    val points: List<StatisticsTrendPoint>,
    val averageSeconds: Double,
    val summary: StatisticsRangeSummary,
    val selectedBucket: StatisticsDateRange?,
    val distributionRows: List<BookDistributionRow>,
)

internal data class CurrentRangeStatisticsUi(
    val mode: StatisticsRangeMode,
    val pageCount: Int,
    val selectedPage: Int,
    val chartPages: Map<Int, StatisticsChartPage>,
) {
    val selected get() = chartPages.getValue(selectedPage)
    val range get() = selected.range
    val summary get() = selected.summary
    val selectedBucket get() = selected.selectedBucket
    val trendAverageSeconds get() = selected.averageSeconds
    val trendPoints get() = selected.points
    val distributionRows get() = selected.distributionRows
}

internal data class StatisticsTargetSettingsUi(
    val values: StatisticsTargetSettings = StatisticsTargetSettings(),
    val isEditorVisible: Boolean = false,
    val error: UiText? = null,
)

internal data class StatisticsEmptyState(
    val hasAnyStatistics: Boolean,
    val hasPartialReadError: Boolean,
    val readError: UiText? = null,
)

internal data class StatisticsGoalStreak(
    val count: Int = 0,
    val range: StatisticsDateRange? = null,
)

internal data class StatisticsHistoryUi(
    val currentStreak: StatisticsGoalStreak = StatisticsGoalStreak(),
    val longestStreak: StatisticsGoalStreak = StatisticsGoalStreak(),
    val metDays: Int = 0,
    val readingDays: Int = 0,
    val bestDay: StatisticsDayAggregate? = null,
)

internal data class StatisticsUiState(
    val hasSnapshot: Boolean,
    val isLoading: Boolean = true,
    val today: TodayStatisticsUi,
    val settings: StatisticsTargetSettingsUi,
    val heatmap: StatisticsHeatmapUi,
    val currentRange: CurrentRangeStatisticsUi,
    val emptyState: StatisticsEmptyState? = null,
    val history: StatisticsHistoryUi = StatisticsHistoryUi(),
    val loadError: UiText? = null,
    val availableLanguages: List<String> = emptyList(),
    val selectedLanguageId: String? = null,
    val displayMetric: StatisticsDisplayMetric = StatisticsDisplayMetric.Characters,
    val unclassifiedBooks: List<UnclassifiedStatisticsBook> = emptyList(),
) {
    val usesWords: Boolean
        get() = displayMetric == StatisticsDisplayMetric.Words

    val isAllLanguagesSummary: Boolean
        get() = displayMetric == StatisticsDisplayMetric.Duration
}

internal sealed interface StatisticsEvent {
    data object OpenTargetSettings : StatisticsEvent
    data object DismissTargetSettings : StatisticsEvent
    data class SelectDailyTargetType(val type: DailyTargetType) : StatisticsEvent
    data class SelectDailyWordTargetType(val type: DailyTargetType) : StatisticsEvent
    data class UpdateDailyCharacterTarget(val characters: Int) : StatisticsEvent
    data class UpdateDailyWordTarget(val words: Int) : StatisticsEvent
    data class UpdateDailyDurationTargetMinutes(val minutes: Int) : StatisticsEvent
    data class SelectLanguage(val languageId: String?) : StatisticsEvent
    data class SelectRangeMode(val mode: StatisticsRangeMode) : StatisticsEvent
    data class SelectPeriodPage(val index: Int) : StatisticsEvent
    data class SelectTrendBucket(val key: String?) : StatisticsEvent
    data class AssignAllUnclassifiedToLanguage(val languageId: String) : StatisticsEvent
}
