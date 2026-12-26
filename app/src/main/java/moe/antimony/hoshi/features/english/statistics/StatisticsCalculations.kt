package moe.antimony.hoshi.features.english.statistics

import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.roundToInt
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.reader.ReaderProgressDisplay

internal const val StatisticsCharactersPerWord = 5

internal fun isWordMetricLanguage(languageId: String?): Boolean =
    languageId == ContentLanguageProfile.EnglishLanguageId

internal fun statisticsDisplayCount(rawCharacters: Int, usesWords: Boolean): Int =
    if (usesWords) ReaderProgressDisplay.word().displayCount(rawCharacters)
    else rawCharacters.coerceAtLeast(0)

internal fun normalizedContributionLanguageId(languageId: String?): String =
    languageId?.takeIf { it.isNotBlank() } ?: StatisticsUnknownLanguageId

internal fun availableStatisticsLanguages(
    days: List<StatisticsDayAggregate>,
    guaranteedLanguageId: String? = null,
): List<String> {
    val present = days.asSequence()
        .flatMap { it.bookContributions.asSequence() }
        .filter { it.characters > 0 || it.readingSeconds > 0.0 }
        .map { normalizedContributionLanguageId(it.languageId) }
        .toMutableSet()
    if (isKnownStatisticsLanguageId(guaranteedLanguageId)) {
        present += requireNotNull(guaranteedLanguageId)
    }
    val ordered = ContentLanguageProfile.Supported
        .map { it.id }
        .filter { it in present }
        .toMutableList()
    if (StatisticsOtherLanguageId in present) ordered += StatisticsOtherLanguageId
    if (StatisticsUnknownLanguageId in present) ordered += StatisticsUnknownLanguageId
    return ordered
}

internal fun showStatisticsLanguageFilter(availableLanguages: List<String>): Boolean =
    availableLanguages.size > 1 ||
        ContentLanguageProfile.EnglishLanguageId in availableLanguages ||
        StatisticsOtherLanguageId in availableLanguages ||
        StatisticsUnknownLanguageId in availableLanguages

internal fun filterStatisticsDaysByLanguage(
    days: List<StatisticsDayAggregate>,
    languageId: String?,
): List<StatisticsDayAggregate> {
    if (languageId == null) return days
    return days.mapNotNull { day ->
        val matching = day.bookContributions.filter {
            normalizedContributionLanguageId(it.languageId) == languageId
        }
        if (matching.isEmpty()) {
            null
        } else {
            StatisticsDayAggregate(
                date = day.date,
                totalCharacters = matching.sumOf { it.characters },
                readingSeconds = matching.sumOf { it.readingSeconds },
                activeBookCount = matching.count { it.characters > 0 || it.readingSeconds > 0.0 },
                bookContributions = matching,
            )
        }
    }
}

internal fun languageSharesForDays(days: List<StatisticsDayAggregate>): List<StatisticsLanguageShare> {
    val grouped = linkedMapOf<String, Pair<Int, Double>>()
    for (day in days) {
        for (contribution in day.bookContributions) {
            if (contribution.characters <= 0 && contribution.readingSeconds <= 0.0) continue
            val key = normalizedContributionLanguageId(contribution.languageId)
            val prev = grouped[key]
            grouped[key] = if (prev == null) {
                contribution.characters to contribution.readingSeconds
            } else {
                (prev.first + contribution.characters) to (prev.second + contribution.readingSeconds)
            }
        }
    }
    return grouped.entries
        .map { (lang, pair) -> StatisticsLanguageShare(lang, pair.first, pair.second) }
        .sortedWith(
            compareByDescending<StatisticsLanguageShare> { it.characters }
                .thenByDescending { it.readingSeconds }
                .thenBy { languageDisplayOrder(it.languageId) },
        )
}

internal fun unclassifiedBooksInDays(days: List<StatisticsDayAggregate>): List<UnclassifiedStatisticsBook> {
    val byFolder = linkedMapOf<String, UnclassifiedStatisticsBook>()
    for (day in days) {
        for (contribution in day.bookContributions) {
            if (contribution.characters <= 0 && contribution.readingSeconds <= 0.0) continue
            if (normalizedContributionLanguageId(contribution.languageId) != StatisticsUnknownLanguageId) continue
            if (contribution.folder !in byFolder) {
                byFolder[contribution.folder] = UnclassifiedStatisticsBook(
                    folder = contribution.folder,
                    title = contribution.title,
                    titleHints = contribution.titleHints,
                    bookId = contribution.bookId,
                )
            }
        }
    }
    return byFolder.values.sortedBy { it.title.lowercase(Locale.ROOT) }
}

private fun languageDisplayOrder(languageId: String): Int = when (languageId) {
    ContentLanguageProfile.JapaneseLanguageId -> 0
    ContentLanguageProfile.EnglishLanguageId -> 1
    ContentLanguageProfile.ChineseLanguageId -> 2
    ContentLanguageProfile.KoreanLanguageId -> 3
    StatisticsOtherLanguageId -> 4
    else -> 5
}

internal fun selectedStatisticsRange(
    mode: StatisticsRangeMode,
    anchor: LocalDate,
    today: LocalDate,
    firstActivity: LocalDate? = null,
    locale: Locale = Locale.getDefault(),
): StatisticsDateRange {
    val boundedAnchor = minOf(anchor, today)
    return when (mode) {
        StatisticsRangeMode.Year -> StatisticsDateRange(
            LocalDate.of(boundedAnchor.year, 1, 1), LocalDate.of(boundedAnchor.year, 12, 31),
        )
        StatisticsRangeMode.Month -> YearMonth.from(boundedAnchor).let { month ->
            StatisticsDateRange(month.atDay(1), month.atEndOfMonth())
        }
        StatisticsRangeMode.Week -> statisticsStartOfWeek(boundedAnchor, locale).let { start ->
            StatisticsDateRange(start, start.plusDays(6))
        }
        StatisticsRangeMode.All -> StatisticsDateRange(minOf(firstActivity ?: today, today), today)
    }
}

internal fun statisticsStartOfWeek(date: LocalDate, locale: Locale = Locale.getDefault()): LocalDate {
    val firstDay = WeekFields.of(locale).firstDayOfWeek
    return date.minusDays(((date.dayOfWeek.value - firstDay.value + 7) % 7).toLong())
}

internal fun shiftedStatisticsAnchor(
    mode: StatisticsRangeMode,
    anchor: LocalDate,
    offset: Int,
    locale: Locale = Locale.getDefault(),
): LocalDate? =
    when (mode) {
        StatisticsRangeMode.Week -> statisticsStartOfWeek(anchor, locale).plusWeeks(offset.toLong())
        StatisticsRangeMode.Month -> anchor.withDayOfMonth(1).plusMonths(offset.toLong())
        StatisticsRangeMode.Year -> anchor.withDayOfYear(1).plusYears(offset.toLong())
        StatisticsRangeMode.All -> null
    }

internal fun overviewRangeSummary(
    days: List<StatisticsDayAggregate>,
    settings: StatisticsTargetSettings,
    mode: StatisticsRangeMode,
    anchor: LocalDate,
    today: LocalDate,
    locale: Locale = Locale.getDefault(),
    usesWords: Boolean = false,
): StatisticsRangeSummary = overviewRangeSummary(
    days = days,
    settings = settings,
    mode = mode,
    anchor = anchor,
    today = today,
    locale = locale,
    displayMetric = if (usesWords) StatisticsDisplayMetric.Words else StatisticsDisplayMetric.Characters,
)

internal fun overviewRangeSummary(
    days: List<StatisticsDayAggregate>,
    settings: StatisticsTargetSettings,
    mode: StatisticsRangeMode,
    anchor: LocalDate,
    today: LocalDate,
    locale: Locale = Locale.getDefault(),
    displayMetric: StatisticsDisplayMetric,
): StatisticsRangeSummary {
    val activity = days.filter { !it.date.isAfter(today) && it.isActiveReadingDay() }
    val firstActivity = activity.minOfOrNull { it.date }
    fun period(reference: LocalDate): Pair<StatisticsRangeSummary, Double> {
        val range = selectedStatisticsRange(mode, reference, today, firstActivity, locale)
        val summary = aggregateRange(activity.filter { range.contains(it.date) }, settings, displayMetric)
        val elapsedEnd = minOf(range.end, today)
        val count = when (mode) {
            StatisticsRangeMode.Year, StatisticsRangeMode.All ->
                ChronoUnit.MONTHS.between(YearMonth.from(range.start), YearMonth.from(elapsedEnd)) + 1
            else -> ChronoUnit.DAYS.between(range.start, elapsedEnd) + 1
        }.coerceAtLeast(1)
        return summary to summary.readingSeconds / count
    }
    val (summary, average) = period(anchor)
    val previous = shiftedStatisticsAnchor(mode, anchor, -1, locale)?.let { period(it).second }
    return summary.copy(
        averageReadingSecondsPerBucket = average,
        averageReadingTimeChangePercent = previous?.takeIf { it > 0.0 }?.let { (average - it) / it * 100.0 },
    )
}

internal fun statisticsHistorySummary(
    days: List<StatisticsDayAggregate>,
    today: LocalDate,
    settings: StatisticsTargetSettings,
    usesWords: Boolean = false,
): StatisticsHistoryUi = statisticsHistorySummary(
    days = days,
    today = today,
    settings = settings,
    displayMetric = if (usesWords) StatisticsDisplayMetric.Words else StatisticsDisplayMetric.Characters,
)

internal fun statisticsHistorySummary(
    days: List<StatisticsDayAggregate>,
    today: LocalDate,
    settings: StatisticsTargetSettings,
    displayMetric: StatisticsDisplayMetric,
): StatisticsHistoryUi {
    val activity = days.filter { !it.date.isAfter(today) && it.isActiveReadingDay() }.sortedBy { it.date }
    if (displayMetric == StatisticsDisplayMetric.Duration) {
        val best = activity.maxByOrNull { it.readingSeconds }
        return StatisticsHistoryUi(
            readingDays = activity.size,
            bestDay = best,
        )
    }
    val usesWords = displayMetric == StatisticsDisplayMetric.Words
    var current = StatisticsGoalStreak()
    var longest = StatisticsGoalStreak()
    var metDays = 0
    activity.filter { it.targetRatio(settings, usesWords) >= 1.0 }.forEach { day ->
        metDays += 1
        val previousRange = current.range
        current = if (previousRange?.end?.plusDays(1) == day.date) {
            StatisticsGoalStreak(current.count + 1, StatisticsDateRange(previousRange.start, day.date))
        } else {
            StatisticsGoalStreak(1, StatisticsDateRange(day.date, day.date))
        }
        if (current.count > longest.count) longest = current
    }
    if (current.range?.end?.let { it < today.minusDays(1) } != false) current = StatisticsGoalStreak()
    val best = activity.maxByOrNull { day ->
        when (settings.effectiveDailyTargetType(usesWords)) {
            DailyTargetType.Characters -> day.totalCharacters.toDouble()
            DailyTargetType.Duration -> day.readingSeconds
        }
    }
    return StatisticsHistoryUi(current, longest, metDays, activity.size, best)
}

internal fun StatisticsDayAggregate.targetRatio(
    settings: StatisticsTargetSettings,
    usesWords: Boolean = false,
): Double =
    when (settings.effectiveDailyTargetType(usesWords)) {
        DailyTargetType.Characters -> {
            val target = settings.effectiveDailyCountTarget(usesWords)
            if (target > 0) {
                statisticsDisplayCount(totalCharacters, usesWords).toDouble() / target.toDouble()
            } else {
                0.0
            }
        }
        DailyTargetType.Duration -> {
            val targetSeconds = settings.dailyDurationTargetMinutes * 60.0
            if (targetSeconds > 0.0) readingSeconds / targetSeconds else 0.0
        }
    }

internal fun StatisticsDayAggregate.isActiveReadingDay(): Boolean =
    totalCharacters > 0 || readingSeconds > 0.0

internal fun aggregateRange(
    days: List<StatisticsDayAggregate>,
    settings: StatisticsTargetSettings,
    usesWords: Boolean = false,
): StatisticsRangeSummary = aggregateRange(
    days = days,
    settings = settings,
    displayMetric = if (usesWords) StatisticsDisplayMetric.Words else StatisticsDisplayMetric.Characters,
)

internal fun aggregateRange(
    days: List<StatisticsDayAggregate>,
    settings: StatisticsTargetSettings,
    displayMetric: StatisticsDisplayMetric,
): StatisticsRangeSummary {
    val totalCharacters = days.sumOf { it.totalCharacters }
    val readingSeconds = days.sumOf { it.readingSeconds }
    if (displayMetric == StatisticsDisplayMetric.Duration) {
        return StatisticsRangeSummary(
            totalCharacters = totalCharacters,
            readingSeconds = readingSeconds,
            averageSpeedPerHour = 0,
            targetDays = 0,
            targetProgressPercent = 0,
            languageShares = languageSharesForDays(days),
        )
    }
    val usesWords = displayMetric == StatisticsDisplayMetric.Words
    return StatisticsRangeSummary(
        totalCharacters = totalCharacters,
        readingSeconds = readingSeconds,
        averageSpeedPerHour = averageSpeedPerHour(totalCharacters, readingSeconds),
        targetDays = days.count { it.targetRatio(settings, usesWords) >= 1.0 },
        targetProgressPercent = if (days.size == 1) {
            (days.single().targetRatio(settings, usesWords) * 100.0).roundToInt()
        } else {
            0
        },
        languageShares = languageSharesForDays(days),
    )
}

internal fun todaySummary(
    daysByDate: Map<LocalDate, StatisticsDayAggregate>,
    today: LocalDate,
    settings: StatisticsTargetSettings,
    usesWords: Boolean = false,
): TodayStatisticsUi = todaySummary(
    daysByDate = daysByDate,
    today = today,
    settings = settings,
    displayMetric = if (usesWords) StatisticsDisplayMetric.Words else StatisticsDisplayMetric.Characters,
)

internal fun todaySummary(
    daysByDate: Map<LocalDate, StatisticsDayAggregate>,
    today: LocalDate,
    settings: StatisticsTargetSettings,
    displayMetric: StatisticsDisplayMetric,
): TodayStatisticsUi {
    val aggregate = daysByDate[today] ?: emptyDayAggregate(today)
    if (displayMetric == StatisticsDisplayMetric.Duration) {
        return TodayStatisticsUi(
            date = today,
            targetPercent = 0,
            totalCharacters = aggregate.totalCharacters,
            readingSeconds = aggregate.readingSeconds,
            averageSpeedPerHour = 0,
            dailyStreakDays = 0,
            languageShares = languageSharesForDays(listOf(aggregate)),
        )
    }
    val usesWords = displayMetric == StatisticsDisplayMetric.Words
    return TodayStatisticsUi(
        date = today,
        targetPercent = (aggregate.targetRatio(settings, usesWords) * 100.0).roundToInt(),
        totalCharacters = aggregate.totalCharacters,
        readingSeconds = aggregate.readingSeconds,
        averageSpeedPerHour = averageSpeedPerHour(aggregate.totalCharacters, aggregate.readingSeconds),
        dailyStreakDays = dailyGoalStreak(daysByDate, today, settings, usesWords),
        languageShares = languageSharesForDays(listOf(aggregate)),
    )
}

internal fun dailyGoalStreak(
    daysByDate: Map<LocalDate, StatisticsDayAggregate>,
    today: LocalDate,
    settings: StatisticsTargetSettings,
    usesWords: Boolean = false,
): Int {
    var cursor = today
    val todayMet = (daysByDate[today]?.targetRatio(settings, usesWords) ?: 0.0) >= 1.0
    if (!todayMet) {
        cursor = cursor.minusDays(1)
    }
    var streak = 0
    while ((daysByDate[cursor]?.targetRatio(settings, usesWords) ?: 0.0) >= 1.0) {
        streak += 1
        cursor = cursor.minusDays(1)
    }
    return streak
}

internal fun trendPoints(
    rangeMode: StatisticsRangeMode,
    range: StatisticsDateRange,
    days: List<StatisticsDayAggregate>,
): List<StatisticsTrendPoint> =
    when (rangeMode) {
        StatisticsRangeMode.Year, StatisticsRangeMode.All -> {
            val daysByMonth = days.filter { range.contains(it.date) }.groupBy { YearMonth.from(it.date) }
            val startMonth = YearMonth.from(range.start)
            val endMonth = YearMonth.from(range.end)
            generateSequence(startMonth) { month ->
                month.plusMonths(1).takeIf { !it.isAfter(endMonth) }
            }.map { month ->
                val groupedDays = daysByMonth[month].orEmpty()
                StatisticsTrendPoint(
                    key = month.toString(),
                    characters = groupedDays.sumOf { it.totalCharacters },
                    readingSeconds = groupedDays.sumOf { it.readingSeconds },
                )
            }.toList()
        }
        StatisticsRangeMode.Month,
        StatisticsRangeMode.Week -> {
            val daysByDate = days.associateBy { it.date }
            generateSequence(range.start) { date ->
                date.plusDays(1).takeIf { !it.isAfter(range.end) }
            }.map { date ->
                val day = daysByDate[date]
                StatisticsTrendPoint(
                    key = date.toString(),
                    characters = day?.totalCharacters ?: 0,
                    readingSeconds = day?.readingSeconds ?: 0.0,
                )
            }.toList()
        }
    }

internal fun distributionRows(
    days: List<StatisticsDayAggregate>,
): List<BookDistributionRow> {
    val grouped = linkedMapOf<String, MutableList<StatisticsBookContribution>>()
    days.flatMap { it.bookContributions }
        .filter { it.characters > 0 || it.readingSeconds > 0.0 }
        .forEach { contribution ->
            grouped.getOrPut(contribution.folder) { mutableListOf() } += contribution
        }
    val totals = grouped.values.map { contributions ->
        val first = contributions.first()
        StatisticsBookContribution(
            bookId = first.bookId,
            folder = first.folder,
            isArchived = contributions.all { it.isArchived },
            epubRemoved = first.epubRemoved,
            title = first.title,
            coverPath = first.coverPath,
            characters = contributions.sumOf { it.characters },
            readingSeconds = contributions.sumOf { it.readingSeconds },
            languageId = first.languageId,
            languageSource = first.languageSource,
            titleHints = first.titleHints,
        )
    }
    val maxReadingSeconds = totals.maxOfOrNull { it.readingSeconds } ?: 0.0
    return totals
        .sortedWith(
            compareByDescending<StatisticsBookContribution> { it.readingSeconds }
                .thenBy { it.title.lowercase(Locale.ROOT) },
        )
        .map { contribution ->
            BookDistributionRow(
                bookId = contribution.bookId,
                folder = contribution.folder,
                isArchived = contribution.isArchived,
                epubRemoved = contribution.epubRemoved,
                title = contribution.title,
                coverPath = contribution.coverPath,
                characters = contribution.characters,
                readingSeconds = contribution.readingSeconds,
                timeFraction = if (maxReadingSeconds > 0.0) {
                    (contribution.readingSeconds / maxReadingSeconds).toFloat().coerceIn(0f, 1f)
                } else {
                    0f
                },
                languageId = contribution.languageId,
                languageSource = contribution.languageSource,
            )
        }
}

internal fun emptyDayAggregate(date: LocalDate): StatisticsDayAggregate =
    StatisticsDayAggregate(
        date = date,
        totalCharacters = 0,
        readingSeconds = 0.0,
        activeBookCount = 0,
        bookContributions = emptyList(),
    )

internal fun datesInRange(range: StatisticsDateRange): List<LocalDate> =
    (0L until range.dayCount.toLong()).map { range.start.plusDays(it) }

internal fun averageSpeedPerHour(characters: Int, readingSeconds: Double): Int =
    if (readingSeconds > 0.0) {
        (characters.toDouble() / readingSeconds * 3_600.0).roundToInt()
    } else {
        0
    }

/** Chart selection drills into a bucket without changing the enclosing reading-time period. */
internal fun statisticsTrendBucket(mode: StatisticsRangeMode, key: String): StatisticsDateRange? =
    runCatching {
        when (mode) {
            StatisticsRangeMode.Week, StatisticsRangeMode.Month -> LocalDate.parse(key).let { StatisticsDateRange(it, it) }
            StatisticsRangeMode.Year, StatisticsRangeMode.All -> YearMonth.parse(key).let {
                StatisticsDateRange(it.atDay(1), it.atEndOfMonth())
            }
        }
    }.getOrNull()

internal fun statisticsPeriodPageCount(mode: StatisticsRangeMode, firstDate: LocalDate, today: LocalDate): Int =
    when (mode) {
        StatisticsRangeMode.All -> 1
        StatisticsRangeMode.Week -> ChronoUnit.WEEKS.between(statisticsStartOfWeek(firstDate), statisticsStartOfWeek(today)).toInt() + 1
        StatisticsRangeMode.Month -> ChronoUnit.MONTHS.between(YearMonth.from(firstDate), YearMonth.from(today)).toInt() + 1
        StatisticsRangeMode.Year -> today.year - firstDate.year + 1
    }.coerceAtLeast(1)

internal fun statisticsPeriodPageAnchor(mode: StatisticsRangeMode, page: Int, pageCount: Int, today: LocalDate): LocalDate =
    shiftedStatisticsAnchor(mode, today, page - pageCount + 1) ?: today

internal const val ReadingHeatActiveLevelCount = 7

internal fun readingHeatLevels(
    days: List<StatisticsDayAggregate>,
    usesWords: Boolean = false,
): Map<LocalDate, Int> = readingHeatLevels(
    days = days,
    displayMetric = if (usesWords) StatisticsDisplayMetric.Words else StatisticsDisplayMetric.Characters,
)

internal fun readingHeatLevels(
    days: List<StatisticsDayAggregate>,
    displayMetric: StatisticsDisplayMetric,
): Map<LocalDate, Int> {
    fun heatScore(day: StatisticsDayAggregate): Int = when (displayMetric) {
        StatisticsDisplayMetric.Duration -> when {
            day.readingSeconds <= 0.0 -> 0
            else -> day.readingSeconds.roundToInt().coerceAtLeast(1)
        }
        StatisticsDisplayMetric.Words -> statisticsDisplayCount(day.totalCharacters, usesWords = true)
        StatisticsDisplayMetric.Characters -> statisticsDisplayCount(day.totalCharacters, usesWords = false)
    }
    val activeCounts = days
        .map(::heatScore)
        .filter { count -> count > 0 }
        .distinct()
        .sorted()
    val levelByCount = activeCounts.adaptiveHeatLevels()
    return days.associate { day ->
        day.date to (levelByCount[heatScore(day)] ?: 0)
    }
}

private fun List<Int>.adaptiveHeatLevels(): Map<Int, Int> {
    if (isEmpty()) {
        return emptyMap()
    }
    if (size == 1) {
        return mapOf(single() to ReadingHeatActiveLevelCount)
    }
    val maxIndex = lastIndex.toDouble()
    return mapIndexed { index, characters ->
        val normalizedRank = index.toDouble() / maxIndex
        val level = 1 + (normalizedRank * (ReadingHeatActiveLevelCount - 1)).roundToInt()
        characters to level.coerceIn(1, ReadingHeatActiveLevelCount)
    }.toMap()
}
