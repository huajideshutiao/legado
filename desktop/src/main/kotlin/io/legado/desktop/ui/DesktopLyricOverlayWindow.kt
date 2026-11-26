package io.legado.desktop.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.audio.AudioLyricOverlay
import io.legado.app.model.audio.LyricOverlayDisplayMode
import io.legado.app.model.audio.LyricOverlayStyle
import io.legado.app.ui.book.audio.AudioLyricOverlayContent
import io.legado.app.ui.book.audio.AudioLyricOverlayStyleCard
import io.legado.app.ui.compose.platform.DesktopAppConfigProvider
import io.legado.app.ui.compose.platform.DesktopThemeStoreProvider
import io.legado.app.ui.compose.platform.LocalAppConfigProvider
import io.legado.app.ui.compose.platform.LocalEventBusProvider
import io.legado.app.ui.compose.platform.LocalThemeStoreProvider
import io.legado.app.ui.compose.platform.SharedEventBusProvider
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.utils.FlowBus
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Window
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect

/**
 * 桌面歌词浮窗: 独立同级窗口 (不是主窗口内容, 不继承窗口控制条)。
 *
 * 可见条件 = 本次会话开关 && 播放态 PLAY/PAUSE; stopPlay 切章的临时 STOP 收起,
 * 下章/恢复同一开关再显示。无边框/透明/不夺焦/置顶, UTILITY 不进任务栏;
 * 拖动沿用标题栏的窗口拖动实现, 松手落位置, 关闭窗口即关歌词且不动播放。
 *
 * 桌面没有可复用的熄屏/锁屏状态通道, 该细节不在本端实现 (Android 由悬浮窗宿主接系统广播)。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DesktopLyricOverlayWindow() {
    val enabled by AudioLyricOverlay.enabled.collectAsState()
    val style by AudioLyricOverlay.style.collectAsState()
    var status by remember { mutableStateOf(AudioPlayShared.status) }
    LaunchedEffect(Unit) {
        FlowBus.withSticky(EventBus.AUDIO_STATE).collect { value ->
            if (value is Int) status = value
        }
    }
    if (!enabled || (status != Status.PLAY && status != Status.PAUSE)) return

    var showStyle by remember { mutableStateOf(false) }

    val prefs = PreferenceProviders.get()
    val hasSavedPosition = prefs.contains(PreferKey.audioLyricOverlayX) &&
        prefs.contains(PreferKey.audioLyricOverlayY)
    val savedX = prefs.getInt(PreferKey.audioLyricOverlayX, 0)
    val savedY = prefs.getInt(PreferKey.audioLyricOverlayY, 0)
    val initialBounds = if (hasSavedPosition) {
        screenBoundsAt(savedX, savedY)
    } else {
        defaultScreenBounds()
    }
    val initialWidthDp = style.widthDp.coerceAtMost(initialBounds.width).coerceAtLeast(1)
    // 只用于初始落点预算; 实际窗口高度首帧由内容 onSizeChanged 决定, 与 Android WRAP_CONTENT 一致。
    val expectedHeightDp = lyricOverlayHeightDp(style)
    val initialX = if (hasSavedPosition) {
        savedX
    } else {
        initialBounds.x + (initialBounds.width - initialWidthDp) / 2
    }
    val initialY = if (hasSavedPosition) {
        savedY
    } else {
        initialBounds.y + (initialBounds.height - expectedHeightDp - 80).coerceAtLeast(0)
    }
    val maxInitialX = initialBounds.x + (initialBounds.width - initialWidthDp).coerceAtLeast(0)
    val maxInitialY = initialBounds.y + (initialBounds.height - expectedHeightDp).coerceAtLeast(0)
    val windowState = rememberWindowState(
        position = WindowPosition.Absolute(
            initialX.coerceIn(initialBounds.x, maxInitialX).dp,
            initialY.coerceIn(initialBounds.y, maxInitialY).dp,
        ),
        // 初始给屏高作为测量上限, 首帧收缩到内容实际高度。
        size = DpSize(initialWidthDp.dp, initialBounds.height.dp),
    )
    SwingWindow(
        onCloseRequest = { AudioLyricOverlay.setEnabled(false) },
        state = windowState,
        visible = true,
        title = "",
        decoration = WindowDecoration.Undecorated(),
        transparent = true,
        resizable = false,
        focusable = false,
        alwaysOnTop = true,
        init = { it.type = Window.Type.UTILITY },
    ) {
        val density = LocalDensity.current
        LaunchedEffect(style.widthDp, window) {
            val bounds = window.graphicsConfiguration?.bounds
                ?: screenBoundsAt(window.x, window.y)
            val widthDp = style.widthDp.coerceAtMost(bounds.width).coerceAtLeast(1)
            windowState.size = DpSize(widthDp.dp, windowState.size.height)
            val position = windowState.position
            if (position is WindowPosition.Absolute) {
                val maxX = bounds.x + (bounds.width - widthDp).coerceAtLeast(0)
                val x = position.x.value.coerceIn(bounds.x.toFloat(), maxX.toFloat())
                if (x != position.x.value) {
                    windowState.position = WindowPosition.Absolute(x.dp, position.y)
                }
            }
        }
        DisposableEffect(window) {
            onDispose { persistOverlayPosition(window) }
        }
        AudioLyricOverlayContent(
            onClose = { AudioLyricOverlay.setEnabled(false) },
            onOpenStyle = { showStyle = true },
            dragModifier = Modifier.windowDragger(window, onMoved = {
                persistOverlayPosition(window)
            }),
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(unbounded = true)
                .onSizeChanged { size ->
                    if (size.height <= 0) return@onSizeChanged
                    val bounds = window.graphicsConfiguration?.bounds
                        ?: screenBoundsAt(window.x, window.y)
                    val widthDp = style.widthDp.coerceAtMost(bounds.width).coerceAtLeast(1)
                    val contentHeightDp = with(density) { size.height.toDp() }
                    val screenHeightDp = with(density) { bounds.height.toDp() }
                    val heightDp = contentHeightDp.coerceAtMost(screenHeightDp)
                    windowState.size = DpSize(widthDp.dp, heightDp)
                    val position = windowState.position
                    if (position is WindowPosition.Absolute) {
                        val maxX = bounds.x + (bounds.width - widthDp).coerceAtLeast(0)
                        val maxY = bounds.y + (bounds.height - heightDp.value).coerceAtLeast(0f)
                        val x = position.x.value.coerceIn(bounds.x.toFloat(), maxX.toFloat())
                        val y = position.y.value.coerceIn(bounds.y.toFloat(), maxY)
                        if (x != position.x.value || y != position.y.value) {
                            windowState.position = WindowPosition.Absolute(x.dp, y.dp)
                        }
                    }
                },
        )
        if (showStyle) {
            DesktopLyricOverlayStyleWindow(
                anchor = window,
                onClose = { showStyle = false },
            )
        }
    }
}

/**
 * 桌面歌词外观设置窗口: 独立置顶无边框窗口, 优先贴在浮窗上方/下方; 屏幕空间不足时居中。
 * 尺寸固定, 面板内容超出时在卡片内滚动; 关闭浮窗/停止播放时随外层组合一起销毁。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DesktopLyricOverlayStyleWindow(
    anchor: java.awt.Window,
    onClose: () -> Unit,
) {
    val bounds = anchor.graphicsConfiguration?.bounds
        ?: screenBoundsAt(anchor.x, anchor.y)
    val width = STYLE_WINDOW_WIDTH_DP.coerceAtMost(bounds.width).coerceAtLeast(1)
    val height = STYLE_WINDOW_HEIGHT_DP.coerceAtMost(bounds.height).coerceAtLeast(1)
    val above = anchor.y - height - STYLE_WINDOW_GAP_DP
    val below = anchor.y + anchor.height + STYLE_WINDOW_GAP_DP
    val y = when {
        above >= bounds.y -> above
        below + height <= bounds.y + bounds.height -> below
        else -> bounds.y + (bounds.height - height) / 2
    }
    val x = (anchor.x + (anchor.width - width) / 2)
        .coerceIn(bounds.x, bounds.x + (bounds.width - width).coerceAtLeast(0))
    val state = rememberWindowState(
        position = WindowPosition.Absolute(x.dp, y.dp),
        size = DpSize(width.dp, height.dp),
    )
    SwingWindow(
        onCloseRequest = onClose,
        state = state,
        visible = true,
        title = "",
        decoration = WindowDecoration.Undecorated(),
        transparent = true,
        resizable = false,
        focusable = true,
        alwaysOnTop = true,
        init = { it.type = Window.Type.UTILITY },
    ) {
        DesktopLyricOverlayStyleTheme(anchor = IntSize(width, height)) {
            AudioLyricOverlayStyleCard(onClose = onClose)
        }
    }
}

/** 设置窗口的 AppTheme 注入: 浮窗组合在 AppTheme 之外, 设置卡片需要在应用主题里取色。 */
@Composable
private fun DesktopLyricOverlayStyleTheme(
    anchor: IntSize,
    content: @Composable () -> Unit,
) {
    val themeStoreProvider = remember { DesktopThemeStoreProvider() }
    val appConfigProvider = remember { DesktopAppConfigProvider() }
    val eventBusProvider = remember { SharedEventBusProvider() }
    CompositionLocalProvider(
        LocalThemeStoreProvider provides themeStoreProvider,
        LocalAppConfigProvider provides appConfigProvider,
        LocalEventBusProvider provides eventBusProvider,
    ) {
        AppTheme(anchor = anchor) {
            content()
        }
    }
}

private const val STYLE_WINDOW_WIDTH_DP = 420
private const val STYLE_WINDOW_HEIGHT_DP = 560
private const val STYLE_WINDOW_GAP_DP = 12

private fun defaultScreenBounds(): Rectangle =
    GraphicsEnvironment.getLocalGraphicsEnvironment()
        .defaultScreenDevice.defaultConfiguration.bounds

/** 点所在屏幕的 bounds; 不在任何屏幕内 (如显示器刚拔掉) 时用默认屏。 */
private fun screenBoundsAt(x: Int, y: Int): Rectangle {
    val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
    return env.screenDevices.asSequence()
        .map { it.defaultConfiguration.bounds }
        .firstOrNull { it.contains(x, y) }
        ?: env.defaultScreenDevice.defaultConfiguration.bounds
}

/** 初始落点预算: 双语按四行、单行模式按两行; 实际高度由内容测量决定 (不自行测量文本)。 */
private fun lyricOverlayHeightDp(style: LyricOverlayStyle): Int {
    val lineHeight = (style.fontSizeSp * 1.4f).roundToInt()
    val rows = if (style.displayMode == LyricOverlayDisplayMode.BILINGUAL) 4 else 2
    return lineHeight * rows + 24
}

private fun persistOverlayPosition(window: java.awt.Window) {
    val prefs = PreferenceProviders.get()
    prefs.putInt(PreferKey.audioLyricOverlayX, window.x)
    prefs.putInt(PreferKey.audioLyricOverlayY, window.y)
}
