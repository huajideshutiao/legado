package io.legado.app.ui.book.video

import kotlin.concurrent.Volatile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.interop.ArkUIView2
import androidx.compose.ui.napi.js
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.utils.KS_JSON
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/**
 * 鸿蒙端 [VideoPlayPlatformProvider]: 控制器经 napi Media 桥操作 AVPlayer (playerId "videoBook"),
 * 画面经 CPF [ArkUIView2] interop 混排 ArkTS XComponent surface。
 *
 * 控制器复用 [OhosNativeBridge] 的 media tsfn + @CName legado_media_event 事件回调,
 * 与 OhosAudioPlayCommander ("audioBook") / OhosHttpTtsPlayer ("httpTts") 各持独立 AVPlayer 实例。
 */
object OhosVideoPlayPlatformProvider : VideoPlayPlatformProvider {

    private val mainScope = CoroutineScope(SupervisorJob() + mainDispatcher)

    override fun createController(
        screenModel: VideoPlayScreenModel,
        onPlaybackEnded: () -> Unit,
    ): VideoPlayerController = OhosVideoPlayerController(screenModel, onPlaybackEnded)

    /**
     * 画面渲染: 经 CPF interop 把 ArkTS 的 XComponent(type:'surface') 混排进 Compose 层级。
     *
     * ArkTS 侧需以 [ARKUI_BUILDER_VIDEO_SURFACE] 为 key 调 `registerComposeInteropBuilder`
     * 注册一个 @Builder, 内部 `XComponent({type:'surface'}).onLoad{}` 取到 surfaceId 后
     * 按参数里的逻辑播放面 owner 登记给 MediaBridgeHandler, 只由该 owner 的槽绑面。
     * 播控命令仍走既有 media tsfn 通道, 与本视图无耦合。
     *
     * interactive=false: 触摸留给 Compose 控件层 (进度条/手势), ArkUI 侧不参与触摸测试。
     */
    @Composable
    override fun RenderSurface(
        controller: VideoPlayerController,
        screenModel: VideoPlayScreenModel,
        modifier: Modifier,
    ) {
        val videoUrl by screenModel.shared.videoUrl.collectAsState()
        val url = videoUrl?.url
        // headerMap 必须与 url 同轨取: 书源视频与外部直投地址常靠 Referer/Cookie 过 CDN 防盗链,
        // 只把 url 递给 AVPlayer 就是裸请求 → 403, 观感是"黑屏一下然后报错"
        val headers = videoUrl?.headerMap?.toMap().orEmpty()
        val ohosController = controller as OhosVideoPlayerController

        // 画面缩放: 以控制器为键 (控制器换实例后也要重发一次), 经 media 命令通道推给 ArkTS 侧 ——
        // XComponent 是原生 surface 混排节点, Compose 的图层变换作用不到它。
        LaunchedEffect(ohosController) {
            snapshotFlow { screenModel.zoom.value }.collect { ohosController.applyZoom(it) }
        }

        LaunchedEffect(url, headers) {
            if (url != null) {
                ohosController.loadUrl(url, headers)
            } else {
                // 切章/刷新把源置 null 只是"没有新源"的数据状态, 不是命令:
                // 不显式 stop 的话上一章画面与声音会一直播到新章解析完
                ohosController.stop()
            }
        }

        // 无源时一般把 XComponent 移出组合: AVPlayer 渲染到的是 ArkUI 侧的 surface, 新源到达前
        // 那块 surface 还留着上一章的末帧 (声音已停但画面不走), 移出就让位给黑底。
        // 但本页仍在系统小窗 (或进入请求期) 时, 这块面就是小窗的内容: 拆掉等于把小窗内容抽走,
        // 所以只在本页不在小窗时才移除。
        val pipEntering by screenModel.pipEntering.collectAsState()
        val keepSurface = url != null || pipEntering ||
            rememberIsInPictureInPicture(ohosController) == true
        if (keepSurface) {
            // 本面的实际绑定在组合内建立并挂到所属控制器: 真实 onLoad 送达的 surfaceId 记在本面,
            // 组合离开/放弃/onRelease 都按这个实际对象解除; 非空源切换分支不重建, 就绪态延续
            val pipBinding = remember(ohosController) {
                PipSurfaceBinding(ohosController).also { ohosController.pipBinding = it }
            }
            // 逻辑播放面 owner 经 builder 参数下发 (与视图建立同步, 不经异步命令通道)
            val pipParameter = remember(pipBinding, ohosController) {
                js {
                    "pipOwner"(ohosController.ownerLease)
                }
            }
            ArkUIView2(
                name = ARKUI_BUILDER_VIDEO_SURFACE,
                modifier = modifier.fillMaxSize(),
                background = Color.Black,
                interactive = false,
                parameter = pipParameter,
                onRelease = { pipBinding.release() },
            )
        } else {
            Box(modifier.fillMaxSize().background(Color.Black))
        }
    }

    @Composable
    override fun rememberGestureController(
        controller: VideoPlayerController,
        screenModel: VideoPlayScreenModel,
    ): VideoGestureController? {
        val ohosController = controller as? OhosVideoPlayerController ?: return null
        return remember(ohosController) {
            VideoGestureController(
                // 手势侧读数保持原样 (读控制器字段): speed/亮度/音量都是本端真值;
                // 快照只是给共享层回显用的唯一数据源 (播放意图例外, 快照里有现成的)
                playWhenReady = { ohosController.playback.value.playWhenReady },
                positionMs = { ohosController.positionMs },
                durationMs = { ohosController.durationMs },
                speed = { ohosController.speed },
                setSpeed = { ohosController.setSpeed(it) },
                onPlayPause = { ohosController.playPause() },
                seekTo = { ohosController.seekTo(it) },
                readBrightness = {
                    // 不可读时给 null 而不是 0.5f: 拿假基线会让第一帧就把系统亮度硬拉到一半
                    if (ohosController.brightness >= 0f) ohosController.brightness else null
                },
                writeBrightness = { ohosController.setBrightness(it) },
                readVolume = { ohosController.volume },
                writeVolume = { ohosController.setVolume(it) },
                onToggleControls = screenModel::onToggleControls,
                onGestureText = screenModel::onGestureText,
                // 画面缩放: 手势只改共享状态, 由渲染面推给 ArkTS 侧施加 (见 RenderSurface)
                zoom = VideoZoomHandle(
                    current = { screenModel.zoom.value },
                    set = screenModel::onZoomChange,
                    aspectRatio = { screenModel.videoAspectRatio.value },
                ),
            )
        }
    }

    /** ArkTS 侧 `registerComposeInteropBuilder` 的注册 key (需与 ets 端字面量一致)。 */
    const val ARKUI_BUILDER_VIDEO_SURFACE: String = "legadoVideoSurface"

    /** 逻辑播放面身份分配 (每个 controller 一次, 同面换源不变)。 */
    private val ownerLeaseSeq = atomic(0L)

    /** 装源序号分配 (全局单调, 新旧 controller 不共用实例归零序号)。 */
    private val sourceSeq = atomic(0L)

    internal fun nextOwnerLease(): Long = ownerLeaseSeq.incrementAndGet()
    internal fun nextSourceSeq(): Long = sourceSeq.incrementAndGet()

    /** 已认领的最高视频面 owner (owner 全局单调; 其中仍活跃者为当前面)。 */
    private var highestOwnerLease = 0L
    private var currentOwnerActive = false
    private var currentOwner: OhosVideoPlayerController? = null

    override fun bindCurrentVideo(controller: VideoPlayerController?) {
        val c = controller as? OhosVideoPlayerController ?: return
        if (c.ownerLease < highestOwnerLease) return
        if (c.ownerLease == highestOwnerLease) {
            if (!currentOwnerActive || currentOwner === c) return
        }
        highestOwnerLease = c.ownerLease
        currentOwner = c
        currentOwnerActive = true
        c.bindAsCurrentOwner()
    }

    internal fun isCurrentOwner(ownerLease: Long): Boolean =
        currentOwnerActive && highestOwnerLease == ownerLease

    override fun applyFullscreen(enabled: Boolean) {
        // 沉浸式布局恒开 (宿主启动时建立), 全屏只控制系统栏显隐
        OhosNativeBridge.setWindowSystemBarEnable(!enabled, !enabled)
    }

    /**
     * 鸿蒙的系统级全屏 = 锁横屏 + 隐藏系统栏, 两者必须一起做。
     *
     * 上一版只 `setWindowPreferredOrientation(2)`: 画面转成横屏但状态栏/导航栏还在, 而页面
     * 已按全屏布局渲染 (共享层读 [rememberSystemFullScreen] = null → 用页面意图标志),
     * 观感就是"图标显示退出全屏、实际根本没全屏"。这里复用 [applyFullscreen] 的同一条
     * 系统栏通道补齐缺失的一半; 退出时同时复位方向 (0 = UNSPECIFIED)。
     */
    override fun applySystemFullScreen(enabled: Boolean) {
        // 横屏全屏: 2=LANDSCAPE / 0=UNSPECIFIED (枚举映射见 OhosPlatformServices.setOrientation)
        OhosNativeBridge.setWindowPreferredOrientation(if (enabled) 2 else 0)
        OhosNativeBridge.setWindowSystemBarEnable(!enabled, !enabled)
    }

    /**
     * 鸿蒙全屏是页面意图驱动 (锁向 + 隐藏系统栏, 没有"窗口真实全屏态"可读), 返回 null
     * 让共享层沿用 `UiState.isSystemFullScreen`。
     *
     * 也不需改 [supportsSystemBack]: ArkUI 返回键已接到 OnBackPressedDispatcher
     * (见 PlatformBackHandler.ohos.kt), 全屏期间用户总有系统返回可退。
     */
    @Composable
    override fun rememberSystemFullScreen(): Boolean? = null

    /**
     * ArkTS onLoad 平台事件: 真实 surfaceId 记到该 owner 当前实际面的绑定上;
     * 不是当前面的迟到事件是卸载/旧面取消, 静默丢弃 (就绪事实本就属于该面自身)。
     */
    internal fun onPipSurfaceReady(surfaceId: String?, owner: Long?) {
        mainScope.launch {
            val binding = owner
                ?.let { lease -> currentOwner?.takeIf { it.ownerLease == lease }?.pipBinding }
                ?: return@launch
            surfaceId?.let { binding.surfaceId = it }
        }
    }

    /** 画中画真实态 (ArkTS PiPWindow stateChange 事件驱动, Compose 可观察)。 */
    internal var pipActive: Boolean by mutableStateOf(false)

    /** 当前真实在窗的逻辑播放面 (null = 该绑定已终态/不在窗)。 */
    private var actualPipOwner: OhosVideoPlayerController? by mutableStateOf(null)

    /** 当前在飞/在窗的实际面绑定 (至多一份, 持到真实终态; 不按请求编号建表)。 */
    private var activePipBinding: PipSurfaceBinding? by mutableStateOf(null)

    /**
     * 画中画真实态: 按真实在窗绑定所属的逻辑面判定; null 调用返回整体事实。
     * 旧窗口的收尾事件不会把新面的在窗事实清掉。
     */
    @Composable
    override fun rememberIsInPictureInPicture(controller: VideoPlayerController?): Boolean {
        val c = controller as? OhosVideoPlayerController ?: return pipActive
        return pipActive && actualPipOwner === c
    }

    override val participatesInPictureInPicture: Boolean get() = true

    /** 本面真实 onLoad 已送达 surfaceId (绑定挂在控制器上, 读到的是本面自己的事实)。 */
    @Composable
    override fun rememberPictureInPictureStartable(controller: VideoPlayerController?): Boolean? {
        val c = controller as? OhosVideoPlayerController ?: return false
        return c.pipBinding?.surfaceId != null
    }

    /**
     * 经 media 命令通道请求 ArkTS 拉起画中画 (PiPWindow, 见 MediaBridgeHandler.startVideoPip)。
     * 请求挂在本面实际 surface 的唯一结算槽上, 成功/失败由 videoPipState 平台事件按 owner+surfaceId 结算;
     * 面未就绪或已在窗时当场按真实结果结束请求期 (共享层据返回值立即收尾)。
     */
    override fun enterPictureInPicture(
        controller: VideoPlayerController?,
        onSettled: () -> Unit,
    ): Boolean {
        val c = controller as? OhosVideoPlayerController ?: return false
        val binding = c.pipBinding ?: return false
        if (binding.released || binding.surfaceId == null) return false
        // 已在窗: 请求目标已达成, 只结算不再重复拉起
        if (pipActive && actualPipOwner === c) {
            onSettled()
            return false
        }
        binding.settle = onSettled
        activePipBinding = binding
        c.enterPictureInPicture()
        return true
    }

    /**
     * 画中画事件归属: 只认当前在飞/在窗的实际面绑定 —— 旧面/旧窗的收尾不结算新请求、不清新面事实;
     * 非终态事件不预清在窗事实, 绑定保留到真实 STOPPED。
     */
    internal fun onPipStateEvent(
        isPip: Boolean?,
        message: String?,
        surfaceId: String?,
        owner: Long?,
        terminal: Boolean?,
    ) {
        mainScope.launch {
            handlePipStateEvent(isPip, message, surfaceId, owner, terminal)
        }
    }

    private fun handlePipStateEvent(
        isPip: Boolean?,
        message: String?,
        surfaceId: String?,
        owner: Long?,
        terminal: Boolean?,
    ) {
        // 绑定已终态/不存在: 迟到事件不再改整体态、也不再重复提示
        val binding = activePipBinding ?: return
        if (owner != null && owner != binding.controller.ownerLease) return
        if (surfaceId != null && surfaceId != binding.surfaceId) return
        fun settleBinding() {
            val callback = binding.settle ?: return
            binding.settle = null
            if (!binding.released) callback()
        }
        if (message != null) {
            if (terminal == true) {
                activePipBinding = null
                if (actualPipOwner === binding.controller) {
                    actualPipOwner = null
                    pipActive = false
                }
                settleBinding()
                if (!binding.released) {
                    Toasters.get().toast(message)
                }
            } else if (!binding.released) {
                // 非终态错误只提示: 实际窗事实与绑定保留到真实 STOPPED
                Toasters.get().toast(message)
            }
            return
        }
        when {
            isPip == true -> {
                actualPipOwner = binding.controller
                pipActive = true
                settleBinding()
            }

            terminal == true -> {
                activePipBinding = null
                if (actualPipOwner === binding.controller) {
                    actualPipOwner = null
                    pipActive = false
                }
                settleBinding()
            }
            // 非终态退出不预清已在窗事实: 保持到 STOPPED 终态
        }
    }

    /**
     * 页面/播放器释放: 不伪造退出、不作废其他面的事实; 只保留本面绑定到真实终态,
     * 释放期的请求结算回调不再回打已销毁的页面。停窗命令随 release 命令按 owner 下发。
     */
    internal fun onControllerReleased(controller: OhosVideoPlayerController) {
        if (currentOwner === controller) {
            currentOwner = null
            currentOwnerActive = false
        }
        controller.pipBinding?.let {
            it.released = true
            it.settle = null
        }
    }
}

/**
 * 一个真实渲染面的画中画绑定: 由所属控制器直接持有, 不设随机认领串与按请求编号的全局表。
 *
 * - [surfaceId]: 本面真实 onLoad 送达的面 id (null = 面未就绪, 此时不能起窗);
 * - [settle]: 本面当前进入请求的唯一结算槽 (一面同时只有一个在飞请求);
 * - [released]: 页面已释放, 迟到回调不再回打已销毁的页面。
 */
internal class PipSurfaceBinding(
    val controller: OhosVideoPlayerController,
) : RememberObserver {
    var surfaceId: String? by mutableStateOf(null)
    var settle: (() -> Unit)? = null
    var released = false

    /** 组合离开/放弃/onRelease: 按实际对象从控制器解除本面 (继任面另建对象, 不受影响)。 */
    fun release() {
        released = true
        settle = null
        if (controller.pipBinding === this) {
            controller.pipBinding = null
        }
    }

    override fun onRemembered() {}
    override fun onForgotten() = release()
    override fun onAbandoned() = release()
}

/**
 * 视频播放控制器: 命令经 napi Media 桥发 ArkTS AVPlayer, 事件回推缓存状态。
 * playerId 固定 "videoBook", 与音频书/HttpTTS 互不抢占 (同 OhosAvAudioPlayController 模式)。
 *
 * 播放态以 [playback] 单一快照流回显 (共享层不再缓存播放态, 平台也不再"记得回灌"):
 * ArkTS 上报的 playing/paused/buffering/ready/end 与本地命令下发一起折叠进快照,
 * 判定口径见 [PlaybackSnapshot]。
 */
class OhosVideoPlayerController(
    private val screenModel: VideoPlayScreenModel,
    private val onPlaybackEnded: () -> Unit,
) : VideoPlayerController, OhosNativeBridge.MediaEventListener {

    /** 本逻辑播放面的稳定身份 (同面换书/换章不变; 媒体槽与画面记录按它归属)。 */
    internal val ownerLease: Long = OhosVideoPlayPlatformProvider.nextOwnerLease()
    private val eventScope = CoroutineScope(SupervisorJob() + mainDispatcher)

    /** 本面实际的画中画绑定 (RenderSurface 组合内建立并挂上; 面卸载/页面释放即解除)。 */
    internal var pipBinding: PipSurfaceBinding? by mutableStateOf(null)

    @Volatile
    private var playing = false

    /**
     * 用户播放意图 (对照 media3 playWhenReady): 命令下发时置位, ArkTS 事件同步。
     * 不能用 [playing] 顶替 —— 缓冲中 playing 为 false, 播放钮会在卡顿瞬间跳成播放三角。
     */
    @Volatile
    private var playWhenReady = true

    @Volatile
    var speed = 1f
        private set

    @Volatile
    var volume = 1f
        private set

    @Volatile
    var brightness = -1f
        private set
    @Volatile
    private var cachedDuration = 0L
    @Volatile
    private var cachedPosition = 0L
    /** 本次装载的地址 (http(s) 直链 / 本地 URI); null = 未装载、已 stop 或出错卸载 */
    @Volatile
    private var loadedUrl: String? = null
    /** 本次装载的请求头 (与 [loadedUrl] 一起构成"已装源"去重事实; 只在网络流播时非空) */
    @Volatile
    private var loadedHeaders: Map<String, String> = emptyMap()
    /**
     * 本面最后一次实际装源的序号 (全局单调分配, ArkTS 槽与事件按 seq+owner 对账)。
     * 旧一轮装载的晚到事件与别面事件据此丢弃; stop/release 命令仍指向该实际槽。
     */
    @Volatile
    private var lastSourceSeq = 0L
    /**
     * 本次装载走的是哪条通道: true = 本地 fd (`setSource`), false = 网络流播 (`setSourceUrl`)。
     * 与 [loadedUrl] 同拍写入; 缓冲回显与错误文案要按通道区分 (见 [bufferedMs])。
     */
    @Volatile
    private var loadedLocal = false
    @Volatile
    private var listenerRegistered = false
    /** AVPlayer prepare 完成 (onReady) 前视为加载中 */
    @Volatile
    private var ready = false
    /** 缓冲百分比 (ArkTS onBufferingUpdate 推送, 0-100) */
    @Volatile
    private var bufferingPercent = 100

    /** 已缓存时长 ms (ArkTS onCachedDuration 推送 = AVPlayer CACHED_DURATION 档) */
    @Volatile
    private var cachedBufferedMs = 0L

    /** 播完标记 (对照 media3 STATE_ENDED, ArkTS onEndOfMedia 置位) */
    @Volatile
    private var ended = false

    /** 本次装载待恢复的起播位置; AVPlayer 未 prepared 时 seek 不可靠, 等 ArkTS onReady 再应用 */
    @Volatile
    private var pendingStartSeekMs = 0L

    /** 起播位置是否已应用 (含本次无需应用), 保证一次装载只生效一次 */
    @Volatile
    private var startSeekApplied = true

    /** 缓冲中: 链接就绪后 AVPlayer 未 prepare 完成 (onReady 前), 或缓冲百分比 < 100 (起播/卡顿/seek)。 */
    val isBuffering: Boolean
        get() = !ready || bufferingPercent < 100

    val isPlaying: Boolean
        get() = playing

    private val _playback = MutableStateFlow(PlaybackSnapshot())

    /** 播放态快照 (共享层回显唯一数据源) */
    override val playback: StateFlow<PlaybackSnapshot> = _playback.asStateFlow()

    /**
     * 把本地真值 + ArkTS 回推折叠成 [PlaybackSnapshot]。
     *
     * 各 `onMediaEvent` 分支与命令下发处都调它 (原先的 syncBuffering 只更新一条布尔流,
     * 共享层现在只读这一份快照)。无源 ([loadedUrl] == null) 时 idle = true, 缓冲判定
     * 强制落下, 免得 stop 后转圈常亮。
     */
    private fun publishPlayback() {
        val hasMedia = loadedUrl != null
        _playback.update {
            it.copy(
                playWhenReady = playWhenReady && hasMedia,
                isPlaying = playing && hasMedia,
                isBuffering = hasMedia && isBuffering,
                speed = speed,
                ended = ended,
                idle = !hasMedia,
            )
        }
    }

    /**
     * 装载播放源: 经 tsfn 发命令给 ArkTS, 由它创建 AVPlayer + 设源 + prepare。
     *
     * 两条通道按地址形态分流 (判据见 [unsupportedPlaySource]):
     * - http(s) 直链 → `setSourceUrl` + headers, ArkTS 走 `media.createMediaSourceWithUrl` 流播;
     * - `file://` 授权体 URI / 沙箱绝对路径 → `setSource`, ArkTS 用 `fs.openSync` 升成 fd 喂 AVPlayer
     *   (与音频书缓存播同一条通道, 画面靠 [ARKUI_BUILDER_VIDEO_SURFACE] 的 surface 照常出)。
     */
    fun loadUrl(url: String, headers: Map<String, String> = emptyMap()) {
        // 已装源事实 = 地址 + 请求头: 同址同头 (普通重组/重复触发) 不重装, 请求头变化必须重装
        if (url == loadedUrl && headers == loadedHeaders) return
        if (url.isBlank()) return  // 空串 = 这一拍还没有源 (不是错), 等下一次 videoUrl 变化
        unsupportedPlaySource(url)?.let { message ->
            // 装不了的源不下发命令 (ArkTS 侧也只会回一次 onError), 直接把文案报给页面:
            // loadedUrl 保持 null ⇒ 快照 idle, 不转圈、不黑屏, 错误走与播放失败同一条通道
            screenModel.dispatch(VideoPlayUiEvent.ShowError(message))
            return
        }
        // 起播语义由共享层随地址声明 ([autoPlay]): 装载新章节恒起播 (上一章的暂停不得被
        // 新章继承); 手选清晰度保持用户当前暂停意图。play 命令延到 onReady 再发:
        // ArkTS 侧 prepare 未完成时 play 会被状态机拒 (同 OhosAudioPlayCommander 的时序)。
        val keepPlaying = screenModel.shared.autoPlay.value || loadedUrl == null || playWhenReady
        val local = isLocalPlayUrl(url)
        loadedUrl = url
        loadedHeaders = headers
        loadedLocal = local
        val seq = OhosVideoPlayPlatformProvider.nextSourceSeq()
        lastSourceSeq = seq
        playWhenReady = keepPlaying
        ready = false
        playing = false
        ended = false
        bufferingPercent = 0
        cachedBufferedMs = 0L
        cachedDuration = 0L
        // 本次装载的起播位置: 与 videoUrl 同拍下发 (见 VideoPlayViewModelShared.startPositionMs),
        // 首屏恢复进度 / 书签定位 / 刷新续播 / 切清晰度都靠它, >0 时也照常起播
        pendingStartSeekMs = screenModel.shared.startPositionMs.value
        startSeekApplied = pendingStartSeekMs <= 0L
        ensureListener()
        sendCommand(
            if (local) {
                // 本地形态不带 headers: 请求头只对网络流有意义, 授权体 URI 的访问权在 fd 上
                MediaCommand(action = "setSource", path = url, owner = ownerLease, seq = seq)
            } else {
                MediaCommand(
                    action = "setSourceUrl",
                    url = url,
                    headers = headers.takeIf { it.isNotEmpty() },
                    owner = ownerLease,
                    seq = seq,
                )
            }
        )
        publishPlayback()
    }

    private fun ensureListener() {
        if (!listenerRegistered) {
            OhosNativeBridge.setMediaEventListener(OhosNativeBridge.PLAYER_ID_VIDEO_BOOK, this)
            listenerRegistered = true
        }
    }

    override val positionMs: Long get() = cachedPosition
    override val durationMs: Long get() = cachedDuration

    /**
     * 已缓冲到的时间点 (进度条缓冲层用)。
     *
     * AVPlayer 的 CACHED_DURATION 档给的是"已缓存时长", 从当前播放位置往后算,
     * 换成绝对时间点才能画进度条; 不用 [bufferingPercent] —— 那是起播缓冲进度,
     * 缓冲完成后恒 100, 折算成时长就是一条永远铺满的假缓冲条。
     *
     * 本地 fd 播是例外: `@ohos.multimedia.media.d.ts` 的 `on('bufferingUpdate')` 明写
     * "This subscription is supported only in network playback scenarios", 整只文件都在盘上
     * 时系统一条缓冲事件都不发, 照网络口径算就永远得到 0 (进度条缓冲层空着, 看着像没缓冲)。
     * 本地源的全部时长都可随机读, 缓冲层直接铺满 duration。
     */
    override val bufferedMs: Long
        get() {
            if (loadedLocal) return cachedDuration
            if (cachedBufferedMs <= 0L) return 0L
            val end = cachedPosition + cachedBufferedMs
            return if (cachedDuration > 0L) end.coerceAtMost(cachedDuration) else end
        }

    /**
     * 仅当当前装源仍是 [identity] 对应的媒体且 ArkTS 已回推 onReady 时给位置/时长。
     * 守卫取本控制器真实的装载事实 ([loadedUrl]/[loadedHeaders]/[ready]), 不按 url 单点猜;
     * 与本类 [loadUrl] 的装载去重守卫同一口径。
     * [ready] 进入点 = onMediaEvent("onReady"), 退出点 = loadUrl/stop/release/onError。
     */
    override fun playbackPositionFor(identity: VideoPlaybackIdentity): Pair<Long, Long>? {
        val loaded = loadedUrl ?: return null
        if (!ready || identity.url != loaded || identity.headers != loadedHeaders) return null
        val position = positionMs
        val duration = durationMs
        if (position < 0L || duration < 0L) return null
        return position to duration
    }

    override fun playPause() {
        if (playing || playWhenReady) {
            // 意图位 / playing 任一为真都算"正在播或在等播": 下发暂停并落下意图
            // (缓冲卡顿中 playing 还没回来, 只看它会按出一次 play)
            sendCommand(MediaCommand(action = "pause", owner = ownerLease, seq = lastSourceSeq))
            playing = false
            playWhenReady = false
        } else {
            if (ended) {
                // 播完后按播放 = 重播本片 (AVPlayer 停在 completed 时直接 play 不一定回头)
                ended = false
                cachedPosition = 0L
                sendCommand(
                    MediaCommand(action = "seekTo", position = 0L, owner = ownerLease, seq = lastSourceSeq)
                )
            }
            // play 命令只表示请求起播；重试计数只在 ArkTS 回推 onReady 后清零。
            sendCommand(MediaCommand(action = "play", owner = ownerLease, seq = lastSourceSeq))
            if (speed != 1f) {
                sendCommand(MediaCommand(action = "setSpeed", speed = speed, owner = ownerLease, seq = lastSourceSeq))
            }
            playWhenReady = true
        }
        publishPlayback()
    }

    /** 无条件暂停 (不 toggle): 对照原版点标题进详情前的 player?.pause() */
    override fun pause() {
        playWhenReady = false
        playing = false
        sendCommand(MediaCommand(action = "pause", owner = ownerLease, seq = lastSourceSeq))
        publishPlayback()
    }

    /**
     * 停止并卸载当前媒体 (渲染层观察到源被清空时调用)。
     *
     * 约束: ArkTS `handleMediaCommand` 的 action 白名单里只有 setSource/setSourceUrl/play/
     * pause/stop/seekTo/setSpeed/syncNowPlaying/clearNowPlaying/release, 没有"清源"这一档,
     * 本文件也不得新造它不认识的字符串 —— 所以用既有 `stop` (player.stop() 让 AVPlayer 回
     * idle 并卸媒体), Kotlin 侧同步清 [loadedUrl] 守卫与就绪位。下一次 loadUrl 的装载命令
     * (setSource / setSourceUrl) 在 ArkTS 内部会先 releasePlayer 重建实例 (并关掉上一轮的 fd),
     * 不会残留上一章的画面与声音。
     */
    override fun stop() {
        val hadSource = loadedUrl != null
        loadedUrl = null
        loadedHeaders = emptyMap()
        loadedLocal = false
        // 事件作废靠清 [loadedUrl] (stop 后不会再有同代的合法事件); 序号保持本面最后一次实际装源
        ready = false
        playing = false
        ended = false
        bufferingPercent = 100
        cachedBufferedMs = 0L
        cachedPosition = 0L
        cachedDuration = 0L
        pendingStartSeekMs = 0L
        startSeekApplied = true
        // 从未装载过 (无 ArkTS 侧实例可停) 就不下发: 避免空跑一条命令, 也避开旧实例
        // 残留事件与新装载抢状态
        if (hadSource) {
            sendCommand(
                MediaCommand(action = "stop", owner = ownerLease, seq = lastSourceSeq)
            )
        }
        publishPlayback()
    }

    /**
     * 按当前地址与请求头重装一次 (外部直投错误遮罩的「重新加载」, 见
     * [VideoPlayerController.reload])。
     *
     * 渲染层是 `LaunchedEffect(url, headers)`: 同址同头不重跑, 而 [loadUrl] 守卫比的也正是
     * url —— 不清守卫则重试直接 return (就是之前那颗死按钮)。[stop] 契约里对本次重试真正
     * 有用的就是「清守卫」这一步, 这里只拿它, **不下发 ArkTS 的 stop**:
     * 1. 两条装源通道 (setSource / setSourceUrl) 进 ArkTS 的第一件事就是
     *    `await releasePlayer(id)` —— 旧实例连同上一轮的 fd 已经在那里收掉了, 再叠一条
     *    stop 不会更干净;
     * 2. 反而是害: 出错后 AVPlayer 多停在 error 态, `player.stop()` 会被系统回绝, 而
     *    handleStop 把拒绝转成一条 onError 发回来 —— 它落地时 [loadedUrl] 已被新一轮
     *    loadUrl 写上, Kotlin 侧分不出新旧实例, 刚装好的流会被当成“播放失败”再报一次。
     *
     * 重发的仍是同一条地址, **形态分流在 loadUrl 里自己走** (`isLocalPlayUrl` 比前缀):
     * http(s) → setSourceUrl + 原请求头, file:// 授权体 URI / 沙箱绝对路径 → setSource + fd
     * 通道, 不会把本地那条打回 http 分支。起播位置同其他三端: 读 shared.startPositionMs,
     * 延到 ArkTS `onReady` 才 seekTo。
     */
    override fun reload() {
        val source = screenModel.shared.videoUrl.value
        if (source == null) {
            // 没有地址可重装: 退化成卸载 (与切章同语义)。此时后面不会紧跟一条装源命令,
            // stop 的回执没人抢状态, 照旧下发
            stop()
            return
        }
        // 明确重新加载: 即使地址与请求头都没变也要增新一代实际装源 (清守卫 + 新一轮全局 seq)
        loadedUrl = null
        loadedHeaders = emptyMap()
        loadUrl(source.url, source.headerMap.toMap())
    }

    override fun seekTo(positionMs: Long) {
        cachedBufferedMs = 0L
        sendCommand(MediaCommand(action = "seekTo", position = positionMs, owner = ownerLease, seq = lastSourceSeq))
        cachedPosition = positionMs
        // 手动 seek 即视为已定位: 未消费的恢复位置不得在之后把用户拽回去
        startSeekApplied = true
        publishPlayback()
    }

    override fun seekBy(deltaMs: Long) = seekTo(positionMs + deltaMs)

    override fun setSpeed(speed: Float) {
        this.speed = speed
        // 与 iOS 不同: AVPlayer setSpeed 只改倍速, 不带"以该速率起播"语义,
        // 暂停态下发不会把视频恢复播放, 因此照常透传 (缓存值同时驱动倍速钮回显)
        sendCommand(MediaCommand(action = "setSpeed", speed = speed, owner = ownerLease, seq = lastSourceSeq))
        publishPlayback()
    }

    fun setVolume(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        sendCommand(
            MediaCommand(action = "setVolume", volume = volume.toDouble(), owner = ownerLease, seq = lastSourceSeq)
        )
    }

    fun setBrightness(b: Float) {
        brightness = b.coerceIn(0f, 1f)
        OhosNativeBridge.setWindowBrightness(brightness)
    }

    override fun seekBack() = seekBy(-10000)
    override fun seekForward() = seekBy(10000)

    override fun release() {
        eventScope.cancel()
        if (brightness >= 0f) {
            OhosNativeBridge.setWindowBrightness(-1f)
            brightness = -1f
        }
        // 释放只把自己拥有的小窗停掉 (按 owner 下发); 不伪造退出、不清别面事实,
        // 真实终态仍由本面绑定的 videoPipState 平台事件结算
        OhosVideoPlayPlatformProvider.onControllerReleased(this)
        sendCommand(MediaCommand(action = "release", owner = ownerLease, seq = lastSourceSeq))
        if (listenerRegistered) {
            // 按监听器引用注销: 交接期同 playerId 的新控制器注册不受影响
            OhosNativeBridge.removeMediaEventListener(
                OhosNativeBridge.PLAYER_ID_VIDEO_BOOK,
                this,
            )
            listenerRegistered = false
        }
        playing = false
        playWhenReady = false
        ended = false
        ready = false
        bufferingPercent = 100
        cachedBufferedMs = 0L
        cachedDuration = 0L
        cachedPosition = 0L
        pendingStartSeekMs = 0L
        startSeekApplied = true
        loadedUrl = null
        loadedLocal = false
        publishPlayback()
    }

    // ArkTS AVPlayer 事件回调 (同 OhosAvAudioPlayController.onMediaEvent 模式)
    override fun onMediaEvent(eventJson: String) {
        val event = runCatching {
            KS_JSON.decodeFromString(MediaEvent.serializer(), eventJson)
        }.getOrNull() ?: return
        eventScope.launch {
            handleMediaEvent(event)
        }
    }

    private fun handleMediaEvent(event: MediaEvent) {
        // 别面事件一律丢弃: 交接期新旧控制器都注册了同一 playerId, 旧面事件不得改新面状态
        if (event.owner != null && event.owner != ownerLease) return
        // 无源 (stop / release / 出错后) 一律丢弃: tsfn 投递是异步的, 刚停掉的旧实例还会排队的
        // 残留事件 (paused / error / position), 接下来会把我们自己的 stop 当成播放错误,
        // 反过来触发一次空重试 (或把新章的起播意图抹掉)
        if (loadedUrl == null) return
        // 本面旧一轮装源的晚到事件 (seq 非本面最后一次实际装源) 一律丢弃
        if (event.seq != null && event.seq != lastSourceSeq) return
        when (event.event) {
            "onReady" -> {
                ready = true
                bufferingPercent = 100
                screenModel.shared.resetRetryOnPlayError()
                // 就绪才定位: AVPlayer 未 prepared 时 seek 不可靠, 也不用 delay 掩盖时序
                if (!startSeekApplied) {
                    startSeekApplied = true
                    val startMs = pendingStartSeekMs
                    if (startMs > 0L) {
                        sendCommand(
                            MediaCommand(action = "seekTo", position = startMs, owner = ownerLease, seq = lastSourceSeq)
                        )
                        cachedPosition = startMs
                    }
                }
                // 起播意图在装载侧定下 (见 [loadUrl]), prepare 完成后在此落地
                if (playWhenReady) {
                    sendCommand(MediaCommand(action = "play", owner = ownerLease, seq = lastSourceSeq))
                    if (speed != 1f) {
                        sendCommand(MediaCommand(action = "setSpeed", speed = speed, owner = ownerLease, seq = lastSourceSeq))
                    }
                }
            }

            "onBufferingUpdate" -> event.percent?.let { bufferingPercent = it.toInt() }

            "onCachedDuration" -> event.cachedDuration?.let { cachedBufferedMs = it }

            "onEndOfMedia" -> {
                playing = false
                playWhenReady = false
                ended = true
                bufferingPercent = 100
                // 先落快照再推下一章: 末章 (无下一章) 停在末帧时钮不能还画着暂停条
                publishPlayback()
                onPlaybackEnded()
                return
            }

            "onError" -> {
                playing = false
                playWhenReady = false
                ended = false
                bufferingPercent = 100
                // 先取位置再清守卫: 重试要带当前真实进度续播
                val pos = cachedPosition
                val local = loadedLocal
                loadedUrl = null
                loadedHeaders = emptyMap()
                loadedLocal = false
                ready = false
                publishPlayback()
                // fd 通道回的是 ArkTS 的英文 errno (fs.openSync / prepare 报错), 补一句中文把
                // "本地这条路没走通"说清楚; 网络流播的报错文案逐字保持原样
                val message = if (local) {
                    "本地视频装载失败: ${event.message ?: "文件不存在、格式不支持或访问权已失效"}"
                } else {
                    event.message ?: "视频播放出错"
                }
                val retried = screenModel.shared.retryOnPlayError(seekPositionMs = pos)
                if (!retried) {
                    screenModel.dispatch(VideoPlayUiEvent.ShowError(message))
                }
                return
            }

            "onDuration" -> event.duration?.let { cachedDuration = it }
            "onPosition" -> event.position?.let { cachedPosition = it }

            "onVideoSizeChange" -> {
                // 画面显示比例: 手势层的可平移范围与质心锚点按它算 (变化时共享层重钳位置)
                screenModel.onVideoAspectRatioChanged(
                    event.width?.let { width ->
                        event.height?.let { height -> if (height > 0) width.toFloat() / height else null }
                    }
                )
                return
            }

            "onPlaying" -> {
                playing = true
                ended = false
                // ArkTS 真在播 ⇒ 意图不可能是暂停, 一并同步 (命令下发处已置位, 这里是兜底)
                playWhenReady = true
                bufferingPercent = 100
            }

            "onPaused" -> {
                playing = false
                bufferingPercent = 100
                // 只在这次装载已就绪后才落下意图位: 换源前排队的旧实例 paused 上报
                // 不能把新章的自动起播意图抹掉 (否则新章停在首帧不动)
                if (ready) playWhenReady = false
            }
        }
        publishPlayback()
    }

    private fun sendCommand(cmd: MediaCommand) {
        val stamped = cmd.copy(playerId = OhosNativeBridge.PLAYER_ID_VIDEO_BOOK)
        OhosNativeBridge.sendMediaCommand(
            KS_JSON.encodeToString(
                MediaCommand.serializer(),
                stamped
            )
        )
    }

    /** 经 media 命令通道请求 ArkTS 拉起画中画 (PiPWindow, 见 MediaBridgeHandler.startVideoPip)。 */
    internal fun enterPictureInPicture() {
        sendCommand(
            MediaCommand(
                action = "enterPictureInPicture",
                owner = ownerLease,
            )
        )
    }

    /** 被 VideoRoute live 栈顶绑为实际当前面: 通知 ArkTS 当前 owner 并重发本面缩放。 */
    internal fun bindAsCurrentOwner() {
        sendCommand(MediaCommand(action = "bindVideoOwner", owner = ownerLease))
        applyZoom(screenModel.zoom.value)
    }

    /**
     * 视频宽高比 (宽/高); 未装载或未就绪时 null (手势层边界按铺满容器兜底)。
     */
    /**
     * 画面缩放: 经 media 命令通道交给 ArkTS 侧施加到 XComponent —— 混排的 surface 节点不受
     * Compose 图层变换影响, 缩放只能在 ArkTS 侧做 (见 MediaBridgeHandler.handleSetVideoZoom)。
     */
    internal fun applyZoom(zoom: VideoZoom) {
        // 非实际当前面的旧配置不得改新 owner 的画面
        if (!OhosVideoPlayPlatformProvider.isCurrentOwner(ownerLease)) return
        sendCommand(
            MediaCommand(
                action = "setVideoZoom",
                owner = ownerLease,
                scale = zoom.scale,
                panX = zoom.panX,
                panY = zoom.panY,
            )
        )
    }

    /**
     * media 命令 (Kotlin → ArkTS, 与 MediaBridgeHandler.ets 的 MediaCommand 接口对齐)。
     *
     * 两条装源通道共用一个结构: `setSourceUrl` 填 [url] + [headers], `setSource` 填 [path]
     * (ArkTS `handleSetSource` 拿它直喂 `fs.openSync`, 绝对路径与 file URI 两种形态都认)。
     *
     * headers 走 `headers` 键: ArkTS 侧 `cmd.headers` 直接喂 `media.createMediaSourceWithUrl(url, headers)`。
     * KS_JSON 是 encodeDefaults=false, 空/null 时整个键被省略 (不是 `"headers":null`),
     * ArkTS 读到 undefined 走无头分支 —— 与 OhosAudioPlayCommander.MediaCommand 同一套写法。
     */
    @Serializable
    private data class MediaCommand(
        val action: String,
        val playerId: String = "",
        val path: String? = null,
        val url: String? = null,
        val headers: Map<String, String>? = null,
        val position: Long? = null,
        val speed: Float? = null,
        val volume: Double? = null,
        // 视频画面缩放 (与共享层 VideoZoom 同口径: scale 倍数, pan 为本轴可平移范围的比例 -1..1)
        val scale: Float? = null,
        val panX: Float? = null,
        val panY: Float? = null,
        // 装源与播控/stop/release 共用: 媒体控制回带本面最后一次实际装源序号,
        // ArkTS 按 owner+seq 只动本面对应槽
        val seq: Long? = null,
        // 视频逻辑播放面 owner (媒体槽与视频面记录按它归属; 音频不带)
        val owner: Long? = null,
    )

    @Serializable
    private data class MediaEvent(
        val event: String,
        val message: String? = null,
        val percent: Long? = null,
        val duration: Long? = null,
        val cachedDuration: Long? = null,
        val position: Long? = null,
        // 仅 onVideoSizeChange: 视频解码分辨率 (px)
        val width: Int? = null,
        val height: Int? = null,
        // 本次装源序号 (视频): 本面旧链晚到事件据此丢弃; 音频事件不带
        val seq: Long? = null,
        // 视频逻辑播放面 owner: 别面事件据此丢弃; 音频事件不带
        val owner: Long? = null,
    )
}

/**
 * 鸿蒙端装不出这个源时给用户的文案 (null = 可装)。
 *
 * 两条装载通道各有 SDK 层面的适用边界 (判据取自声明文件, 不凭记忆):
 * - http(s) 直链 → `media.createMediaSourceWithUrl`, 它只覆盖流媒体
 *   (`@ohos.multimedia.media.d.ts`: "The following streaming media formats are supported: HLS,
 *   HTTP-FLV, DASH, and HTTPS");
 * - 本地形态 ([isLocalPlayUrl]) → ArkTS `fs.openSync` 拿 fd 再喂 `AVPlayer.url = 'fd://<n>'`
 *   (`@ohos.file.fs.d.ts` openSync: "Application sandbox path or file URI of the file to open"),
 *   媒体库 `file://media/Video/<id>` 与文档 `file://docs/...` 授权体 URI 走这条。
 * 剩下的地址 (content:// / datashare:// 等非 file 的自定义 scheme) 两条通道都递不进去,
 * 在装载处就说清楚, 不许挂个空 surface 静默黑屏。
 */
private fun unsupportedPlaySource(url: String): String? {
    if (isStreamPlayUrl(url) || isLocalPlayUrl(url)) return null
    val scheme = url.substringBefore("://", missingDelimiterValue = "")
        .substringBefore('/')
        .lowercase()
    // 不带 "://" 又不是绝对路径 (如书源规则漏出的相对路径): 不能把它当 scheme 拼进文案
    return if (scheme.isEmpty() || !url.contains("://")) {
        "鸿蒙端视频只支持 http(s) 直链与本地文件, 拿到的地址既不是链接也不是可打开的本地路径: $url"
    } else {
        "鸿蒙端不支持直接播放 $scheme:// 视频, 请改用 http(s) 直链或本地文件 (file://)"
    }
}

/** 网络流播地址 (走 setSourceUrl + headers)。 */
private fun isStreamPlayUrl(url: String): Boolean {
    val lower = url.lowercase()
    return lower.startsWith("http://") || lower.startsWith("https://")
}

/**
 * 本地形态: `file://` URI (媒体库授权体 / 文档授权体 / 沙箱绝对路径拼成的三段形式)
 * 或裸绝对路径 —— 后者就是音频书缓存播在用的形态
 * (OhosAudioPlayCommander.ohos.kt 拿 `file.path` 发同一个 `setSource`)。
 */
private fun isLocalPlayUrl(url: String): Boolean {
    if (url.startsWith("/")) return true
    return url.substringBefore(":", missingDelimiterValue = "").lowercase() == "file"
}
