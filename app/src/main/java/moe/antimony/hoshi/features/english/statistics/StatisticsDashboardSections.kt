package moe.antimony.hoshi.features.english.statistics

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import moe.antimony.hoshi.R
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.ui.theme.LocalHoshiEInkMode
import moe.antimony.hoshi.ui.theme.hoshiContainerBorder
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

@Composable
internal fun TodayStatisticsSection(
    today: TodayStatisticsUi,
    history: StatisticsHistoryUi,
    heatmap: StatisticsHeatmapUi,
    heatmapScrollState: LazyListState,
    targetEditor: StatisticsTargetSettingsUi,
    onEvent: (StatisticsEvent) -> Unit,
    modifier: Modifier = Modifier,
    displayMetric: StatisticsDisplayMetric = StatisticsDisplayMetric.Characters,
    selectedLanguageId: String? = null,
) {
    val isAllLanguages = displayMetric == StatisticsDisplayMetric.Duration
    val usesWords = displayMetric == StatisticsDisplayMetric.Words
    StatisticsSection(
        title = stringResource(R.string.statistics_today),
        modifier = modifier,
        action = if (isAllLanguages) null else {
            {
                Box {
                    TextButton(onClick = { onEvent(StatisticsEvent.OpenTargetSettings) }) {
                        Icon(Icons.Rounded.Edit, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.statistics_daily_target), Modifier.padding(start = 6.dp))
                    }
                    if (targetEditor.isEditorVisible) StatisticsGoalPicker(targetEditor, onEvent, usesWords = usesWords)
                }
            }
        },
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 680.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    DailyGoalGauge(
                        today = today,
                        settings = targetEditor.values,
                        modifier = Modifier.weight(1f),
                        displayMetric = displayMetric,
                        selectedLanguageId = selectedLanguageId,
                        onSelectLanguage = { onEvent(StatisticsEvent.SelectLanguage(it)) },
                    )
                    StatisticsHistoryGrid(history, targetEditor.values, today.date, Modifier.weight(1f), displayMetric = displayMetric)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DailyGoalGauge(
                        today = today,
                        settings = targetEditor.values,
                        displayMetric = displayMetric,
                        selectedLanguageId = selectedLanguageId,
                        onSelectLanguage = { onEvent(StatisticsEvent.SelectLanguage(it)) },
                    )
                    StatisticsHistoryGrid(history, targetEditor.values, today.date, displayMetric = displayMetric)
                }
            }
        }
        Surface(
            shape = MaterialTheme.shapes.large,
            color = hoshiSurfaces.group,
            border = hoshiContainerBorder(),
        ) {
            Box(Modifier.padding(16.dp)) { StatisticsHeatmap(heatmap, heatmapScrollState) }
        }
    }
}

@Composable
internal fun StatisticsSection(
    title: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                color = hoshiSurfaces.content,
                fontWeight = FontWeight.SemiBold,
            )
            action?.invoke()
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun DailyGoalGauge(
    today: TodayStatisticsUi,
    settings: StatisticsTargetSettings,
    modifier: Modifier = Modifier,
    displayMetric: StatisticsDisplayMetric = StatisticsDisplayMetric.Characters,
    selectedLanguageId: String? = null,
    onSelectLanguage: (String) -> Unit = {},
) {
    val isAllLanguages = displayMetric == StatisticsDisplayMetric.Duration
    val usesWords = displayMetric == StatisticsDisplayMetric.Words
    val countGoal = settings.effectiveDailyTargetType(usesWords) == DailyTargetType.Characters
    val displayedCount = statisticsDisplayCount(today.totalCharacters, usesWords)
    val seconds = today.readingSeconds.roundToInt().coerceAtLeast(0)
    val showAllLanguageBreakdown = if (isAllLanguages) {
        today.languageShares.isNotEmpty()
    } else {
        selectedLanguageId == null && shouldShowLanguageBreakdown(today.languageShares)
    }
    val eInkMode = LocalHoshiEInkMode.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (eInkMode) {
                    Modifier
                } else {
                    Modifier.animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow))
                },
            ),
        shape = MaterialTheme.shapes.extraLarge,
        color = hoshiSurfaces.group,
        border = hoshiContainerBorder(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isAllLanguages) {
                TodayMetric(
                    label = stringResource(R.string.statistics_reading_time),
                    value = formatStatisticsDuration(today.readingSeconds),
                    target = null,
                )
            } else {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val ringSize = (maxWidth * 0.36f).coerceAtMost(128.dp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        GoalProgressRing(statisticsDailyGoalProgress(today, settings, usesWords), today.targetPercent, Modifier.size(ringSize))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            TodayMetric(
                                label = stringResource(if (usesWords) R.string.statistics_target_type_words else R.string.statistics_target_type_characters),
                                value = formatStatisticsGroupedCount(displayedCount),
                                target = if (countGoal) formatStatisticsGroupedCount(settings.effectiveDailyCountTarget(usesWords)) else null,
                            )
                            TodayMetric(
                                label = stringResource(if (countGoal) R.string.statistics_target_type_duration else R.string.statistics_today_clock),
                                value = if (countGoal) formatStatisticsDuration(today.readingSeconds)
                                    else stringResource(R.string.statistics_goal_clock_format, seconds / 60, seconds % 60),
                                target = if (countGoal) null else stringResource(
                                    R.string.statistics_goal_clock_format, settings.dailyDurationTargetMinutes, 0,
                                ),
                            )
                        }
                    }
                }
            }
            if (showAllLanguageBreakdown) {
                StatisticsLanguageShareRow(
                    shares = today.languageShares,
                    onSelectLanguage = onSelectLanguage,
                )
            }
        }
    }
}

@Composable
private fun TodayMetric(
    label: String,
    value: String,
    target: String?,
) {
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge, color = hoshiSurfaces.muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                value,
                modifier = Modifier.alignByBaseline(),
                style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = if (target != null) MaterialTheme.colorScheme.primary else hoshiSurfaces.content,
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = 28.sp),
            )
            if (target != null) {
                Text(
                    stringResource(R.string.statistics_goal_limit_format, target),
                    modifier = Modifier.alignByBaseline(),
                    style = MaterialTheme.typography.titleMedium,
                    color = hoshiSurfaces.muted,
                    maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 16.sp),
                )
            }
        }
    }
}

@Composable
internal fun StatisticsLanguageShareRow(
    shares: List<StatisticsLanguageShare>,
    onSelectLanguage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        shares.forEach { share ->
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable { onSelectLanguage(share.languageId) },
                shape = RoundedCornerShape(999.dp),
                color = hoshiSurfaces.nested,
                border = hoshiContainerBorder(),
            ) {
                Text(
                    text = formatStatisticsLanguageShare(share),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = hoshiSurfaces.muted,
                )
            }
        }
    }
}

internal fun shouldShowLanguageBreakdown(shares: List<StatisticsLanguageShare>): Boolean =
    shares.size > 1 || shares.any {
        isWordMetricLanguage(it.languageId) ||
            it.languageId == StatisticsUnknownLanguageId ||
            it.languageId == StatisticsOtherLanguageId
    }

@Composable
internal fun statisticsLanguageLabel(languageId: String?): String = when (languageId) {
    null -> stringResource(R.string.statistics_language_all)
    StatisticsOtherLanguageId -> stringResource(R.string.statistics_language_other)
    StatisticsUnknownLanguageId -> stringResource(R.string.statistics_language_unclassified)
    else -> ContentLanguageProfile.fromDictionaryLanguageId(languageId)
        ?.displayNameRes
        ?.let { stringResource(it) }
        ?: languageId
}

@Composable
internal fun formatStatisticsLanguageShare(share: StatisticsLanguageShare): String {
    val label = statisticsLanguageLabel(share.languageId)
    val amountText = if (isWordMetricLanguage(share.languageId)) {
        formatStatisticsWords(statisticsDisplayCount(share.characters, usesWords = true))
    } else {
        formatStatisticsCharacters(share.characters)
    }
    return stringResource(R.string.statistics_language_share_chars_format, label, amountText)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GoalProgressRing(progress: Float, percent: Int, modifier: Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val eInkMode = LocalHoshiEInkMode.current
    val displayedProgress = if (eInkMode) {
        progress
    } else {
        val animatedProgress by animateFloatAsState(
            targetValue = progress,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "statistics_goal_progress",
        )
        animatedProgress
    }
    val showCheckmark = if (eInkMode) progress >= 1f else (progress >= 1f && displayedProgress >= 0.99f)
    val displayedPercent = if (eInkMode || abs(displayedProgress - progress) < 0.005f) {
        percent
    } else {
        (displayedProgress * 100f).roundToInt()
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (eInkMode) {
            CircularProgressIndicator(
                progress = { displayedProgress }, modifier = Modifier.fillMaxSize(),
                color = primary, strokeWidth = 7.dp, trackColor = primary.copy(alpha = 0.15f),
            )
        } else {
            val stroke = Stroke(with(LocalDensity.current) { 7.dp.toPx() }, cap = StrokeCap.Round)
            CircularWavyProgressIndicator(
                progress = { displayedProgress },
                modifier = Modifier.fillMaxSize(),
                color = primary,
                trackColor = primary.copy(alpha = 0.16f),
                stroke = stroke,
                trackStroke = stroke,
                wavelength = 24.dp,
                waveSpeed = 0.dp,
            )
        }
        if (showCheckmark) {
            Icon(Icons.Rounded.CheckCircle, null, Modifier.fillMaxSize(0.48f), tint = primary)
        } else {
            Text(
                text = stringResource(R.string.statistics_goal_percent_format, displayedPercent.coerceIn(0, 99)),
                modifier = Modifier.fillMaxWidth(0.70f),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 26.sp),
            )
        }
    }
}

internal fun statisticsDailyGoalProgress(
    today: TodayStatisticsUi,
    settings: StatisticsTargetSettings,
    usesWords: Boolean = false,
): Float {
    val ratio = when (settings.effectiveDailyTargetType(usesWords)) {
        DailyTargetType.Characters -> {
            val target = settings.effectiveDailyCountTarget(usesWords)
            if (target > 0) {
                statisticsDisplayCount(today.totalCharacters, usesWords).toDouble() / target.toDouble()
            } else {
                0.0
            }
        }
        DailyTargetType.Duration -> today.readingSeconds / (settings.dailyDurationTargetMinutes * 60.0)
    }
    return ratio.toFloat().coerceIn(0f, 1f)
}

internal fun formatStatisticsGroupedCount(value: Int): String =
    java.text.NumberFormat.getIntegerInstance().format(value)

internal fun formatInteger(value: Int): String =
    value.toString()

@Composable
internal fun formatStatisticsDuration(seconds: Double): String {
    if (seconds > 0.0 && seconds < 60.0) {
        return stringResource(R.string.statistics_duration_under_minute)
    }
    val minutes = (seconds / 60.0).roundToInt().coerceAtLeast(0)
    val hours = minutes / 60
    val remainingMinutes = minutes % 60
    return when {
        hours <= 0 -> stringResource(R.string.statistics_duration_minutes_format, minutes)
        remainingMinutes == 0 -> stringResource(R.string.statistics_duration_hours_format, hours)
        else -> stringResource(R.string.statistics_duration_hours_minutes_format, hours, remainingMinutes)
    }
}

@Composable
internal fun formatStatisticsCharacters(characters: Int): String =
    stringResource(R.string.statistics_characters_value_format, formatStatisticsGroupedCount(characters))

@Composable
internal fun formatStatisticsWords(words: Int): String =
    pluralStringResource(R.plurals.statistics_words_value, words, formatStatisticsGroupedCount(words))

@Composable
internal fun formatStatisticsDays(days: Int): String =
    pluralStringResource(R.plurals.statistics_days_value, days, days)

@Composable
internal fun statisticsWeekdayLabels(firstDay: java.time.DayOfWeek): List<String> =
    (0..6).map { statisticsWeekdayLabel(firstDay.plus(it.toLong()).value) }

@Composable
private fun statisticsWeekdayLabel(dayOfWeekValue: Int): String = stringResource(
    when (dayOfWeekValue) {
        1 -> R.string.statistics_weekday_monday_short
        2 -> R.string.statistics_weekday_tuesday_short
        3 -> R.string.statistics_weekday_wednesday_short
        4 -> R.string.statistics_weekday_thursday_short
        5 -> R.string.statistics_weekday_friday_short
        6 -> R.string.statistics_weekday_saturday_short
        else -> R.string.statistics_weekday_sunday_short
    },
)
