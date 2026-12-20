package io.legado.app.base

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.KeyEvent
import androidx.core.graphics.drawable.toDrawable
import io.legado.app.R
import io.legado.app.constant.EventBus
import io.legado.app.constant.Theme
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.file.HandleFileSession
import io.legado.app.help.config.ThemeConfig
import io.legado.app.lib.theme.ThemeStore
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.book.read.ReadConfigChange
import io.legado.app.ui.compose.platform.AndroidAppConfigProvider
import io.legado.app.ui.compose.platform.AndroidEventBusProvider
import io.legado.app.ui.compose.platform.AndroidThemeStoreProvider
import io.legado.app.ui.compose.platform.AppKeyRouter
import io.legado.app.ui.compose.platform.LocalAppConfigProvider
import io.legado.app.ui.compose.platform.LocalEventBusProvider
import io.legado.app.ui.compose.platform.LocalThemeStoreProvider
import androidx.compose.ui.platform.LocalWindowInfo
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.disableAutoFill
import io.legado.app.utils.edgeToEdge
import io.legado.app.utils.hideSoftInput
import io.legado.app.utils.observeEvent
import io.legado.app.utils.setLightNavigationBar
import io.legado.app.utils.setLightStatusBar
import io.legado.app.utils.isNightMode
import io.legado.app.utils.sysConfiguration
import io.legado.app.utils.setNavigationBarColorAuto
import io.legado.app.utils.setStatusBarColorAuto
import io.legado.app.utils.windowSize

/**
 * 纯 Compose 宿主 Activity：主题背景/全屏/系统栏着色/背景图/EventBus RECREATE 观察，
 * 内容由 [Content] 提供。残留 View 岛（alert customView 等）着色改由构造点
 * 显式调用 lib/theme 的 applyThemeTree，不再有 Factory2 注入。
 */
abstract class BaseComposeActivity(
    val fullScreen: Boolean = true,
    private val theme: Theme = Theme.Auto,
    private val toolBarTheme: Theme = Theme.Auto,
    private val imageBg: Boolean = true
) : ComponentActivity() {

    /** 本宿主的文件选择会话: onCreate 内随宿主建立, 随宿主存亡; 动态入口只发起请求。 */
    val handleFileSession by lazy { HandleFileSession(this) }

    /** 是否在 onCreate 挂 Compose 内容; false 时子类自定去向 (欢迎页关闭即转发主界面, 不建组合)。 */
    protected open val composesContent: Boolean = true

    private var needRecreate = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppContextWrapper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        initTheme()
        window.decorView.disableAutoFill()
        super.onCreate(savedInstanceState)
        // 文件选择会话须在 STARTED 前随宿主建立: 系统选择器通道在此时登记到
        // activityResultRegistry (带 lifecycleOwner 的重载禁止 STARTED 后登记),
        // 之后的动态入口 (含重建后) 只发起请求, 不再登记
        handleFileSession
        // 重建后接回在途请求 (宿主 ViewModel 记录) 并登记各系统通道的进程死亡占用:
        // 无主旧结果只排空, 不交给新请求
        handleFileSession.restoreFrom(savedInstanceState)
        if (!composesContent) return
        setupSystemBar()
        upBackgroundImage()
        setContent {
            // 注入 Android actual Provider，供 commonMain AppTheme 通过 LocalXxx 取依赖
            val themeStoreProvider = remember { AndroidThemeStoreProvider() }
            val appConfigProvider = remember { AndroidAppConfigProvider() }
            val eventBusProvider = remember { AndroidEventBusProvider() }
            CompositionLocalProvider(
                // Android 12+ 默认 stretch overscroll: 越界下拉整体下移, 露出窗口背景
                // (主题黑/白); 统一禁用 overscroll 视觉效果 (对齐原版 View 体系无边行为),
                // 只改 Android 入口, iOS rubber-band / 桌面 overscroll 不受影响
                LocalOverscrollFactory provides null,
                LocalThemeStoreProvider provides themeStoreProvider,
                LocalAppConfigProvider provides appConfigProvider,
                LocalEventBusProvider provides eventBusProvider,
            ) {
                AppTheme(anchor = LocalWindowInfo.current.containerSize) { Content() }
            }
        }
        onBackPressedDispatcher.addCallback(this) {
            finish()
        }
        observeLiveBus()
        onActivityCreated(savedInstanceState)
    }

    /** 页面内容，子类以纯 Compose 提供(通常含 AppTitleBar)。 */
    @Composable
    abstract fun Content()

    /** 内容已挂载后的初始化钩子(如订阅数据流)，默认空实现。 */
    open fun onActivityCreated(savedInstanceState: Bundle?) {}

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 记录各系统通道的在途占用, 供重建后的宿主排空旧结果
        handleFileSession.saveTo(outState)
    }

    override fun onStart() {
        super.onStart()
        if (needRecreate) {
            needRecreate = false
            recreate()
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        reapplySystemBarAppearance()
        // 多窗口切换会改窗口尺寸与 insets: 重采系统栏外观, 并让阅读页重算避让
        // (复用 SYSTEM_UI 事件, LegadoApp / readerBarConfig 均订阅)
        ReadBookEvents.postConfig(ReadConfigChange.SYSTEM_UI)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        reapplySystemBarAppearance()
        // 屏幕配置变化会把窗口系统栏重置为页面默认值 (阅读页可见期内的图标明暗/导航栏底色也
        // 被覆盖), 复用 SYSTEM_UI 事件让阅读页重读配置并重下发外观
        // (对照原版 ReadBookActivity.onConfigurationChanged → upSystemUiVisibility)
        ReadBookEvents.postConfig(ReadConfigChange.SYSTEM_UI)
    }

    /**
     * 重建系统栏外观并重新盖回页面声明。
     *
     * [setupSystemBar] 按主题/壁纸把系统栏外观整个重设一遍 (含图标明暗), 页面声明会被一并冲掉,
     * 故两者必须成对调用。
     */
    private fun reapplySystemBarAppearance() {
        setupSystemBar()
        // 平台实现可能还没注册 (Activity 启动极早期的配置回调): 未注册就没人持有声明, 无处可补
        PlatformServiceProviders.getOrNull()?.window?.reapplyPageSystemBarAppearance()
    }

    open fun initTheme() {
        // 在 super.onCreate 之前注入 Window 背景，防止过渡瞬间的黑屏/白屏闪烁
        if (theme != Theme.Transparent) {
            // imageBg=false (MainActivity): 壁纸由 shared 页面级层绘制 (每个路由页面底部),
            // 窗口恒用主题纯色兜底 —— 不再按 curBgImagePath 置空, 转场缝隙/系统栏区域不露黑边
            val bg = if (imageBg) ThemeConfig.curBgImagePath else null
            if (bg.isNullOrBlank()) {
                window.setBackgroundDrawable(backgroundColor.toDrawable())
            } else {
                window.setBackgroundDrawable(null)
            }
        } else {
            window.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        }

        val isDark = when (theme) {
            Theme.Dark -> true
            Theme.Light -> false
            Theme.Transparent -> AppConfig.isNightTheme
            else -> AppConfig.isNightTheme
        }

        when (theme) {
            Theme.Transparent -> setTheme(R.style.AppTheme_Transparent)
            else -> {
                if (isDark) {
                    setTheme(R.style.AppTheme_Dark)
                } else {
                    if (ColorUtils.isColorLight(backgroundColor)) {
                        setTheme(R.style.AppTheme_Light)
                    } else {
                        setTheme(R.style.AppTheme_Dark)
                    }
                }
            }
        }
    }

    open fun upBackgroundImage() {
        // 壁纸绘制已全部走 shared 页面级 WallpaperLayer / 欢迎页 Compose 层,
        // 钩子保留仅供子类覆盖 (调用时序在 setupSystemBar 后、setContent 前)
    }

    @Suppress("DEPRECATION") // window.statusBarColor 在 API 35 弃用, 与 ActivityExtensions 同一兼容路径
    open fun setupSystemBar() {
        // 多窗口下同样铺满: Android 15 起非浮动窗口强制边到边 (setDecorFitsSystemWindows 已失效),
        // 铺满与否不再由应用决定; 避让量由 insets 自适应 (窗口不在状态栏下方时为 0),
        // 故不再按多窗口状态分叉
        if (fullScreen) {
            edgeToEdge()
        }
        // 透明宿主: 系统栏底色交给页外内容, 图标明暗跟随系统深浅色; 深链透明壳同此
        if (theme == Theme.Transparent) {
            val isSystemNight = sysConfiguration.isNightMode
            setLightStatusBar(!isSystemNight)
            setLightNavigationBar(!isSystemNight)
            return
        }
        val bg = ThemeConfig.curBgImagePath
        if (bg.isNullOrBlank()) {
            setStatusBarColorAuto(ThemeStore.statusBarColor, fullScreen)
        } else {
            // 壁纸页状态栏底色透明, 图标明暗改按壁纸顶边像素亮度判 —— 透明色的 RGB 是纯黑,
            // 交给 isColorLight 会恒判深色底, 浅色壁纸上白图标看不见; 采样失败回落主题色
            window.statusBarColor = Color.TRANSPARENT
            setLightStatusBar(
                ThemeConfig.curBgEdgeIsLight(windowManager.windowSize, top = true)
                    ?: ColorUtils.isColorLight(ThemeStore.statusBarColor)
            )
        }
        if (toolBarTheme == Theme.Dark) {
            setLightStatusBar(false)
        } else if (toolBarTheme == Theme.Light) {
            setLightStatusBar(true)
        }
        upNavigationBarColor()
    }

    @Suppress("DEPRECATION") // 同 setupSystemBar: window.navigationBarColor 已弃用
    open fun upNavigationBarColor() {
        val bg = ThemeConfig.curBgImagePath
        if (bg.isNullOrBlank()) {
            setNavigationBarColorAuto(ThemeStore.navigationBarColor)
        } else {
            // 同状态栏: 底色透明, 明暗按壁纸底边像素亮度判
            window.navigationBarColor = Color.TRANSPARENT
            setLightNavigationBar(
                ThemeConfig.curBgEdgeIsLight(windowManager.windowSize, top = false)
                    ?: ColorUtils.isColorLight(ThemeStore.navigationBarColor)
            )
        }
    }

    open fun observeLiveBus() {
        observeEvent<String>(EventBus.RECREATE) {
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                recreate()
            } else {
                needRecreate = true
            }
        }
    }

    /**
     * 页面级快捷键的 Activity 层桥接：Android 触摸模式下硬件键能否进入 Compose 焦点链
     * 不可靠（2026-08 用户实测音量键不翻页），故在 Activity 层无条件收键后送
     * [AppKeyRouter.dispatchPlatform]（统一路由: 全屏 Esc → 统一返回 → F5 刷新 →
     * 快捷键栈捕获+冒泡两阶段）。对照原版 ReadBookActivity.dispatchKeyEvent →
     * keyHandler.dispatchKeyEvent 的 Activity 层拦截语义（原版连 onKeyUp 也消费，迁移版
     * repeatPolicy=TRIGGER 已内建抬起消费语义，KeyDown/KeyUp 都直接送分发即可）。
     *
     * 注册栈只在页面组合时非空（如阅读页 [io.legado.app.ui.compose.platform.VolumeKeyPageTurnHandler]），
     * 故桥接自然只在该页面生效，无全局开关。两阶段均从 Activity 层可达（不再依赖焦点链,
     * 顺带修复阅读/漫画方向键在无焦点场景的响应）; 未命中时交还原链路（系统音量等），
     * 带修饰键/功能键的组合由捕获阶段消费, 不抢占输入框文本输入。
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val composeEvent = KeyEvent(event)
        if (AppKeyRouter.dispatchPlatform(composeEvent)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        return try {
            super.dispatchTouchEvent(ev)
        } catch (e: IllegalArgumentException) {
            e.printStackTrace()
            false
        }
    }

    override fun finish() {
        currentFocus?.hideSoftInput()
        super.finish()
    }
}
