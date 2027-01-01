package io.legado.app.ui.config

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.sync.SyncCategory
import io.legado.app.help.sync.SyncDataTarget
import io.legado.app.help.sync.SyncDirection
import io.legado.app.help.sync.SyncGroup
import io.legado.app.help.sync.syncDataTargets
import io.legado.app.ui.compose.preference.PreferenceScreen
import io.legado.app.ui.compose.preference.editTextPreference
import io.legado.app.ui.compose.preference.preference
import io.legado.app.ui.compose.preference.preferenceCategory
import io.legado.app.ui.compose.preference.rememberPrefState
import io.legado.app.ui.compose.preference.switchPreference
import io.legado.app.ui.compose.theme.AppTheme
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.backup_and_restore
import legado.ui.generated.resources.backup_content
import legado.ui.generated.resources.book_tree_uri_t
import legado.ui.generated.resources.cloud_sync_action_history_restore
import legado.ui.generated.resources.cloud_sync_action_history_restore_summary
import legado.ui.generated.resources.cloud_sync_action_sync
import legado.ui.generated.resources.cloud_sync_cat_book_source
import legado.ui.generated.resources.cloud_sync_cat_bookmark
import legado.ui.generated.resources.cloud_sync_cat_bookshelf
import legado.ui.generated.resources.cloud_sync_cat_dict_rule
import legado.ui.generated.resources.cloud_sync_cat_http_tts
import legado.ui.generated.resources.cloud_sync_cat_keyboard_assists
import legado.ui.generated.resources.cloud_sync_cat_keyword_highlight
import legado.ui.generated.resources.cloud_sync_cat_progress
import legado.ui.generated.resources.cloud_sync_cat_read_config
import legado.ui.generated.resources.cloud_sync_cat_read_record
import legado.ui.generated.resources.cloud_sync_cat_replace_rule
import legado.ui.generated.resources.cloud_sync_cat_search_history
import legado.ui.generated.resources.cloud_sync_cat_servers
import legado.ui.generated.resources.cloud_sync_cat_settings
import legado.ui.generated.resources.cloud_sync_cat_source_filter_rule
import legado.ui.generated.resources.cloud_sync_cat_source_login
import legado.ui.generated.resources.cloud_sync_cat_source_sub
import legado.ui.generated.resources.cloud_sync_cat_txt_toc_rule
import legado.ui.generated.resources.cloud_sync_cat_theme_config
import legado.ui.generated.resources.cloud_sync_cat_upload_rule
import legado.ui.generated.resources.cloud_sync_data_config
import legado.ui.generated.resources.cloud_sync_data_none
import legado.ui.generated.resources.cloud_sync_data_reading
import legado.ui.generated.resources.cloud_sync_data_rules
import legado.ui.generated.resources.cloud_sync_data_source_login
import legado.ui.generated.resources.cloud_sync_data_sources
import legado.ui.generated.resources.cloud_sync_data_title
import legado.ui.generated.resources.cloud_sync_dir_both
import legado.ui.generated.resources.cloud_sync_dir_off
import legado.ui.generated.resources.cloud_sync_dir_pull
import legado.ui.generated.resources.cloud_sync_dir_push
import legado.ui.generated.resources.cloud_sync_group_title
import legado.ui.generated.resources.local_zip_backup_s
import legado.ui.generated.resources.local_zip_backup_t
import legado.ui.generated.resources.restore_ignore
import legado.ui.generated.resources.restore_ignore_summary
import legado.ui.generated.resources.set_local_password
import legado.ui.generated.resources.set_local_password_summary
import legado.ui.generated.resources.sub_dir
import legado.ui.generated.resources.sync_book_progress_plus_s
import legado.ui.generated.resources.sync_book_progress_plus_t
import legado.ui.generated.resources.sync_high_frequency_s
import legado.ui.generated.resources.sync_high_frequency_t
import legado.ui.generated.resources.sync_target_summary_config
import legado.ui.generated.resources.sync_target_summary_reading
import legado.ui.generated.resources.sync_target_summary_rules
import legado.ui.generated.resources.sync_target_summary_source_login
import legado.ui.generated.resources.sync_target_summary_sources
import legado.ui.generated.resources.sync_webdav_books_s
import legado.ui.generated.resources.sync_webdav_books_t
import legado.ui.generated.resources.web_dav_account
import legado.ui.generated.resources.web_dav_pw
import legado.ui.generated.resources.web_dav_set
import legado.ui.generated.resources.web_dav_url
import legado.ui.generated.resources.webdav_max_backup_count_t
import org.jetbrains.compose.resources.stringResource

@Composable
fun BackupConfigScreen(
    state: BackupConfigUiState,
    webDavUrlSummary: String,
    webDavAccountSummary: String,
    webDavPasswordSummary: String,
    webDavDirSummary: String,
    webDavMaxBackupCountSummary: String,
    backupContentSummary: String,
    bookSaveDirWarning: String? = null,
    onBookSaveDirPick: () -> Unit,
    onWebDavConfigChanged: () -> Unit,
    onWebDavMaxBackupCount: () -> Unit,
    onRestoreIgnore: () -> Unit,
    onBackupContent: () -> Unit,
    onSetLocalPassword: () -> Unit,
    onOpenSyncData: () -> Unit,
    onManualSync: () -> Unit,
    onBackupLocalZip: () -> Unit,
    onRestoreLocalZip: () -> Unit,
    onOpenHistoryRestore: () -> Unit,
    editDialogWidthFraction: Float = 1f,
) {
    val autoSyncEnabled by rememberPrefState(PreferKey.syncBookProgress) {
        it.getBoolean(PreferKey.syncBookProgress, true)
    }
    val ready = state.directions.isNotEmpty()
    val selectedDataLabels = ArrayList<String>()
    for (dataTarget in syncDataTargets) {
        if (dataTarget.direction(state.directions) != SyncDirection.OFF) {
            selectedDataLabels.add(syncDataTargetLabel(dataTarget))
        }
    }
    val syncDataSummary = if (selectedDataLabels.isEmpty()) {
        stringResource(Res.string.cloud_sync_data_none)
    } else {
        selectedDataLabels.joinToString("、")
    }

    val webDavSetTitle = stringResource(Res.string.web_dav_set)
    val webDavUrlTitle = stringResource(Res.string.web_dav_url)
    val webDavAccountTitle = stringResource(Res.string.web_dav_account)
    val webDavPwTitle = stringResource(Res.string.web_dav_pw)
    val subDirTitle = stringResource(Res.string.sub_dir)
    val highFrequencySyncTitle = stringResource(Res.string.sync_high_frequency_t)
    val highFrequencySyncSummary = stringResource(Res.string.sync_high_frequency_s)
    val progressPlusTitle = stringResource(Res.string.sync_book_progress_plus_t)
    val progressPlusSummary = stringResource(Res.string.sync_book_progress_plus_s)
    val webDavBooksTitle = stringResource(Res.string.sync_webdav_books_t)
    val webDavBooksSummary = stringResource(Res.string.sync_webdav_books_s)
    val cloudSyncGroupTitle = stringResource(Res.string.cloud_sync_group_title)
    val syncDataTitle = stringResource(Res.string.cloud_sync_data_title)
    val syncActionTitle = stringResource(Res.string.cloud_sync_action_sync)
    val historyActionTitle = stringResource(Res.string.cloud_sync_action_history_restore)
    val historyActionSummary = stringResource(Res.string.cloud_sync_action_history_restore_summary)
    val backupAndRestoreTitle = stringResource(Res.string.backup_and_restore)
    val bookTreeTitle = stringResource(Res.string.book_tree_uri_t)
    val localZipBackupTitle = stringResource(Res.string.local_zip_backup_t)
    val localZipBackupSummary = stringResource(Res.string.local_zip_backup_s)
    val restoreIgnoreTitle = stringResource(Res.string.restore_ignore)
    val restoreIgnoreSummary = stringResource(Res.string.restore_ignore_summary)
    val localPasswordTitle = stringResource(Res.string.set_local_password)
    val localPasswordSummary = stringResource(Res.string.set_local_password_summary)
    val backupContentTitle = stringResource(Res.string.backup_content)
    val maxBackupCountTitle = stringResource(Res.string.webdav_max_backup_count_t)

    AppTheme {
        PreferenceScreen {
            preferenceCategory(webDavSetTitle)
            editTextPreference(
                prefKey = PreferKey.webDavUrl,
                title = webDavUrlTitle,
                summary = webDavUrlSummary,
                widthFraction = editDialogWidthFraction,
                onValueChange = { onWebDavConfigChanged() },
            )
            editTextPreference(
                prefKey = PreferKey.webDavAccount,
                title = webDavAccountTitle,
                summary = webDavAccountSummary,
                widthFraction = editDialogWidthFraction,
                onValueChange = { onWebDavConfigChanged() },
            )
            editTextPreference(
                prefKey = PreferKey.webDavPassword,
                title = webDavPwTitle,
                summary = webDavPasswordSummary,
                isPassword = true,
                widthFraction = editDialogWidthFraction,
                onValueChange = { onWebDavConfigChanged() },
            )
            editTextPreference(
                prefKey = PreferKey.webDavDir,
                title = subDirTitle,
                summary = webDavDirSummary,
                defaultValue = AppConfigProviders.get().webDavDir,
                widthFraction = editDialogWidthFraction,
                onValueChange = { onWebDavConfigChanged() },
            )

            preferenceCategory(cloudSyncGroupTitle)
            preference(
                title = syncDataTitle,
                summary = syncDataSummary,
                enabled = ready,
                onClick = onOpenSyncData,
            )
            preference(
                title = syncActionTitle,
                enabled = ready,
                onClick = onManualSync,
            )
            switchPreference(
                prefKey = PreferKey.syncBookProgress,
                title = highFrequencySyncTitle,
                summary = highFrequencySyncSummary,
                defaultValue = true,
                enabled = ready,
            )
            switchPreference(
                prefKey = PreferKey.syncBookProgressPlus,
                title = progressPlusTitle,
                summary = progressPlusSummary,
                defaultValue = false,
                enabled = ready && autoSyncEnabled,
            )
            switchPreference(
                prefKey = PreferKey.syncWebDavBooks,
                title = webDavBooksTitle,
                summary = webDavBooksSummary,
                defaultValue = false,
            )

            preferenceCategory(backupAndRestoreTitle)
            preference(
                title = localPasswordTitle,
                summary = localPasswordSummary,
                onClick = onSetLocalPassword,
            )
            preference(
                title = backupContentTitle,
                summary = backupContentSummary,
                onClick = onBackupContent,
            )
            bookSaveDirWarning?.let { warning ->
                preference(
                    title = bookTreeTitle,
                    summary = warning,
                    onClick = onBookSaveDirPick,
                )
            }
            preference(
                title = localZipBackupTitle,
                summary = localZipBackupSummary,
                onClick = onBackupLocalZip,
            )
            preference(
                title = historyActionTitle,
                summary = historyActionSummary,
                onClick = onOpenHistoryRestore,
                onLongClick = onRestoreLocalZip,
            )
            preference(
                title = restoreIgnoreTitle,
                summary = restoreIgnoreSummary,
                onClick = onRestoreIgnore,
            )
            preference(
                title = maxBackupCountTitle,
                summary = webDavMaxBackupCountSummary,
                onClick = onWebDavMaxBackupCount,
            )
        }
    }
}

@Composable
internal fun cloudSyncCategoryLabel(category: SyncCategory): String = when (category) {
    SyncCategory.BOOKSHELF -> stringResource(Res.string.cloud_sync_cat_bookshelf)
    SyncCategory.BOOK_SOURCE -> stringResource(Res.string.cloud_sync_cat_book_source)
    SyncCategory.SOURCE_LOGIN -> stringResource(Res.string.cloud_sync_cat_source_login)
    SyncCategory.BOOKMARK -> stringResource(Res.string.cloud_sync_cat_bookmark)
    SyncCategory.KEYWORD_HIGHLIGHT -> stringResource(Res.string.cloud_sync_cat_keyword_highlight)
    SyncCategory.PROGRESS -> stringResource(Res.string.cloud_sync_cat_progress)
    SyncCategory.READ_RECORD -> stringResource(Res.string.cloud_sync_cat_read_record)
    SyncCategory.REPLACE_RULE -> stringResource(Res.string.cloud_sync_cat_replace_rule)
    SyncCategory.SOURCE_FILTER_RULE -> stringResource(Res.string.cloud_sync_cat_source_filter_rule)
    SyncCategory.TXT_TOC_RULE -> stringResource(Res.string.cloud_sync_cat_txt_toc_rule)
    SyncCategory.SOURCE_SUB -> stringResource(Res.string.cloud_sync_cat_source_sub)
    SyncCategory.DICT_RULE -> stringResource(Res.string.cloud_sync_cat_dict_rule)
    SyncCategory.HTTP_TTS -> stringResource(Res.string.cloud_sync_cat_http_tts)
    SyncCategory.KEYBOARD_ASSISTS -> stringResource(Res.string.cloud_sync_cat_keyboard_assists)
    SyncCategory.SEARCH_HISTORY -> stringResource(Res.string.cloud_sync_cat_search_history)
    SyncCategory.READ_CONFIG -> stringResource(Res.string.cloud_sync_cat_read_config)
    SyncCategory.THEME_CONFIG -> stringResource(Res.string.cloud_sync_cat_theme_config)
    SyncCategory.SETTINGS -> stringResource(Res.string.cloud_sync_cat_settings)
    SyncCategory.UPLOAD_RULE -> stringResource(Res.string.cloud_sync_cat_upload_rule)
    SyncCategory.SERVERS -> stringResource(Res.string.cloud_sync_cat_servers)
}

@Composable
internal fun syncDataTargetLabel(dataTarget: SyncDataTarget): String = when (dataTarget) {
    is SyncDataTarget.Group -> when (dataTarget.group) {
        SyncGroup.READING -> stringResource(Res.string.cloud_sync_data_reading)
        SyncGroup.SOURCES -> stringResource(Res.string.cloud_sync_data_sources)
        SyncGroup.RULES -> stringResource(Res.string.cloud_sync_data_rules)
        SyncGroup.CONFIG -> stringResource(Res.string.cloud_sync_data_config)
    }
    is SyncDataTarget.Category -> when (dataTarget.category) {
        SyncCategory.BOOK_SOURCE -> stringResource(Res.string.cloud_sync_data_sources)
        SyncCategory.SOURCE_LOGIN -> stringResource(Res.string.cloud_sync_data_source_login)
        else -> cloudSyncCategoryLabel(dataTarget.category)
    }
}

@Composable
internal fun syncDataTargetSummary(dataTarget: SyncDataTarget): String? = when (dataTarget) {
    is SyncDataTarget.Group -> when (dataTarget.group) {
        SyncGroup.READING -> stringResource(Res.string.sync_target_summary_reading)
        SyncGroup.SOURCES -> stringResource(Res.string.sync_target_summary_sources)
        SyncGroup.RULES -> stringResource(Res.string.sync_target_summary_rules)
        SyncGroup.CONFIG -> stringResource(Res.string.sync_target_summary_config)
    }
    is SyncDataTarget.Category -> when (dataTarget.category) {
        SyncCategory.BOOK_SOURCE -> stringResource(Res.string.sync_target_summary_sources)
        SyncCategory.SOURCE_LOGIN -> stringResource(Res.string.sync_target_summary_source_login)
        else -> null
    }
}

@Composable
internal fun cloudSyncDirectionLabel(direction: SyncDirection): String = when (direction) {
    SyncDirection.OFF -> stringResource(Res.string.cloud_sync_dir_off)
    SyncDirection.PULL -> stringResource(Res.string.cloud_sync_dir_pull)
    SyncDirection.PUSH -> stringResource(Res.string.cloud_sync_dir_push)
    SyncDirection.BOTH -> stringResource(Res.string.cloud_sync_dir_both)
}
