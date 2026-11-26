package io.legado.app.ui.config

import androidx.compose.runtime.Composable
import io.legado.app.constant.PreferKey
import io.legado.app.ui.compose.component.AppSwitch
import io.legado.app.ui.compose.platform.rememberLauncherIconPainters
import io.legado.app.ui.compose.preference.PreferenceRow
import io.legado.app.ui.compose.preference.PreferenceScreen
import io.legado.app.ui.compose.preference.iconListPreference
import io.legado.app.ui.compose.preference.preference
import io.legado.app.ui.compose.preference.switchPreference
import io.legado.app.ui.compose.theme.AppTheme
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.book_info_horizontal_layout
import legado.ui.generated.resources.book_info_horizontal_layout_summary
import legado.ui.generated.resources.bookshelf_layout
import legado.ui.generated.resources.bottom_nav_config
import legado.ui.generated.resources.bottom_nav_config_summary
import legado.ui.generated.resources.change_icon
import legado.ui.generated.resources.change_icon_summary
import legado.ui.generated.resources.cover_config
import legado.ui.generated.resources.cover_config_summary
import legado.ui.generated.resources.customize_day_theme
import legado.ui.generated.resources.customize_night_theme
import legado.ui.generated.resources.font_scale
import legado.ui.generated.resources.icon_names
import legado.ui.generated.resources.icons
import legado.ui.generated.resources.monet_color_extract
import legado.ui.generated.resources.monet_color_follow_summary
import legado.ui.generated.resources.search_layout
import legado.ui.generated.resources.source_edit_text_max_line
import legado.ui.generated.resources.theme_list
import legado.ui.generated.resources.theme_list_summary
import legado.ui.generated.resources.welcome_style
import legado.ui.generated.resources.welcome_style_summary
import org.jetbrains.compose.resources.stringArrayResource
import org.jetbrains.compose.resources.stringResource

/**
 * 主题设置页（迁 pref_config_theme.xml）。逐条对齐原条目顺序/key/默认值。
 * 唯一新增为莫奈取色开关 (无原版对应): 取壁纸主色 + 自动跟随壁纸变化, 平台能力注入,
 * 仅 Android 12+ 非 eInk 显示 ([monetColorExtractSupported] 门, 同换图标的平台过滤模式)。
 * 换图标 launcherIcon 写 prefs 后经 [onIconChange] 回调宿主 (ThemeConfigRoute 委托
 * PlatformCapabilities.changeLauncherIcon → Android LauncherIconHelp / iOS setAlternateIconName);
 * [iconChangeSupported] 为 false 的端 (桌面/鸿蒙无平台机制) 隐藏"换图标"项 (对照 MoreConfig
 * hasSystemBars 平台过滤); 动态 summary（字体缩放）与点击型交互（布局/搜索/底栏/主题弹窗/NumberPicker/跳转）由宿主传入。
 *
 * 下沉 shared/sharedUiMain:
 * - stringResource(R.string.xxx) → stringResource(Res.string.xxx) (key-based, 跨平台)
 * - stringArrayResource(R.array.icon_names/icons) → rememberStringArray("icon_names"/"icons")
 * - LocalContext + getCompatDrawable + BitmapPainter 图标加载链 → rememberLauncherIconPainters
 *   (AdaptiveIconDrawable 不支持 painterResource, Android actual 内部转 Bitmap)
 * - PreferenceScreen/switchPreference/iconListPreference/preference 走 shared/sharedUiMain 的
 *   io.legado.app.ui.compose.preference 包, 与 app 端原包名/类名一致, app/desktop 端共用。
 */
@Composable
fun ThemeConfigScreen(
    fontScaleSummary: String,
    onBookshelfLayout: () -> Unit,
    onSearchLayout: () -> Unit,
    onCoverConfig: () -> Unit,
    onWelcomeStyle: () -> Unit,
    onBottomNavConfig: () -> Unit,
    onThemeList: () -> Unit,
    onCustomizeDayTheme: () -> Unit,
    onCustomizeNightTheme: () -> Unit,
    /** 莫奈取色开关回调 (Android 12+: 打开=取壁纸主色并跟随壁纸变化, 关闭=停用并回落用户主题色) */
    onMonetColorFollow: (Boolean) -> Unit,
    /** 莫奈取色是否开启 (开关态唯一真源: 持久化跟随标记) */
    monetColorFollow: Boolean = false,
    onFontScale: () -> Unit,
    /** 平台是否支持莫奈取色 (false 时隐藏“莫奈取色”项; 同 [iconChangeSupported] 平台过滤) */
    monetColorExtractSupported: Boolean = false,
    /** 源编辑框最大行数 summary (动态: 格式化后的当前值) */
    sourceEditMaxLineSummary: String,
    /** 源编辑框最大行数点击回调 (弹 NumberPicker) */
    onSourceEditMaxLine: () -> Unit,
    /** 平台是否支持更换桌面图标 (false 时隐藏"换图标"项; 默认 true 与 Android 行为一致) */
    iconChangeSupported: Boolean = true,
    /** 选中图标回调 (Android/iOS 经平台能力切换桌面图标; null 时仅写 pref 不触发切换) */
    onIconChange: ((String) -> Unit)? = null,
) {
    val iconNames = stringArrayResource(Res.array.icon_names)
    val icons = stringArrayResource(Res.array.icons)
    // 换图标图集：按 mipmap 名解析预览 painter（复刻 IconListPreference：getIdentifier + getCompatDrawable）。
    // 图标是自适应图标(AdaptiveIconDrawable)，painterResource 不支持，Android actual 内部转 bitmap 后包 BitmapPainter。
    // 仅在"换图标"项展示时求值 (桌面/鸿蒙 launcherIconChangeSupported=false 隐藏该项,
    // 同时跳过 rememberLauncherIconPainters 调用, 对应端 actual 返回空列表)。
    val iconPainters = if (iconChangeSupported) rememberLauncherIconPainters(icons) else emptyList()

    val titleBookshelfLayout = stringResource(Res.string.bookshelf_layout)
    val titleSearchLayout = stringResource(Res.string.search_layout)
    val titleBookInfoHLayout = stringResource(Res.string.book_info_horizontal_layout)
    val summaryBookInfoHLayout = stringResource(Res.string.book_info_horizontal_layout_summary)
    val titleCoverConfig = stringResource(Res.string.cover_config)
    val summaryCoverConfig = stringResource(Res.string.cover_config_summary)
    val titleChangeIcon = stringResource(Res.string.change_icon)
    val summaryChangeIcon = stringResource(Res.string.change_icon_summary)
    val titleWelcomeStyle = stringResource(Res.string.welcome_style)
    val summaryWelcomeStyle = stringResource(Res.string.welcome_style_summary)
    val titleBottomNav = stringResource(Res.string.bottom_nav_config)
    val summaryBottomNav = stringResource(Res.string.bottom_nav_config_summary)
    val titleThemeList = stringResource(Res.string.theme_list)
    val summaryThemeList = stringResource(Res.string.theme_list_summary)
    val titleCustomizeDay = stringResource(Res.string.customize_day_theme)
    val titleCustomizeNight = stringResource(Res.string.customize_night_theme)
    val titleMonetColorExtract = stringResource(Res.string.monet_color_extract)
    val summaryMonetColorFollow = stringResource(Res.string.monet_color_follow_summary)
    val titleFontScale = stringResource(Res.string.font_scale)
    val titleSourceEditMaxLine = stringResource(Res.string.source_edit_text_max_line)

    AppTheme {
        PreferenceScreen {
            preference(
                title = titleBookshelfLayout,
                onClick = onBookshelfLayout,
            )
            preference(
                title = titleSearchLayout,
                onClick = onSearchLayout,
            )
            switchPreference(
                prefKey = PreferKey.bookInfoHorizontalLayout,
                title = titleBookInfoHLayout,
                summary = summaryBookInfoHLayout,
                defaultValue = false,
            )
            preference(
                title = titleCoverConfig,
                summary = summaryCoverConfig,
                onClick = onCoverConfig,
            )
            if (iconChangeSupported) {
                iconListPreference(
                    prefKey = PreferKey.launcherIcon,
                    title = titleChangeIcon,
                    summary = summaryChangeIcon,
                    entries = iconNames,
                    values = icons,
                    icons = iconPainters,
                    defaultValue = "ic_launcher",
                    onValueChange = onIconChange,
                )
            }
            preference(
                title = titleWelcomeStyle,
                summary = summaryWelcomeStyle,
                onClick = onWelcomeStyle,
            )
            preference(
                title = titleBottomNav,
                summary = summaryBottomNav,
                onClick = onBottomNavConfig,
            )
            preference(
                title = titleThemeList,
                summary = summaryThemeList,
                onClick = onThemeList,
            )
            preference(
                title = titleCustomizeDay,
                onClick = onCustomizeDayTheme,
            )
            preference(
                title = titleCustomizeNight,
                onClick = onCustomizeNightTheme,
            )
            if (monetColorExtractSupported) {
                preferenceItem {
                    PreferenceRow(
                        title = titleMonetColorExtract,
                        summary = summaryMonetColorFollow,
                        switchState = monetColorFollow,
                        onClick = { onMonetColorFollow(!monetColorFollow) },
                        widget = { AppSwitch(checked = monetColorFollow, onCheckedChange = null) },
                    )
                }
            }
            preference(
                title = titleFontScale,
                summary = fontScaleSummary,
                onClick = onFontScale,
            )
            preference(
                title = titleSourceEditMaxLine,
                summary = sourceEditMaxLineSummary,
                onClick = onSourceEditMaxLine,
            )
        }
    }
}
