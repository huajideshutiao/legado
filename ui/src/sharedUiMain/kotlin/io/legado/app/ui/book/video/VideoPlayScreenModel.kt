package io.legado.app.ui.book.video

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.VideoResolution
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.showSourceLogin
import io.legado.app.help.toast.Toasters
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.model.chapter.ChapterLoadState
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ImportStageOwner
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.VideoPlayTarget
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.withFrameNanos
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 视频播放页 shared ScreenModel: 适配 [VideoPlayViewModelShared] 各 StateFlow
 * 为统一 [VideoPlayUiState], 供 [VideoPlayerScreenContent] 消费。
 *
 * 对照 app 端 [VideoPlayActivity] onActivityCreated 中各 LiveData observe:
 * - chapterListData.observe → combine(shared.curChapterIndex/chapterSize/curChapterTitle)
 * - videoUrl.observe → 平台渲染层订阅 (shared.videoUrl 由 host 注入播放器)
 * - resolutions.observe → combine(shared.resolutions/currentResolutionIndex) → state.resolutionText
 * - loading/error → combine(shared.loadState)
 *
 * 章节切换 (onPrevChapter/onNextChapter) 委托 [shared] 的 moveToPrevChapter/moveToNextChapter,
 * 对照 Activity playPrevChapter/playNextChapter。
 *
 * 播放器回显 (播放态/倍速/缓冲) 不在本 ScreenModel 缓存: 直接由
 * [VideoPlayerController.playback] 快照流供给 UI (见 [PlaybackSnapshot])。
 *
 * 菜单动作 (onRefreshChapter/onToggleShelf/onShowLogin 等) 对照 Activity 同名方法:
 * - shared VM 能做的 (refreshChapter/switchResolution/loadChapter) 直接调用
 * - 平台能力 (剪贴板/书源变量/书架) 走 [PlatformCapabilityProviders]
 * - 平台专属 (Dialog/Activity 结果) 待 host 注入, 暂空实现
 */
/**
 * 播放器实时态快照 —— 视频播放界面回显的**唯一数据源**。
 *
 * 由各端 [VideoPlayerController] 维护并以 [VideoPlayerController.playback] 暴露，共享层
 * `collectAsState` 现取。上一版把播放态缓存进 [VideoPlayUiState]、靠各端「记得回灌」，
 * 结果桌面/iOS/鸿蒙三端全漏（播放钮恒显示暂停态、控制栏永不自动隐藏），Android 端则因
 * 监听器随渲染面进出组合而丢状态沿（缓冲圈永转 / 丢 ENDED 不自动下一章）—— 故改回
 * 需要时向唯一数据源现取，平台不再背「回灌义务」。
 */
data class PlaybackSnapshot(
    /** 用户播放意图（对应 media3 `playWhenReady`）：驱动播放/暂停钮图标。 */
    val playWhenReady: Boolean = false,
    /** 时钟是否真在前进（缓冲中为 false）：驱动控制栏自动隐藏计时。 */
    val isPlaying: Boolean = false,
    /** 是否在等数据（起播缓冲 / 中途卡顿 / seek 后）。 */
    val isBuffering: Boolean = false,
    /** 当前倍速（驱动倍速钮文字与档位高亮）。 */
    val speed: Float = 1f,
    /**
     * 已播到末尾（对应 media3 `STATE_ENDED` **且播放列表仍有媒体**）。
     *
     * 不能只看 `STATE_ENDED`: media3 把"播放列表被清空"（切章卸载旧媒体）也报成它,
     * 而那是"没有媒体可播"不是"播完"。
     */
    val ended: Boolean = false,
    /** 尚未装载任何媒体（对应 media3 `STATE_IDLE`，或播放列表已空）。 */
    val idle: Boolean = true,
) {
    /**
     * 播放/暂停钮是否画「播放三角」。
     *
     * 逐字对齐原版 media3 `Util.shouldShowPlayButton`：`!playWhenReady || IDLE || ENDED`。
     * 刻意不用 [isPlaying]：那会让缓冲卡顿的瞬间图标从暂停条跳成播放三角，原版不会。
     */
    val showPlayIcon: Boolean
        get() = !playWhenReady || ended || idle
}

/**
 * 画面缩放状态 (双指捏合 / Ctrl+滚轮改写, 渲染层读它应用)。
 *
 * @param scale 相对 FIT 显示的画面缩放倍数 ([VideoZoomMinScale]..[VideoZoomMaxScale])
 * @param panX 画面中心的横向位置, 单位是“本轴可平移范围” (0 = 居中, ±1 = 贴左/右边)
 * @param panY 同上, 纵向 (0 = 居中, ±1 = 贴上/下边)
 */
/** 位移残留容差 (归一化位移): 极轻的捏合会因锚点公式留下远小于它的位移 */
private const val PanDefaultEpsilon = 0.005f

/**
 * 小窗请求期的兜底时长: 系统进入小窗的过渡在数百毫秒内完成, 平台迟迟不回送结果就按"没进去"
 * 收尾 —— 请求期不结束页面会一直停在纯画面渲染, 用户连唤出控制栏的入口都没有。
 */
private const val PipRequestTimeoutMs = 2000L

data class VideoZoom(
    val scale: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    /**
     * 是否为默认视图 (显示值四舍五入为 100% 且未平移)。
     * 判据必须与控制栏显隐同一口径: 两套标准会让“状态已非默认但界面没有重置入口”的空档复活。
     * 位移与倍率用同一套容差: 严格要求等于 0 会让极轻的捏合留下微小位移时,
     * 界面看着是默认视图却常驻一个显示 100% 的重置入口。
     */
    val isDefault: Boolean
        get() = percent == 100 &&
            abs(panX) <= PanDefaultEpsilon &&
            abs(panY) <= PanDefaultEpsilon

    /** 显示用缩放百分比 (四舍五入) */
    val percent: Int get() = (scale * 100f).roundToInt()
}

/**
 * 平台播放器控制器。
 *
 * 播放态一律经 [playback] 单一快照流暴露（图标/倍速/缓冲/自动隐藏都读它），
 * 位置/时长/缓冲时间点属高频读数，仍走普通属性由控制层轮询现取。
 */
interface VideoPlayerController {
    /** 播放态快照流（回显唯一数据源，见 [PlaybackSnapshot]）。 */
    val playback: StateFlow<PlaybackSnapshot>

    val positionMs: Long
    val durationMs: Long

    /**
     * 已缓冲到的**绝对**时间点 ms (不是缓冲时长), 供进度条缓冲层绘制。
     *
     * 口径以 media3 `bufferedPosition` 为准: 安卓直取; 桌面读 mpv `demuxer-cache-time`;
     * iOS 取 `loadedTimeRanges` 各段 end 的最大值; 鸿蒙用 AVPlayer CACHED_DURATION
     * 加当前位置。取不到时给 0 (缓冲层不绘制), 不要拿 duration 顶替 —— 那会画出一条
     * 永远铺满的假缓冲条。
     */
    val bufferedMs: Long
    fun playPause()

    /**
     * 无条件暂停 (不切换)。对照原版 `VideoPlayActivity` 点标题进书籍详情前的
     * `player?.pause()` (那条路径是显式暂停, 不是 toggle)。
     */
    fun pause()

    /**
     * 停止并卸载当前媒体（切章 / 刷新时调用）。
     *
     * `videoUrl` 置 null 只是「没有新源」的数据状态，不是命令：不显式 stop 的话上一章
     * 画面与声音会一直播到新章解析完。实现须同时清掉「已装载 url」守卫，让同链接重试可用。
     */
    fun stop()

    /**
     * 按**当前 `videoUrl` 里的原地址 + 原请求头**重新装载一次（外部直投播放失败时页面上
     * 唯一真能用的「重新加载」，由 [VideoPlayScreenModel.onRetryLoad] 驱动）。
     *
     * 为什么必须是控制器上的显式动作，而不是「把同一条地址再发一遍 StateFlow」：四端渲染层
     * 装载的订阅键就是地址字符串（Android/desktop 按 url，iOS/鸿蒙 按 url + headers 的
     * `LaunchedEffect`），同址再发既不会让 effect 重跑，StateFlow 对相等值也根本不发射 ——
     * 靠重发状态在四端都推不动播放器。故实现口径固定两步：先按 [stop] 的契约清掉「已装载
     * url」守卫并让当前媒体下台（三端直接走 [stop]；鸿蒙只取它的「清守卫」那一半，卸媒体交给
     * ArkTS 装源通道开头的 `releasePlayer` —— 那里连旧 fd 一起收，且避开出错后 `stop()` 被
     * 系统回绝再回一条 onError 把新装载打成播放失败），再用当前 videoUrl 的 url + headerMap
     * 走**与首次装载完全相同**的那条装载路径（起播位置照旧读
     * [VideoPlayViewModelShared.startPositionMs]；鸿蒙还须按原地址形态分流：
     * http(s) → setSourceUrl，本地/授权体 URI → setSource + fd 通道）。
     *
     * 刻意不给默认实现：任何「只 stop 不重装」的实现都是一颗死按钮，宁可让编译期逼每端表态。
     * 当前无源（`videoUrl` 为 null）时静默返回 —— 没有地址可重装，也不该凭空造一个错误。
     */
    fun reload()

    fun seekTo(positionMs: Long)
    fun seekBy(deltaMs: Long)
    fun setSpeed(speed: Float)
    fun seekBack()
    fun seekForward()
    fun release()
}

interface VideoPlayPlatformProvider {
    fun createController(
        screenModel: VideoPlayScreenModel,
        onPlaybackEnded: () -> Unit,
    ): VideoPlayerController

    /**
     * 页面进入可见期 (在栈顶且界面可见): 平台据此登记"当前视频播放器"。
     *
     * 多个视频页可同时存活 (页→详情→再开播放页), "最后创建的"不等于"当前可见的",
     * 所以登记跟随可见期而不是创建时机。
     */
    fun onControllerVisible(controller: VideoPlayerController?) = Unit

    /** 页面离开可见期 (被压栈、退到后台或出栈): 注销登记。 */
    fun onControllerInvisible(controller: VideoPlayerController?) = Unit

    /**
     * [controller] 是否只是降级占位实现。默认 false —— 其它端的「重新加载」永不重建控制器,
     * 行为与引入按需下载前完全一致; 桌面端在媒体组件未就绪时给空控制器, 此时为 true。
     */
    fun isPlaceholderController(controller: VideoPlayerController?): Boolean = false

    /**
     * 渲染平台原生视频画面 (纯 Surface, 如 Android PlayerView / 桌面 mpv Canvas / iOS UIKitView / 鸿蒙 ArkUIView2)。
     * 全部 UI 覆盖层 (手势、加载转圈、缓冲圈、错误重试、播放控制条、锁定钮、手势提示) 统一由共享层 [VideoPlayerHostContainer] 编排。
     */
    @Composable
    fun RenderSurface(
        controller: VideoPlayerController,
        screenModel: VideoPlayScreenModel,
        modifier: Modifier,
    )

    /**
     * 平台手势控制器 (可选)。未重写时使用共享层默认手势控制器。
     */
    @Composable
    fun rememberGestureController(
        controller: VideoPlayerController,
        screenModel: VideoPlayScreenModel,
    ): VideoGestureController? = null

    /**
     * 是否处于缓冲态 (可选)。平台可通过控制器或特定状态源自定义判定, 未提供时依据 UiState 判定。
     */
    /**
     * 平台「系统级全屏」真实态（可选）。非 null 时共享层以它为准渲染，页面不再自存副本：
     * 桌面真全屏由窗口决定（ESC / 标题栏 / 原生控制条都能改），返回窗口实际全屏态即可，
     * 全屏切换失败的平台上它恒 false，页面就不会按全屏渲染。返回 null 表示该平台全屏是
     * 页面意图驱动（安卓横屏 / 鸿蒙锁向 / iOS 隐藏状态栏），沿用 `UiState.isSystemFullScreen`。
     */
    @Composable
    fun rememberSystemFullScreen(): Boolean? = null

    /**
     * 平台是否有系统小窗参与面: false = 平台无小窗机制 (桌面), 小窗打开意图按普通播放归一,
     * 自动入口整体忽略; true = 参与自动小窗, 无能力 (Android<26/设备不支持) 与系统拒绝
     * 均真实发起请求并按各端既有错误反馈, 不静默跳过。
     */
    val participatesInPictureInPicture: Boolean get() = false

    /**
     * 请求进入系统画中画（手动钮与 openVideoPlayer 小窗意图共用同一入口；退出永远由用户在系统小窗上操作）。
     * [controller] 供平台取当前媒体宽高比（Android 需显式声明宽高比，iOS/鸿蒙系统自动适配）。
     * 平台不支持（桌面）或系统版本不支持（Android API<26）时走默认空实现 —— 按钮显隐由
     * [rememberIsInPictureInPicture] 是否返回 null 决定，正常走不到这里。
     *
     * [onSettled] 是本次请求的结果信号: 进入成功与进入失败都必须回传恰好一次。请求期的结束不能
     * 按平台态取值变化推断 —— 进入失败时平台把态置成与请求前相同的值, 取值不变就永远等不到
     * 结束信号。
     *
     * @return 是否已向系统发起进入请求 (false = 平台当场判定没进去, 共享层立即结束请求期)
     */
    fun enterPictureInPicture(
        controller: VideoPlayerController?,
        onSettled: () -> Unit,
    ): Boolean = false

    /**
     * 平台「画中画」真实态（可选）。
     * - null = 该端不支持画中画（控制栏不渲染画中画钮）
     * - true/false = 当前是否处于系统画中画窗口：共享层据此只渲染纯画面，隐藏手势/控制栏等一切覆盖层
     * （与 [rememberSystemFullScreen] 同一模式：平台真实态，页面不自存副本）。
     * [controller] 供多页并存端按面归属判定（在窗 native 所对应的逻辑面才算本面在窗）;
     * 端整体单窗口态（Android Activity 态 / OHOS 单例结构）忽略该参数。
     */
    @Composable
    fun rememberIsInPictureInPicture(controller: VideoPlayerController? = null): Boolean? = null

    /**
     * 实际当前视频绑定 (多页并存端的画中画可控性/参数/源矩形归属): 调用方以已有 live 栈顶
     * guard 交入实际当前视频, 账目寿命由平台侧退出/释放管理; 无多页归属需求的端默认无动作。
     */
    fun bindCurrentVideo(controller: VideoPlayerController?) {}

    /**
     * 平台「系统真实可起小窗」就绪态（可选）。
     * - null = 本端没有平台级就绪观察 (自动入口按媒体就绪判据, 系统可起性由请求时门禁判定)
     * - true/false = 系统当前能否受理进入请求, 以平台事实为准 (iOS KVO pictureInPicturePossible /
     *   鸿蒙画中画 surface 前提), 不以装载/画面比例推断; [controller] 供多页并存端读取所属渲染面状态,
     *   多页压栈各自持有, 不取另页
     */
    @Composable
    fun rememberPictureInPictureStartable(controller: VideoPlayerController?): Boolean? = null

    /**
     * 该平台是否有可用的"系统返回"通道 (返回键 / 滑动返回 / 桌面 ESC 统一返回链),
     * 取平台能力 [io.legado.app.ui.root.PlatformCapabilities.supportsSystemBack]。
     * 无返回通道的端 (iOS): 视频页一经全屏就把顶栏隐掉, 而"窗口内全屏"的退出口只在顶栏菜单里
     * → 路由在全屏期间常驻一个退出入口。
     */
    val supportsSystemBack: Boolean get() = PlatformCapabilityProviders.get().supportsSystemBack

    /** 全屏切换失败时不得置真页面全屏态 */
    fun applyFullscreen(enabled: Boolean) {}

    // 系统级全屏 (隐藏系统底栏/窗口装饰, 对照 app applyFullscreen 在桌面端的增强版);
    // 与 applyFullscreen (右上角菜单的窗口内全屏) 区分
    fun applySystemFullScreen(enabled: Boolean) {}
}

object VideoPlayPlatformProviders {
    @Volatile
    private var impl: VideoPlayPlatformProvider? = null
    fun register(provider: VideoPlayPlatformProvider) {
        impl = provider
    }

    fun getOrNull(): VideoPlayPlatformProvider? = impl
}

class VideoPlayScreenModel : ScreenModel {

    private val scope = screenModelScope("视频播放")

    val shared = VideoPlayViewModelShared(scope = scope)
    var platform by mutableStateOf(VideoPlayPlatformProviders.getOrNull())
        private set

    /** 导入链用户选择阶段 (webFile 书点"上架"会走下载导入): 归本模型, 由本页组合呈现。 */
    val importStages = ImportStageOwner()

    /**
     * 宿主重建后把平台绑定换到当前实例: 保留的模型不沿用旧界面的播放器/窗口入口。
     * 播放器绑在界面上, 重建时先释放旧的再按新宿主建新的。
     */
    fun rebindHost() {
        val current = VideoPlayPlatformProviders.getOrNull()
        if (current === platform) return
        platform = current
        controller?.release()
        controller = current?.createController(
            screenModel = this,
            onPlaybackEnded = ::onNextChapter,
        )
    }

    /**
     * 进入小窗的请求期 (按下画中画钮到系统确认之间)。
     *
     * 平台真实态要到系统进入动画结束后才翻 true (Android 的进入回调 / iOS 的启动完成回调 /
     * 鸿蒙的窗口状态事件), 只按它收起覆盖层, 系统过渡期间窗口里就是带着标题栏与选集的整页界面,
     * 缩小到小窗时先露出的就是那片页底 (视频页所在窗口底色为亮色, 观感即白屏)。请求期内先按
     * 小窗语义渲染, 系统过渡拿到的最小画面里只有视频。
     *
     * 请求期的结束一律由结算结果决定: 平台回传进入成功/失败、平台当场拒绝、平台不回送结果超时,
     * 三条路径见 [requestEnterPictureInPicture]。
     */
    private val _pipEntering = MutableStateFlow(false)
    val pipEntering: StateFlow<Boolean> = _pipEntering.asStateFlow()

    /**
     * 当前待发自动小窗请求身份 (openVideoPlayer isFloat=true / 同址重开投递; null = 无待发)。
     * 消费即清空; 每个请求 token 只触发一次进入序列。
     */
    var autoPipRequestToken: String? by mutableStateOf(null)
        private set

    /**
     * 自动小窗意图账户代次: 每次 rearm/取消递增。自动请求两帧窗口内被同址后续打开
     * (false 或更新请求) 取代时, 发起方按代次复核, 不沿用旧意图。
     */
    var autoPipGeneration: Int by mutableStateOf(0)
        private set

    /** 初始路由意图只武装一次 (同 model 生命周期内), 不覆盖 rearm/cancel 账目; 调用方以 saveable 已接纳事实保证进程重建不重放。 */
    private var initialTokenArmed = false

    /** 页面按 isFloat=true 首次打开时武装初始意图 (token 由路由稳定派生)。 */
    fun armAutoPictureInPicture(token: String) {
        if (initialTokenArmed) return
        initialTokenArmed = true
        autoPipRequestToken = token
    }

    /**
     * 同址重复打开: 新请求身份再武装 (取代在飞自动意图), Route 据新 token 重开请求机会。
     * 先到的新调用优先: 接纳时一并关闭旧初始意图的初始化机会, 后到的初始 arm 不再覆盖。
     */
    fun rearmAutoPictureInPicture(token: String) {
        initialTokenArmed = true
        autoPipRequestToken = token
        autoPipGeneration++
    }

    /**
     * 同址普通打开复用: 取消尚未执行的自动意图并作废在飞自动请求代次; 已进小窗不退出。
     * 先到的新调用优先: 接纳时一并关闭旧初始意图的初始化机会, 后到的初始 arm 不再覆盖。
     */
    fun cancelAutoPictureInPicture() {
        initialTokenArmed = true
        autoPipRequestToken = null
        autoPipGeneration++
    }

    /** 消费一次待发请求身份; null = 无待发。 */
    fun consumeAutoPictureInPictureRequest(): String? {
        val token = autoPipRequestToken ?: return null
        autoPipRequestToken = null
        return token
    }

    /** 本页小窗进入序列 (实际 Job 身份, 完成含未启动取消时清理渲染态)。 */
    private var pipEnterJob: Job? = null

    /**
     * 本次小窗请求的结算信号 (平台回传结果时完成); null = 没有请求在飞。
     * 请求从主线程发起、结算判定在自管 scope 上, 跨线程读写故加 @Volatile。
     */
    @Volatile
    private var pipRequestSettle: CompletableDeferred<Unit>? = null

    /**
     * 播控器。不写成 val: 桌面端媒体播放组件是首次进本页才按需下载的, 构造期可能还没装好,
     * 当时拿到的是占位控制器 —— 下载完成后靠 [onRetryLoad] 补建真控制器。其它端一次创建即定型。
     */
    var controller: VideoPlayerController? by mutableStateOf(
        platform?.createController(
            screenModel = this,
            onPlaybackEnded = ::onNextChapter,
        )
    )
        private set

    private val _state = MutableStateFlow(VideoPlayUiState())
    val state: StateFlow<VideoPlayUiState> = _state.asStateFlow()

    /**
     * 手势/按键反馈文字 (如 "2.0X" / "音量: 50%"), 由渲染层显示 (null = 隐藏)。
     * 独立 flow 而非并入 [state]: 拖动进度时文字每帧变, 并进主 state 会整页重组。
     * 键盘长按倍速 (快捷键栈 onGestureText) 与鼠标手势 (平台渲染槽) 共用此通道,
     * 桌面/Android 渲染层都订阅它显示。
     */
    private val _gestureText = MutableStateFlow<String?>(null)
    val gestureText: StateFlow<String?> = _gestureText.asStateFlow()

    /**
     * 画面缩放状态 (双指捏合 / Ctrl+滚轮改写, 控制层与渲染层同读这一份)。
     * 独立 flow 而非并入 [state]: 捏合期间每帧变, 并进主 state 会整页重组。
     */
    private val _zoom = MutableStateFlow(VideoZoom())
    val zoom: StateFlow<VideoZoom> = _zoom.asStateFlow()

    /**
     * 画面显示宽高比 (宽/高, 已含变形像素比与旋转后的显示尺寸); null = 未就绪。
     *
     * 各端在几何变化时上报 (装载完成 / 换分辨率): 手势层的可平移范围与质心锚点都按它算。
     */
    private val _videoAspectRatio = MutableStateFlow<Float?>(null)
    val videoAspectRatio: StateFlow<Float?> = _videoAspectRatio.asStateFlow()

    /** onExit 已执行标记: 一次活跃期只保存一次 (释放后位置归零), [onResume] 重开 */
    private var exited = false

    /** 标题净化计算任务 (章节列表变更时重算, 旧任务取消) */
    private var displayTitleJob: Job? = null

    /** 上次算过标题的章节列表 (按引用比较, 防重复重算) */
    private var lastTitledChapters: List<BookChapter>? = null

    init {
        // 合并 shared 各 StateFlow → 统一 UiState (对照 Activity chapterListData/resolutions observe)
        // chapters 随每次发射一并取回, 避免与其它写入交错时丢失章节列表
        combine(
            shared.curChapterIndex, shared.chapterSize, shared.loadState,
        ) { index, size, loadState ->
            // 返回增量合并函数交给 update{} 原子完成: scope 是线程池, 本收集器与下面的
            // 分辨率收集器、UI 线程直写并发操作同一个 _state, 非原子读改写会整字段丢更新
            val chapters = shared.chapters
            val merge: (VideoPlayUiState) -> VideoPlayUiState = { cur ->
                cur.copy(
                    curChapterIndex = index,
                    chapterSize = size,
                    loadState = loadState,
                    chapters = chapters,
                )
            }
            merge
        }.onEach { merge ->
            val applied = _state.updateAndGet(merge)
            // 章节列表换了才重算标题 (对照 Activity chapterListData.observe → upDisplayTitles)
            if (applied.chapters !== lastTitledChapters) {
                lastTitledChapters = applied.chapters
                upDisplayTitles(applied.chapters)
            }
        }.launchIn(scope)

        // 分辨率列表 + 当前索引 → hasMultiResolution/currentResolutionIndex
        // (对照 Activity resolutions.observe + updateResolutionText)。索引必须是状态流:
        // 上一版它是普通 var、combine 键只有 resolutions/videoSource, 切档后无任何上游发射
        // → 钮文字与对话框高亮永远停在旧档。
        combine(shared.resolutions, shared.currentResolutionIndex) { resolutions, currentIndex ->
            val merge: (VideoPlayUiState) -> VideoPlayUiState = { cur ->
                cur.copy(
                    resolutions = resolutions,
                    currentResolutionIndex = currentIndex,
                    hasMultiResolution = resolutions.size > 1,
                )
            }
            merge
        }.onEach { merge -> _state.update(merge) }.launchIn(scope)
    }

    /** 标题净化规则后台计算 (对照 app VideoChapterGrid 内 upDisplayTitles) */
    private fun upDisplayTitles(chapters: List<BookChapter>) {
        val book = shared.curBook ?: return
        displayTitleJob?.cancel()
        displayTitleJob = scope.launch {
            val useReplace = runCatching {
                AppConfigProviders.get().tocUiUseReplace
            }.getOrDefault(false) && book.getUseReplaceRule()
            val replaceRules = runCatching {
                ContentProcessorProviders.get().getTitleReplaceRules(book)
            }.getOrNull().orEmpty()
            val titles = chapters.map { it.getDisplayTitle(replaceRules, useReplace) }
            _state.update { it.copy(displayTitles = titles) }
        }
    }

    fun dispatch(event: VideoPlayUiEvent) {
        when (event) {
            is VideoPlayUiEvent.ShowBook -> {
                // 初始化书籍名 + 章节列表 + 书架态 (对照 Activity viewModel.initData +
                // chapterListData.observe + BaseReadViewModel.upBook 的 inBookshelf = !book.isNotShelf)
                // 上一版 ShowBook 只写 bookName、从不初始化 inShelf → 从书架进页星恒空心,
                // 下一次点击又拿陈旧 false 当“不在架”去上架 (空点一下)
                val snapshot = event.book.asBook()
                _state.update {
                    it.copy(
                        bookName = snapshot.name,
                        inShelf = !snapshot.isNotShelf,
                        isDirect = false,
                    )
                }
                scope.launch {
                    // 章节定位 (书签/目录回传) 交给 initData 在装载对账之后施加 ——
                    // 先写会写在被对账丢弃的瘦身副本上。persistProgress=false: 首次装载
                    // 不得回写进度 (会把 just 取到的 durChapterPos 归零), 与原版 initData 一致
                    shared.initData(
                        book = snapshot,
                        chapterIndexOverride = event.chapterIndex ?: -1,
                        chapterPosOverride = event.chapterPos ?: 0,
                        persistProgress = false,
                        isSearchBook = event.book is BookRef.Search,
                    )
                    // 装载对账后以库里那本为准刷新书名/在架态 (路由快照的 type 位不可信:
                    // 首页展示项进来的未入架书没有 notShelf 标)
                    shared.curBook?.let { loaded ->
                        _state.update {
                            it.copy(bookName = loaded.name, inShelf = !loaded.isNotShelf)
                        }
                    }
                }
            }

            // 外部直投 (不携书): 跳过书/书源/章节装载链, 直接把地址喂给播放器
            is VideoPlayUiEvent.PlayDirect -> {
                _state.update {
                    it.copy(
                        bookName = event.target.displayTitle,
                        inShelf = false,
                        isDirect = true,
                    )
                }
                shared.playDirect(event.target)
            }

            // 播放器错误归一到 shared VM 的 loadState (单一状态源): 上一版直接写 _state.loadState,
            // 而 combine 每次发射都用 shared.loadState 覆盖回去 → 错误占位要么被无声抹掉
            // (黑屏无重试钮), 要么挂在已恢复的画面上不走
            is VideoPlayUiEvent.ShowError -> shared.reportPlayError(event.message)

            is VideoPlayUiEvent.UpdateInShelf -> _state.update {
                it.copy(inShelf = event.inShelf)
            }
        }
    }

    // ---- 章节切换 (委托 shared VM, 对照 Activity playPrevChapter/playNextChapter) ----

    fun onPrevChapter() {
        shared.moveToPrevChapter()
    }

    fun onNextChapter() {
        // 直投只有一条地址, 无章可切 (不得弹“已播放到最后一章”那种类书提示)
        if (shared.isDirect) return
        // 末章播完给一条提示: 原版什么都不做 (停在末帧 + 控制层自动收起), 看起来像卡死。
        // 单章视频不存在"最后一章"这回事 (播完即播完), 只在多章目录下提示
        if (!shared.moveToNextChapter() && shared.chapterSize.value > 1 && allowEndedToast()) {
            Toasters.get().toast("已播放到最后一章")
        }
    }

    /** 末章提示节流: 引擎 Ended 是电平态, 防连发 */
    private var lastEndedToastAt = 0L
    private fun allowEndedToast(): Boolean {
        val now = systemCurrentTimeMillis()
        if (now - lastEndedToastAt < 5000L) return false
        lastEndedToastAt = now
        return true
    }

    /** 选集网格点击章节 (对照 Activity openChapter) */
    fun onOpenChapter(index: Int) {
        shared.loadChapter(index)
    }

    // ---- 播放器控制 (平台专属, 待 host 注入; 下沉前空实现占位) ----

    fun onPlayPause() = controller?.playPause() ?: Unit
    fun onSeekTo(positionMs: Long) = controller?.seekTo(positionMs) ?: Unit
    fun onSeekDelta(deltaMs: Long) = controller?.seekBy(deltaMs) ?: Unit
    fun onSpeedChange(speed: Float) = controller?.setSpeed(speed) ?: Unit
    fun onToggleControls() {
        _state.update { it.copy(controlsVisible = !it.controlsVisible) }
    }

    /** 锁定 / 解锁 (锁定态只影响鼠标手势与控制层的问题已修: 键盘快捷键同步让位) */
    fun setLocked(locked: Boolean) {
        _state.update { it.copy(isLocked = locked) }
    }

    /**
     * 点标题进书籍详情前暂停播放 (对照原版 toolbar.setOnClickListener 里
     * `bookInfoResult.launch { … player?.pause() }`)。
     *
     * 只覆盖这一个入口: 原版 `onPause()` 本身**不暂停播放器** (只结束计时 + saveRead +
     * uploadProgress), 所以退后台/压其他页仍继续出声是原版行为, 不在这里改。
     */
    fun onPausePlayback() = controller?.pause() ?: Unit

    /** 当前是否锁定 (键盘快捷键分发读它) */
    fun isLocked(): Boolean = _state.value.isLocked

    /** 手势/按键反馈文字 (null = 隐藏), 见 [gestureText]。 */
    fun onGestureText(text: String?) {
        _gestureText.value = text
    }

    /**
     * 画面缩放变更 (双指捏合 / Ctrl+滚轮)。
     *
     * 传进来的值已经按容器与画面尺寸钳制过 (见 [VideoGestureController]), 这里只兜底倍率范围。
     */
    fun onZoomChange(zoom: VideoZoom) {
        _zoom.value = zoom.copy(
            scale = zoom.scale.coerceIn(VideoZoomMinScale, VideoZoomMaxScale),
        )
    }

    /** 重置画面缩放到默认视图 (重置钮)。 */
    fun onResetZoom() {
        if (!_zoom.value.isDefault) _zoom.value = VideoZoom()
    }

    /** 画面显示比例变化上报 (各端渲染层); 非正或非有限值按未就绪处理。 */
    fun onVideoAspectRatioChanged(aspectRatio: Float?) {
        _videoAspectRatio.value = aspectRatio?.takeIf { it.isFinite() && it > 0f }
    }

    fun onSeekBack() = controller?.seekBack() ?: Unit
    fun onSeekForward() = controller?.seekForward() ?: Unit

    /**
     * 进入系统画中画的统一动作 (手动钮与自动入口共用): 先按小窗语义渲染, 等两帧落版后
     * 向系统发起请求。序列挂在调用方组合 scope 上, 页面失去组合/宿主即随协程取消;
     * [canRequest] 在发起前复核 (两帧窗口内失去栈顶等前提变化时不再发起)。
     * 请求在飞时重复调用直接忽略 (一次只有一个序列)。
     */
    fun enterPictureInPicture(scope: CoroutineScope, canRequest: () -> Boolean = { true }) {
        if (_pipEntering.value) return
        onResetZoom()
        _pipEntering.value = true
        // 固化本次渲染资产: rebindHost 换控制器后旧两帧准备不得转给新播放器
        val currentPlatform = platform
        val currentController = controller
        val sequence = scope.launch {
            withFrameNanos { }
            withFrameNanos { }
            // 发起前复核: rebindHost 换平台/控制器后, 固化的旧两帧准备不得对已替换实例发请求
            if (canRequest() && currentPlatform === platform && currentController === controller) {
                requestEnterPictureInPicture(currentPlatform, currentController)
            }
        }
        pipEnterJob = sequence
        // 实际 Job 完成 (含未启动即随 scope 取消, body/finally 不执行) 清理渲染态;
        // 按序列身份防旧清理新; 请求在飞时由结算路径复位
        sequence.invokeOnCompletion {
            if (pipEnterJob === sequence && pipRequestSettle == null) {
                _pipEntering.value = false
            }
        }
    }

    /**
     * 手动入口: 手动请求先到, 待发的自动意图作废, 再走统一进入序列。
     */
    fun onEnterPictureInPicture(scope: CoroutineScope, canRequest: () -> Boolean = { true }) {
        autoPipRequestToken = null
        enterPictureInPicture(scope, canRequest)
    }

    /**
     * 界面已按小窗语义绘制完成后真正请求系统进入 (调用方先等过两帧, 见画中画钮)。
     * 平台当场判定没进去时立刻结束请求期, 页面回到常规渲染。
     * 平台/控制器为序列发起时的固化值 (rebindHost 换控制器不影响在飞请求)。
     */
    private fun requestEnterPictureInPicture(
        currentPlatform: VideoPlayPlatformProvider?,
        currentController: VideoPlayerController?,
    ) {
        // 上一次请求没结算就被新请求顶掉: 它的信号不再改动状态 (结算身份对不上), 计时到点自行结束
        val settle = CompletableDeferred<Unit>()
        pipRequestSettle = settle
        val onSettled: () -> Unit = { settle.complete(Unit) }
        if (currentPlatform?.enterPictureInPicture(currentController, onSettled = onSettled) != true) {
            onSettled()
        }
        scope.launch {
            // 进入成功 / 进入失败 / 平台不回送结果三条路径都在这里收口。不能只等平台回传结果:
            // 进入失败时平台把态置成与请求前相同的值, 取值不变就永远等不到结束信号, 页面会一直
            // 停在纯画面渲染 (标题栏/控制栏/选集/手势全不见), 只能退出页面重进。
            withTimeoutOrNull(PipRequestTimeoutMs) { settle.await() }
            if (pipRequestSettle === settle) {
                pipRequestSettle = null
                _pipEntering.value = false
            }
        }
    }

    // ---- 菜单动作 (对照 Activity onCompatOptionsItemSelected / VideoTitleActions) ----

    /** 刷新当前章节 (对照 Activity refreshChapter: pause + viewModel.refreshChapter) */
    fun onRefreshChapter() {
        // 刷新后从当前位置续播 (对照原版 refreshChapter 不清 position)
        shared.refreshChapter(
            persistProgress = false,
            seekPositionMs = controller?.positionMs ?: 0L,
        )
    }

    /**
     * 失败提示页「重新加载」的唯一入口。
     *
     * 两条形态必须分开: 由书进入的刷新是**重新解析章节内容** (拿一条新直链),
     * 而外部直投根本没有章节可言 —— 地址就挂在 `shared.videoUrl` 上,
     * 能做的只有按原地址、原请求头重新起播一次 (见 [VideoPlayerController.reload])。
     * 上一版直投态这个入口接的是 [onRefreshChapter], 而它在 `isDirect` 下直接早退
     * → 错误页上是一颗死按钮 (只能退页重进)。
     */
    fun onRetryLoad() {
        recreateControllerIfPlaceholder()
        if (shared.isDirect) retryDirectPlay() else onRefreshChapter()
    }

    /**
     * 占位控制器 → 真控制器: 现有实例是占位时就重新走一次 [VideoPlayPlatformProvider.createController]。
     *
     * **不得**先拿平台的"当前是否就绪"判定早退: 取消下载后它恒为 false,
     * 早退会让「重新加载」既不重弹下载确认框也不换控制器 —— 画面永远起不来, 只能退页重进。
     * `createController` 内部已用 `ensureReady()` 把"未就绪"推成确认弹框并返回占位,
     * 用户在那里下载完再点本按钮即可直接起播。
     */
    private fun recreateControllerIfPlaceholder() {
        val p = platform ?: return
        if (!p.isPlaceholderController(controller)) return
        controller = p.createController(screenModel = this, onPlaybackEnded = ::onNextChapter)
    }

    /**
     * 外部直投的重新起播: 不重发 StateFlow (同址不会让渲染层 effect 重跑),
     * 而是给控制器一条显式命令。
     *
     * 取位置的顺序不能反: [VideoPlayerController.reload] 第一步就是卸媒体,
     * 装完之后 `positionMs` 已经是 0 (或新流的缓冲位置), 续播点必须在 reload **前**拿到。
     */
    private fun retryDirectPlay() {
        val c = controller ?: return
        // 地址还没送达渲染层 (首帧未装完就出错) 也没关系: reload 内部会读当前 videoUrl
        shared.prepareDirectReload(seekPositionMs = c.positionMs)
        c.reload()
    }

    /**
     * 上架/下架切换 (对照 Activity toggleShelf)。
     * 平台能力走 [PlatformCapabilityProviders.toggleBookshelf];
     *
     * 在不在架以 [curBook] 的 `isNotShelf` 为权威源 (它是 toggleBookshelfCore 原地增删的位),
     * 不再拿 UiState 缓存值当分支判据; 完成回调按平台契约写回 (true=已上架, false=取消上架,
     * **null=下架成功**, 见 BookExtensionsShared.toggleBookshelfCore)。
     */
    fun onToggleShelf() {
        val book = shared.curBook ?: return
        val inShelf = !book.isNotShelf
        PlatformCapabilityProviders.get().toggleBookshelf(
            book, inShelf, scope = scope, stages = importStages, onComplete = { result ->
                // null = 下架成功: 上一版只接 true/false → 书已删但星永远亮着,
                // 再点又是“删一本不存在的书”
                val nowInShelf = if (result == null) false else result
                _state.update { it.copy(inShelf = nowInShelf) }
            },
            // 上架时把已装载的目录一并落库 (对照原 addToBookshelf), 否则进阅读页要回源再拉一次
            chapters = shared.chapters,
        )
    }

    /** 切换窗口内全屏 (对照 Activity toggleFullScreen: applyFullScreen(!isFullScreen))。
     *  与系统级全屏互斥: 进入窗口内全屏前退出系统级全屏 */
    fun onToggleFullScreen() {
        val enabled = !_state.value.isFullScreen
        _state.update { it.copy(isFullScreen = enabled, isSystemFullScreen = false) }
        // 互斥: 进入窗口内全屏前退出系统级全屏
        if (enabled) platform?.applySystemFullScreen(false)
        platform?.applyFullscreen(enabled)
    }

    fun setFullScreen(enabled: Boolean) {
        _state.update { it.copy(isFullScreen = enabled) }
        platform?.applyFullscreen(enabled)
    }

    // 系统级全屏切换 (桌面端隐藏系统底栏/窗口装饰; 与窗口内全屏互斥)。
    // 目标值由调用方传入 —— 桌面真全屏由窗口决定, 页面自己取反会与窗口实际态分叉
    fun onToggleSystemFullScreen(enabled: Boolean) {
        val wasWindowFullScreen = _state.value.isFullScreen
        _state.update { it.copy(isSystemFullScreen = enabled, isFullScreen = false) }
        // 互斥反向补齐: 上一版只改标志位不退窗口内全屏, 会留下“页面按新全屏渲染、
        // 旧全屏的系统栏/方向没回收”的错乱
        if (enabled && wasWindowFullScreen) platform?.applyFullscreen(false)
        platform?.applySystemFullScreen(enabled)
    }

    fun setSystemFullScreen(enabled: Boolean) {
        _state.update { it.copy(isSystemFullScreen = enabled) }
        platform?.applySystemFullScreen(enabled)
    }

    /** 登录 (对照原版 VideoPlayActivity menu_login: 预置 IntentData.book + nowChapter 后
     *  showLoginDialog)。统一走 [showSourceLogin], 带当前书与当前章供登录 JS 上下文绑定。 */
    fun onShowLogin() {
        val source = shared.curBookSource ?: return
        val book = shared.curBook
        val chapter = book?.let { shared.chapters.getOrNull(it.durChapterIndex) }
        showSourceLogin(source.getKey(), source, book, chapter)
    }

    /** 复制播放地址 (对照 Activity copyPlayUrl: sendToClip)。
     *  走平台能力 [PlatformCapabilityProviders.copyToClipboard] */
    fun onCopyPlayUrl() {
        val url = shared.videoUrl.value?.url ?: return
        PlatformCapabilityProviders.get().copyToClipboard(url)
    }

    /** 源变量 (对照 Activity showSourceVariable: showSourceVariableDialog)。
     *  走平台能力 [PlatformCapabilityProviders.showBookSourceVariableDialog] */
    fun onShowSourceVariable() {
        val source = shared.curBookSource ?: return
        PlatformCapabilityProviders.get().showBookSourceVariableDialog(source)
    }

    /** 书籍变量 (对照 Activity showBookVariable: showBookVariableDialog)。
     *  走平台能力 [PlatformCapabilityProviders.showBookVariableDialog] */
    fun onShowBookVariable() {
        val book = shared.curBook ?: return
        PlatformCapabilityProviders.get().showBookVariableDialog(book)
    }

    /** 添加书签 (对照 Activity addBookmark: 取 player 真实位置 + createBookmark + 弹 BookmarkDialog)。
     *  从 controller 取当前 positionMs/durationMs, 构造书签后置 pendingBookmark,
     *  由 Route 订阅 state 弹 shared BookmarkDialog 供用户编辑 */
    fun onAddBookmark() {
        val book = shared.curBook ?: return
        val pos = controller?.positionMs ?: 0L
        val dur = controller?.durationMs?.takeIf { it > 0 } ?: 0L
        val bookmark = shared.createBookmark(
            positionMs = pos,
            durationMs = dur,
            bookName = book.name,
            chapterIndex = shared.curChapterIndex.value,
            chapterName = shared.curChapterTitle.value,
        ) ?: return
        _state.update { it.copy(pendingBookmark = bookmark) }
    }

    /** 清除待编辑书签 (Route 端 BookmarkDialog 关闭后调用) */
    fun clearPendingBookmark() {
        _state.update { it.copy(pendingBookmark = null) }
    }

    /** 清晰度切换 (对照 Activity switchResolution: 重建播放器 + seekTo 原位置)。
     *  位置从控制器现取: 上一版不传位置 → 切清晰度必从片头重播 */
    fun onSwitchResolution(index: Int) {
        shared.switchResolution(index, seekPositionMs = controller?.positionMs ?: 0L)
    }


    /** 当前倍速 (键盘长按前快照用): 直读控制器快照, 不在 UiState 里缓存副本 */
    fun currentSpeed(): Float = controller?.playback?.value?.speed ?: 1f

    /** 进入活跃期 (对照原版 onResume): 开始计时; 重开 [exited] 让本次活跃期结束时能再保存。 */
    fun onResume() {
        exited = false
        shared.onResume()
        // 进入可见期: 登记为当前视频播放器 (Android 退到后台暂停据此定位)
        platform?.onControllerVisible(controller)
    }

    /** 离开活跃期 (对照原版 onPause: 结束计时 + 落库 + 上传), 走 [onExit] 保证一次活跃期只保存一次。 */
    fun onPause() {
        // 先注销登记再收尾: 被压栈/退到后台后不应再作为暂停目标
        platform?.onControllerInvisible(controller)
        onExit()
    }

    /**
     * 保存真实进度 (对照 app `VideoPlayActivity.onPause` + `onDestroy`)。
     *
     * 由宿主 [io.legado.app.ui.route.VideoPlayRoute] 的活跃期回调调用, [onCleared] 兜底
     * (防回调未触发)。先取播放器真实位置保存, 再释放 controller (位置读取后才有意义)。
     *
     * [force] =无视 [exited] 幂等屏障 (仅 onCleared 用): 画中画窗口期活跃期回调已保存过
     * 一次, 而视频在小窗里继续播, 那份位置已过期 —— 兜底必须再存一次最新位置;
     * controller 在本调用之后才释放, 读到的是真实进度。
     */
    fun onExit(force: Boolean = false) {
        if (exited && !force) return
        exited = true
        val c = controller
        val pos = c?.positionMs ?: 0L
        val dur = c?.durationMs?.takeIf { it > 0 } ?: 0L
        // 保存屏障: 媒体已卸载 (切章时 stop() 卸源 / release 后引擎把位置归零) 时读到的 0
        // 不是真实进度, 拿它写库会把用户看到一半的位置抹成 0。此时不覆盖已存进度。
        if (c != null && pos <= 0L && c.playback.value.idle) return
        // 保存进度: Preference 视频位置 + books 表 durChapterPos + WebDav 上传
        shared.onExit(pos, dur)
    }

    override fun onPreRemoved() {
        // 导航 pop 动画开始前先保存视频进度: onExit 幂等 (exited 标志保证 onCleared 跳过),
        // 此处提前取 controller 真实位置保存 (对照原版返回键按下即 onPause 保存),
        // 书架返回立即可见最新进度
        onExit()
    }

    override fun onCleared() {
        // 对照原版 VideoPlayActivity.onDestroy: 立即结束阅读计时 (不等 end 的延迟结算)
        ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.VIDEO)
        // 先保存进度 (controller 释放前取真实位置): 画中画窗口期播放的进度只在这次兜底落库
        runCatching { onExit(force = true) }
        // 再释放播放器 (对照 app onDestroy: player.release)
        controller?.release()
        platform?.applyFullscreen(false)
        platform?.applySystemFullScreen(false)
        scope.cancel()
    }
}

/** 视频播放页 UI 状态 (章节 + 加载/错误 + 播放控制回显 + 屏幕状态)。 */
data class VideoPlayUiState(
    val bookName: String = "",
    val curChapterIndex: Int = 0,
    val chapterSize: Int = 0,
    /** 章节装载状态 (空闲/加载中/失败, 单一状态源: shared VM 的 loadState 直传) */
    val loadState: ChapterLoadState = ChapterLoadState.Idle,
    val controlsVisible: Boolean = false,
    /** 锁定态 (手势层与控制层隐藏)。存于页面状态而非渲染层 remember:
     *  remember 会随布局分支切换被子树重建而静默丢失，键盘快捷键也读不到它 */
    val isLocked: Boolean = false,
    /** 是否在书架中 (对照 Activity inShelf) */
    val inShelf: Boolean = false,
    /** 是否全屏 (对照 Activity isFullScreen) */
    val isFullScreen: Boolean = false,
    /** 是否系统级全屏 (仅作无平台真实态钩子端的页面意图; 桌面由
     *  [VideoPlayPlatformProvider.rememberSystemFullScreen] 取窗口真值覆盖) */
    val isSystemFullScreen: Boolean = false,
    /** 是否多分辨率源 (控制分辨率钮显隐) */
    val hasMultiResolution: Boolean = false,
    /** 分辨率/清晰度档列表 (TVBox 时 = 当前线路的清晰度档) */
    val resolutions: List<VideoResolution> = emptyList(),
    /** 当前分辨率索引 */
    val currentResolutionIndex: Int = 0,
    /** 章节列表 (对照 Activity chapters, 供选集网格使用) */
    val chapters: List<BookChapter> = emptyList(),
    /** 章节显示标题 (与 [chapters] 同序, 已过标题净化规则) */
    val displayTitles: List<String> = emptyList(),
    /** 待编辑书签 (onAddBookmark 构造后由 Route 弹 BookmarkDialog) */
    val pendingBookmark: Bookmark? = null,
    /**
     * 外部直投播放态 (地址由其他应用/文件关联交给我们的)。
     *
     * 页面据此隐藏一切依赖“书”的能力: 上架星、选集网格、上/下一章、书签、
     * 刷新、登录、源/书变量、编辑书源、书评、点标题进详情。
     */
    val isDirect: Boolean = false,
)

/**
 * 视频播放页事件, 由宿主 (app Activity / desktop Window / Route) 推入。
 *
 * 只保留真实有生产者的三个: 播放态不再走事件回灌 (改由
 * [VideoPlayerController.playback] 单一快照流现取, 见 [PlaybackSnapshot])。
 */
sealed interface VideoPlayUiEvent {
    /** 书籍数据更新 (对齐 VideoPlayActivity.titleText/durChapterIndex 初始化)。
     *  chapterIndex/chapterPos 用于书签/目录回传定位 (对照 AudioPlayUiEvent.Init) */
    data class ShowBook(
        val book: BookRef,
        val chapterIndex: Int? = null,
        val chapterPos: Int? = null,
    ) : VideoPlayUiEvent

    /** 显示错误 */
    data class ShowError(val message: String) : VideoPlayUiEvent

    /**
     * 外部直投起播 (对照 [io.legado.app.ui.root.VideoPlayTarget.Direct]):
     * 不携书、不查书源、不拉章节, 页面按最小播放器渲染。
     */
    data class PlayDirect(val target: VideoPlayTarget.Direct) : VideoPlayUiEvent

    /** 书架状态更新 (对齐 Activity inShelf) */
    data class UpdateInShelf(val inShelf: Boolean) : VideoPlayUiEvent
}
