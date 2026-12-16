package io.legado.app.help.media

import io.legado.app.help.tts.OhosReadAloudHost
import io.legado.app.model.audio.AudioLyricOverlay
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.utils.KS_JSON
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * 鸿蒙端系统媒体控制: 经 NAPI 桥与 ArkTS 的 AVSession (播控中心 / 锁屏卡片 / 长时任务) 收发。
 *
 * 归属判定与取值都在 [SystemMediaControl], 这里只做 JSON 编解码。
 */
object OhosMediaNotificationController : NowPlayingSink, OhosNativeBridge.MediaEventListener {

    /** ArkTS isDesktopLyricSupported 回投; 未查询/不支持时为 false, 入口隐藏。 */
    private val desktopLyricSupportState = MutableStateFlow(false)
    val desktopLyricSupportFlow: StateFlow<Boolean> get() = desktopLyricSupportState
    val desktopLyricSupported: Boolean get() = desktopLyricSupportState.value

    /** 查询系统歌词组件能力 (API 23+ 且设备支持才为 true); 查询异常由 ArkTS 侧重试。 */
    fun queryDesktopLyric() = send(MediaCommand(action = "queryDesktopLyric"))

    /** 交给 ArkTS 的 AVSession 元数据 lyric 字段; visible=false 时关闭系统歌词组件。 */
    fun setDesktopLyric(lrc: String, visible: Boolean) {
        // 能力未确认/不支持时不发跨端命令, 不无意义地触碰系统会话。
        if (!desktopLyricSupportState.value) return
        send(
            MediaCommand(
                action = "setDesktopLyric",
                lyric = lrc.takeIf { it.isNotEmpty() },
                visible = visible,
            )
        )
    }

    // ===== NowPlayingSink =====

    override fun sync(info: NowPlayingInfo) {
        send(
            MediaCommand(
                action = "syncNowPlaying",
                title = info.title,
                artist = info.bookName,
                album = info.author,
                duration = info.durationMs,
                position = info.positionMs,
                speed = info.playbackRate,
                isPlaying = info.isPlaying,
                isPaused = info.isPaused,
                isLoading = info.isLoading,
                coverUrl = info.coverUrl?.takeIf { it.isNotBlank() },
            )
        )
    }

    override fun clear() = send(MediaCommand(action = "clearNowPlaying"))

    /** 鸿蒙音频焦点由 AVPlayer 按 StreamUsage 自动申请/归还, 无需应用侧介入。 */
    override fun setAudioFocus(active: Boolean, exclusive: Boolean) = Unit

    // ===== 播控中心指令 =====

    override fun onMediaEvent(eventJson: String) {
        val payload = runCatching {
            KS_JSON.decodeFromString(SessionCommandPayload.serializer(), eventJson)
        }.getOrNull() ?: return
        when (payload.event) {
            "desktopLyricSupported" -> {
                desktopLyricSupportState.value = payload.supported == true
                return
            }

            // 只由 ArkTS 确认的 6600111 / 查询 false 回投; 传输或销毁竞态错误不会走到这里。
            "desktopLyricUnsupported" -> {
                desktopLyricSupportState.value = false
                AudioLyricOverlay.setEnabled(false)
                return
            }
        }
        if (payload.event != "onCommand") return
        val command = when (payload.command) {
            "play" -> RemoteMediaCommand.Play
            "pause" -> RemoteMediaCommand.Pause
            "stop" -> RemoteMediaCommand.Stop
            "next" -> RemoteMediaCommand.Next
            "previous" -> RemoteMediaCommand.Previous
            "seek" -> RemoteMediaCommand.Seek
            else -> return
        }
        SystemMediaControl.onRemoteCommand(command, payload.position ?: 0L)
    }

    private fun send(cmd: MediaCommand) =
        OhosNativeBridge.sendMediaCommand(KS_JSON.encodeToString(MediaCommand.serializer(), cmd))

    @Serializable
    private data class MediaCommand(
        val action: String,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val duration: Long? = null,
        val position: Long? = null,
        val speed: Float? = null,
        val isPlaying: Boolean? = null,
        val isPaused: Boolean? = null,
        val isLoading: Boolean? = null,
        val coverUrl: String? = null,
        val lyric: String? = null,
        val visible: Boolean? = null,
    )

    @Serializable
    private data class SessionCommandPayload(
        val event: String,
        val command: String? = null,
        val position: Long? = null,
        val supported: Boolean? = null,
    )
}

/** 注册鸿蒙端系统媒体控制 (播控事件监听 + 卡片写入端 + 朗读宿主)。 */
fun registerOhosMediaNotificationController() {
    OhosNativeBridge.setMediaEventListener(
        OhosNativeBridge.PLAYER_ID_SESSION,
        OhosMediaNotificationController
    )
    SystemMediaControl.registerSink(OhosMediaNotificationController)
    SystemMediaControl.registerReadAloudHost(OhosReadAloudHost)
}
