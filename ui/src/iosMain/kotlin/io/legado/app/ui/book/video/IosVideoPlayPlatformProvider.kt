@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.legado.app.ui.book.video

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import io.legado.app.constant.AppLog
import io.legado.app.constant.DirUsage
import io.legado.app.exception.SecurityException
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.http.cookieJarHeader
import io.legado.app.help.media.AvPlayerBufferingObserver
import io.legado.app.help.media.AvPictureInPicturePossibleObserver
import io.legado.app.help.media.AvPlayerItemStatusObserver
import io.legado.app.help.media.maxLoadedTimeRangeEndMs
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.IosStatusBarHiddenKey
import io.legado.app.ui.IosStatusBarHiddenNotification
import io.legado.app.ui.appSupportedOrientationMask
import io.legado.app.ui.landscapeMask
import io.legado.app.ui.requestSceneOrientation
import io.legado.app.utils.IosSecurityScopedStorage
import io.legado.app.utils.canonicalizeUri
import io.legado.app.utils.hasPlayableScheme
import io.legado.app.utils.ignoreError
import io.legado.app.ui.toLocalFilePath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.setActive
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.setRate
import platform.AVFoundation.setVolume
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.volume
import platform.AVKit.AVPictureInPictureController
import platform.AVKit.AVPictureInPictureControllerDelegateProtocol
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRect
import platform.CoreGraphics.CGRectMake
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.QuartzCore.CATransform3DMakeScale
import platform.Foundation.NSError
import platform.darwin.NSObject
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.UIKit.UIColor
import platform.UIKit.UIScreen
import platform.UIKit.UIView

// iOS 视频播放平台能力: AVPlayer 播控, 自管 AVPlayerLayer 纯画面渲染 (系统控制条不显示),
// AVPictureInPictureController 提供系统画中画 (控制栏手动入口)
object IosVideoPlayPlatformProvider : VideoPlayPlatformProvider {

    /** 画中画真实态 (AVPictureInPictureControllerDelegate 回调驱动, Compose 可观察)。 */
    internal var pipActive: Boolean by mutableStateOf(false)

    /**
     * 一个渲染面的画中画绑定: 自己的 layer、PiP 控制器、delegate、KVO 观察器与结算槽,
     * 由所属控制器直接持有 (无需按 native 身份反查归属表)。
     */
    internal class IosPipBinding(
        val view: PlayerLayerView,
        val pipController: AVPictureInPictureController?,
    ) {
        /** 系统真实可起态 (KVO pictureInPicturePossible, 进入可行性以它为准)。 */
        var possible: Boolean by mutableStateOf(false)

        /** 本绑定当前小窗请求的结算回调; null = 没有请求在飞。 */
        var settle: (() -> Unit)? = null

        /** 可起态观察器 (渲染面挂载期有效, 卸载即停)。 */
        var possibleObserver: AvPictureInPicturePossibleObserver? = null

        /** delegate 系统侧弱引用, 由本绑定强持到必要终态 (didStart/didStop/failed)。 */
        var delegate: IosPipDelegate? = null
    }

    /** 系统当前真实在窗的绑定 (didStart 记录; 旧绑定迟到回调不改当前窗口态)。 */
    private var activeBinding: IosPipBinding? by mutableStateOf(null)

    /** 在飞/在窗绑定的强持有 (移除渲染面不截断真实在飞/在窗生命周期), 终态释放。 */
    private var pipStrong: IosPipBinding? = null

    internal fun onPipPossibleChanged(binding: IosPipBinding, possible: Boolean) {
        binding.possible = possible
    }

    /** didStart: 记录在窗绑定并翻真实态, 结算本绑定自己的请求。 */
    private fun onPipDidStart(binding: IosPipBinding) {
        activeBinding = binding
        pipActive = true
        settlePipRequest(binding)
    }

    /**
     * didStop/failedToStart: 只结束本绑定 (旧绑定迟到回调不动当前 PiP);
     * 终态释放强持有 (delegate 须存活到收到终态回调)。
     */
    private fun onPipDidStopOrFailed(binding: IosPipBinding) {
        if (activeBinding === binding) {
            activeBinding = null
            pipActive = false
        }
        settlePipRequest(binding)
        if (pipStrong === binding) pipStrong = null
    }

    private fun settlePipRequest(binding: IosPipBinding) {
        val settled = binding.settle ?: return
        binding.settle = null
        settled()
    }

    override fun createController(
        screenModel: VideoPlayScreenModel,
        onPlaybackEnded: () -> Unit,
    ): VideoPlayerController = IosVideoPlayerController(screenModel, onPlaybackEnded)

    @Composable
    override fun RenderSurface(
        controller: VideoPlayerController,
        screenModel: VideoPlayScreenModel,
        modifier: Modifier,
    ) {
        val iosController = controller as? IosVideoPlayerController ?: return
        val videoUrl by screenModel.shared.videoUrl.collectAsState()
        val url = videoUrl?.url
        // 装载键必须同时带上请求头: 只订阅 url 时, 「同 url 换 header」不会重装载 ——
        // 刷新章节重签名的直链 / 切清晰度带不同 Referer / 书签定位后换 header 重试,
        // 都拿着上一批 header 去请求, 服务端 403 而画面停在旧流 (AVPlayer 实例不换,
        // 下面的 playback 重绑 effect 也救不了它 —— 换的只是 item 里的 asset 参数)。
        // Map 的 equals 按内容比, 同一个 AnalyzeUrlCore 反复重组不会误触发重载。
        val headers = videoUrl?.headerMap?.toMap()
        // 订阅播放态快照 (不画任何东西, 只当 effect 的 key): 重绑只在 AVPlayer 实例真的
        // 变了时才需要 (首次装载 null→player / release player→null), 两者都会翻转快照的 idle;
        // 换章不换实例, 本来就不需重绑。UIKitView 的 update 槽拿走了这一份: 它只在本组合体
        // 重组时才跑, 而捕获的 iosController 是稳定引用 → 几乎不会重跑, 靠它绑会漏绑新实例→黑屏。
        val playback by iosController.playback.collectAsState()
        // 纯画面渲染面: 自管 AVPlayerLayer (系统画中画必须持有一个稳定的 AVPlayerLayer 引用,
        // AVPlayerViewController 的 view 层类型系统不承诺能转出 playerLayer)
        val playerLayerView = remember { PlayerLayerView(CGRectMake(0.0, 0.0, 100.0, 100.0)) }
        // 画中画: 创建 AVPictureInPictureController 前先判系统支持 (官方 Adopting PiP custom
        // player 的创建前置条件); 不支持的设备普通渲染照常, PiP 请求走拒绝反馈。
        // delegate 系统侧是弱引用, 必须由本组合强持有; canStartPictureInPictureAutomaticallyFromInline
        // 保持默认 false, 画中画只走手动/自动显式入口
        val pipSupported = AVPictureInPictureController.isPictureInPictureSupported()
        val pipBinding = remember(pipSupported, iosController, playerLayerView) {
            val delegate = if (pipSupported) IosPipDelegate() else null
            val pip = if (pipSupported) {
                AVPictureInPictureController(playerLayer = playerLayerView.playerLayer)
            } else {
                null
            }
            IosPipBinding(playerLayerView, pip).also { binding ->
                binding.delegate = delegate
                delegate?.binding = binding
                pip?.delegate = delegate
            }
        }
        DisposableEffect(iosController, pipBinding) {
            iosController.pipBinding = pipBinding
            val pip = pipBinding.pipController
            if (pip != null) {
                // 系统真实可起态观察 (Initial 即回当前值; KVO 键路径仅支持设备上存在);
                // 回调直接到所属绑定, 旧组合迟到回调不写新绑定
                val possibleObserver =
                    AvPictureInPicturePossibleObserver(pip) { possible ->
                        IosVideoPlayPlatformProvider.onPipPossibleChanged(pipBinding, possible)
                    }.also { pipBinding.possibleObserver = it }
                possibleObserver.start()
            }
            onDispose {
                pipBinding.possibleObserver?.dispose()
                pipBinding.possibleObserver = null
                if (iosController.pipBinding === pipBinding) iosController.pipBinding = null
            }
        }

        // 画面缩放: 手势层只写共享状态, 这里施加到 AVPlayerLayer —— UIKitView 是原生视图混排,
        // Compose 的图层变换作用不到它; 以控制器为键, 控制器重建后也要写回一次
        LaunchedEffect(iosController) {
            snapshotFlow { screenModel.zoom.value }.collect {
                playerLayerView.applyZoom(
                    scale = it.scale.toDouble(),
                    panX = it.panX.toDouble(),
                    panY = it.panY.toDouble(),
                )
            }
        }
        // 画面显示矩形要等装载完成才有效: 上报比例, 由共享层按新几何重钳位置
        LaunchedEffect(iosController, playback) {
            val ratio = playerLayerView.playerLayer.videoRect.useContents {
                if (size.height > 0.0) size.width / size.height else 0.0
            }
            screenModel.onVideoAspectRatioChanged(ratio.toFloat())
        }

        LaunchedEffect(url, headers) {
            if (url != null) {
                // AVPlayer 声画与画中画的会话前提: playback 类别 (对齐 Android 端视频不处理
                // 音频焦点的混音语义, 带 MixWithOthers 不打断并行的听书/朗读);
                // 缺它画中画/锁屏会被系统挂起。幂等, 每次装载重设无副作用
                activatePlaybackSession()
                iosController.loadUrl(url, headers.orEmpty())
            } else {
                // 切章/刷新把源置 null 只是"没有新源"的数据状态, 不是命令:
                // 不显式 stop 的话上一章画面与声音会一直播到新章解析完
                iosController.stop()
            }
        }

        // 装载状态一变就重绑当前 AVPlayer (实例在 loadUrl 里创建 / release 里被放掉)
        LaunchedEffect(playback) {
            playerLayerView.playerLayer.player = iosController.player
        }

        UIKitView(
            factory = { playerLayerView },
            modifier = modifier.fillMaxSize(),
        )
    }

    @Composable
    override fun rememberGestureController(
        controller: VideoPlayerController,
        screenModel: VideoPlayScreenModel,
    ): VideoGestureController? {
        val iosController = controller as? IosVideoPlayerController ?: return null
        return remember(iosController) {
            VideoGestureController(
                playWhenReady = { iosController.playback.value.playWhenReady },
                positionMs = { iosController.positionMs },
                durationMs = { iosController.durationMs },
                // 倍速读快照: 读 player.rate() 会在暂停态读到 0 ——
                // 暂停态长按倍速取不到原速、松手把暂停的视频擅自恢复播放 (已确认缺陷)
                speed = { iosController.playback.value.speed },
                setSpeed = { iosController.setSpeed(it) },
                onPlayPause = { iosController.playPause() },
                seekTo = { iosController.seekTo(it) },
                readBrightness = { UIScreen.mainScreen.brightness.toFloat() },
                writeBrightness = { UIScreen.mainScreen.brightness = it.toDouble() },
                // 无 player = 真读不到, 给 null 而不是 1f: 拿假基线会让音量手势起手第一帧
                // 就把系统音量硬拉到 100% (见 VideoGestureController 读槽契约)
                readVolume = { iosController.player?.volume },
                writeVolume = { iosController.player?.setVolume(it) },
                onToggleControls = screenModel::onToggleControls,
                onGestureText = screenModel::onGestureText,
                // 画面缩放: 手势只改共享状态, 由渲染面施加到 AVPlayerLayer
                zoom = VideoZoomHandle(
                    current = { screenModel.zoom.value },
                    set = screenModel::onZoomChange,
                    // 画面宽高比取 AVPlayerLayer 的 videoRect (画面 FIT 后的真实显示矩形);
                    // 尚未就绪时为 CGRectZero, 返回 null 让手势层按铺满容器兜底
                    aspectRatio = { screenModel.videoAspectRatio.value },
                ),
            )
        }
    }

    /**
     * iOS 没有"系统级全屏真实态"可读 (无窗口全屏能力; 方向只是请求, 不是可读的真实态),
     * 返回 null = 全屏是页面意图驱动, 共享层沿用 `UiState.isSystemFullScreen` 渲染。
     */
    @Composable
    override fun rememberSystemFullScreen(): Boolean? = null

    /**
     * 画中画真实态: 按在窗 native 所对应的逻辑面归属判定 —— 别的视频在窗不算本面在窗。
     * 系统不支持返回 null (控制栏不渲染画中画钮); controller 为 null 时退回端整体态。
     */
    @Composable
    override fun rememberIsInPictureInPicture(controller: VideoPlayerController?): Boolean? {
        if (!AVPictureInPictureController.isPictureInPictureSupported()) return null
        if (controller == null) return pipActive
        val active = activeBinding ?: return false
        return pipActive && (controller as? IosVideoPlayerController)?.pipBinding === active
    }

    override val participatesInPictureInPicture: Boolean get() = true

    /**
     * 进入可行性以本面 KVO pictureInPicturePossible 为准 (多页压栈各面独立)。
     * 系统不支持返回 null: 不在本处堵死自动入口, 无能力设备由实际 enterPictureInPicture 拒绝并反馈。
     */
    @Composable
    override fun rememberPictureInPictureStartable(controller: VideoPlayerController?): Boolean? =
        if (AVPictureInPictureController.isPictureInPictureSupported()) {
            (controller as? IosVideoPlayerController)?.pipBinding?.possible ?: false
        } else {
            null
        }

    override fun enterPictureInPicture(
        controller: VideoPlayerController?,
        onSettled: () -> Unit,
    ): Boolean {
        // 系统不支持 (老机型): 普通渲染不受影响, 请求直接拒绝并反馈
        if (!AVPictureInPictureController.isPictureInPictureSupported()) {
            AppLog.put("iOS 画中画请求被拒: 系统不支持画中画")
            Toasters.get().toast("设备不支持画中画")
            return false
        }
        // 只取本 controller 自己绑定的 PiP 对象 (多页压栈各面独立)
        val binding = (controller as? IosVideoPlayerController)?.pipBinding
        val pip = binding?.pipController
        if (binding == null || pip == null) {
            AppLog.put("iOS 画中画请求被拒: 视频画面未就绪")
            Toasters.get().toast("画中画不可用: 视频画面未就绪")
            return false
        }
        if (pip.isPictureInPictureActive()) {
            // 已在系统小窗: 请求目标已达成, 不再调用 start (旧窗口退出后也不重开)
            onSettled()
            return false
        }
        // 小窗要完整画面: 先同步把层变换复位再启动 —— 只改状态得等下一帧落层, 系统可能
        // 已把放大裁剪的首帧抽进小窗
        binding.view.applyZoom(1.0, 0.0, 0.0)
        // layer 尚无可显示画面时 start 会被系统拒 (走 delegate failedToStart 回滚并落日志),
        // 先判可起性回 false: 共享层据此结束请求期, 页面回常规渲染
        if (!pip.pictureInPicturePossible) {
            AppLog.put("iOS 画中画请求被拒: 系统当前不可进入画中画")
            Toasters.get().toast("画中画当前不可用")
            return false
        }
        binding.settle = onSettled
        // 强持到终态: delegate 系统侧弱引用, 移除渲染面不影响已发起请求的结算与真实态
        pipStrong = binding
        pip.startPictureInPicture()
        return true
    }

    /** 视频 AVPlayer 声画与画中画的会话前提: playback + MixWithOthers (失败落日志不阻断播放)。 */
    private fun activatePlaybackSession() {
        val session = AVAudioSession.sharedInstance()
        memScoped {
            val err = alloc<ObjCObjectVar<NSError?>>()
            if (!session.setCategory(
                    AVAudioSessionCategoryPlayback,
                    withOptions = AVAudioSessionCategoryOptionMixWithOthers,
                    error = err.ptr,
                )
            ) {
                AppLog.put("iOS 视频音频会话设置类别失败: ${err.value?.localizedDescription}")
                return
            }
            if (!session.setActive(true, error = err.ptr)) {
                AppLog.put("iOS 视频音频会话激活失败: ${err.value?.localizedDescription}")
            }
        }
    }

    override fun applyFullscreen(enabled: Boolean) {
        setStatusBarHidden(enabled)
    }

    /**
     * 系统级全屏 = 锁横屏 + 隐状态栏 (对照 Android 的 SENSOR_LANDSCAPE、鸿蒙的 2=LANDSCAPE + 隐两栏)。
     * 状态栏那半条必须**真的有动作** —— 上一版本方法是接口默认空实现, 点一下只翻
     * `UiState.isSystemFullScreen`, 页面按全屏重排而系统栏纹丝不动,
     * 观感上就是"进得去、画面没变、退不出去"。
     *
     * 退全屏入口: iOS 的边缘返回手势在播放器全屏内不可靠 (播放器自身吃横向拖动), 共享层按
     * `supportsSystemBack=false` 在全屏期间常驻一个退出钮 (不随控制栏自动隐藏而消失),
     * 与本方法搭成完整闭环: 系统栏真的隐了, 也真的退得回来。
     */
    override fun applySystemFullScreen(enabled: Boolean) {
        setStatusBarHidden(enabled)
        // 方向请求与阅读页/漫画页方向锁共用一份实现 (见 IosSceneOrientation.kt)
        requestSceneOrientation(
            if (enabled) landscapeMask() else appSupportedOrientationMask(),
            "视频全屏",
        )
    }

    /** 全屏观感统一通道: 经 SwiftUI 根视图 .statusBarHidden 桥, 与 WindowPolicy.setSystemBars 同源 */
    private fun setStatusBarHidden(hidden: Boolean) {
        NSNotificationCenter.defaultCenter.postNotificationName(
            aName = IosStatusBarHiddenNotification,
            `object` = null,
            userInfo = mapOf(IosStatusBarHiddenKey to hidden),
        )
    }

    /**
     * 画中画生命周期回调: 直接结算它所属的绑定 (不按 native 身份反查别的绑定);
     * 系统侧 delegate 弱引用, 由绑定强持到必要终态。
     */
    internal class IosPipDelegate : NSObject(), AVPictureInPictureControllerDelegateProtocol {
        var binding: IosPipBinding? = null

        override fun pictureInPictureControllerDidStartPictureInPicture(pictureInPictureController: AVPictureInPictureController) {
            binding?.let { IosVideoPlayPlatformProvider.onPipDidStart(it) }
        }

        override fun pictureInPictureControllerDidStopPictureInPicture(pictureInPictureController: AVPictureInPictureController) {
            binding?.let { IosVideoPlayPlatformProvider.onPipDidStopOrFailed(it) }
        }

        override fun pictureInPictureController(
            pictureInPictureController: AVPictureInPictureController,
            failedToStartPictureInPictureWithError: NSError,
        ) {
            binding?.let { IosVideoPlayPlatformProvider.onPipDidStopOrFailed(it) }
            AppLog.put("iOS 画中画启动失败: ${failedToStartPictureInPictureWithError.localizedDescription}")
            Toasters.get().toast("画中画启动失败")
        }
    }
}

/**
 * AVPlayer 视频控制器: 播放/暂停/进度/倍速 (参考 IosHttpTtsPlayer 的 AVPlayer 用法)。
 *
 * 播放态以 [playback] 单一快照流回显 (共享层不再缓存播放态, 平台也不再"记得回灌");
 * 判定口径见 [PlaybackSnapshot]:
 * - [playWhenReady] 是**用户意图** (自己维护), 不取 player.rate() —— 暂停/缓冲中 rate 为 0
 *   或不确定, 拿它当意图会让播放钮永远停在播放三角
 * - 倍速取**请求值** [requestedSpeed], 同理不取 rate() (暂停态会显示 0X)
 * - "媒体在装载但还没出帧" ([ready] 为 false) 折叠进 isBuffering, 不留黑屏无指示的空档
 */
class IosVideoPlayerController(
    private val screenModel: VideoPlayScreenModel,
    private val onPlaybackEnded: () -> Unit,
) : VideoPlayerController {

    /** 本控制器渲染面自己的画中画绑定 (无渲染面/PiP 不支持时为 null)。 */
    internal var pipBinding: IosVideoPlayPlatformProvider.IosPipBinding? = null

    var player: AVPlayer? = null
        private set
    private var item: AVPlayerItem? = null
    private var endObserver: Any? = null
    private var failObserver: Any? = null
    private var statusObserver: AvPlayerItemStatusObserver? = null
    private var bufferingObserver: AvPlayerBufferingObserver? = null
    private var loadedUrl: String? = null

    /** 本次装载真正生效的请求头 (伪头已剔除), 与 [loadedUrl] 同作装载守卫 */
    private var loadedHeaders: Map<String, String> = emptyMap()

    /** 外部视频稳定副本的准备任务: 换源/卸载/释放即取消 */
    private var prepareJob: Job? = null

    /** 当前播放所用稳定副本路径 (仅本控制器所有, 换源/释放时清理) */
    private var stableCopyPath: String? = null
    private val prepareScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** KVO 上报的缓冲态 (item.status 加载中 / timeControlStatus 等待起播), 事件驱动无轮询 */
    private var kvoBuffering = false

    /** 本次装载的 item 是否已到 ReadyToPlay (未就绪一律算"在等数据") */
    private var ready = false

    /** 用户播放意图 (对照 media3 playWhenReady): 装载即播, pause 置否, error/ended 置否 */
    private var playWhenReady = true

    /** 用户请求的倍速 (回显与恢复播放都读它, 见类注释) */
    private var requestedSpeed = 1f

    /** 播完标记 (对照 media3 STATE_ENDED) */
    private var ended = false

    /** 本次装载待恢复的起播位置; AVPlayer 在 item 就绪前 seek 不可靠, 到 onReady 再执行一次 */
    private var pendingStartSeekMs = 0L

    /** 起播位置是否已应用 (含本次无需应用), 保证一次装载只生效一次 */
    private var startSeekApplied = true

    private val _playback = MutableStateFlow(PlaybackSnapshot())

    /** 播放态快照 (共享层回显唯一数据源) */
    override val playback: StateFlow<PlaybackSnapshot> = _playback.asStateFlow()

    /**
     * 装载一条地址 (headers 默认空 = 与修复前逐字同行为)。
     *
     * [headers] 必须与 url 一起进守卫 (见 RenderSurface 装载键注释): 只比 url 会把
     * "同地址换请求头" 吃成一次空装载。
     *
     * 先过 [iosPlayRejectReason]: AVPlayer 播不了的地址不给它试错的份 —— 交给 AVFoundation
     * 只会拿到一个不透明的系统错误 (甚至什么都不报), 黑屏到用户退出为止。
     */
    fun loadUrl(url: String, headers: Map<String, String> = emptyMap()) {
        iosPlayRejectReason(url)?.let { message ->
            rejectUnsupportedAddress(message)
            return
        }
        // cookieJarHeader 是给 legado 自己的 HTTP 栈的开关伪头, 喂进 AVURLAsset 会被
        // 当真实请求头发出 —— 与 commonMain AnalyzeUrlCore.resolveMedia() 同一剔除口径
        // (不直接调 resolveMedia: 它内部的 setCookie 会在组合期同步读库)
        val realHeaders = headers.filterKeys { key -> key != cookieJarHeader }
        if (url == loadedUrl && realHeaders == loadedHeaders) return
        // 起播语义由共享层随地址声明 ([autoPlay]): 装载新章节恒起播 (上一章的暂停不得被
        // 新章继承); 手选清晰度保持用户当前暂停意图。接纳时只把意图落一次到
        // [playWhenReady], 卸载旧媒体不清它; 异步副本完成时直接沿用期间用户可能改写的值。
        playWhenReady = screenModel.shared.autoPlay.value || loadedUrl == null || playWhenReady
        loadedUrl = url
        loadedHeaders = realHeaders
        // 先卸上一件媒体 (保留 AVPlayer 本体: 渲染面绑的是实例引用, 换源不换实例可避开
        // 「新 player 已建但 avpvc 仍指旧实例」的黑屏窗口; 真的换实例只有首装与 release 两条路)
        unloadMedia()
        // 沙盒外本地视频: 投递口已把 bookmark 登记进授权表, 装载期间持既有租约,
        // 卸载/换源/释放即配对关闭; 授权失效直接报错 (重试拿到的还是同一条失效授权)
        // 换到非本地源: 旧稳定副本不再使用, 立即回收
        if (!url.startsWith("file://", true)) {
            stableCopyPath?.let { ignoreError { FileSystem.SYSTEM.delete(it.toPath()) } }
            stableCopyPath = null
        }
        // 沙盒外本地视频: 先用协调把内容复制成稳定副本, 播放期间不再依赖授权租约
        if (url.startsWith("file://", true)) {
            val sourcePath = url.toLocalFilePath()
            val lease = try {
                IosSecurityScopedStorage.acquireLease(sourcePath, DirUsage.BookTree)
            } catch (e: SecurityException) {
                rejectUnsupportedAddress("没有访问该视频文件的授权")
                return
            }
            val outsideScope = lease.holdsScope
            lease.close()
            if (outsideScope) {
                prepareStableCopy(sourcePath, realHeaders)
                return
            }
        }
        loadMedia(url, realHeaders)
    }

    /**
     * 用实际交给 AVPlayer 的地址与已剔除伪头的有效请求头创建 item、挂观察器并起播。
     *
     * 沙盒外文件副本只把副本地址传到这里供 AVPlayer 读取；[loadedUrl]/[loadedHeaders]
     * 始终保留共享层发布的原地址与有效请求头，[playbackPositionFor] 按原址核对归属。
     * 是否起播直接读目前的 [playWhenReady] (副本复制期间可被暂停改写，不得在此重算覆盖)。
     * 起播恢复点必须在注册观察器之前写入：缓存命中时 KVO 初始回调会同步 onReady。
     */
    private fun loadMedia(
        address: String,
        headers: Map<String, String>,
    ) {
        val nsUrl = NSURL.URLWithString(address.canonicalizeUri()) ?: run {
            handlePlayError("视频地址不可用")
            return
        }
        // 请求头经 AVURLAsset options 注入 (与 HttpTtsPlayer.ios.kt / IosMediaService 同一写法);
        // 无头时传 null → 与修复前的 `AVURLAsset(nsUrl, null)` 逐字一致, 零行为变化
        val options: Map<Any?, Any?>? = if (headers.isEmpty()) {
            null
        } else {
            mapOf<Any?, Any?>(AV_URL_ASSET_HTTP_HEADER_FIELDS_KEY to headers)
        }
        val newItem = AVPlayerItem(asset = AVURLAsset(nsUrl, options))
        item = newItem
        val existing = player
        if (existing != null) {
            existing.replaceCurrentItemWithPlayerItem(newItem)
        } else {
            player = AVPlayer(playerItem = newItem)
        }
        // 起播位置与本次 url 同拍下发的 startPositionMs 一致 (装载侧消费, 不再比较时间戳);
        // 必须在注册观察器**之前**定下来: item 命中本地缓存时 KVO 带 Initial 选项会同步回调
        // onReady, 晚一步就错过那一次唯一的定位时机
        pendingStartSeekMs = screenModel.shared.startPositionMs.value
        startSeekApplied = pendingStartSeekMs <= 0L
        registerEndObserver(newItem)
        registerBufferingObserver(newItem)
        registerStatusObserver(newItem)
        if (playWhenReady) startPlayback()
        publishPlayback()
    }

    /**
     * 沙盒外视频: 在协调内整份复制到临时目录, 用副本装载。
     * 播放期间 AVPlayer 只读应用自己的临时文件, 不再依赖 security scope。
     */
    private fun prepareStableCopy(sourcePath: String, headers: Map<String, String>) {
        prepareJob?.cancel()
        prepareJob = prepareScope.launch {
            var copiedPath: String? = null
            try {
                val localPath = withContext(IoDispatcher) {
                    IosSecurityScopedStorage.withAccessAsync(sourcePath, DirUsage.BookTree) { scoped ->
                        val dir = NSTemporaryDirectory().trimEnd('/') + "/legado-video"
                        FileSystem.SYSTEM.createDirectories(dir.toPath())
                        val name = scoped.substringAfterLast('/')
                        val dst = "$dir/${NSProcessInfo.processInfo.globallyUniqueString}-$name"
                        // 复制前登记: copy 抛异常时半件也能被 catch/finally 回收
                        copiedPath = dst
                        FileSystem.SYSTEM.copy(scoped.toPath(), dst.toPath())
                        dst
                    }
                }
                currentCoroutineContext().ensureActive()
                prepareJob = null
                // 新副本就绪后再删旧副本 (旧播放此时已卸载)
                val previous = stableCopyPath
                stableCopyPath = localPath
                previous?.let { ignoreError { FileSystem.SYSTEM.delete(it.toPath()) } }
                // 副本地址只交给 AVPlayer 读取; loadedUrl/loadedHeaders 仍是共享层原址与有效请求头。
                // 是否起播由 loadMedia 直接读当前的 playWhenReady (复制期间的 pause 已落下)。
                loadMedia("file://$localPath", headers)
            } catch (e: CancellationException) {
                copiedPath?.takeIf { it != stableCopyPath }?.let {
                    ignoreError { FileSystem.SYSTEM.delete(it.toPath()) }
                }
                throw e
            } catch (e: Throwable) {
                copiedPath?.takeIf { it != stableCopyPath }?.let {
                    ignoreError { FileSystem.SYSTEM.delete(it.toPath()) }
                }
                rejectUnsupportedAddress("无法读取视频文件: ${e.message ?: e}")
            }
        }
    }

    override val positionMs: Long
        get() = player?.let {
            val sec = CMTimeGetSeconds(it.currentTime())
            if (sec.isNaN() || sec.isInfinite()) 0L else (sec * 1000.0).toLong()
        } ?: 0L

    override val durationMs: Long
        get() = item?.let {
            val sec = CMTimeGetSeconds(it.duration)
            if (sec.isNaN() || sec.isInfinite()) 0L else (sec * 1000.0).toLong()
        } ?: 0L

    /**
     * 已缓冲到的时间点 (进度条缓冲层用)。
     *
     * `AVPlayerItem.loadedTimeRanges` 是 `NSValue`(装 `CMTimeRange`) 数组, 逐段取
     * `CMTimeRangeGetEnd` 的最大值 = 缓冲到哪儿了。seek 后会出现多段不连续区间,
     * 取最大 end 与 media3 `bufferedPosition` 口径一致。
     */
    override val bufferedMs: Long
        get() = item?.maxLoadedTimeRangeEndMs() ?: 0L

    /**
     * 仅当当前装载仍是 [identity] 对应的媒体且 item 已到 ReadyToPlay 时给位置/时长。
     * 守卫取本控制器真实的装载事实 ([loadedUrl]/[loadedHeaders]/[ready]), 不按 url 单点猜;
     * 与本类 [loadUrl] 的装载去重守卫同一口径 (含伪头剔除)。
     * [ready] 进入点 = AvPlayerItemStatusObserver.onReady, 退出点 = unloadMedia (stop/release/
     * 换源/出错均经它) 与 onFailed。
     */
    override fun playbackPositionFor(identity: VideoPlaybackIdentity): Pair<Long, Long>? {
        if (!ready || item == null || player == null) return null
        if (identity.url != loadedUrl ||
            identity.headers.filterKeys { it != cookieJarHeader } != loadedHeaders
        ) return null
        val position = positionMs
        val duration = durationMs
        if (position < 0L || duration < 0L) return null
        return position to duration
    }

    override fun playPause() {
        val pl = player ?: return
        if (playWhenReady) {
            pl.pause()
            playWhenReady = false
        } else {
            if (ended) {
                // 播完后按播放 = 重播本片 (AVPlayer 停在末帧时直接 play 无效果)
                ended = false
                pl.seekToTime(CMTimeMake(0L, 1000))
            }
            startPlayback()
        }
        publishPlayback()
    }

    /** 无条件暂停 (不 toggle): 对照原版点标题进详情前的 player?.pause() */
    override fun pause() {
        playWhenReady = false
        player?.pause()
        publishPlayback()
    }

    override fun seekTo(positionMs: Long) {
        player?.seekToTime(CMTimeMake(positionMs.coerceAtLeast(0L), 1000))
        // 手动 seek 即视为已定位: 未消费的恢复位置不得在之后把用户拽回去
        startSeekApplied = true
        publishPlayback()
    }

    override fun seekBy(deltaMs: Long) = seekTo(positionMs + deltaMs)

    /**
     * 倍速: 暂停态**只记录请求值**。
     *
     * AVPlayer `setRate` 的语义是"以该速率起播", 暂停态调用会把视频直接恢复播放 ——
     * 长按倍速松手后暂停中的视频自己跑起来 (已确认缺陷)。恢复播放时由 [startPlayback]
     * 把 [requestedSpeed] 补 apply 一次。
     */
    override fun setSpeed(speed: Float) {
        requestedSpeed = speed
        val pl = player
        if (pl != null && playWhenReady) pl.setRate(speed)
        publishPlayback()
    }

    override fun seekBack() = seekBy(-10000)

    override fun seekForward() = seekBy(10000)

    /**
     * 停止并卸载当前媒体 (渲染层观察到源被清空时调用): pause + `replaceCurrentItemWithPlayerItem(null)`
     * + 清 loadedUrl 守卫, 让同链接重试可用。快照随 idle 翻回"未装载", 播放钮画播放三角。
     */
    override fun stop() {
        loadedUrl = null
        loadedHeaders = emptyMap()
        unloadMedia()
        publishPlayback()
    }

    /**
     * 按当前地址与请求头重装一次 (外部直投错误遮罩的「重新加载」, 见
     * [VideoPlayerController.reload])。
     *
     * 重发 StateFlow 推不动它: 渲染层键是 `LaunchedEffect(url, headers)`, 同址同头不重跑,
     * 而 [loadUrl] 的守卫比的也正是这一对 (url + 剔除伪头后的 headers) —— 守卫不清则重试
     * 被当成“已在播”直接 return。故先用 [stop] 把守卫与媒体一起清掉, 再走与首帧完全同一条
     * [loadUrl] 通道: 伪头剔除 / AVURLAsset 请求头注入 / KVO 与播完通知重注册 / 起播位置
     * (读 shared.startPositionMs, 装完在 onReady 才 seek) 都在里面。
     *
     * AVPlayer 实例不换 ([stop] 只卸 item), 所以不依赖 `LaunchedEffect(playback)` 重绑渲染面。
     */
    override fun reload() {
        val source = screenModel.shared.videoUrl.value
        stop()
        if (source == null) return
        loadUrl(source.url, source.headerMap.toMap())
    }

    override fun release() {
        prepareScope.cancel()
        loadedUrl = null
        loadedHeaders = emptyMap()
        unloadMedia()
        playWhenReady = false
        // 页面销毁: 连 AVPlayer 本体一起放掉 (stop 不放, 见 [unloadMedia] 注释)
        player = null
        // 稳定副本归本控制器所有: 播放器放掉后清理
        stableCopyPath?.let { ignoreError { FileSystem.SYSTEM.delete(it.toPath()) } }
        stableCopyPath = null
        publishPlayback()
    }

    /** 以当前请求倍速起播 (play() 只按 1X 起播, 倍速必须随后补 apply) */
    private fun startPlayback() {
        val pl = player ?: return
        playWhenReady = true
        pl.play()
        if (requestedSpeed != 1f) pl.setRate(requestedSpeed)
    }

    /**
     * 把内部真值折叠成 [PlaybackSnapshot]。
     *
     * 每次状态变化 (装载 / play-pause / 倍速 / seek / KVO 回调 / 播完 / 出错 / 停止) 都调它,
     * 共享层读的就是这一份, 平台不再有"记得回灌"的义务。
     */
    private fun publishPlayback() {
        val pl = player
        val hasMedia = pl != null && item != null
        // "装载中但还没出帧" (!ready) 必须算缓冲: 共享层已不再拿 playbackState 兜底,
        // 不折叠进来就是起播前那段黑屏且无任何转圈提示
        val buffering = hasMedia && (kvoBuffering || !ready)
        _playback.update {
            it.copy(
                playWhenReady = playWhenReady && hasMedia,
                isPlaying = hasMedia && pl.timeControlStatus() == AVPlayerTimeControlStatusPlaying,
                isBuffering = buffering,
                speed = requestedSpeed,
                ended = ended,
                idle = !hasMedia,
            )
        }
    }

    private fun handlePlayError(message: String) {
        // 先取位置再卸载: 卸载后读不到真实进度了
        val pos = positionMs
        // 卸载失败媒体 + 清装载守卫: 快照回到 idle (钮画播放三角, 与 media3 出错进 IDLE 一致),
        // 守卫不清的话重试重新 emit 的同一条 url 必被吃掉 ("重新加载"是死按钮)
        loadedUrl = null
        loadedHeaders = emptyMap()
        unloadMedia()
        playWhenReady = false
        publishPlayback()
        val retried = screenModel.shared.retryOnPlayError(seekPositionMs = pos)
        if (!retried) {
            screenModel.dispatch(VideoPlayUiEvent.ShowError(message))
        }
    }

    /**
     * 本端根本播不了的地址: 直接落错误, 不走 [handlePlayError] 的自动重试 ——
     * 重试会重新拉章节再解析一次, 拿回来的还是同一条 iOS 认不出的地址,
     * 白费一次网络请求与进度条闪烁, 然后还是要报错。
     */
    private fun rejectUnsupportedAddress(message: String) {
        loadedUrl = null
        loadedHeaders = emptyMap()
        unloadMedia()
        playWhenReady = false
        publishPlayback()
        screenModel.dispatch(VideoPlayUiEvent.ShowError(message))
    }

    /**
     * iOS 能直接交给 AVPlayer 的地址 = `http` / `https` (含原生 HLS 的 .m3u8) / `file`。
     *
     * [hasPlayableScheme] 是四端并集 (含 Android 专有的 `content://`), 外部投递链
     * ([io.legado.app.ui.video.VideoDirect]) 按它放行, 所以 `content://` 真的会被投到 iOS
     * 播放页; 不在装载侧显式拦下, AVFoundation 只会给一个读不懂的系统错误甚至静默失败。
     *
     * @return null = 本端可播; 非空 = 给用户看的错误文案
     */
    private fun iosPlayRejectReason(url: String): String? {
        if (url.startsWith("http://", true) || url.startsWith("https://", true) ||
            url.startsWith("file://", true)
        ) {
            return null
        }
        return if (url.hasPlayableScheme()) {
            "该地址是 Android 专有格式 (content://), iOS 播放器无法读取"
        } else {
            "iOS 只支持 http / https / m3u8 直链与本地视频文件, 无法播放该地址"
        }
    }

    private fun registerStatusObserver(target: AVPlayerItem) {
        statusObserver?.dispose()
        statusObserver = null
        val observer = AvPlayerItemStatusObserver(
            item = target,
            onReady = {
                ready = true
                screenModel.shared.resetRetryOnPlayError()
                // item 就绪才 seek: AVPlayer 在 ReadyToPlay 前 seek 不可靠, 也不用 delay 掩盖时序
                if (!startSeekApplied) {
                    startSeekApplied = true
                    if (pendingStartSeekMs > 0L) seekTo(pendingStartSeekMs)
                }
                // 起播前设的 rate 会被装载流程吞掉, 就绪后按请求倍速重申一次
                if (playWhenReady && requestedSpeed != 1f) player?.setRate(requestedSpeed)
                publishPlayback()
            },
            // 就绪前装载失败、就绪后流中途断掉 / seek 落点分片拉不到, 同走这条重试通道
            onFailed = { message ->
                statusObserver = null
                ready = false
                handlePlayError(message)
            },
        )
        statusObserver = observer
        observer.start()
    }

    // 缓冲状态 KVO 观察 (事件驱动: item.status 加载中 / player.timeControlStatus 等待起播)
    private fun registerBufferingObserver(target: AVPlayerItem) {
        val pl = player ?: return
        bufferingObserver?.dispose()
        bufferingObserver = null
        val observer = AvPlayerBufferingObserver(
            player = pl,
            item = target,
            onBufferingChange = { buffering ->
                kvoBuffering = buffering
                // 外部暂停兜底 (来电 / 音频会话被打断): 既不在等数据也不在推进 (rate==0)
                // ⇒ 时钟真的停了, 把意图位同步落下, 否则钮停在暂停态而画面已冻
                // (对照 media3 onPlayWhenReadyChanged; ready 前不下落, 免得抢在起播前抹掉意图)
                if (!buffering && ready && playWhenReady && (player?.rate() ?: 0f) == 0f) {
                    playWhenReady = false
                }
                publishPlayback()
            },
        )
        bufferingObserver = observer
        observer.start()
    }

    // 注册播放结束监听 (AVPlayerItemDidPlayToEndTimeNotification 与 AVPlayerItemFailedToPlayToEndTimeNotification)
    private fun registerEndObserver(target: AVPlayerItem) {
        val center = NSNotificationCenter.defaultCenter
        endObserver?.let { center.removeObserver(it) }
        endObserver = null
        failObserver?.let { center.removeObserver(it) }
        failObserver = null
        endObserver = center.addObserverForName(
            AVPlayerItemDidPlayToEndTimeNotification,
            `object` = target,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            // 已卸载媒体 (换章/退出) 后迟到的播完通知不得再推下一章
            if (item !== target) return@addObserverForName
            // ENDED 先落快照再推下一章: 否则末章 (无下一章) 停在末帧时钮还画着暂停条
            ended = true
            playWhenReady = false
            publishPlayback()
            onPlaybackEnded()
        }
        failObserver = center.addObserverForName(
            AVPlayerItemFailedToPlayToEndTimeNotification,
            `object` = target,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            // 同一次失败 status KVO 同步先到并已卸载媒体时, 这条迟到通知不得再报一次
            if (item !== target) return@addObserverForName
            ended = false
            playWhenReady = false
            val message = target.error?.localizedDescription ?: "视频播放失败"
            handlePlayError(message)
        }
    }

    /** 卸载当前 item 与观察器 (不清 loadedUrl / playWhenReady: 由调用方按语义决定; 也不销毁 AVPlayer 本体) */
    private fun unloadMedia() {
        statusObserver?.dispose()
        statusObserver = null
        bufferingObserver?.dispose()
        bufferingObserver = null
        kvoBuffering = false
        ready = false
        ended = false
        pendingStartSeekMs = 0L
        startSeekApplied = true
        val center = NSNotificationCenter.defaultCenter
        endObserver?.let { center.removeObserver(it) }
        endObserver = null
        failObserver?.let { center.removeObserver(it) }
        failObserver = null
        player?.pause()
        player?.replaceCurrentItemWithPlayerItem(null)
        item = null
        prepareJob?.cancel()
        prepareJob = null
    }

    private companion object {
        /**
         * AVURLAsset options 里的 HTTP 请求头 key。
         *
         * 该常量未随 Kotlin/Native platform.AVFoundation 绑定导出 (已核
         * `~/.konan/kotlin-native-prebuilt-<版本号>/klib/platform/ios_arm64/org.jetbrains.kotlin.native.platform.AVFoundation`
         * 的 linkdata: 只有 AVURLAssetHTTPCookiesKey / AVURLAssetHTTPUserAgentKey 等, 没有 HTTPHeaderFieldsKey),
         * 故按同名字面量传 —— 仓库既成写法, 见 HttpTtsPlayer.ios.kt / IosPlatformServices.kt /
         * IosAudioPlayCommander.ios.kt。
         */
        const val AV_URL_ASSET_HTTP_HEADER_FIELDS_KEY = "AVURLAssetHTTPHeaderFieldsKey"
    }
}

/**
 * 纯画面渲染视图: 挂 AVPlayerLayer 子层的 UIView, 布局变化时同步层尺寸。
 *
 * 画面缩放 (双指捏合 / Ctrl+滚轮) 经 [applyZoom] 施加: 平移用层的 position, 缩放用层的
 * transform, 二者与 bounds 相互独立 —— 不能用 setFrame, 层带非单位变换时 setFrame 会用
 * 变换后的外接矩形反算 bounds, 把画面缩放抵消掉。
 */
@OptIn(ExperimentalForeignApi::class)
internal class PlayerLayerView : UIView {
    val playerLayer = AVPlayerLayer()

    /** 当前画面缩放 (默认值 1.0): 布局/画面尺寸变化后按同一份比例重放, 故存在视图上 */
    private var zoomScale = 1.0
    private var panX = 0.0
    private var panY = 0.0

    @OverrideInit
    constructor(frame: CValue<CGRect>) : super(frame = frame) {
        layer().addSublayer(playerLayer)
        backgroundColor = UIColor.blackColor
        // 放大后的画面必须裁在视频区内, 否则会盖到控制栏/选集网格上
        clipsToBounds = true
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        applyTransform()
    }

    /**
     * 画面缩放: 传比例 (与 [VideoZoom] 同口径), 像素平移量由层尺寸与画面显示矩形现场折算。
     *
     * @param scale 缩放倍数 (1.0 = 默认视图)
     * @param panX 横向位置, 单位是本轴可平移范围 (0 = 居中, ±1 = 贴左/右边)
     * @param panY 同上, 纵向
     */
    fun applyZoom(scale: Double, panX: Double, panY: Double) {
        zoomScale = scale
        this.panX = panX
        this.panY = panY
        applyTransform()
    }

    private fun applyTransform() {
        val layerBounds = bounds()
        playerLayer.setBounds(layerBounds)
        val (containerWidth, containerHeight) = layerBounds.useContents {
            size.width to size.height
        }
        // videoRect = 画面按其宽高比 FIT 后的显示矩形 (与共享手势层的边界口径一致)
        val (videoWidth, videoHeight) = playerLayer.videoRect.useContents {
            size.width to size.height
        }
        val maxPanX = ((videoWidth * zoomScale - containerWidth) / 2.0).coerceAtLeast(0.0)
        val maxPanY = ((videoHeight * zoomScale - containerHeight) / 2.0).coerceAtLeast(0.0)
        playerLayer.setPosition(
            CGPointMake(
                containerWidth / 2.0 + panX * maxPanX,
                containerHeight / 2.0 + panY * maxPanY,
            )
        )
        playerLayer.setTransform(CATransform3DMakeScale(zoomScale, zoomScale, 1.0))
    }
}
