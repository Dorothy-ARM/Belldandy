package moe.antimony.hoshi.features.english.statistics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import moe.antimony.hoshi.R
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.navigation.MainShellLayoutSpec
import moe.antimony.hoshi.navigation.MainTabHeadingScaffold
import moe.antimony.hoshi.ui.ErrorDetailsText
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.HoshiPageLoading
import moe.antimony.hoshi.ui.HoshiTabRow
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.theme.hoshiContainerBorder
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

private const val BookPageSize = 5

@Composable
internal fun StatisticsView(
    layoutSpec: MainShellLayoutSpec,
    onOpenBook: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: StatisticsViewModel = hiltViewModel(),
) {
    // The dashboard keeps its last values during refresh. A loading flag alone must
    // not recompose the chart, heatmap and book rows twice when resuming the tab.
    val state = viewModel.uiState.collectAsStateWithLifecycle()
    val uiState by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) {
            val current = state.value
            if (current.hasSnapshot && current.isLoading) current.copy(isLoading = false) else current
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var confirmAssignUnclassifiedToJapanese by rememberSaveable { mutableStateOf(false) }

    LifecycleResumeEffect(viewModel) {
        viewModel.onResume()
        onPauseOrDispose { viewModel.onPause() }
    }

    uiState.loadError?.let { message ->
        HoshiAlertDialog(
            onDismissRequest = viewModel::dismissLoadError,
            text = { ErrorDetailsText(message.asString()) },
            confirmButton = {
                TextButton(onClick = viewModel::reload) { Text(stringResource(R.string.settings_retry)) }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissLoadError) { Text(stringResource(R.string.action_close)) }
            },
        )
    }

    if (confirmAssignUnclassifiedToJapanese && uiState.unclassifiedBooks.isNotEmpty()) {
        val count = uiState.unclassifiedBooks.size
        HoshiAlertDialog(
            onDismissRequest = { confirmAssignUnclassifiedToJapanese = false },
            title = { Text(stringResource(R.string.statistics_unclassified_assign_confirm_title)) },
            text = { Text(pluralStringResource(R.plurals.statistics_unclassified_assign_confirm_message, count, count)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmAssignUnclassifiedToJapanese = false
                        viewModel.onEvent(
                            StatisticsEvent.AssignAllUnclassifiedToLanguage(
                                ContentLanguageProfile.JapaneseLanguageId,
                            ),
                        )
                    },
                ) {
                    Text(stringResource(R.string.statistics_unclassified_assign_japanese))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmAssignUnclassifiedToJapanese = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    MainTabHeadingScaffold(
        modifier = modifier,
        title = stringResource(R.string.statistics_title),
    ) {
        if (!uiState.hasSnapshot) {
            // A retained, hidden dashboard stops collecting snapshots. Stop its spinner too.
            if (!lifecycleOwner.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)) return@MainTabHeadingScaffold
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                when {
                    !uiState.isLoading -> TextButton(onClick = viewModel::reload) {
                        Text(stringResource(R.string.settings_retry))
                    }
                    else -> HoshiPageLoading()
                }
            }
            return@MainTabHeadingScaffold
        }
        // Keep the same expanded list when the reading section moves to a separate pane.
        val heatmapScrollState = key(uiState.selectedLanguageId) { rememberHeatmapScrollState(uiState.heatmap) }
        val range = uiState.currentRange
        var visibleBooks by rememberSaveable(range.range, range.selectedBucket, uiState.selectedLanguageId) {
            mutableIntStateOf(BookPageSize)
        }
        StatisticsDashboardLayout(
            layoutSpec = layoutSpec,
            modifier = Modifier.align(Alignment.TopCenter),
            goal = {
                if (uiState.emptyState?.hasPartialReadError == true) {
                    Text(
                        text = uiState.emptyState?.readError?.asString() ?: stringResource(R.string.statistics_partial_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                val showLanguageFilter = showStatisticsLanguageFilter(uiState.availableLanguages)
                if (showLanguageFilter) {
                    val languageOptions = listOf<String?>(null) + uiState.availableLanguages
                    val languageLabels = languageOptions.map { statisticsLanguageLabel(it) }
                    HoshiTabRow(
                        labels = languageLabels,
                        selectedIndex = languageOptions.indexOf(uiState.selectedLanguageId).coerceAtLeast(0),
                        onSelected = { index ->
                            val nextLanguage = languageOptions[index]
                            if (nextLanguage != uiState.selectedLanguageId) {
                                viewModel.onEvent(StatisticsEvent.SelectLanguage(nextLanguage))
                            }
                        },
                    )
                }
                if (uiState.selectedLanguageId == StatisticsUnknownLanguageId && uiState.unclassifiedBooks.isNotEmpty()) {
                    UnclassifiedBooksCard(
                        bookCount = uiState.unclassifiedBooks.size,
                        onAssignAllToJapanese = { confirmAssignUnclassifiedToJapanese = true },
                    )
                }
                TodayStatisticsSection(
                    today = uiState.today,
                    history = uiState.history,
                    heatmap = uiState.heatmap,
                    heatmapScrollState = heatmapScrollState,
                    targetEditor = uiState.settings,
                    onEvent = viewModel::onEvent,
                    usesWords = uiState.usesWords,
                    selectedLanguageId = uiState.selectedLanguageId,
                )
            },
            reading = {
                StatisticsReadingTimeSection(
                    currentRange = range,
                    today = uiState.today.date,
                    onEvent = viewModel::onEvent,
                    usesWords = uiState.usesWords,
                    selectedLanguageId = uiState.selectedLanguageId,
                ) { page ->
                    if (page.distributionRows.isNotEmpty()) {
                        StatisticsBooksSection(
                            rows = page.distributionRows,
                            visibleCount = visibleBooks,
                            onShowMore = { visibleBooks += BookPageSize },
                            onOpenBook = onOpenBook,
                            selectedLanguageId = uiState.selectedLanguageId,
                        )
                    }
                }
            },
        )
    }
}

@Composable
private fun UnclassifiedBooksCard(
    bookCount: Int,
    onAssignAllToJapanese: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = hoshiSurfaces.group,
        border = hoshiContainerBorder(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = pluralStringResource(R.plurals.statistics_unclassified_banner_title, bookCount, bookCount),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = hoshiSurfaces.content,
            )
            Text(
                text = stringResource(R.string.statistics_unclassified_banner_message),
                style = MaterialTheme.typography.bodySmall,
                color = hoshiSurfaces.muted,
            )
            HoshiButton(
                onClick = onAssignAllToJapanese,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.statistics_unclassified_assign_japanese))
            }
        }
    }
}

// Keep each section composed while scrolling so the heatmap and chart retain their positions.
@Composable
private fun StatisticsDashboardLayout(
    layoutSpec: MainShellLayoutSpec,
    modifier: Modifier,
    goal: @Composable () -> Unit,
    reading: @Composable () -> Unit,
) {
    val singleScroll = rememberScrollState()
    val goalScroll = rememberScrollState()
    val readingScroll = rememberScrollState()
    BoxWithConstraints(modifier.widthIn(max = MainShellLayoutSpec.ExpandedContentMaxWidthDp.dp).fillMaxSize()) {
        val spacing = Arrangement.spacedBy(24.dp)
        val margin = layoutSpec.pageHorizontalPaddingDp.dp
        // Use the window orientation so collapsing the heading cannot switch layouts.
        if (layoutSpec.isLandscape && maxWidth > 700.dp) {
            Row(Modifier.fillMaxSize().padding(horizontal = margin), horizontalArrangement = spacing) {
                val pane = Modifier.weight(1f)
                Column(
                    pane.verticalScroll(goalScroll).padding(top = 16.dp, bottom = 24.dp),
                    verticalArrangement = spacing,
                ) { goal() }
                Column(
                    pane.verticalScroll(readingScroll).padding(top = 16.dp, bottom = 24.dp),
                    verticalArrangement = spacing,
                ) { reading() }
            }
        } else {
            Column(
                Modifier.align(Alignment.TopCenter).widthIn(max = layoutSpec.contentMaxWidthDp.dp)
                    .fillMaxSize().verticalScroll(singleScroll)
                    .padding(start = margin, end = margin, top = 16.dp, bottom = 24.dp),
                verticalArrangement = spacing,
            ) {
                goal()
                reading()
            }
        }
    }
}
