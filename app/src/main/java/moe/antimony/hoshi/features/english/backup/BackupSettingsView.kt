package moe.antimony.hoshi.features.english.backup

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.backup.booksBackupFileName
import moe.antimony.hoshi.features.backup.dictionariesBackupFileName
import moe.antimony.hoshi.features.backup.ttuBookDataBackupFileName
import moe.antimony.hoshi.features.settings.SettingsGroupSpacing
import moe.antimony.hoshi.features.settings.SettingsItem
import moe.antimony.hoshi.features.settings.SettingsPagePadding
import moe.antimony.hoshi.features.settings.SettingsSection
import moe.antimony.hoshi.features.settings.StaticSettingsDetailScaffold
import moe.antimony.hoshi.importing.FileImportContent
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.ui.ErrorDetailsText
import moe.antimony.hoshi.ui.HoshiAlertDialog
import moe.antimony.hoshi.ui.HoshiBlockingProgressOverlay
import moe.antimony.hoshi.ui.HoshiIcons
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.resolve
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

internal suspend fun showBackupSnackbar(
    show: suspend () -> Unit,
    changingConfigurations: () -> Boolean,
    consume: () -> Unit,
) {
    try {
        show()
    } catch (cancelled: CancellationException) {
        if (!changingConfigurations()) consume()
        throw cancelled
    }
    consume()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupSettingsView(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel = hiltViewModel<BackupSettingsViewModel>()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) {
        viewModel.uiState.map { it.snackbarMessage }.distinctUntilChanged().collect { message ->
            if (message != null) {
                showBackupSnackbar(
                    show = { snackbarHostState.showSnackbar(message.text.resolve(context)) },
                    changingConfigurations = { activity?.isChangingConfigurations == true },
                    consume = { viewModel.consumeSnackbar(message.id) },
                )
            }
        }
    }

    state.error?.let { message ->
        HoshiAlertDialog(
            onDismissRequest = viewModel::dismissError,
            text = { ErrorDetailsText(message.asString()) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissError) { Text(stringResource(R.string.action_ok)) }
            },
        )
    }

    val booksExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.exportBooks(uri)
    }
    val dictionariesExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.exportDictionaries(uri)
    }
    val ttuExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.exportTtuBookData(uri)
    }
    val booksImporter = rememberLauncherForActivityResult(FileImportContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.restoreBooks(uri)
    }
    val dictionariesImporter = rememberLauncherForActivityResult(FileImportContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.restoreDictionaries(uri)
    }
    val ttuImporter = rememberLauncherForActivityResult(FileImportContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.restoreTtuBookData(uri)
    }

    StaticSettingsDetailScaffold(
        title = stringResource(R.string.settings_backup),
        onClose = { if (!state.isBusy) onClose() },
        modifier = modifier.fillMaxSize(),
        containerColor = hoshiSurfaces.page,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = SettingsPagePadding,
                verticalArrangement = Arrangement.spacedBy(SettingsGroupSpacing),
            ) {
                item {
                    BackupSection(
                        title = stringResource(R.string.backup_books),
                        footer = null,
                        onBackup = { booksExporter.launch(booksBackupFileName()) },
                        onRestore = { booksImporter.launch(ImportFileType.HoshiBackup.mimeTypes) },
                        enabled = !state.isBusy,
                    )
                }
                item {
                    BackupSection(
                        title = stringResource(R.string.backup_dictionaries),
                        footer = stringResource(R.string.backup_restore_overwrites),
                        onBackup = { dictionariesExporter.launch(dictionariesBackupFileName()) },
                        onRestore = { dictionariesImporter.launch(ImportFileType.HoshiBackup.mimeTypes) },
                        enabled = !state.isBusy,
                    )
                }
                item {
                    BackupSection(
                        title = stringResource(R.string.backup_ttu_bookdata),
                        footer = stringResource(R.string.backup_ttu_bookdata_description),
                        onBackup = { ttuExporter.launch(ttuBookDataBackupFileName()) },
                        onRestore = { ttuImporter.launch(ImportFileType.TtuBookDataBackup.mimeTypes) },
                        enabled = !state.isBusy,
                        exportImport = true,
                    )
                }
            }
            state.activeOperation?.let { current ->
                HoshiBlockingProgressOverlay(
                    stringResource(current.labelRes),
                )
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Composable
private fun BackupSection(
    title: String,
    footer: String?,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
    enabled: Boolean,
    exportImport: Boolean = false,
) {
    SettingsSection(title = title, footer = footer) {
        SettingsItem(
            leadingContent = { Icon(if (exportImport) HoshiIcons.SaveFile else Icons.Rounded.Save, contentDescription = null) },
            headlineContent = { Text(stringResource(if (exportImport) R.string.action_export else R.string.backup_action_backup)) },
            enabled = enabled,
            onClick = onBackup,
        )
        SettingsItem(
            leadingContent = { Icon(if (exportImport) Icons.Rounded.FileOpen else Icons.Rounded.Restore, contentDescription = null) },
            headlineContent = { Text(stringResource(if (exportImport) R.string.action_import else R.string.backup_action_restore)) },
            enabled = enabled,
            onClick = onRestore,
        )
    }
}
