package io.legado.app.ui.config

import androidx.compose.runtime.Composable
import io.legado.app.constant.PreferKey
import io.legado.app.ui.compose.preference.PreferenceScreen
import io.legado.app.ui.compose.preference.listPreference
import io.legado.app.ui.compose.preference.preference
import io.legado.app.ui.compose.preference.switchPreference
import io.legado.app.ui.compose.theme.AppTheme
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add_to_text_context_menu_s
import legado.ui.generated.resources.add_to_text_context_menu_t
import legado.ui.generated.resources.audio_play_wake_lock
import legado.ui.generated.resources.auto_check_update
import legado.ui.generated.resources.auto_pip_summary
import legado.ui.generated.resources.auto_pip_title
import legado.ui.generated.resources.book_info_delete_alert_summary
import legado.ui.generated.resources.book_info_delete_alert_title
import legado.ui.generated.resources.book_tree_uri_t
import legado.ui.generated.resources.clear_cache
import legado.ui.generated.resources.clear_cache_summary
import legado.ui.generated.resources.clear_webview_data
import legado.ui.generated.resources.clear_webview_data_summary
import legado.ui.generated.resources.close_to_tray_summary
import legado.ui.generated.resources.close_to_tray_title
import legado.ui.generated.resources.click_book_open_read
import legado.ui.generated.resources.click_book_open_read_summary
import legado.ui.generated.resources.custom_page_key
import legado.ui.generated.resources.default_app_variant
import legado.ui.generated.resources.default_app_variant_value
import legado.ui.generated.resources.default_concurrent_rate
import legado.ui.generated.resources.default_concurrent_rate_s
import legado.ui.generated.resources.default_home_page
import legado.ui.generated.resources.default_home_page_value
import legado.ui.generated.resources.direct_link_upload_rule
import legado.ui.generated.resources.direct_link_upload_rule_summary
import legado.ui.generated.resources.ignore_audio_focus_summary
import legado.ui.generated.resources.ignore_audio_focus_title
import legado.ui.generated.resources.language
import legado.ui.generated.resources.language_value
import legado.ui.generated.resources.pre_download
import legado.ui.generated.resources.predictive_back_summary
import legado.ui.generated.resources.predictive_back_title
import legado.ui.generated.resources.pref_cronet_summary
import legado.ui.generated.resources.ps_auto_refresh
import legado.ui.generated.resources.pt_auto_refresh
import legado.ui.generated.resources.publish_lyric
import legado.ui.generated.resources.publish_lyric_summary
import legado.ui.generated.resources.read_aloud_by_media_button_summary
import legado.ui.generated.resources.read_aloud_by_media_button_title
import legado.ui.generated.resources.record_debug_log
import legado.ui.generated.resources.record_heap_dump_s
import legado.ui.generated.resources.record_heap_dump_t
import legado.ui.generated.resources.record_log
import legado.ui.generated.resources.replace_enable_default_s
import legado.ui.generated.resources.replace_enable_default_t
import legado.ui.generated.resources.set_local_password
import legado.ui.generated.resources.set_local_password_summary
import legado.ui.generated.resources.show_add_to_shelf_alert_summary
import legado.ui.generated.resources.show_add_to_shelf_alert_title
import legado.ui.generated.resources.shrink_database
import legado.ui.generated.resources.shrink_database_summary
import legado.ui.generated.resources.threads_num_title
import legado.ui.generated.resources.update_to_variant_summary
import legado.ui.generated.resources.update_to_variant_title
import legado.ui.generated.resources.user_agent
import legado.ui.generated.resources.web_port_title
import legado.ui.generated.resources.web_service_wake_lock
import legado.ui.generated.resources.web_service_wake_lock_summary
import org.jetbrains.compose.resources.stringArrayResource
import org.jetbrains.compose.resources.stringResource

/**
 * 其它设置页（迁 pref_config_other.xml）。逐条对齐原条目顺序/key/默认值。
 * 开关/单选写 prefs（key 不变），副作用仍由宿主的 OnSharedPreferenceChangeListener 承接；
 * 动态 summary 与点击型交互（弹窗/NumberPicker/文件选择）由宿主传入。
 *
 * 下沉 shared/sharedUiMain:
 * - stringResource(R.string.xxx) → stringResource(Res.string.xxx)
 * - stringArrayResource(R.array.xxx) → stringArrayResource(Res.array.xxx)
 * - 与 app 端原包名/类名一致, app/desktop 端共用。
 */
@Composable
fun OtherConfigScreen(
    userAgentSummary: String,
    bookTreeUriSummary: String,
    preDownloadSummary: String,
    webPortSummary: String,
    threadCountSummary: String,
    onLocalPassword: () -> Unit,
    onUserAgent: () -> Unit,
    onBookTreeUri: () -> Unit,
    onUploadRule: () -> Unit,
    onPreDownloadNum: () -> Unit,
    onWebPort: () -> Unit,
    onCleanCache: () -> Unit,
    onClearWebViewData: () -> Unit,
    onShrinkDatabase: () -> Unit,
    onThreadCount: () -> Unit,
    onDefaultConcurrentRate: () -> Unit,
    onCustomPageKey: () -> Unit,
    /** 唤醒锁两项是否显示 (仅 Android 真持锁; 对照 PlatformCapabilities.wakeLockSupported) */
    showWakeLock: Boolean = false,
    /** Cronet 开关是否显示 (仅 Android 注册了 CronetProvider) */
    showCronet: Boolean = false,
    /** 自动视频 PiP 开关是否显示 (Android 12+ 且设备支持 PiP) */
    showAutoPip: Boolean = false,
    /** 预测式返回开关是否显示 (仅 Android 接了跟手通道) */
    showPredictiveBack: Boolean = false,
    /** 语言条目是否显示 (Android/desktop 能切, iOS/鸿蒙未接入) */
    showLanguage: Boolean = false,
    /** 更新渠道选项是否显示 (仅 Android/桌面消费, iOS/鸿蒙固定测试发布) */
    showUpdateChannel: Boolean = false,
    /** 媒体按键两项是否显示 (仅 Android 有 MediaButtonReceiver) */
    showMediaButton: Boolean = false,
    /** 忽略音频焦点是否显示 (桌面/鸿蒙无焦点模型) */
    showAudioFocus: Boolean = false,
    /** 文字操作菜单开关是否显示 (仅 Android PROCESS_TEXT) */
    showProcessText: Boolean = false,
    /** 文字操作菜单开启态 (读组件真实启用态, 不是 pref) */
    processTextEnabled: Boolean = false,
    /** 写文字操作菜单开启态 */
    onProcessTextChange: (Boolean) -> Unit = {},
    /** 记录堆转储开关是否显示 (仅 Android CrashHandler 消费) */
    showHeapDumpRecord: Boolean = false,
    /** 关闭主窗口行为开关是否显示 (仅桌面端有系统托盘) */
    showCloseToTray: Boolean = false,
    /** 语言变更后的平台收尾 (对照原版 appCtx.restart()) */
    onLanguageChange: () -> Unit = {},
) {
    val languageEntries = stringArrayResource(Res.array.language)
    val languageValues = stringArrayResource(Res.array.language_value)
    val homePageEntries = stringArrayResource(Res.array.default_home_page)
    val homePageValues = stringArrayResource(Res.array.default_home_page_value)
    val variantEntries = stringArrayResource(Res.array.default_app_variant)
    val variantValues = stringArrayResource(Res.array.default_app_variant_value)

    val titleLanguage = stringResource(Res.string.language)
    val titleHomePage = stringResource(Res.string.default_home_page)
    val titleAutoRefresh = stringResource(Res.string.pt_auto_refresh)
    val summaryAutoRefresh = stringResource(Res.string.ps_auto_refresh)
    val titlePredictiveBack = stringResource(Res.string.predictive_back_title)
    val summaryPredictiveBack = stringResource(Res.string.predictive_back_summary)
    val titleDevFeat = stringResource(Res.string.click_book_open_read)
    val summaryDevFeat = stringResource(Res.string.click_book_open_read_summary)
    val titleLocalPassword = stringResource(Res.string.set_local_password)
    val summaryLocalPassword = stringResource(Res.string.set_local_password_summary)
    val titleUserAgent = stringResource(Res.string.user_agent)
    val titleWebWakeLock = stringResource(Res.string.web_service_wake_lock)
    val summaryWebWakeLock = stringResource(Res.string.web_service_wake_lock_summary)
    val titleAudioWakeLock = stringResource(Res.string.audio_play_wake_lock)
    val titlePublishLyric = stringResource(Res.string.publish_lyric)
    val summaryPublishLyric = stringResource(Res.string.publish_lyric_summary)
    val titleBookTree = stringResource(Res.string.book_tree_uri_t)
    val titleUploadRule = stringResource(Res.string.direct_link_upload_rule)
    val summaryUploadRule = stringResource(Res.string.direct_link_upload_rule_summary)
    val summaryCronet = stringResource(Res.string.pref_cronet_summary)
    val titleAutoPip = stringResource(Res.string.auto_pip_title)
    val summaryAutoPip = stringResource(Res.string.auto_pip_summary)
    val titlePreDownload = stringResource(Res.string.pre_download)
    val titleReplaceEnable = stringResource(Res.string.replace_enable_default_t)
    val summaryReplaceEnable = stringResource(Res.string.replace_enable_default_s)
    val titleReadAloudMediaButton = stringResource(Res.string.read_aloud_by_media_button_title)
    val summaryReadAloudMediaButton = stringResource(Res.string.read_aloud_by_media_button_summary)
    val titleIgnoreAudioFocus = stringResource(Res.string.ignore_audio_focus_title)
    val summaryIgnoreAudioFocus = stringResource(Res.string.ignore_audio_focus_summary)
    val titleAddToShelfAlert = stringResource(Res.string.show_add_to_shelf_alert_title)
    val summaryAddToShelfAlert = stringResource(Res.string.show_add_to_shelf_alert_summary)
    val titleBookInfoDeleteAlert = stringResource(Res.string.book_info_delete_alert_title)
    val summaryBookInfoDeleteAlert = stringResource(Res.string.book_info_delete_alert_summary)
    val titleUpdateToVariant = stringResource(Res.string.update_to_variant_title)
    val summaryUpdateToVariant = stringResource(Res.string.update_to_variant_summary)
    val titleAutoCheckUpdate = stringResource(Res.string.auto_check_update)
    val titleWebPort = stringResource(Res.string.web_port_title)
    val titleCleanCache = stringResource(Res.string.clear_cache)
    val summaryCleanCache = stringResource(Res.string.clear_cache_summary)
    val titleClearWebView = stringResource(Res.string.clear_webview_data)
    val summaryClearWebView = stringResource(Res.string.clear_webview_data_summary)
    val titleShrinkDatabase = stringResource(Res.string.shrink_database)
    val summaryShrinkDatabase = stringResource(Res.string.shrink_database_summary)
    val titleCloseToTray = stringResource(Res.string.close_to_tray_title)
    val summaryCloseToTray = stringResource(Res.string.close_to_tray_summary)
    val titleThreadCount = stringResource(Res.string.threads_num_title)
    val titleDefaultConcurrentRate = stringResource(Res.string.default_concurrent_rate)
    val summaryDefaultConcurrentRate = stringResource(Res.string.default_concurrent_rate_s)
    val titleProcessText = stringResource(Res.string.add_to_text_context_menu_t)
    val summaryProcessText = stringResource(Res.string.add_to_text_context_menu_s)
    val titleRecordLog = stringResource(Res.string.record_log)
    val summaryRecordLog = stringResource(Res.string.record_debug_log)
    val titleRecordHeapDump = stringResource(Res.string.record_heap_dump_t)
    val summaryRecordHeapDump = stringResource(Res.string.record_heap_dump_s)
    val titleCustomPageKey = stringResource(Res.string.custom_page_key)

    AppTheme {
        PreferenceScreen {
            // 语言: 安卓 AppContextWrapper.wrap / 桌面 Locale.setDefault + 重启;
            // iOS/鸿蒙未接入 —— 拨了不生效的端直接隐藏
            if (showLanguage) {
                listPreference(
                    prefKey = PreferKey.language,
                    title = titleLanguage,
                    entries = languageEntries,
                    values = languageValues,
                    defaultValue = "auto",
                    // 对照原版 onSharedPreferenceChanged 的 PreferKey.language -> appCtx.restart()
                    onValueChange = { onLanguageChange() },
                )
            }
            listPreference(
                prefKey = PreferKey.defaultHomePage,
                title = titleHomePage,
                entries = homePageEntries,
                values = homePageValues,
                defaultValue = "bookshelf",
            )
            switchPreference(
                prefKey = PreferKey.autoRefresh,
                title = titleAutoRefresh,
                summary = summaryAutoRefresh,
                defaultValue = false,
            )
            // 预测式返回: 只有 Android 有跟手通道; 开关即时生效 (下一页返回就按新规则走)
            if (showPredictiveBack) {
                switchPreference(
                    prefKey = PreferKey.predictiveBack,
                    title = titlePredictiveBack,
                    summary = summaryPredictiveBack,
                    defaultValue = true,
                )
            }
            // 关闭主窗口时缩小到托盘: 只有桌面端有系统托盘 (其余端无窗口关闭语义)。
            // 键不存在 = 用户未选择过 (开关显示为关), 首次关闭时弹询问框; 拨过开关即定案
            if (showCloseToTray) {
                switchPreference(
                    prefKey = PreferKey.closeToTray,
                    title = titleCloseToTray,
                    summary = summaryCloseToTray,
                    defaultValue = false,
                )
            }
            switchPreference(
                prefKey = PreferKey.devFeat,
                title = titleDevFeat,
                summary = summaryDevFeat,
                defaultValue = false,
            )
            preference(
                title = titleLocalPassword,
                summary = summaryLocalPassword,
                onClick = onLocalPassword,
            )
            preference(
                title = titleUserAgent,
                summary = userAgentSummary,
                onClick = onUserAgent,
            )
            // 唤醒锁: 仅 Android 前台服务真持锁 (WebService / AudioPlayService), 其余端拨了没效果
            if (showWakeLock) {
                switchPreference(
                    prefKey = PreferKey.webServiceWakeLock,
                    title = titleWebWakeLock,
                    summary = summaryWebWakeLock,
                    defaultValue = false,
                )
                switchPreference(
                    prefKey = PreferKey.audioPlayWakeLock,
                    title = titleAudioWakeLock,
                    defaultValue = false,
                )
            }
            preference(
                title = titleBookTree,
                summary = bookTreeUriSummary,
                onClick = onBookTreeUri,
            )
            preference(
                title = titleUploadRule,
                summary = summaryUploadRule,
                onClick = onUploadRule,
            )
            // Cronet: 只有 Android 注册了 CronetProvider, 其余端拨了无效
            if (showCronet) {
                switchPreference(
                    prefKey = PreferKey.cronet,
                    title = "Cronet",
                    summary = summaryCronet,
                    defaultValue = false,
                )
            }
            preference(
                title = titlePreDownload,
                summary = preDownloadSummary,
                onClick = onPreDownloadNum,
            )
            switchPreference(
                prefKey = PreferKey.replaceEnableDefault,
                title = titleReplaceEnable,
                summary = summaryReplaceEnable,
                defaultValue = true,
            )
            // 媒体按键: 只有 Android MediaButtonReceiver 读这个 pref
            if (showMediaButton) {
                switchPreference(
                    prefKey = PreferKey.readAloudByMediaButton,
                    title = titleReadAloudMediaButton,
                    summary = summaryReadAloudMediaButton,
                    defaultValue = false,
                )
            }
            // 忽略音频焦点: 桌面 (DesktopSmtc) 与鸿蒙 (OhosMediaNotificationController)
            // 的 setAudioFocus 是空实现 (鸿蒙的申请/归还由 AVPlayer 自动做), 拨了等于没拨
            if (showAudioFocus) {
                switchPreference(
                    prefKey = PreferKey.ignoreAudioFocus,
                    title = titleIgnoreAudioFocus,
                    summary = summaryIgnoreAudioFocus,
                    defaultValue = false,
                )
            }
            if (showAutoPip) {
                switchPreference(
                    prefKey = PreferKey.autoPip,
                    title = titleAutoPip,
                    summary = summaryAutoPip,
                    defaultValue = false,
                )
            }
            // 车载歌词: 当前歌词行顶掉 now-playing 标题 (车机/蓝牙/锁屏只有这一个文本通道)。
            // 会顶掉章节名, 所以默认关、由用户显式开启
            switchPreference(
                prefKey = PreferKey.publishLyric,
                title = titlePublishLyric,
                summary = summaryPublishLyric,
                defaultValue = false,
            )
            switchPreference(
                prefKey = PreferKey.showAddToShelfAlert,
                title = titleAddToShelfAlert,
                summary = summaryAddToShelfAlert,
                defaultValue = true,
            )
            switchPreference(
                prefKey = PreferKey.bookInfoDeleteAlert,
                title = titleBookInfoDeleteAlert,
                summary = summaryBookInfoDeleteAlert,
                defaultValue = true,
            )
            if (showUpdateChannel) {
                listPreference(
                    prefKey = PreferKey.updateToVariant,
                    title = titleUpdateToVariant,
                    summary = summaryUpdateToVariant,
                    entries = variantEntries,
                    values = variantValues,
                    defaultValue = "official_version",
                )
            }
            switchPreference(
                prefKey = PreferKey.autoCheckUpdate,
                title = titleAutoCheckUpdate,
                defaultValue = true,
            )
            preference(
                title = titleWebPort,
                summary = webPortSummary,
                onClick = onWebPort,
            )
            preference(
                title = titleCleanCache,
                summary = summaryCleanCache,
                onClick = onCleanCache,
            )
            preference(
                title = titleClearWebView,
                summary = summaryClearWebView,
                onClick = onClearWebViewData,
            )
            preference(
                title = titleShrinkDatabase,
                summary = summaryShrinkDatabase,
                onClick = onShrinkDatabase,
            )
            preference(
                title = titleThreadCount,
                summary = threadCountSummary,
                onClick = onThreadCount,
            )
            preference(
                title = titleDefaultConcurrentRate,
                summary = summaryDefaultConcurrentRate,
                onClick = onDefaultConcurrentRate,
            )
            // 文字操作菜单: 对应 Android PROCESS_TEXT activity-alias。
            // checked 读组件真实启用态而不是 pref (对照原版 onCreatePreferences 里
            // putPrefBoolean(processText, isProcessTextEnabled()) 的回填),
            // 拨动时真去改组件启用态 (对照 setProcessTextEnable)
            if (showProcessText) {
                switchPreference(
                    prefKey = PreferKey.processText,
                    title = titleProcessText,
                    summary = summaryProcessText,
                    defaultValue = true,
                    checked = processTextEnabled,
                    onCheckedChange = onProcessTextChange,
                )
            }
            switchPreference(
                prefKey = PreferKey.recordLog,
                title = titleRecordLog,
                summary = summaryRecordLog,
                defaultValue = false,
            )
            // 记录堆转储: 只有 Android CrashHandler 在 OOM 时读它
            if (showHeapDumpRecord) {
                switchPreference(
                    prefKey = PreferKey.recordHeapDump,
                    title = titleRecordHeapDump,
                    summary = summaryRecordHeapDump,
                    defaultValue = false,
                )
            }
            preference(
                title = titleCustomPageKey,
                onClick = onCustomPageKey,
            )
        }
    }
}
