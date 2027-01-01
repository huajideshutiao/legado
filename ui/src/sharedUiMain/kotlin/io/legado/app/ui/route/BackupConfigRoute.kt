package io.legado.app.ui.route

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.RadioButton
import androidx.compose.material.RadioButtonDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.HelpVersion
import io.legado.app.help.config.LocalConfigKeys
import io.legado.app.help.config.LocalConfigProviders
import io.legado.app.help.config.LocalConfigShared
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.storage.BackupConfigShared
import io.legado.app.help.storage.RestoreMode
import io.legado.app.help.sync.SyncAction
import io.legado.app.help.sync.SyncCategory
import io.legado.app.help.sync.SyncDataTarget
import io.legado.app.help.sync.SyncDirection
import io.legado.app.help.sync.SyncResult
import io.legado.app.help.sync.syncDataTargets
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppCheckbox
import io.legado.app.ui.compose.component.AppDropdownField
import io.legado.app.ui.compose.component.AppSelectorDialog
import io.legado.app.ui.compose.component.AppTextButton
import io.legado.app.ui.compose.component.AppTitleBar
import io.legado.app.ui.compose.component.AppUnderlineTextField
import io.legado.app.ui.compose.component.PasswordOutputTransformation
import io.legado.app.ui.compose.preference.rememberPrefState
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.config.BackupConfigScreen
import io.legado.app.ui.config.BackupConfigScreenModel
import io.legado.app.ui.config.cloudSyncCategoryLabel
import io.legado.app.ui.config.cloudSyncDirectionLabel
import io.legado.app.ui.config.direction
import io.legado.app.ui.config.syncDataTargetLabel
import io.legado.app.ui.config.syncDataTargetSummary
import io.legado.app.ui.dialog.NumberPickerDialog
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.reselectBookSaveDir
import io.legado.app.ui.widget.dialog.HelpDialog
import io.legado.app.ui.widget.dialog.WaitDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.backup_content
import legado.ui.generated.resources.backup_content_all
import legado.ui.generated.resources.backup_content_selected
import legado.ui.generated.resources.backup_no_destination
import legado.ui.generated.resources.backup_restore
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.cloud_history_empty
import legado.ui.generated.resources.cloud_sync_action_history_restore
import legado.ui.generated.resources.cloud_sync_action_sync
import legado.ui.generated.resources.cloud_sync_collapse_success
import legado.ui.generated.resources.cloud_sync_conflict_hint
import legado.ui.generated.resources.cloud_sync_data_title
import legado.ui.generated.resources.cloud_sync_dir_both
import legado.ui.generated.resources.cloud_sync_expand_success
import legado.ui.generated.resources.cloud_sync_manual_config
import legado.ui.generated.resources.cloud_sync_manual_overwrite_cloud
import legado.ui.generated.resources.cloud_sync_manual_overwrite_local
import legado.ui.generated.resources.cloud_sync_overwrite_cloud_confirm
import legado.ui.generated.resources.cloud_sync_overwrite_local_confirm
import legado.ui.generated.resources.cloud_sync_prefer_local
import legado.ui.generated.resources.cloud_sync_prefer_remote
import legado.ui.generated.resources.cloud_sync_results_summary
import legado.ui.generated.resources.cloud_sync_results_title
import legado.ui.generated.resources.help
import legado.ui.generated.resources.ic_help
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.restore_ignore
import legado.ui.generated.resources.restore_mode_merge
import legado.ui.generated.resources.restore_mode_merge_summary
import legado.ui.generated.resources.restore_mode_overwrite
import legado.ui.generated.resources.restore_mode_overwrite_summary
import legado.ui.generated.resources.restore_mode_title
import legado.ui.generated.resources.select_restore_file
import legado.ui.generated.resources.set_local_password
import legado.ui.generated.resources.set_local_password_summary
import legado.ui.generated.resources.unlimited
import legado.ui.generated.resources.web_dav_account_s
import legado.ui.generated.resources.web_dav_pw_s
import legado.ui.generated.resources.web_dav_url_s
import legado.ui.generated.resources.webdav_max_backup_count_keep
import legado.ui.generated.resources.webdav_max_backup_count_off
import legado.ui.generated.resources.webdav_max_backup_count_t
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

private val bookSourceTarget = SyncDataTarget.Category(SyncCategory.BOOK_SOURCE)
private val sourceLoginTarget = SyncDataTarget.Category(SyncCategory.SOURCE_LOGIN)

@Composable
fun BackupConfigRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val appConfig = remember { AppConfigProviders.get() }
    val platform = remember { PlatformCapabilityProviders.get() }

    val webDavUrlSStr = stringResource(Res.string.web_dav_url_s)
    val webDavAccountSStr = stringResource(Res.string.web_dav_account_s)
    val webDavPwSStr = stringResource(Res.string.web_dav_pw_s)
    val noBackupDestinationWarning = stringResource(Res.string.backup_no_destination)
    val bookSaveDirPref by rememberPrefState(PreferKey.defaultBookTreeUri) {
        it.getStringOrNull(PreferKey.defaultBookTreeUri)
    }
    val webDavUrlSummary by rememberPrefState(PreferKey.webDavUrl) {
        appConfig.webDavUrl.ifBlank { webDavUrlSStr }
    }
    val webDavAccountSummary by rememberPrefState(PreferKey.webDavAccount) {
        appConfig.webDavAccount.ifBlank { webDavAccountSStr }
    }
    val webDavPasswordSummary by rememberPrefState(PreferKey.webDavPassword) {
        val pw = it.getString(PreferKey.webDavPassword)
        if (pw.isEmpty()) webDavPwSStr else "*".repeat(pw.length)
    }
    val webDavDirSummary by rememberPrefState(PreferKey.webDavDir) {
        appConfig.webDavDir
    }

    val titleStr = stringResource(Res.string.backup_restore)
    val okStr = stringResource(Res.string.ok)
    val cancelStr = stringResource(Res.string.cancel)

    val webDavMaxBackupCountPref by rememberPrefState(PreferKey.webDavMaxBackupCount) {
        it.getInt(PreferKey.webDavMaxBackupCount, -1)
    }
    val unlimitedStr = stringResource(Res.string.unlimited)
    val webDavMaxBackupCountSummary = when {
        webDavMaxBackupCountPref < 0 -> unlimitedStr
        webDavMaxBackupCountPref == 0 -> stringResource(Res.string.webdav_max_backup_count_off)
        else -> stringResource(Res.string.webdav_max_backup_count_keep, webDavMaxBackupCountPref)
    }
    val backupExcludePref by rememberPrefState(PreferKey.backupExclude) {
        it.getString(PreferKey.backupExclude)
    }
    val excludedBackupCategoryKeys = remember(backupExcludePref) {
        BackupConfigShared.excludedBackupCategories()
    }
    val selectedBackupCategoryCount =
        syncDataTargets.count { it.key !in excludedBackupCategoryKeys }
    val backupContentTitleStr = stringResource(Res.string.backup_content)
    val backupContentAllStr = stringResource(Res.string.backup_content_all)
    val backupContentSelectedStr = stringResource(
        Res.string.backup_content_selected,
        selectedBackupCategoryCount,
        syncDataTargets.size,
    )
    val backupContentSummary =
        if (selectedBackupCategoryCount == syncDataTargets.size) backupContentAllStr
        else backupContentSelectedStr

    var showHelpDialog by remember { mutableStateOf(false) }
    var showRestoreIgnore by remember { mutableStateOf(false) }
    var showMaxBackupCountDialog by remember { mutableStateOf(false) }
    var showLocalPasswordDialog by remember { mutableStateOf(false) }
    var showBackupContentDialog by remember { mutableStateOf(false) }
    var pendingDangerAction by remember { mutableStateOf<SyncAction?>(null) }

    val screenModel = screenModelStore.getOrCreateTyped(entry) {
        BackupConfigScreenModel()
    }
    DisposableEffect(screenModel) {
        onDispose {
            screenModel.dismissManualSync()
            screenModel.dismissSyncData()
            screenModel.dismissHistoryEmptyPrompt()
            screenModel.dismissHistorySelector()
            screenModel.dismissRestoreMode()
            screenModel.dismissResults()
        }
    }
    val state by screenModel.state.collectAsState()

    LaunchedEffect(Unit) {
        val local = LocalConfigProviders.get()
        val isLastHelp = LocalConfigShared.isLastVersion(
            lastVersion = HelpVersion.backupHelp,
            versionKey = LocalConfigKeys.backupHelpVersion,
            firstOpenKey = LocalConfigKeys.firstBackup,
            getInt = local::getInt,
            getBoolean = local::getBoolean,
            putInt = local::putInt,
        )
        if (!isLastHelp) showHelpDialog = true
    }

    LaunchedEffect(webDavUrlSummary, webDavAccountSummary, webDavDirSummary) {
        screenModel.refreshDirections()
    }

    Column(Modifier.fillMaxSize()) {
        AppTitleBar(
            title = titleStr,
            onBack = { navigator.pop() },
            actions = {
                IconButton(onClick = { showHelpDialog = true }) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_help),
                        contentDescription = stringResource(Res.string.help),
                        tint = AppTheme.colors.primaryText,
                    )
                }
            },
        )
        BackupConfigScreen(
            state = state,
            webDavUrlSummary = webDavUrlSummary,
            webDavAccountSummary = webDavAccountSummary,
            webDavPasswordSummary = webDavPasswordSummary,
            webDavDirSummary = webDavDirSummary,
            webDavMaxBackupCountSummary = webDavMaxBackupCountSummary,
            backupContentSummary = backupContentSummary,
            bookSaveDirWarning = if (bookSaveDirPref.isNullOrBlank()) noBackupDestinationWarning else null,
            onBookSaveDirPick = {
                screenModel.scope.launch { reselectBookSaveDir(currentCoroutineContext()[Job]) }
            },
            onWebDavConfigChanged = { screenModel.onWebDavConfigChanged() },
            onWebDavMaxBackupCount = { showMaxBackupCountDialog = true },
            onRestoreIgnore = { showRestoreIgnore = true },
            onBackupContent = { showBackupContentDialog = true },
            onSetLocalPassword = { showLocalPasswordDialog = true },
            onOpenSyncData = { screenModel.requestSyncData() },
            onManualSync = { screenModel.requestManualSync() },
            onBackupLocalZip = { screenModel.backupLocalZip() },
            onRestoreLocalZip = { screenModel.pickLocalZipRestore() },
            onOpenHistoryRestore = { screenModel.openHistoryRestore() },
        )
    }

    if (showRestoreIgnore) {
        val titles = remember { BackupConfigShared.ignoreTitle.toList() }
        val keys = remember { BackupConfigShared.ignoreKeys.toList() }
        var draft by remember {
            mutableStateOf(List(keys.size) { BackupConfigShared.ignoreConfig[keys[it]] ?: false })
        }
        AppAlertDialog(
            onDismissRequest = { showRestoreIgnore = false },
            title = stringResource(Res.string.restore_ignore),
            okButton = AlertButton(text = okStr) {
                keys.forEachIndexed { index, key ->
                    BackupConfigShared.ignoreConfig[key] = draft[index]
                }
                BackupConfigShared.saveIgnoreConfig()
            },
            cancelButton = AlertButton(text = cancelStr),
        ) {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                titles.forEachIndexed { index, title ->
                    val checked = draft[index]
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checked,
                                role = Role.Checkbox,
                                onValueChange = { newValue ->
                                    draft = draft.toMutableList().apply { this[index] = newValue }
                                },
                            )
                            .padding(
                                horizontal = DesignTokens.spacingDefault,
                                vertical = DesignTokens.spacingDefault,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.spacingMd),
                    ) {
                        AppCheckbox(checked = checked, onCheckedChange = null)
                        Text(
                            text = title,
                            color = AppTheme.colors.primaryText,
                            fontSize = 16.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    state.busyMessage?.let { msg ->
        WaitDialog(
            visible = true,
            message = msg,
            onDismissRequest = { screenModel.cancelTask() },
        )
    }

    state.historyNames?.let { names ->
        AppSelectorDialog(
            onDismissRequest = { screenModel.dismissHistorySelector() },
            title = stringResource(Res.string.select_restore_file),
            items = names,
            onItemSelected = { index -> screenModel.selectHistoryName(index) },
        )
    }

    if (state.historyEmptyPrompt) {
        AppAlertDialog(
            onDismissRequest = { screenModel.dismissHistoryEmptyPrompt() },
            title = stringResource(Res.string.cloud_sync_action_history_restore),
            okButton = AlertButton(text = okStr) {
                screenModel.confirmHistoryEmptyLocal()
            },
            cancelButton = AlertButton(text = cancelStr),
        ) {
            Text(
                text = stringResource(Res.string.cloud_history_empty),
                color = AppTheme.colors.primaryText,
            )
        }
    }

    if (state.manualSyncPicker) {
        val options = listOf(
            SyncAction.SYNC to stringResource(Res.string.cloud_sync_manual_config),
            SyncAction.BOTH to stringResource(Res.string.cloud_sync_dir_both),
            SyncAction.OVERWRITE to stringResource(Res.string.cloud_sync_manual_overwrite_cloud),
            SyncAction.RESTORE to stringResource(Res.string.cloud_sync_manual_overwrite_local),
        )
        AppAlertDialog(
            onDismissRequest = { screenModel.dismissManualSync() },
            title = stringResource(Res.string.cloud_sync_action_sync),
            cancelButton = AlertButton(text = cancelStr),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { (action, label) ->
                    val dangerous = action == SyncAction.OVERWRITE || action == SyncAction.RESTORE
                    Text(
                        text = label,
                        color = if (dangerous) DesignTokens.arcoDanger else AppTheme.colors.primaryText,
                        fontSize = 16.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (dangerous) {
                                    screenModel.dismissManualSync()
                                    pendingDangerAction = action
                                } else {
                                    screenModel.confirmManualSync(action)
                                }
                            }
                            .padding(vertical = 14.dp),
                    )
                }
            }
        }
    }

    pendingDangerAction?.let { action ->
        val isOverwriteCloud = action == SyncAction.OVERWRITE
        val categoryLabels = SyncCategory.entries
            .filter { it in state.selectedCategories }
            .map { cloudSyncCategoryLabel(it) }
            .joinToString("、")
        AppAlertDialog(
            onDismissRequest = { pendingDangerAction = null },
            title = stringResource(
                if (isOverwriteCloud) Res.string.cloud_sync_manual_overwrite_cloud
                else Res.string.cloud_sync_manual_overwrite_local
            ),
        ) {
            Column {
                Text(
                    text = stringResource(
                        if (isOverwriteCloud) Res.string.cloud_sync_overwrite_cloud_confirm
                        else Res.string.cloud_sync_overwrite_local_confirm,
                        categoryLabels,
                    ),
                    color = AppTheme.colors.primaryText,
                    fontSize = 15.sp,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(
                            horizontal = DesignTokens.spacingDefault,
                            vertical = DesignTokens.spacingDefault,
                        ),
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(AppTheme.colors.fillet),
                    horizontalArrangement = Arrangement.End,
                ) {
                    AppTextButton(
                        text = cancelStr,
                        color = AppTheme.colors.secondaryText,
                        onClick = { pendingDangerAction = null },
                    )
                    AppTextButton(
                        text = okStr,
                        color = DesignTokens.arcoDanger,
                        onClick = {
                            pendingDangerAction = null
                            screenModel.confirmManualSync(action)
                        },
                    )
                }
            }
        }
    }

    state.draftSelection?.let { draftSelection ->
        val bookSourceSelected = draftSelection[SyncCategory.BOOK_SOURCE]?.enabled == true
        AppAlertDialog(
            onDismissRequest = { screenModel.dismissSyncData() },
            title = stringResource(Res.string.cloud_sync_data_title),
            okButton = AlertButton(
                text = okStr,
                enabled = !state.isBusy,
                onClick = { screenModel.confirmSyncData() },
            ),
            cancelButton = AlertButton(text = cancelStr, enabled = !state.isBusy),
        ) {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                syncDataTargets.forEach { dataTarget ->
                    val isLogin = dataTarget == sourceLoginTarget
                    val item = draftSelection[dataTarget.categories.first()]
                    SyncTargetRow(
                        dataTarget = dataTarget,
                        selected = item?.enabled == true,
                        enabled = !state.isBusy && (!isLogin || bookSourceSelected),
                        onCheckedChange = {
                            screenModel.setDraftDataTargetEnabled(dataTarget, it)
                        },
                        direction = item?.direction ?: SyncDirection.BOTH,
                        onDirectionSelect = {
                            screenModel.setDraftDataTargetDirection(dataTarget, it)
                        },
                    )
                }
            }
        }
    }

    if (state.results != null || state.globalError != null) {
        val items = state.results.orEmpty()
        val shelfConflict = items.any { it.category == SyncCategory.BOOKSHELF && it.conflict }
        fun priorityOf(item: SyncResult): Int = when {
            item.failed -> 0
            item.conflict -> 1
            shelfConflict && item.category == SyncCategory.PROGRESS && !item.failed && !item.conflict -> 2
            else -> 3
        }
        val sortedItems = items.sortedBy { priorityOf(it) }
        val attentionItems = sortedItems.filter { priorityOf(it) < 3 }
        val successItems = sortedItems.filter { priorityOf(it) == 3 }
        var successExpanded by remember { mutableStateOf(false) }

        AppAlertDialog(
            onDismissRequest = { screenModel.dismissResults() },
            title = stringResource(Res.string.cloud_sync_results_title),
            okButton = AlertButton(
                text = okStr,
                enabled = !state.isBusy,
                onClick = { screenModel.dismissResults() },
            ),
        ) {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                state.globalError?.let { error ->
                    Text(
                        text = error,
                        color = DesignTokens.arcoDanger,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(DesignTokens.spacingDefault),
                    )
                }
                if (items.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            Res.string.cloud_sync_results_summary,
                            items.size,
                            successItems.size,
                            attentionItems.size,
                        ),
                        color = AppTheme.colors.primaryText,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = DesignTokens.spacingDefault),
                    )
                }
                if (items.any { it.conflict }) {
                    Text(
                        text = stringResource(Res.string.cloud_sync_conflict_hint),
                        color = AppTheme.colors.secondaryText,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(DesignTokens.spacingDefault),
                    )
                }
                attentionItems.forEach { item ->
                    SyncResultRow(
                        item = item,
                        direction = if (item.forceBoth) SyncDirection.BOTH
                        else state.directions[item.category] ?: SyncDirection.OFF,
                        enabled = !state.isBusy,
                        onResolve = { preferLocal ->
                            screenModel.resolveConflict(item.category, preferLocal, item.forceBoth)
                        },
                    )
                }
                if (successItems.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            if (successExpanded) Res.string.cloud_sync_collapse_success
                            else Res.string.cloud_sync_expand_success,
                            successItems.size,
                        ),
                        color = if (state.isBusy) AppTheme.colors.secondaryText else AppTheme.colors.accent,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.isBusy) { successExpanded = !successExpanded }
                            .padding(DesignTokens.spacingDefault),
                    )
                    if (successExpanded) {
                        successItems.forEach { item ->
                            SyncResultRow(
                                item = item,
                                direction = SyncDirection.OFF,
                                enabled = !state.isBusy,
                                onResolve = {},
                            )
                        }
                    }
                }
            }
        }
    }

    if (showLocalPasswordDialog) {
        var password by remember { mutableStateOf("") }
        AppAlertDialog(
            onDismissRequest = { showLocalPasswordDialog = false },
            title = stringResource(Res.string.set_local_password),
            message = stringResource(Res.string.set_local_password_summary),
            okButton = AlertButton(text = okStr) {
                platform.setLocalPassword(password)
            },
            cancelButton = AlertButton(text = cancelStr),
        ) {
            AppUnderlineTextField(
                value = password,
                onValueChange = { password = it },
                singleLine = true,
                visualTransformation = PasswordOutputTransformation,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (showMaxBackupCountDialog) {
        NumberPickerDialog(
            title = stringResource(Res.string.webdav_max_backup_count_t),
            value = if (webDavMaxBackupCountPref < 0) 5 else webDavMaxBackupCountPref,
            range = 0..30,
            neutralButtonText = unlimitedStr,
            onNeutral = {
                PreferenceProviders.get().putInt(PreferKey.webDavMaxBackupCount, -1)
                showMaxBackupCountDialog = false
            },
            onConfirm = { PreferenceProviders.get().putInt(PreferKey.webDavMaxBackupCount, it) },
            onDismiss = { showMaxBackupCountDialog = false },
        )
    }

    if (showBackupContentDialog) {
        var selected by remember {
            mutableStateOf(syncDataTargets.filter { BackupConfigShared.isBackupCategoryEnabled(it) }.toSet())
        }
        val bookSourceSelected = bookSourceTarget in selected
        AppAlertDialog(
            onDismissRequest = { showBackupContentDialog = false },
            title = backupContentTitleStr,
            okButton = AlertButton(
                text = okStr,
                enabled = selected.isNotEmpty(),
                onClick = {
                    val excluded = syncDataTargets
                        .filterNot { it in selected }
                        .map { it.key }
                        .toSet()
                    BackupConfigShared.setExcludedBackupCategories(excluded)
                },
            ),
            cancelButton = AlertButton(text = cancelStr),
        ) {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                syncDataTargets.forEach { dataTarget ->
                    val isLogin = dataTarget == sourceLoginTarget
                    SyncTargetRow(
                        dataTarget = dataTarget,
                        selected = dataTarget in selected,
                        enabled = !isLogin || bookSourceSelected,
                        onCheckedChange = { checked ->
                            val next = selected.toMutableSet()
                            if (checked) next.add(dataTarget) else next.remove(dataTarget)
                            if (!checked && dataTarget == bookSourceTarget) {
                                next.remove(sourceLoginTarget)
                            }
                            selected = next
                        },
                    )
                }
            }
        }
    }

    state.pendingRestore?.let {
        val restoreModeTitle = stringResource(Res.string.restore_mode_title)
        val mergeTitle = stringResource(Res.string.restore_mode_merge)
        val mergeSummary = stringResource(Res.string.restore_mode_merge_summary)
        val overwriteTitle = stringResource(Res.string.restore_mode_overwrite)
        val overwriteSummary = stringResource(Res.string.restore_mode_overwrite_summary)
        AppAlertDialog(
            onDismissRequest = { screenModel.dismissRestoreMode() },
            title = restoreModeTitle,
            okButton = AlertButton(text = okStr) {
                screenModel.confirmRestore()
            },
            cancelButton = AlertButton(text = cancelStr),
        ) {
            Column(Modifier.selectableGroup()) {
                RestoreModeOptionRow(
                    title = mergeTitle,
                    summary = mergeSummary,
                    selected = state.restoreMode == RestoreMode.MERGE,
                    onClick = { screenModel.setRestoreMode(RestoreMode.MERGE) },
                )
                RestoreModeOptionRow(
                    title = overwriteTitle,
                    summary = overwriteSummary,
                    selected = state.restoreMode == RestoreMode.OVERWRITE,
                    onClick = { screenModel.setRestoreMode(RestoreMode.OVERWRITE) },
                )
            }
        }
    }

    if (showHelpDialog) {
        HelpDialog(fileName = "webDavHelp", onDismiss = { showHelpDialog = false })
    }
}

@Composable
private fun SyncTargetRow(
    dataTarget: SyncDataTarget,
    selected: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    direction: SyncDirection? = null,
    onDirectionSelect: ((SyncDirection) -> Unit)? = null,
) {
    val colors = AppTheme.colors
    val isSubordinate = dataTarget == sourceLoginTarget
    val label = syncDataTargetLabel(dataTarget)
    val summary = syncDataTargetSummary(dataTarget)
    val currentDirection = direction ?: SyncDirection.BOTH
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .toggleable(
                    value = selected,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = onCheckedChange,
                )
                .padding(
                    start = if (isSubordinate) DesignTokens.spacingXl else DesignTokens.spacingDefault,
                    end = DesignTokens.spacingXs,
                    top = DesignTokens.spacingDefault,
                    bottom = DesignTokens.spacingDefault,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppCheckbox(checked = selected, onCheckedChange = null, enabled = enabled)
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = DesignTokens.spacingMd, end = DesignTokens.spacingXs),
            ) {
                Text(
                    text = label,
                    color = if (enabled) colors.primaryText else colors.secondaryText,
                    fontSize = 16.sp,
                )
                if (summary != null) {
                    Text(text = summary, color = colors.secondaryText, fontSize = 13.sp)
                }
            }
        }
        if (onDirectionSelect != null) {
            val directionOptions = listOf(SyncDirection.PUSH, SyncDirection.PULL, SyncDirection.BOTH)
            val directionLabels = directionOptions.map { cloudSyncDirectionLabel(it) }
            val directionDescription = "$label · ${cloudSyncDirectionLabel(currentDirection)}"
            AppDropdownField(
                options = directionLabels,
                selectedIndex = directionOptions.indexOf(currentDirection),
                onSelect = { index ->
                    directionOptions.getOrNull(index)?.let { onDirectionSelect(it) }
                },
                enabled = enabled,
                modifier = Modifier
                    .semantics(mergeDescendants = true) {
                        contentDescription = directionDescription
                    }
                    .padding(end = DesignTokens.spacingDefault),
            )
        }
    }
}

@Composable
private fun SyncResultRow(
    item: SyncResult,
    direction: SyncDirection,
    enabled: Boolean,
    onResolve: (Boolean) -> Unit,
) {
    val colors = AppTheme.colors
    val canPreferLocal = direction == SyncDirection.PUSH || direction == SyncDirection.BOTH
    val canPreferRemote = direction == SyncDirection.PULL || direction == SyncDirection.BOTH
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = DesignTokens.spacingDefault, vertical = DesignTokens.spacingXs),
    ) {
        Text(
            text = cloudSyncCategoryLabel(item.category),
            color = if (item.failed) DesignTokens.arcoDanger else colors.primaryText,
            fontSize = 15.sp,
        )
        Text(
            text = item.message,
            color = if (item.failed) DesignTokens.arcoDanger else colors.secondaryText,
            fontSize = 13.sp,
        )
        if (item.conflict && (canPreferLocal || canPreferRemote)) {
            if (canPreferLocal) {
                AppTextButton(
                    text = stringResource(Res.string.cloud_sync_prefer_local),
                    enabled = enabled,
                    onClick = { onResolve(true) },
                )
            }
            if (canPreferRemote) {
                AppTextButton(
                    text = stringResource(Res.string.cloud_sync_prefer_remote),
                    enabled = enabled,
                    onClick = { onResolve(false) },
                )
            }
        }
    }
}

@Composable
private fun RestoreModeOptionRow(
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = DesignTokens.spacingMd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.spacingMd),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = colors.accent,
                unselectedColor = colors.secondaryText,
            ),
        )
        Column(Modifier.weight(1f)) {
            Text(title, color = colors.primaryText, fontSize = 16.sp)
            Text(
                summary,
                color = colors.secondaryText,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = DesignTokens.spacingDefault),
            )
        }
    }
}
