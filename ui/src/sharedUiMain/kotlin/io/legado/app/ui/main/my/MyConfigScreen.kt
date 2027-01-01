package io.legado.app.ui.main.my

import androidx.compose.runtime.Composable
import io.legado.app.constant.PreferKey
import io.legado.app.ui.compose.preference.PreferenceScreen
import io.legado.app.ui.compose.preference.listPreference
import io.legado.app.ui.compose.preference.preference
import io.legado.app.ui.compose.preference.preferenceCategory
import io.legado.app.ui.compose.preference.switchPreference
import io.legado.app.ui.compose.theme.AppTheme
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.about
import legado.ui.generated.resources.backup_restore
import legado.ui.generated.resources.book_source
import legado.ui.generated.resources.book_source_manage
import legado.ui.generated.resources.book_source_manage_desc
import legado.ui.generated.resources.bookmark
import legado.ui.generated.resources.dialog_preview
import legado.ui.generated.resources.dialog_preview_summary
import legado.ui.generated.resources.dict_rule
import legado.ui.generated.resources.ic_baseline_sort_24
import legado.ui.generated.resources.ic_bookmark
import legado.ui.generated.resources.ic_bug_report
import legado.ui.generated.resources.ic_cfg_about
import legado.ui.generated.resources.ic_cfg_backup
import legado.ui.generated.resources.ic_other_setting
import legado.ui.generated.resources.ic_cfg_replace
import legado.ui.generated.resources.ic_cfg_source
import legado.ui.generated.resources.ic_cfg_theme
import legado.ui.generated.resources.ic_cfg_web
import legado.ui.generated.resources.ic_history
import legado.ui.generated.resources.ic_import
import legado.ui.generated.resources.ic_extension
import legado.ui.generated.resources.ic_layout_video
import legado.ui.generated.resources.ic_translate
import legado.ui.generated.resources.manga_extension
import legado.ui.generated.resources.manga_extension_desc
import legado.ui.generated.resources.other
import legado.ui.generated.resources.other_setting
import legado.ui.generated.resources.read_record
import legado.ui.generated.resources.replace_purify
import legado.ui.generated.resources.rule_subscription
import legado.ui.generated.resources.source_filter_rule
import legado.ui.generated.resources.source_toolbox
import legado.ui.generated.resources.sync_backup_entry_summary
import legado.ui.generated.resources.theme_mode
import legado.ui.generated.resources.theme_mode_v
import legado.ui.generated.resources.theme_setting
import legado.ui.generated.resources.theme_setting_s
import legado.ui.generated.resources.tvbox
import legado.ui.generated.resources.tvbox_desc
import legado.ui.generated.resources.txt_toc_rule
import legado.ui.generated.resources.web_service
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringArrayResource
import org.jetbrains.compose.resources.stringResource

/**
 * 我的页设置内容（迁 pref_main.xml）。逐条对齐原条目顺序/key/默认值/图标。
 * themeMode 切换后 applyDayNight、webService 开关/长按/动态 summary 由 [MyTab] 承接。
 *
 * 下沉 shared/sharedUiMain:
 * - stringResource(R.string.xxx) → stringResource(Res.string.xxx)
 * - stringArrayResource(R.array.xxx) → stringArrayResource(Res.array.xxx)
 * - painterResource(R.drawable.xxx) → rememberPainter("xxx")
 * - 与 app 端原包名/类名一致, app/desktop 端共用。
 *
 * ## 资源 key 需求清单（需 ResourceProvider actual 命中）
 *
 * ### Painter key (drawable)
 * - `ic_cfg_theme`        主题/外观（listPreference + preference 共用）
 * - `ic_cfg_backup`       备份/恢复
 * - `ic_cfg_web`          web 服务
 * - `ic_other_setting`    其它设置入口
 * - `ic_cfg_source`       书源/目录规则
 * - `ic_cfg_replace`      替换净化
 * - `ic_baseline_sort_24` 书源过滤
 * - `ic_translate`        字典规则
 * - `ic_import`           规则订阅
 * - `ic_bookmark`         书签
 * - `ic_history`          阅读记录（已注册, 复用）
 * - `ic_bug_report`       书源工具箱（复用）
 * - `ic_cfg_about`        关于
 *
 * ### String key (string)
 * - `theme_mode`                主题模式（标题）
 * - `theme_setting` / `theme_setting_s`
 * - `backup_restore` / `sync_backup_entry_summary`
 * - `web_service`
 * - `other_setting`
 * - `book_source`               分类标题
 * - `book_source_manage` / `book_source_manage_desc`
 * - `replace_purify` / `source_filter_rule` / `txt_toc_rule`
 * - `dict_rule` / `rule_subscription`
 * - `other`                     分类标题
 * - `bookmark` / `read_record` / `source_toolbox` / `about`
 *
 * ### StringArray key (string-array)
 * - `theme_mode`        主题模式名（系统/亮/暗/E-Ink）
 * - `theme_mode_v`      主题模式值（0/1/2/3）
 *
 * @see io.legado.app.ui.compose.platform.ResourceProvider
 */
@Composable
fun MyConfigScreen(
    webServiceChecked: Boolean,
    webServiceSummary: String,
    onThemeModeChange: () -> Unit,
    onWebServiceChange: (Boolean) -> Unit,
    onWebServiceLongClick: () -> Unit,
    onThemeSetting: () -> Unit,
    onWebDavSetting: () -> Unit,
    onOtherSetting: () -> Unit,
    onBookSourceManage: () -> Unit,
    onReplaceManage: () -> Unit,
    onSourceFilterRuleManage: () -> Unit,
    onTxtTocRuleManage: () -> Unit,
    onDictRuleManage: () -> Unit,
    onRuleSubManage: () -> Unit,
    onBookmark: () -> Unit,
    onReadRecord: () -> Unit,
    onSourceToolbox: () -> Unit,
    onAbout: () -> Unit,
    // 漫画插件管理 (MangaExtensionService 未注册端 null, 条目隐藏)
    onMangaExtensionManage: (() -> Unit)? = null,
    // 影视源 TVBox 管理 (TvBoxService 未注册端 null, 条目隐藏)
    onTvBoxManage: (() -> Unit)? = null,
    // 弹窗预览 (仅桌面端提供入口, 其余端 null 时条目不渲染)
    onDialogPreview: (() -> Unit)? = null,
    // 网络服务开关是否显示 (未注册 WebServerPlatform 的端没有该服务, 条目隐藏)
    showWebService: Boolean = false,
) {
    val themeModeEntries = stringArrayResource(Res.array.theme_mode)
    val themeModeValues = stringArrayResource(Res.array.theme_mode_v)

    val titleThemeMode = stringResource(Res.string.theme_mode)
    val titleThemeSetting = stringResource(Res.string.theme_setting)
    val summaryThemeSetting = stringResource(Res.string.theme_setting_s)
    val titleBackupRestore = stringResource(Res.string.backup_restore)
    val summaryWebDav = stringResource(Res.string.sync_backup_entry_summary)
    val titleWebService = stringResource(Res.string.web_service)
    val titleOtherSetting = stringResource(Res.string.other_setting)
    val titleBookSource = stringResource(Res.string.book_source)
    val titleBookSourceManage = stringResource(Res.string.book_source_manage)
    val summaryBookSourceManage = stringResource(Res.string.book_source_manage_desc)
    val titleReplacePurify = stringResource(Res.string.replace_purify)
    val titleSourceFilterRule = stringResource(Res.string.source_filter_rule)
    val titleTxtTocRule = stringResource(Res.string.txt_toc_rule)
    val titleDictRule = stringResource(Res.string.dict_rule)
    val titleRuleSub = stringResource(Res.string.rule_subscription)
    val titleOther = stringResource(Res.string.other)
    val titleBookmark = stringResource(Res.string.bookmark)
    val titleReadRecord = stringResource(Res.string.read_record)
    val titleSourceToolbox = stringResource(Res.string.source_toolbox)
    val titleAbout = stringResource(Res.string.about)
    val titleMangaExtension = stringResource(Res.string.manga_extension)
    val summaryMangaExtension = stringResource(Res.string.manga_extension_desc)
    val titleTvBox = stringResource(Res.string.tvbox)
    val summaryTvBox = stringResource(Res.string.tvbox_desc)

    // rememberPainter 是 @Composable，须在此层取值，不能在 LazyListScope 构建 lambda 内调用
    val iconTheme = painterResource(Res.drawable.ic_cfg_theme)
    val iconBackup = painterResource(Res.drawable.ic_cfg_backup)
    val iconWeb = painterResource(Res.drawable.ic_cfg_web)
    val iconOther = painterResource(Res.drawable.ic_other_setting)
    val iconSource = painterResource(Res.drawable.ic_cfg_source)
    val iconReplace = painterResource(Res.drawable.ic_cfg_replace)
    val iconFilter = painterResource(Res.drawable.ic_baseline_sort_24)
    val iconTranslate = painterResource(Res.drawable.ic_translate)
    val iconImport = painterResource(Res.drawable.ic_import)
    val iconBookmark = painterResource(Res.drawable.ic_bookmark)
    val iconHistory = painterResource(Res.drawable.ic_history)
    val iconToolbox = painterResource(Res.drawable.ic_bug_report)
    val iconExtension = painterResource(Res.drawable.ic_extension)
    val iconVideo = painterResource(Res.drawable.ic_layout_video)
    val iconAbout = painterResource(Res.drawable.ic_cfg_about)
    val titleDialogPreview = stringResource(Res.string.dialog_preview)
    val summaryDialogPreview = stringResource(Res.string.dialog_preview_summary)

    AppTheme {
        PreferenceScreen {
            listPreference(
                prefKey = PreferKey.themeMode,
                title = titleThemeMode,
                entries = themeModeEntries,
                values = themeModeValues,
                defaultValue = "0",
                icon = iconTheme,
                onValueChange = { onThemeModeChange() },
            )
            preference(
                title = titleThemeSetting,
                summary = summaryThemeSetting,
                icon = iconTheme,
                onClick = onThemeSetting,
            )
            preference(
                title = titleBackupRestore,
                summary = summaryWebDav,
                icon = iconBackup,
                onClick = onWebDavSetting,
            )
            // 网络服务开关: 只在注册了 WebServerPlatform 的端显示 (未注册端拨了无效)
            if (showWebService) {
                switchPreference(
                    prefKey = PreferKey.webService,
                    title = titleWebService,
                    summary = webServiceSummary,
                    defaultValue = false,
                    icon = iconWeb,
                    onCheckedChange = onWebServiceChange,
                    onLongClick = onWebServiceLongClick,
                    checked = webServiceChecked,
                )
            }
            preference(
                title = titleOtherSetting,
                icon = iconOther,
                onClick = onOtherSetting,
            )

            preferenceCategory(titleBookSource)
            preference(
                title = titleBookSourceManage,
                summary = summaryBookSourceManage,
                icon = iconSource,
                onClick = onBookSourceManage,
            )
            if (onMangaExtensionManage != null) {
                preference(
                    title = titleMangaExtension,
                    summary = summaryMangaExtension,
                    icon = iconExtension,
                    onClick = { onMangaExtensionManage.invoke() },
                )
            }
            if (onTvBoxManage != null) {
                preference(
                    title = titleTvBox,
                    summary = summaryTvBox,
                    icon = iconVideo,
                    onClick = { onTvBoxManage.invoke() },
                )
            }
            preference(
                title = titleReplacePurify,
                icon = iconReplace,
                onClick = onReplaceManage,
            )
            preference(
                title = titleSourceFilterRule,
                icon = iconFilter,
                onClick = onSourceFilterRuleManage,
            )
            preference(
                title = titleTxtTocRule,
                icon = iconSource,
                onClick = onTxtTocRuleManage,
            )
            preference(
                title = titleDictRule,
                icon = iconTranslate,
                onClick = onDictRuleManage,
            )
            preference(
                title = titleRuleSub,
                icon = iconImport,
                onClick = onRuleSubManage,
            )

            preferenceCategory(titleOther)
            preference(
                title = titleBookmark,
                icon = iconBookmark,
                onClick = onBookmark,
            )
            preference(
                title = titleReadRecord,
                icon = iconHistory,
                onClick = onReadRecord,
            )
            preference(
                title = titleSourceToolbox,
                icon = iconToolbox,
                onClick = onSourceToolbox,
            )
            preference(
                title = titleAbout,
                icon = iconAbout,
                onClick = onAbout,
            )
            if (onDialogPreview != null) {
                preference(
                    title = titleDialogPreview,
                    summary = summaryDialogPreview,
                    icon = iconToolbox,
                    onClick = { onDialogPreview.invoke() },
                )
            }
        }
    }
}
