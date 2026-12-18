package io.legado.desktop.help.webview.win

import com.sun.jna.Native
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import io.legado.app.constant.AppLog
import kotlinx.coroutines.CancellationException
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.lib.theme.ThemeStorePrefKeys
import io.legado.desktop.help.win.DwmApi

/**
 * WebView2 可见窗口的原生标题栏跟随应用主题, 与主窗口原生控制栏观感统一
 * (用户拍板 2026-08: 主窗口转原生控制栏, webview 窗口同步适配)。
 *
 * - DWMWA_USE_IMMERSIVE_DARK_MODE=20: 标题栏深色两档 (Win10 1809+);
 * - DWMWA_CAPTION_COLOR=35 / DWMWA_TEXT_COLOR=36: 标题栏底色/文字色 (Win11 22000+,
 *   Win10 不认返回 E_INVALIDARG, 静默忽略只保留深浅两档 —— 主窗口 WindowTitleBar
 *   同款已验证策略);
 * - 工具栏标准控件深色: SetWindowTheme(hwnd, "DarkMode_Explorer", null)
 *   (Win10 1809+, uxtheme; 官方 apply-windows-themes 推荐做法)。
 */
internal object WebView2WindowTheme {

    private const val TAG = "WebView2WindowTheme"

    // dwmapi 绑定与 DWMWA_* 常量统一收口在 help/win/DwmApi (原先与本文件各写一份)

    private interface UxTheme : StdCallLibrary {
        fun SetWindowTheme(hWnd: WinDef.HWND, pszSubAppName: String?, pszSubIdList: String?): Int
    }

    private val uxTheme: UxTheme? by lazy {
        runCatching {
            Native.load("uxtheme", UxTheme::class.java, W32APIOptions.UNICODE_OPTIONS)
        }.getOrNull()
    }

    /** 应用当前深色主题 (themeMode == "2"; 读不到时按浅色)。 */
    fun isDarkTheme(): Boolean = runCatching {
        PreferenceProviders.get().getString(PreferKey.themeMode, "0") == "2"
    }.getOrDefault(false)

    /** 应用主题背景色 (Int ARGB; 未设置时 null → 只做深浅两档)。 */
    private fun themeBgArgb(): Int? = runCatching {
        val p = PreferenceProviders.get()
        if (p.contains(ThemeStorePrefKeys.KEY_BACKGROUND_COLOR)) {
            p.getInt(ThemeStorePrefKeys.KEY_BACKGROUND_COLOR)
        } else {
            null
        }
    }.getOrNull()

    /** 窗口背景画刷用 COLORREF (工具栏区背景; 未设置时白)。 */
    fun themeBgColorRef(): Int = DwmApi.argbToColorRef(themeBgArgb() ?: 0xFFFFFFFF.toInt())

    /** 把窗口原生标题栏同步成应用主题 (深浅两档 + Win11 标题栏染色)。 */
    fun apply(hwnd: WinDef.HWND) {
        if (DwmApi.dwmapi == null) return
        val dark = isDarkTheme()
        try {
            // Win10 不认 35/36 返回 E_INVALIDARG 是预期失败, 走 putDebug 不刷普通日志
            DwmApi.setAttributeChecked(
                hwnd, DwmApi.DWMWA_USE_IMMERSIVE_DARK_MODE, if (dark) 1 else 0, TAG
            )
            themeBgArgb()?.let { bg ->
                DwmApi.setAttributeChecked(
                    hwnd, DwmApi.DWMWA_CAPTION_COLOR, DwmApi.argbToColorRef(bg), TAG
                )
                val fg = if (dark) 0xFFF2F2F2.toInt() else 0xFF1F1F1F.toInt()
                DwmApi.setAttributeChecked(
                    hwnd, DwmApi.DWMWA_TEXT_COLOR, DwmApi.argbToColorRef(fg), TAG
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("$TAG: DWM 主题同步失败", e)
        }
        applyDarkControls(hwnd, dark)
    }

    /** 工具栏标准控件深色 (对窗口/每个 BUTTON 子窗口调用)。 */
    fun applyDarkControls(hwnd: WinDef.HWND, dark: Boolean) {
        val theme = uxTheme ?: return
        try {
            theme.SetWindowTheme(hwnd, if (dark) "DarkMode_Explorer" else null, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("$TAG: SetWindowTheme 失败", e)
        }
    }
}
