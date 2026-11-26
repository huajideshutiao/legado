package io.legado.app.ui.book.audio

import io.legado.app.help.media.OhosMediaNotificationController
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.audio.AudioLyricOverlay
import io.legado.app.model.audio.toOverlayLrcText
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.ui.compose.platform.syncGetString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 鸿蒙桌面歌词: 只把当前时间轴按显示模式序列化为 LRC 交给系统 AVSession 歌词组件。
 *
 * 组件是系统绘制的悬浮窗 (API 23+), 应用不创建 WindowManager 悬浮窗、不走 PiP 降级;
 * 可见性与样式由系统控制, 这里只决定"给哪段文本 / 显示还是隐藏"。
 */
object OhosAudioLyricOverlayHost {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var attached = false
    private var lastVisible: Boolean? = false
    private var lastLrc: String = ""

    fun attach() {
        if (attached) return
        attached = true
        scope.launch {
            // registerOhosProviders 早于 EntryAbility 的 media tsfn 注入; 早发一定被丢弃
            while (isActive && !OhosNativeBridge.isMediaBridgeReady()) delay(50)
            // 先查询系统能力, 不支持时入口保持隐藏, 不建 AVSession、不尝试组件。
            // StateFlow 初值 false 是"未查询"; first { it } 等 ArkTS 回投 true, 即使
            // 查询结果在订阅前已到达也不会被 drop(1) 丢掉; 不支持时协程挂起, 不建收集器。
            OhosMediaNotificationController.queryDesktopLyric()
            OhosMediaNotificationController.desktopLyricSupportFlow.first { it }
            combine(
                AudioLyricOverlay.enabled,
                AudioLyricOverlay.style,
                AudioPlayShared.durLrc,
            ) { enabled, style, lrc ->
                val timeline = lrc?.toOverlayLrcText(style.displayMode).orEmpty()
                val text = if (timeline.isEmpty() && enabled) {
                    // 系统组件只读 LRC; 无时间轴时给一条标题 + 暂无同步的静态行,
                    // 与 Android/iOS 的"暂无同步歌词"可见态对齐, 避免开关开着却全空。
                    val title = AudioPlayShared.durChapter?.title?.takeIf { it.isNotBlank() }
                        ?: AudioPlayShared.book?.name.orEmpty()
                    val noSync = syncGetString("audio_lyric_overlay_no_sync")
                    val first = title.ifBlank { noSync }
                    "[00:00.000]$first\r\n[00:00.000]$noSync\r\n"
                } else {
                    timeline
                }
                val visible = enabled && text.isNotEmpty()
                text to visible
            }.collect { (lrcText, visible) ->
                if (visible == lastVisible && lrcText == lastLrc) return@collect
                lastVisible = visible
                lastLrc = lrcText
                OhosMediaNotificationController.setDesktopLyric(lrcText, visible)
            }
        }
    }
}
