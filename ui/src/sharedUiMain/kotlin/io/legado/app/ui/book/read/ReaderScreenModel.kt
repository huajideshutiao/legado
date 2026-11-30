package io.legado.app.ui.book.read

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Bookmark
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.BookImageStorageProviders
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.changeSourceTo
import io.legado.app.help.book.isLocal
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.image.ReaderImageCache
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.help.toast.Toasters
import io.legado.app.help.tts.OneShotTts
import io.legado.app.model.ActiveReadBookRegistry
import io.legado.app.model.ReadBookPlatforms
import io.legado.app.model.ReadBookShared
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.model.analyzeRule.AnalyzeRuleFactories
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.chapter.ChapterPositionAt
import io.legado.app.model.chapter.SelectionCommitResult
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.read.ReaderPlatformProviders.getOrNull
import io.legado.app.ui.book.read.ReaderPlatformProviders.register
import io.legado.app.ui.book.read.page.PageSelPos
import io.legado.app.ui.book.read.page.PageSelectionState
import io.legado.app.ui.book.read.page.SelectionGeometry
import io.legado.app.ui.book.read.page.detectClickArea
import io.legado.app.ui.book.read.page.overlay.SearchHighlightOverlay
import io.legado.app.ui.book.searchContent.SearchResult
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppNavigatorProviders
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.formatTimeOfDay
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isTrue
import io.legado.app.utils.mapParallelSafe
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.systemNanoTime
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onEmpty
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * 阅读页自动翻页活动状态（由各平台自动翻页控制器/Provider 置位，统一聚合入阅读页窗口常亮策略）。
 * 桌面端等无后台计时的平台以此为单一真相源驱动窗口常亮，杜绝自动翻页与窗口策略多头双写覆盖（拍板 4a）。
 */
var readerAutoPageActive: Boolean by mutableStateOf(false)

/**
 * 阅读页菜单布局可见状态（阅读菜单 || 搜索底部菜单 || 底部弹层；对照原版 menuLayoutIsVisible），
 * 由阅读页系统栏外观效果写入，根层窗口策略统一消费（readerSystemBarsPolicy 的 menuVisible 入参），
 * 菜单显示时状态栏/导航栏一律显示（对照原版 upSystemUiVisibility）。
 */
var readerMenuLayoutVisible: Boolean by mutableStateOf(false)

/**
 * 阅读页平台能力注入接口。
 *
 * [ReadMenuState] 实现深度依赖平台宿主（app 端 [ReadMenu] 依赖 Activity/lifecycleScope/
 * ReadBookConfig/ThemeConfig 等），无法在 shared 层直接创建。各平台 actual 实现本接口
 * 并通过 [ReaderPlatformProviders.register] 注册。
 *
 * 对照 [io.legado.app.ui.root.PlatformServiceProviders] 的注册模式。
 */
interface ReaderPlatformProvider {
    /** 创建平台菜单控制器（含 [ReadMenuState] + 显隐触发） */
    fun createMenuController(
        navigator: io.legado.app.ui.root.AppNavigator,
        screenModel: ReaderScreenModel,
    ): ReadMenuController

    /** 当前电池电量 0-100；读取失败/无电池统一回落 100 (用户拍板 2026-08: 电量恒显示) */
    fun getBatteryLevel(): Int

    /** 路由进入：注册平台窗口副作用（亮屏/系统栏等） */
    fun onEnter(screenModel: ReaderScreenModel) {}

    /** 路由退出：清理 [onEnter] 注册的副作用 */
    fun onExit(screenModel: ReaderScreenModel) {}

    /**
     * 激活本端为 [controller] 建的 UI 绑定/订阅 (菜单显隐入口、自动翻页、页面变化订阅等)。
     *
     * 由组合在**成功提交后**的 Effect 调用, 与 [releaseMenuController] 成对: 构造控制器本身
     * 不再启动任何订阅 (否则为被放弃的组合也会起订阅)。默认空实现。
     */
    fun activateMenuController(screenModel: ReaderScreenModel, controller: ReadMenuController) {}

    /**
     * 宿主重绑/页面退出时成对释放本端为 [controller] 建的 UI 绑定/订阅 (菜单显隐、自动翻页、
     * 页面变化订阅等宿主对象)。业务状态不在这里复位。默认空实现。
     */
    fun releaseMenuController(screenModel: ReaderScreenModel, controller: ReadMenuController) {}

    /**
     * 屏幕超时设置变更 (对照 app 端 keepLightChange → upScreenTimeOut)。
     * ReaderRoute 订阅 [ReadBookEvents.keepLightChange] 后桥接, 平台 actual 重算常亮计时。
     */
    fun onKeepLightChange(screenModel: ReaderScreenModel) {}

    /**
     * 页内文字选择完成（长按选中文字后抬起）：携带选中文本与选区几何快照（全窗坐标，
     * 文字投影并集 + 两个手柄矩形同次定格，见 [SelectionGeometry]；几何失效时
     * ReadViewComposable 不触发本回调），平台弹浮动文本操作菜单并跟随选区
     * （对照旧 ReadView.CallBack.showTextActionMenu → TextActionMenu 浮动菜单；
     * 四端统一走共享自绘弹层 [io.legado.app.ui.reader.ReaderTextActionMenu]）。
     * 默认空实现。
     */
    fun onTextSelected(
        screenModel: ReaderScreenModel,
        text: String,
        geometry: SelectionGeometry
    ) {
    }

    /**
     * 页内选区已消失（点按取消选择/翻页/重排/菜单动作后等任意路径）：平台收起浮动文本操作菜单。
     * 对照旧 ReadBookActivity.onCancelSelect → textActionMenu.dismiss：选区与菜单强绑定，
     * 选区消失时菜单必须同步关闭。由 ReaderRoute 收集 [ReadBookEvents.selectionDismissed]
     * 后桥接调用；默认空实现（无浮动菜单的平台如 desktop 对话框形态无需处理）。
     */
    fun onTextSelectionDismissed(screenModel: ReaderScreenModel) {}

    /**
     * 同步立即关闭浮动文本操作菜单（对照原版 ReadView ACTION_DOWN → textActionMenu.dismiss()
     * 的同步语义）：点按取消选择等手势分支在选区清除的同一帧同步直调，避免事件链异步延迟
     * （snapshotFlow 下降沿 → SharedFlow → LaunchedEffect 收集，约 2~5 帧）造成
     * FloatingActionMode enter 动画未播完就被 finish() 快进、菜单"完整闪一下再消失"的视觉问题。
     *
     * 与 [onTextSelectionDismissed]（异步事件链，覆盖翻页/重排等非手势路径的兜底）互补：
     * 手势路径同步关闭后事件链仍会再触发一次，平台 dismiss 实现必须幂等（菜单未显示时
     * 无操作），重复调用安全。默认空实现（无浮动菜单的平台如 desktop 对话框形态无需处理）。
     */
    fun dismissTextActionMenu(screenModel: ReaderScreenModel) {}

    /**
     * 图片长按（命中图片列，携带长按点坐标）：平台弹图片操作菜单（对照旧
     * ContentTextView.longPress 的 ImageColumn 分支 → ReadBookActivity.onImageLongPress：
     * 查看/刷新/保存/选择目录）
     */
    fun onImageLongPress(screenModel: ReaderScreenModel, src: String, x: Float, y: Float) {}

    /**
     * 平台宿主 onPause（对照 app 端 ReadBookActivity.onPause）：默认空实现，
     * 平台 actual 在 Activity Lifecycle 中调用 [ReaderScreenModel.onPause]。
     */
    fun onPause(screenModel: ReaderScreenModel) {}

    /**
     * 平台宿主 onResume（对照 app 端 ReadBookActivity.onResume）：默认空实现，
     * 平台 actual 在 Activity Lifecycle 中调用 [ReaderScreenModel.onResume]。
     */
    fun onResume(screenModel: ReaderScreenModel) {}

    /**
     * 自动翻页面板的平台动作桥 (对照原版 AutoReadDialog 的 CallBack + 平台侧副作用)。
     * 默认 no-op: 未实现的端面板仍可调速度, 但停止/设置/语速动作降级为空。
     */
    fun autoPageStop(screenModel: ReaderScreenModel) {}

    /**
     * 页面离开可见期但仍在栈内时挂起自动翻页 (退到后台 / 被别的页面盖住)。
     *
     * 默认按原语义停止 (未实现挂起的端行为不变); 桌面端覆写为挂起: 开关保持, 只停推进,
     * 回到可见期由 [autoPageResume] 接着推进。真正离开阅读页仍走 [autoPageStop]。
     */
    fun autoPagePause(screenModel: ReaderScreenModel) {
        autoPageStop(screenModel)
    }

    /** 页面重新可见时恢复自动翻页 (仅与 [autoPagePause] 成对; 未实现挂起的端 no-op)。 */
    fun autoPageResume(screenModel: ReaderScreenModel) {}

    /** 自动翻页滑条抬手后同步 TTS 语速 (对照原版 AutoReadDialog upTtsSpeechRate) */
    fun upTtsSpeechRate(screenModel: ReaderScreenModel) {}

    /**
     * 朗读控制桥：驱动长按朗读弹出的共享面板
     * [io.legado.app.ui.book.read.config.ReadAloudDialog]。
     *
     * 四端 (app/desktop/iOS/鸿蒙) 都已实现本方法, 各自把面板动作落到本端朗读宿主
     * (AndroidReadAloudControls / DesktopReadAloudControls / IosReadAloudControls /
     * OhosReadAloudControls); 返回 null 只出现在未覆写本方法 (接口默认实现) 的平台上,
     * 此时路由不弹面板、直接销事件。
     */
    fun readAloudControls(
        navigator: io.legado.app.ui.root.AppNavigator,
        screenModel: ReaderScreenModel,
    ): ReadAloudControls? = null
}

/**
 * 朗读控制动作集：对照 app 端 `ReadAloud` 门面 + `BaseReadAloudService` 静态态，
 * 平台无关地暴露给共享 [io.legado.app.ui.book.read.config.ReadAloudDialog]。
 *
 * 语速口径与原版 `AppConfig.ttsSpeechRate` 一致：Int 0..45，展示倍率 = (value + 5) / 10f。
 */
interface ReadAloudControls {
    /** 是否正在朗读（对照 `!BaseReadAloudService.pause`） */
    val isPlaying: Boolean

    /** 当前定时剩余分钟（对照 `BaseReadAloudService.timeMinute`，无定时时回落 `AppConfig.ttsTimer`） */
    val timerMinute: Int

    /** 当前语速 0..45（对照 `AppConfig.ttsSpeechRate`） */
    val speechRate: Int

    /** 是否跟随系统语速（对照 `AppConfig.ttsFlowSys`） */
    val followSys: Boolean

    /** 播放/暂停切换（对照 `ReadBookActivity.onClickReadAloud`） */
    fun playPause()

    fun stop()

    /** 上一章 / 下一章（对照原版 `ReadBook.moveToPrevChapter/moveToNextChapter`） */
    fun prevChapter()
    fun nextChapter()

    /** 上一句 / 下一句（对照 `ReadAloud.prevParagraph/nextParagraph`） */
    fun prevParagraph()
    fun nextParagraph()

    /** 设定定时关闭分钟数（对照 `ReadAloud.setTimer`） */
    fun setTimer(minute: Int)

    /** 设定语速并实时生效（对照 `AppConfig.ttsSpeechRate = v` + `ReadAloud.upTtsSpeechRate`） */
    fun setSpeechRate(rate: Int)

    /** 切换跟随系统语速 */
    fun setFollowSys(follow: Boolean)

    /** 打开目录 / 朗读设置 / 转到后台（对照原版 CallBack.openChapterList/设置按钮/finish） */
    fun openChapterList()
    fun openSettings()
    fun toBackstage()
}

/**
 * 阅读菜单控制器：封装 [ReadMenuState] + 显隐触发。
 *
 * app 端 [ReadMenu.runMenuIn]/[ReadMenu.runMenuOut] 含平台专属副作用
 * （sourceActionText 赋值、onMenuShow/onMenuHide 回调、系统栏刷新等），
 * 不适合直接下沉到 shared，故由平台实现本接口桥接。
 *
 * app 端实现示例：
 * ```kotlin
 * class AppReadMenuController(readMenu: ReadMenu) : ReadMenuController {
 *     override val state: ReadMenuState get() = readMenu
 *     override fun showMenu() = readMenu.runMenuIn()
 *     override fun hideMenu() = readMenu.runMenuOut()
 * }
 * ```
 */
interface ReadMenuController {
    val state: ReadMenuState
    fun showMenu()
    fun hideMenu()
}

/**
 * 阅读页平台能力注册中心。
 *
 * 平台入口在系统启动时调用 [register]；shared 路由层通过 [getOrNull] 取用，
 * 未注册属于启动接线错误，由路由显式失败，避免展示无反馈空页。
 */
object ReaderPlatformProviders {
    @Volatile
    private var impl: ReaderPlatformProvider? = null

    fun register(provider: ReaderPlatformProvider) {
        impl = provider
    }

    fun getOrNull(): ReaderPlatformProvider? = impl
}

/**
 * 阅读页 shared ScreenModel：封装 [ReadBookViewModelShared] 的创建与生命周期，
 * 持有 [ReadMenuController] 桥接平台菜单。
 *
 * 对照 app 端 [ReadBookActivity]：
 * - [viewModel] 创建：app 端由 ReadBookViewModel 持有，shared 端在本类构造
 * - [menuController]：app 端 readMenu 字段，shared 端通过 [ReaderPlatformProvider] 注入
 * - [batteryLevel]：app 端 TimeBatteryReceiver 广播，shared 端由 provider 提供 + [refreshBattery] 刷新
 *
 * 生命周期：[ScreenModelStore.retain] 移除本条目时调 [onCleared]，
 * 触发 [ReadBookViewModelShared.onCleared] 落库 + 上传进度（对照 app onPause）。
 *
 * 电量来源与全文搜索入口不在这里构造: 它们随宿主绑定 ([acceptBinding]) 注入, 解绑即不再引用,
 * 模型内没有与绑定并列的第二份副本。
 *
 * @param layoutConfig 排版配置，默认 [ReadBookViewModelShared.LayoutConfig.DEFAULT]
 */
class ReaderScreenModel(
    layoutConfig: ReadBookViewModelShared.LayoutConfig = ReadBookViewModelShared.LayoutConfig.DEFAULT,
) : ScreenModel {

    // 自管 scope（与 TocScreenModel 一致，异常兜底见 screenModelScope）
    private val scope = screenModelScope("阅读")

    private val readBook = ReadBookShared()

    /** 一次宿主绑定: 平台入口 + 菜单控制器工厂 + 电量来源 + 全文搜索入口。 */
    private class HostBinding(
        val provider: ReaderPlatformProvider,
        val navigator: AppNavigator,
        val battery: () -> Int,
        val openSearch: (ReaderScreenModel, Book, String?) -> Unit,
    )

    /** 已接纳的绑定 (只在组合提交后的 Effect 里设置/释放; null = 当前没有已接纳的宿主)。 */
    private var binding: HostBinding? = null

    /**
     * 已接纳绑定对应的菜单控制器 (UI 记着它并直接渲染)。
     *
     * 模型**不**按需构造控制器: 构造会启动平台菜单状态 (Android 的页面变化订阅、provider 的
     * activeMenuState), 在组合期按需构造就会为被放弃的组合起订阅。这里只引用 UI 已交给本模型的
     * 那一个; 后台入口读不到就跳过, 不隐式构造。
     */
    var acceptedController by mutableStateOf<ReadMenuController?>(null)
        private set

    /** 当前菜单状态 (未接纳绑定时 null; 调用方自行决定跳过)。 */
    val menuStateOrNull: ReadMenuState? get() = acceptedController?.state

    /**
     * 接纳一次宿主绑定 (由组合在**成功提交后**的 Effect 调用): 记下 provider/navigator/控制器
     * 与电量、搜索入口闭包。此后模型只通过它取用, 不再持有旧宿主的闭包。
     */
    fun acceptBinding(
        provider: ReaderPlatformProvider,
        navigator: AppNavigator,
        controller: ReadMenuController,
        getBatteryLevel: () -> Int,
        onOpenSearch: (ReaderScreenModel, Book, String?) -> Unit,
    ) {
        binding = HostBinding(provider, navigator, getBatteryLevel, onOpenSearch)
        acceptedController = controller
        // 绑定刚建立 (已在组合提交后的主线程): 按本宿主真实读数刷一次电量
        _batteryLevel.value = getBatteryLevel()
    }

    /**
     * 放掉这次绑定 (由同一 Effect 的 onDispose 调用, 只释放**这条**绑定):
     * provider/navigator/电量/搜索闭包都不再被本模型引用; 阅读业务状态 (ReadBookShared/进度/在途请求)
     * 一概不动。
     */
    fun releaseBinding(
        provider: ReaderPlatformProvider,
        navigator: AppNavigator,
        controller: ReadMenuController,
    ) {
        val current = binding ?: return
        // 身份 = provider + navigator + **实际 controller**: 换绑后同 provider 的新控制器
        // 不会被旧组合的 onDispose 误放; 旧代次的释放也不会串到新绑定上
        if (current.provider !== provider || current.navigator !== navigator) return
        if (acceptedController !== controller) return
        binding = null
        acceptedController = null
        // 不伪造状态: 电量保留最后一次真实读数, 搜索出口置空 (调用方按"无宿主"跳过,
        // 而不是调一个假 no-op 装作已处理)
        // 不写假回调: 电量保留最后一次真实读数 (无绑定时不再读), 搜索入口因 binding 为空自然跳过
    }

    /** 启动一次装载就挂最新请求的处理链: 后到请求取消并等前一次真正结束。 */
    private fun observeContentRequests() {
        scope.launch {
            contentRequests.collectLatest { request ->
                // 空初值 = 尚无请求; 有请求才进入装载链
                if (request == null) return@collectLatest
                runContentRequest(request)
            }
        }
    }

    val viewModel: ReadBookViewModelShared = ReadBookViewModelShared(
        readBook = readBook,
        scope = scope,
        layoutConfig = layoutConfig,
    )

    init {
        ActiveReadBookRegistry.attach(readBook)
        // 桥接 ReadBookShared 回调到 ReadBookEvents (对照 app 端 ReadBook.CallBack → Activity 方法)
        readBook.callback = object : ReadBookShared.ReadBookCallback {
            // 阅读消息/内容状态变化后的视图刷新（对照原版 ReadBook.CallBack.upContent →
            // ReadBookActivity.upContent → readView.upContent：重新推导三页流，
            // 呈现"更新目录中…"/"加载数据中…"等消息/占位页）
            override fun upContent(success: (() -> Unit)?) {
                viewModel.onUpContent()
                success?.invoke()
            }

            override fun onBookChanged(book: Book) = ReadBookEvents.postMenuRefresh()

            override fun onChapterChanged(index: Int) {
                ReadBookEvents.postSeekBarChange()
                ReadBookEvents.postMenuRefresh()
            }

            override fun onPageChanged() = ReadBookEvents.postSeekBarChange()

            override fun onChapterListChanged(chapterList: List<BookChapter>) {
                ReadBookEvents.postMenuRefresh()
                // 目录提交在 owner 门禁内完成, 回调不能在门禁锁内直接 openChapter;
                // 消费放到 Main, 与用户选章同串行域; 只认回调携带的当前已发布列表。
                scope.launch(mainDispatcher) {
                    if (chapterList !== readBook.chapterList.value) return@launch
                    applyPendingLocate()
                }
            }

            override fun onBookContentChanged() {
                ReadBookEvents.postSeekBarChange()
                ReadBookEvents.postMenuRefresh()
            }
        }
        // region ReadBookEvents 订阅 (对照 app 端 ReadBookActivity.observeLiveBus 的 EventBus 观察者)
        // 朗读状态: STOP/PAUSE 时清当前页朗读 span (对照 app 端 ALOUD_STATE 观察者)
        scope.launch {
            ReadBookEvents.aloudState.collect { state ->
                if (state == Status.STOP || state == Status.PAUSE) {
                    viewModel.clearAloudSpanForCurrentPage()
                }
            }
        }
        // 媒体按钮: 按菜单可见性分流, 可见时弹朗读面板否则直切 (对照 app 端 MEDIA_BUTTON 观察者)
        scope.launch {
            ReadBookEvents.mediaButton.collect { _ ->
                // 菜单状态/控制器只在主线程读: 本收集器跑在自管 scope (Default), 直接读会触发
                // 控制器构造 (Android 菜单状态构造即起订阅并改 provider 活状态) 与 UI 状态跨线程写
                withContext(mainDispatcher) {
                    // 先切主线程再读菜单状态 (不在后台线程隐式构造/读写)
                    val menu = menuStateOrNull
                    if (menu != null && menu.isVisible) {
                        postDialogEvent(ReaderDialogEvent.ReadAloud)
                    } else {
                        // 无 UI 绑定 (组合间隙/已释放) 也照常切换朗读: 业务不因读不到菜单被吞
                        if (menu?.autoPage == true) menu.clickAutoPage()
                        viewModel.toggleReadAloud()
                    }
                }
            }
        }
        // 朗读进度推进 (对照 app 端 TTS_PROGRESS sticky 观察者, replay=1 会在订阅时重放最后进度)
        scope.launch {
            ReadBookEvents.ttsProgress.collect { chapterStart ->
                viewModel.onTtsProgress(chapterStart)
            }
        }
        // 时间/电池刷新 (对照 app 端 TIME_CHANGED/BATTERY_CHANGED 观察者 → PageView.upTime/upBattery):
        // 平台广播经 ReadBookEvents 推送, 订阅者更新 StateFlow 驱动 tip 槽位重组
        scope.launch {
            ReadBookEvents.timeChanged.collect {
                _clockText.value = formatTimeOfDay(systemCurrentTimeMillis())
            }
        }
        // 无 ACTION_TIME_TICK 的平台 (桌面/iOS/鸿蒙) 整分兜底刷新:
        // 对齐原版 TimeBatteryReceiver 的 ACTION_TIME_TICK 整分语义 —— 首次 delay 等到下个整分,
        // 之后每整分刷新; 若从 model 创建时刻起算, 刷新点漂移会导致页眉周期性滞后最多 59 秒
        scope.launch {
            delay(60_000L - systemCurrentTimeMillis() % 60_000L)
            while (isActive) {
                _clockText.value = formatTimeOfDay(systemCurrentTimeMillis())
                // 桌面端无 BATTERY_CHANGED 广播, 电池随同一整分轮询读取 (对照原版 BATTERY_CHANGED 事件语义);
                // 没有已接纳宿主时不轮询 (不在无绑定时报电量)
                withContext(mainDispatcher) {
                    binding?.let { bound -> _batteryLevel.value = bound.battery() }
                }
                delay(60_000L)
            }
        }
        scope.launch {
            ReadBookEvents.batteryChanged.collect { level ->
                _batteryLevel.value = level
            }
        }
        // endregion

        // 九宫格点击区域配置校验 (对照原版 ReadBookViewModel.init → AppConfig.detectClickArea):
        // 全部 9 格均非“菜单”时强制恢复中间格为菜单 + toast, 避免无菜单入口死区
        detectClickArea()
    }


    /**
     * 页内文字选择状态（搜索跳转的程序化选区与手势选择共用）。
     * 由 ReaderRoute 经 [ReaderUiState.selection] 注入 ReadViewComposable（hoisting），
     * 保证搜索跳转与手势选择操作同一实例。
     */
    val selection = PageSelectionState()

    /**
     * 全文搜索态：是否正在展示搜索结果（对照原版 ReadBookActivity.isShowingSearchResult）。
     * 普通字段非 Compose 状态：只被返回键/点屏/搜索回传等事件读取，不驱动 UI。
     */
    var isShowingSearchResult = false

    /** 搜索菜单状态（对照原版 SearchMenu View），由 [SearchMenuOverlay] 组合消费 */
    val searchMenuState: SearchMenuStateImpl by lazy { SearchMenuStateImpl(this) }

    val currentBook: Book? get() = viewModel.book.value
    val currentChapter get() = viewModel.chapterList.value.getOrNull(viewModel.durChapterIndex.value)

    /**
     * 加载当前章节完整正文 (对照原版 ContentEditViewModel.initContent):
     * 从章节缓存读取全文 (非当前页), 经 ContentProcessor 完整处理 (includeTitle=false,
     * 正文不含章节标题, 标题由标题栏展示)。内容编辑对话框与桌面端文字选择对话框共用,
     * 替代误用当前页文本 (curTextPage) 作为整章正文的问题。
     *
     * @param reset true 时先删缓存并重新拉取 (在线书走 WebBook.getContentAwait), 再读取处理
     *   (对照原版 menu_reset 语义: delContent + 重拉 + 读新缓存)。
     */
    suspend fun loadChapterFullText(reset: Boolean = false): String? {
        val book = viewModel.book.value ?: return null
        val chapter = currentChapter ?: return null
        // 缓存删除/读取 + ContentProcessor 处理均含同步文件 IO, 必须切 IO 线程
        // (对照原版 ContentEditViewModel.initContent 在 Coroutine.async(IO) 中执行)
        return withContext(IoDispatcher) {
            if (reset) {
                BookStorageProviders.get().delContent(book, chapter)
                if (!book.isLocal) {
                    val source = viewModel.bookSource.value
                    if (source != null) {
                        WebBook.getContentAwait(source, book, chapter)
                    }
                }
            }
            val raw = BookHelpShared.getContent(book, chapter) ?: return@withContext null
            ContentProcessorProviders.get()
                .getContent(book, chapter, raw, includeTitle = false, useReplace = true)
                .toString()
        }
    }

    /** 书源登录入口是否可见 (对照原版 ReadMenu: menu_login.isVisible = hasLogin) */
    fun sourceLoginVisible(): Boolean = viewModel.bookSource.value?.hasLogin() == true

    /** 购买按钮是否可见 (对照原版 ReadMenu: menu_chapter_pay.isVisible = hasLogin && isVip && !isPay) */
    fun sourcePayVisible(): Boolean =
        viewModel.bookSource.value?.hasLogin() == true &&
            currentChapter?.isVip == true &&
            currentChapter?.isPay != true

    /** 书源变量对话框 (对照原版 ReadMenu.showSourceVariableDialog, 走平台能力) */
    fun showSourceVariableDialog() {
        val source = viewModel.bookSource.value ?: return
        PlatformCapabilityProviders.get().showBookSourceVariableDialog(source)
    }

    /** 书籍变量对话框 (对照原版 ReadMenu.showBookVariableDialog, 走平台能力) */
    fun showBookVariableDialog() {
        val book = viewModel.book.value ?: return
        PlatformCapabilityProviders.get().showBookVariableDialog(book)
    }

    /**
     * 书源下拉展开时的菜单可见性刷新 (对照原版 ReadMenu sourceMenu.show 前逐项赋 isVisible)。
     * 段评入口仅在书源配置了 reviewUrl 时显示。
     */
    fun updateSourceMenu() {
        val menu = menuStateOrNull ?: return
        menu.topMenu.reviewVisible =
            viewModel.bookSource.value?.reviewRule?.reviewUrl.isNullOrBlank() == false
    }

    /**
     * 购买当前章 (对照原版 ReadBookActivity.payAction):
     * 执行书源 contentRule.payAction JS → 返回 URL 时交 [onOpenUrl] 打开支付页 (各端打开 WebView/浏览器);
     * 返回 true 时清本章内容缓存 + 刷新目录 (章节 isPay 随之更新)。
     * 确认弹窗由调用方 (ReaderRoute ChapterPay 对话框) 负责。
     */
    fun payChapter(onOpenUrl: (String) -> Unit) {
        val book = viewModel.book.value ?: return
        if (book.isLocal) return
        val chapter = currentChapter ?: return
        val source = viewModel.bookSource.value ?: return
        scope.launch {
            runCatching {
                val payAction = source.contentRule.payAction
                if (payAction.isNullOrBlank()) error("no pay action")
                // 工厂经各端注册的 AnalyzeRule 子类, 保平台 JS 扩展面 (对照原版 new AnalyzeRule(book, source))
                val analyzeRule = AnalyzeRuleFactories.create(source = source)
                analyzeRule.setBaseUrl(chapter.url)
                analyzeRule.chapter = chapter
                analyzeRule.evalJS(payAction).toString()
            }.onSuccess { result ->
                when {
                    result.isAbsUrl() -> onOpenUrl(result)
                    result.isTrue() -> {
                        // 购买成功后刷新目录 (对照原版: curTextChapter=null + delContent + loadChapterList)
                        BookStorageProviders.get().delContent(book, chapter)
                        viewModel.loadChapterList(book)
                    }
                }
            }.onFailure {
                AppLog.put("执行购买操作出错\n${it.stackTraceStr}", it, true)
            }
        }
    }

    // 电量: 只由已接纳绑定读取; 构造期没有宿主, 故初值是"未读到"(-1), 不伪造满电
    private val _batteryLevel = MutableStateFlow(-1)
    val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

    private val _clockText = MutableStateFlow(formatTimeOfDay(systemCurrentTimeMillis()))
    val clockText: StateFlow<String> = _clockText.asStateFlow()

    // 搜索内容页的结果缓存, 返回阅读器后再次进入时免重搜
    // (对照 app 端 ReadBookActivity.viewModel.searchResultList/searchContentQuery/searchResultIndex)
    var searchResultList: List<SearchResult>? = null
    var searchContentQuery: String = ""
    var searchResultIndex: Int = 0

    // region 全文搜索态（对照原版 ReadBookActivity 的搜索段逻辑）

    /**
     * 搜索页选中结果回传后进入搜索态（对照原版 searchContentActivity 回调体
     * ReadBookActivity:170-186）：灌列表 + 置搜索态 + 存进度快照 + 跳转 + 弹搜索菜单。
     */
    fun onSearchContentResult(searchResult: SearchResult) {
        searchMenuState.upSearchResultList(searchResultList.orEmpty())
        isShowingSearchResult = true
        searchMenuState.updateSearchResultIndex(searchResultIndex)
        // 退出全文搜索恢复此时进度（原版注释原文）
        saveCurrentBookProgress()
        skipToSearch(searchResult)
        showActionMenu()
    }

    /** 跨章跳转的等排版任务, 搜索菜单上一个/下一个连点时只保留最后一次 */
    private var searchJumpJob: Job? = null

    /**
     * 全文搜索跳转（对照原版 ReadBookActivity.skipToSearch）：跨章时装载目标章并等排版完成再定位。
     *
     * 必须走 [ReadBookViewModelShared.loadChapter]：[ReadBookShared.openChapter] 那条链清掉三章
     * 滑窗后只取正文不排版，curTextChapter 永不回填，阅读页卡"加载中"且 [jumpToPosition] 首行直接返回。
     */
    fun skipToSearch(searchResult: SearchResult) {
        viewModel.markUserChapterSelection()
        if (searchResult.chapterIndex != readBook.durChapterIndexValue) {
            searchJumpJob?.cancel()
            searchJumpJob = scope.launch {
                viewModel.loadChapter(searchResult.chapterIndex, null, false)
                // 对照原版 skipToSearch: 跳章时 durChapterPos 归零 (原版 openChapter 默认 0)
                // 排版产物回填滑窗后才有 pages 可定位 (装载失败的占位章同样带本章号, 不会干等)
                viewModel.curTextChapter.first { it?.chapterIndex == searchResult.chapterIndex }
                withContext(mainDispatcher) { jumpToPosition(searchResult) }
            }
        } else {
            jumpToPosition(searchResult)
        }
    }

    /**
     * 跳转到命中位置并高亮（对照原版 ReadBookActivity.jumpToPosition:1140-1161）。
     * 定位选区仍供手柄/菜单使用；搜索视觉由独立章内区间在绘制期投影，
     * 不再把命中状态写入排版列。
     */
    private fun jumpToPosition(searchResult: SearchResult) {
        val curTextChapter = viewModel.curTextChapter.value ?: return
        // 装载失败的章节是占位消息章 (正文里没有命中词, 视口未注入时还可能整页无行),
        // searchResultPositions 会算出 -1 起的行列索引, 不能拿它去定位选区
        if (curTextChapter.pages.firstOrNull()?.isMsgPage != false) return
        searchMenuState.updateSearchInfo()
        val query = searchContentQuery
        val pos = searchResultPositions(
            pages = curTextChapter.pages,
            // 对照原版 TextChapter.getContent(): pages 拼接
            content = curTextChapter.pages.joinToString("") { it.text },
            query = query,
            searchResult = searchResult,
        )
        // searchResultPositions 的 charIndex 是行内 UTF-16 偏移，不是排版列号。
        // 先得到章内半开区间；程序化选区随后按 TextColumn.charData.length 逐列反算，
        // 与 PageOverlayProjector 的搜索高亮共用同一字符账本。
        val chapterStart = curTextChapter.pages
            .getOrNull(pos.pageIndex)
            ?.lines
            ?.getOrNull(pos.lineIndex)
            ?.chapterPosition
            ?.plus(pos.charIndex)
            ?: return
        val chapterEndExclusive = chapterStart + query.length
        selection.updateSearchHighlight(
            SearchHighlightOverlay(
                chapterIndex = searchResult.chapterIndex,
                start = chapterStart,
                endExclusive = chapterEndExclusive,
            )
        )
        readBook.skipToPage(pos.pageIndex) {
            viewModel.curTextPage.value ?: return@skipToPage
            selection.selectChapterRange(
                pages = curTextChapter.pages,
                firstPageIndex = pos.pageIndex,
                startChapterOffset = chapterStart,
                endChapterOffsetExclusive = chapterEndExclusive,
            )
        }
    }

    /**
     * 退出搜索态（对照原版 ReadBookActivity.exitSearchMenu:869-879）：
     * 置 false + 隐藏搜索菜单 + 清搜索结果高亮 + 取消选区。
     */
    fun exitSearchMenu() {
        if (!isShowingSearchResult) return
        isShowingSearchResult = false
        // 原版 searchMenu.invalidate() + invisible()（Compose 无重绘概念，只隐藏根）
        searchMenuState.hideRoot()
        // 原版 ReadBook.clearSearchResult() + readView.cancelSelect(true)
        selection.updateSearchHighlight(null)
        selection.cancel()
    }

    /**
     * 打开全文搜索页（对照原版 ReadBookActivity.openSearchActivity:823-833）：
     * 搜索词取选中结果的 query，回退当前搜索词；结果列表仅在首条 query 与当前
     * 搜索词一致时携带（原版防列表与搜索词不匹配的条件）。
     */
    fun openSearchActivity(searchWord: String?) {
        val book = currentBook ?: return
        // 搜索入口归已接纳宿主: 无绑定 (组合间隙/已释放) 时不调假 no-op, 如实跳过
        binding?.openSearch?.invoke(this, book, searchWord)
    }

    // endregion

    /**
     * 初始化书籍并装载章节（对照 app 端 ReadBookViewModel.initData + applyBookmarkPosition）。
     * chapterIndex + chapterPos 来自书签跳转入口（对照 app 端 intent extra chapterIndex/chapterPos）。
     *
     * @param isSearchBook 书来自搜索/发现列表 (路由的 BookRef.Search) → 装载入口做来源对账,
     *   在架时换成库里那本 (对照 archive upBook)
     *
     * 装载 (来源对账 + 详情补全 + 目录) 统一走 [BookChapterLoader.upBook], 与音/视/漫/RSS 同一条链。
     * 装载完成后按原版 initBook 语义补两件事：
     * - 云进度同步（仅同书 + 朗读运行中跳过）
     * - 无书源时自动换源（而非静默失败）
     */
    // region 路由接纳 (ReaderRoute 唯一入口; 定位一律在目录提交后施加)
    /** 最新固定请求的内容身份 (路由冻结键; 直调重载取书址+来源)。 */
    private var acceptedContentKey: BookContentKey? = null

    /** 一次固定的内容请求 (最新一个由 [contentRequests] 的 collectLatest 独占处理)。 */
    private class ContentRequest(
        val book: Book,
        val key: BookContentKey,
        /** 显式定位章号 (null = 无显式定位, 路由定位留在 [pendingLocateIndex]) */
        val chapterIndex: Int?,
        val chapterPos: Int?,
        val isSearchBook: Boolean,
        /** 路由冻结键 (null = 非路由入口: 重装后按 [chapterIndex] 定位) */
        val routeKey: BookContentKey?,
        /** 目录选章进度提交载荷 (null = 无): 旧内容退休与旧快照落库后提交, 完成后才暂存定位 */
        val tocCommitIndex: Int?,
        val tocCommitPos: Int,
        /** 该载荷对应的目录选章请求代次 (链内核权用; 非 TOC/重试为 null 不核权) */
        val tocGeneration: Long?,
    )

    /** 最新固定的内容请求; 新请求取消并等旧处理真正结束。 */
    private val contentRequests = MutableStateFlow<ContentRequest?>(null)

    /** 本目标最新待定位 (目录未就绪时暂存, 到齐后取最新一次施加)。 */
    private var pendingLocateIndex: Int? = null
    private var pendingLocatePos = 0
    /** 一次解析后冻结的目标 URL; 后续目录变化只按它重定位, 不按 index 改投。 */
    private var pendingLocateUrl: String? = null
    /** 建 pending 时的用户选章代次; 用户在消费前接管章节则待定位作废。 */
    private var pendingLocateSelectionVersion = 0L
    /** 待定位所属目录选章请求的交接代次 (消费时在 owner 门禁内复核仍是最新)。 */
    private var pendingLocateGeneration: Long? = null
    /** 单调不复用: set/clear/换内容都递增, 旧异步请求不得清或发布新 pending。 */
    private val pendingLocateToken = atomic(0L)

    /**
     * 路由目标 + 定位接纳。
     *
     * 换内容: 冻结内容键、作废旧定位、按本次定位暂存后完整装载 (初始定位同经待定位字段, 装载对账后施加);
     * 同内容无定位: 保持当前阅读; 同内容新定位: 目录已提交则直接跳章, 否则暂存最新一次。
     * 详情目录选章由本页按实际章节提交，异章不建跳前快照。普通定位沿用原快照逻辑。
     */
    suspend fun acceptRouteContent(
        book: Book,
        key: BookContentKey,
        chapterIndex: Int?,
        chapterPos: Int?,
        isSearchBook: Boolean,
        /** 详情页目录章节点击: 进度由本页按实际运行章提交 */
        tocChapter: Boolean = false,
    ) {
        val tocGeneration = if (tocChapter) systemNanoTime() else null
        val locateIndex = chapterIndex?.takeIf { it >= 0 }
        val locatePos = chapterPos ?: 0
        val replaceTarget = acceptedContentKey != key
        if (!replaceTarget && locateIndex == null) return
        readBook.progressGate().withLockBlocking {
            acceptedContentKey = key
            readBook.tocRequestGeneration = tocGeneration
            if (tocGeneration == null && locateIndex != null) setPendingLocateLocked(locateIndex, locatePos)
            else clearPendingLocateLocked()
        }
        val catalogReady = locateIndex != null && isCatalogReadyFor(key) &&
            locateIndex in readBook.chapterList.value.indices
        if (replaceTarget || (tocGeneration != null && !catalogReady)) {
            initBook(
                book, chapterIndex = null, isSearchBook = isSearchBook, routeKey = key,
                tocCommitIndex = locateIndex?.takeIf { tocGeneration != null },
                tocCommitPos = locatePos, tocGeneration = tocGeneration,
            )
            return
        }
        if (tocGeneration != null && locateIndex != null) {
            scope.launch {
                when (val committed = commitRouteSelection(book, key, locateIndex, locatePos, tocGeneration)) {
                    SelectionCommitResult.Committed -> {
                        currentCoroutineContext().ensureActive()
                        applyPendingLocate()
                    }
                    is SelectionCommitResult.SameChapter -> {
                        // 门禁内判真实活动章已是所选: 零写保持阅读位置, 快照按同一锁内
                        // 捕获的实际章位对齐
                        book.durChapterIndex = committed.actual.index
                        book.durChapterPos = committed.actual.pos
                    }
                    SelectionCommitResult.Superseded -> {}
                    is SelectionCommitResult.Failed -> {
                        AppLog.put("提交选章进度失败\n${committed.error.message}", committed.error)
                        // 写入失败不改库, 仍按所选章施加定位; 仅仍属本次请求时登记并提示
                        var stillMine = false
                        readBook.progressGate().withLockBlocking {
                            stillMine = readBook.tocRequestGeneration == tocGeneration
                            if (stillMine) {
                                setPendingLocateLocked(locateIndex, locatePos, tocGeneration)
                            }
                        }
                        if (stillMine) {
                            readBook.upMsg("提交选章进度失败: ${committed.error.message}")
                            applyPendingLocate()
                        }
                    }
                }
            }
        } else if (catalogReady) {
            applyPendingLocate()
        }
    }

    private suspend fun commitRouteSelection(
        book: Book, key: BookContentKey, index: Int, pos: Int, generation: Long,
    ): SelectionCommitResult = readBook.commitTocSelection(
        book.bookUrl, index, pos, generation, key,
        onCommittedLocked = {
            viewModel.markUserChapterSelection(userAction = false)
            setPendingLocateLocked(index, pos, generation)
        },
    )

    /** 调用方已持进度门禁；目录选章的待定位只在写入成功时登记。 */
    private fun setPendingLocateLocked(index: Int, pos: Int, generation: Long? = null) {
        pendingLocateIndex = index
        pendingLocatePos = pos
        pendingLocateUrl = null
        pendingLocateSelectionVersion = viewModel.chapterSelectionVersion
        pendingLocateGeneration = generation
        pendingLocateToken.incrementAndGet()
    }

    /** 目录已在本目标上提交 (数据归属按冻结内容键 + 当前已装载书址, 不看加载态)。 */
    private fun isCatalogReadyFor(key: BookContentKey): Boolean =
        readBook.chapterList.value.isNotEmpty() &&
            readBook.bookValue?.let { BookContentKey(it.bookUrl, it.origin) } == key

    private fun clearPendingLocate() =
        readBook.progressGate().withLockBlocking { clearPendingLocateLocked() }

    /** 只在本目标仍是当前 pending 时消费: token 校验与消费在同一门禁内。 */
    private fun clearPendingLocateIf(token: Long, selectionVersion: Long) =
        readBook.progressGate().withLockBlocking {
            if (pendingLocateToken.value == token &&
                viewModel.chapterSelectionVersion == selectionVersion
            ) {
                consumePendingLocateLocked()
            }
        }

    /**
     * 成功接纳: 清待定位字段但保留最新 token, 本请求的邻章预热仍按同一身份核准;
     * 真正的新请求/撤销由 [clearPendingLocateLocked] 推进 token。
     */
    private fun consumePendingLocateLocked() {
        pendingLocateIndex = null
        pendingLocatePos = 0
        pendingLocateUrl = null
        pendingLocateSelectionVersion = 0L
    }

    private fun clearPendingLocateLocked() {
        pendingLocateGeneration = null
        consumePendingLocateLocked()
        // token 单调递增, 不复用: 旧 async accepted 不会误清新 pending。
        pendingLocateToken.incrementAndGet()
    }

    private data class PendingLocateTarget(
        val index: Int,
        val pos: Int,
        val url: String,
        val bookKey: BookContentKey,
        val selectionVersion: Long,
        val token: Long,
        val generation: Long?,
    )

    /** 在目录 owner 门禁内把 pending index 解析成当前已发布目录里的固定 URL。 */
    private fun resolvePendingLocate(): PendingLocateTarget? =
        readBook.progressGate().withLockBlocking {
            val initialIndex = pendingLocateIndex ?: return@withLockBlocking null
            if (viewModel.chapterSelectionVersion != pendingLocateSelectionVersion) {
                clearPendingLocateLocked()
                return@withLockBlocking null
            }
            val key = acceptedContentKey ?: return@withLockBlocking null
            if (!isCatalogReadyFor(key)) return@withLockBlocking null
            val chapterList = readBook.chapterList.value
            if (chapterList.firstOrNull()?.bookUrl != key.bookUrl) return@withLockBlocking null
            // 已解析过就只认冻结 URL; 找不到即等待/失效, 不得把同一 index 的新 URL 当目标。
            val actual = if (pendingLocateUrl != null) {
                chapterList.indexOfFirst {
                    it.bookUrl == key.bookUrl && it.url == pendingLocateUrl
                }
            } else {
                initialIndex
            }
            val chapter = chapterList.getOrNull(actual) ?: return@withLockBlocking null
            if (chapter.bookUrl != key.bookUrl || chapter.url.isEmpty()) return@withLockBlocking null
            if (pendingLocateUrl == null) pendingLocateUrl = chapter.url
            PendingLocateTarget(
                index = actual,
                pos = pendingLocatePos,
                url = pendingLocateUrl ?: chapter.url,
                bookKey = key,
                selectionVersion = pendingLocateSelectionVersion,
                token = pendingLocateToken.value,
                generation = pendingLocateGeneration,
            )
        }

    /**
     * 目录发布点补施加待定位: 先把 index 冻成当前目录 URL, 再由 VM 在目录就绪后按 URL
     * 重定位并等待真实正文接纳。返回 true 表示本次 pending 已处理 (已发起装载或已被
     * 更新请求取代/已接纳), 调用方不得再用同一 pending 按裸 index 装载。
     */
    private fun applyPendingLocate(): Boolean {
        val target = resolvePendingLocate() ?: return false
        var superseded = false
        var sameAt: ChapterPositionAt? = null
        readBook.progressGate().withLockBlocking {
            if (target.generation != null && readBook.tocRequestGeneration != target.generation) {
                superseded = true
                if (pendingLocateToken.value == target.token &&
                    viewModel.chapterSelectionVersion == target.selectionVersion
                ) clearPendingLocateLocked()
            } else if (
                target.generation != null &&
                target.index == readBook.durChapterIndexValue &&
                viewModel.publishedIdentity == target.bookKey &&
                readBook.activeChapterUrl?.let { url ->
                    readBook.chapterList.value.firstOrNull { it.url == url }?.index
                } == target.index &&
                readBook.curTextChapter.value != null
            ) {
                sameAt = ChapterPositionAt(readBook.durChapterIndexValue, readBook.durChapterPosValue)
                if (pendingLocateToken.value == target.token &&
                    viewModel.chapterSelectionVersion == target.selectionVersion
                ) clearPendingLocateLocked()
            }
        }
        if (superseded) return true
        sameAt?.let { aligned ->
            readBook.bookValue?.let {
                it.durChapterIndex = aligned.index
                it.durChapterPos = aligned.pos
            }
            return true
        }
        val activeUrl = readBook.activeChapterUrl
        if (target.generation == null &&
            viewModel.publishedIdentity == target.bookKey &&
            (target.index != readBook.durChapterIndexValue ||
                target.pos != readBook.durChapterPosValue ||
                (activeUrl != null && activeUrl != target.url))
        ) {
            // 与原同书 route 跳章一致: 清 active URL 前先固定旧位置快照, 否则 saveRead 无票可用。
            saveCurrentBookProgress()
        }
        viewModel.openChapterByUrl(
            chapterUrl = target.url,
            indexHint = target.index,
            durChapterPos = target.pos,
            expectedSelectionVersion = target.selectionVersion,
            routeTargetValid = {
                pendingLocateToken.value == target.token &&
                    (target.generation == null || readBook.tocRequestGeneration == target.generation)
            },
            routePendingValid = { pendingLocateIndex != null },
            onAccepted = {
                // VM 装载任务在默认调度器上完成; pending 字段归 Main, 清除条件在门禁内复核。
                scope.launch(mainDispatcher) {
                    clearPendingLocateIf(target.token, target.selectionVersion)
                }
            },
        )
        // 登记被拒 (目标已被更新请求取代/已接纳) 也不得回退到旧 index 装载。
        return true
    }
    // endregion

    fun initBook(
        book: Book,
        chapterIndex: Int?,
        chapterPos: Int? = null,
        isSearchBook: Boolean = false,
        routeKey: BookContentKey? = null,
        tocCommitIndex: Int? = null,
        tocCommitPos: Int = 0,
        tocGeneration: Long? = null,
    ) {
        // 只提交一个固定请求: 处理在可取消任务内按序执行, 组合期调用不在 UI 线程做 DB IO
        // (对照原版 initData 在 execute 的 IO 协程内)。顺序不变: 装载书籍状态 → 存跳转前
        // 进度快照 → 装载目标章 → 云进度/自动换源。本地书文件可打开性检查随装载下沉到
        // [ReadBookViewModelShared.loadChapter] (对照原版 checkLocalBookFileExist 在 execute
        // 的 IO 协程内、loadContent 之前执行)。后到的请求由 collectLatest 取消并等旧处理真正
        // 结束, 各提交点 ensureActive 兼兑现 (loadBook 是同步 IO 不响应取消)。
        // 换书交接: 归属取自旧『已生效身份』; 请求身份为路由冻结键 (无键时按请求书快照)。
        // 同书同源只换章节属轻量定位, 不清理也不保存。
        contentRequests.value = ContentRequest(
            book = book,
            key = routeKey ?: BookContentKey(book.bookUrl, book.origin),
            chapterIndex = chapterIndex,
            chapterPos = chapterPos,
            isSearchBook = isSearchBook,
            routeKey = routeKey,
            tocCommitIndex = tocCommitIndex,
            tocCommitPos = tocCommitPos,
            tocGeneration = tocGeneration,
        )
    }

    private suspend fun runContentRequest(request: ContentRequest) {
        val requestKey = request.key
        val previousIdentity = viewModel.publishedIdentity
        val isContentSwitch = previousIdentity != requestKey
        // 换内容即清旧上传事实, A 传过不算 B 已传
        if (isContentSwitch) progressUploadedIdentity = null
        val handoffSnapshot = if (isContentSwitch && previousIdentity != null) {
            viewModel.progressSnapshot(previousIdentity, forHandoff = true)
        } else {
            null
        }
        // 1) 旧书内容子树与旧书任务整体取消, 并等它们真正结束 (在途普通保存在此退休)
        viewModel.retireBookContentTasks()?.join()
        readBook.retireBookTasks().join()
        // 2) 最后一次进度快照落库: 很小的不可取消段, 内部切 IO; 网络不进本段
        if (handoffSnapshot != null && !readBook.isProgressDetached) {
            withContext(NonCancellable) {
                withContext(IoDispatcher) { ChapterProgressStore.save(handoffSnapshot) }
            }
            viewModel.uploadHandoffProgress(handoffSnapshot)
        }
        val selectionGeneration = request.tocGeneration
        if (selectionGeneration != null && request.tocCommitIndex != null) {
            when (val committed = commitRouteSelection(
                request.book, requestKey, request.tocCommitIndex, request.tocCommitPos, selectionGeneration,
            )) {
                SelectionCommitResult.Superseded -> return
                is SelectionCommitResult.Failed -> {
                    withContext(mainDispatcher) {
                        if (request.routeKey != null && acceptedContentKey != request.routeKey) return@withContext
                        AppLog.put("提交选章进度失败\n${committed.error.message}", committed.error)
                        readBook.upMsg("提交选章进度失败: ${committed.error.message}")
                    }
                }
                is SelectionCommitResult.SameChapter -> {
                    // 零写保持位置: 装载仍按已发布章位对齐, 不因目录点击回到章首
                    request.book.durChapterIndex = committed.actual.index
                    request.book.durChapterPos = committed.actual.pos
                }
                SelectionCommitResult.Committed -> Unit
            }
        }
        // 3) Main 卸旧 A (纯内存) — 在任何 B 网络/DB 读取之前
        if (isContentSwitch) {
            withContext(mainDispatcher) {
                ensureActive()
                if (request.routeKey != null && acceptedContentKey != request.routeKey) return@withContext
                readBook.resetContentForSwitch(request.book)
                viewModel.clearPublishedIdentity()
            }
        }
        try {
            // 4) IO 准备 (含换内容的既有文件缓存动作)
            var failure: Throwable? = null
            val prepared = withContext(IoDispatcher) {
                if (isContentSwitch) readBook.clearTextFileCacheForSwitch()
                try {
                    BookChapterLoader.upBook(request.book, isSearchBook = request.isSearchBook)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    ensureActive()
                    failure = e
                    AppLog.put("装载书籍失败\n${e.message}", e)
                    null
                }
            }
            val target = prepared?.book ?: request.book
            val preparedSource: BookSource?
            val preparedChapterCount: Int
            if (prepared != null) {
                preparedSource = prepared.source
                preparedChapterCount = prepared.chapterList.size
            } else {
                // 正常装载失败走原 B 目录链; 源/章数读取异常沿现有错误渠道 (不伪造缺源/空目录)
                preparedSource = withContext(IoDispatcher) {
                    if (target.isLocal) null
                    else AppDbProviders.get().bookSourceDao.getBookSource(target.origin)
                }
                preparedChapterCount = withContext(IoDispatcher) {
                    AppDbProviders.get().bookChapterDao.getChapterCount(target.bookUrl)
                }
            }
            // 5) Main 核权后成组接纳 (无 DB/文件 IO), 再走原目录链装载
            withContext(mainDispatcher) {
                ensureActive()
                if (request.routeKey != null && acceptedContentKey != request.routeKey) return@withContext
                val isSameBook = viewModel.publishedIdentity == requestKey
                readBook.acceptPreparedBook(
                    book = target,
                    source = preparedSource,
                    chapters = prepared?.chapterList,
                    chapterCount = preparedChapterCount,
                    isContentSwitch = isContentSwitch,
                )
                // 目录结果已在手时按 URL 消费路由待定位; 没有 pending 才走原裸 index 装载。
                val pendingApplied = if (request.routeKey != null) {
                    applyPendingLocate()
                } else {
                    false
                }
                if (!pendingApplied) {
                    val locateIndex = request.chapterIndex ?: target.durChapterIndex
                    val locatePos = request.chapterPos
                    if (readBook.durChapterIndexValue != locateIndex ||
                        (locatePos != null && readBook.durChapterPosValue != locatePos)
                    ) {
                        readBook.saveCurrentBookProgress()
                    }
                    viewModel.loadChapter(
                        locateIndex,
                        chapterPos = locatePos.takeIf { request.chapterIndex != null },
                        keepScrollOffset = false,
                    )
                    // 本波装载期间后到的同内容定位: 以最新一次为准补施加
                    if (request.routeKey != null) applyPendingLocate()
                }
                // 打开书即同步云进度; 非本地书无书源时自动换源
                viewModel.syncProgressOnBookOpen(target, isSameBook)
                if (!target.isLocal && readBook.bookSource.value == null) {
                    autoChangeSource(target.name, target.author)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 准备阶段异常 (源/章数读取等): 沿现有错误渠道报 B 错误
            withContext(mainDispatcher) {
                ensureActive()
                if (request.routeKey != null && acceptedContentKey != request.routeKey) return@withContext
                readBook.upMsg("装载书籍失败: ${e.message}")
            }
        }
    }

    /**
     * 本地书权限失效/文件被移动后, 在用户重新选定的目录里找回文件并重载目录。
     *
     * 对照 app 端 `BaseReadBookActivity` 的 `selectBookFolderResult` 回调:
     * 按 `book.originName` 在所选目录里找到文件 → 改 `book.bookUrl` → 落库 → 重载目录。
     * 找不到/未选中时给出与原版同口径的提示。
     *
     * 书籍记录已不在书架时不新建、不改内存书址, 只如实提示 —— 与原版 `book.save()`
     * (记录不在即新建) 的差别。
     *
     * @param book 需要重新定位的本地书 (调用方传阅读器现行书籍)
     * @param dirUri 用户选定的目录 ([PlatformCapabilities.findBookFileInDir] 的入参形态)
     */
    fun relocateLocalBook(book: Book, dirUri: String) {
        scope.launch {
            val newUrl = PlatformCapabilityProviders.get().findBookFileInDir(dirUri, book.originName)
            if (newUrl == null) {
                readBook.upMsg("找不到文件")
                return@launch
            }
            val oldUrl = book.bookUrl
            // 记录已不在书架: 不新建也不改内存书址 (定位动作不产生书籍记录)
            val exists = runCatching { AppDbProviders.get().bookDao.has(oldUrl) }
                .onFailure { AppLog.put("重新定位本地书失败\n${it.message}", it) }
                .getOrNull() ?: return@launch
            if (!exists) {
                readBook.upMsg("书籍已不在书架，未更新地址")
                return@launch
            }
            book.bookUrl = newUrl
            // 主键变了, 按 bookUrl 的 update 会匹配不到旧行, 必须删旧插新
            runCatching {
                AppDbProviders.get().bookDao.replace(book.copy(bookUrl = oldUrl), book)
            }.onFailure {
                AppLog.put("重新定位本地书失败\n${it.message}", it)
            }
            // 书 url 变更后旧目录/缓存全失效: [loadChapterList] 内已清当前章缓存并重载滑窗
            viewModel.loadChapterList(book)
        }
    }

    /**
     * 自动换源 (对照原版 BaseReadViewModel.autoChangeSource):
     * 遍历启用文本书源, 并发精确搜索 + 取目录 + 预取首章正文, 首个成功源直接换源落地。
     * 全部失败则记日志 + toast (原版 catch 语义)。
     */
    private fun autoChangeSource(name: String, author: String) {
        // 对照原版 `if (!AppConfig.autoChangeSource) return` (默认 true)
        if (!PreferenceProviders.get().getBoolean(PreferKey.autoChangeSource, true)) return
        scope.launch {
            // 对照原版 getTextEnabledSources() = appDb.bookSourceDao.allTextEnabledPart
            val sources = AppDbProviders.get().bookSourceDao.allTextEnabledPart()
            flow {
                for (source in sources) {
                    AppDbProviders.get().bookSourceDao.getBookSource(source.bookSourceUrl)?.let {
                        emit(it)
                    }
                }
            }.onStart {
                    // 对照原版 onSourceChanging(R.string.source_auto_changing)
                    readBook.upMsg("自动换源中…")
                }.mapParallelSafe(AppConfigProviders.get().threadCount, sources.size) { source ->
                    val book = WebBook.preciseSearchAwait(source, name, author).getOrThrow()
                    if (book.tocUrl.isEmpty()) {
                        WebBook.getBookInfoAwait(source, book)
                    }
                    val toc = WebBook.getChapterListAwait(source, book).getOrThrow()
                    val chapter = toc.getOrElse(book.durChapterIndex) { toc.last() }
                    val nextChapter = toc.getOrElse(chapter.index + 1) { toc.first() }
                    WebBook.getContentAwait(
                        bookSource = source,
                        book = book,
                        bookChapter = chapter,
                        nextChapterUrl = nextChapter.url
                    )
                    Triple(book, toc, source)
                }.take(1).onEach { (book, toc, source) ->
                    // 对照原版 changeTo(curBookSource!!, book, toc): 新书源即搜索命中的 source,
                    // 落地语义同 [changeTo] (迁移+落库+重装)
                    changeTo(source, book, toc)
                }.onEmpty {
                    throw NoStackTraceException("没有合适书源")
                }.onCompletion {
                    readBook.upMsg(null)
                }.catch {
                AppLog.put("自动换源失败\n${it.message}", it)
                Toasters.get().toast("自动换源失败\n${it.message}")
                }.collect()
        }
    }

    /** 刷新电池电量（平台收到电量变化广播时调用） */
    suspend fun refreshBattery() {
        // 广播可能来自平台线程: 先切主线程拿**当前**绑定再读, 不把某个旧 binding 跨线程使用
        withContext(mainDispatcher) {
            binding?.let { bound -> _batteryLevel.value = bound.battery() }
        }
    }

    /**
     * 整书换源落地（对照 app 端 `BaseReadViewModel.changeTo`）。
     *
     * 换源页只负责搜出 (source, newBook, toc)，迁移与落库必须在此完成：
     * 迁移进度/分组等字段 → 删旧书 → 插新书 → 插新目录，最后重新装载。
     * 少任一步都会导致书架残留旧书或目录取不到（新目录只存在于内存）。
     */
    fun changeTo(source: BookSource, newBook: Book, toc: List<BookChapter>) {
        scope.launch {
            runCatching {
                currentBook?.changeSourceTo(newBook, toc)
                readBook.loadBook(newBook)
                withContext(mainDispatcher) {
                    ensureActive()
                    // 页内换源成功后更新接纳内容身份
                    val key = BookContentKey(newBook.bookUrl, newBook.origin)
                    if (acceptedContentKey != key) {
                        viewModel.clearPublishedIdentity()
                        progressUploadedIdentity = null
                    }
                    acceptedContentKey = key
                    clearPendingLocate()
                    readBook.bookSourceValue = source
                    // 对照原版 chapterListData.postValue(toc): 目录先进内存,
                    // 未入书架的书没落库, 少了这步会再回源拉一次目录
                    readBook.updateChapterList(toc)
                    viewModel.markUserChapterSelection()
                    // 对照 onSourceChanged: ReadBook.initData(book) + loadContent
                    viewModel.loadChapter(newBook.durChapterIndex, null, false)
                }
            }.onFailure {
                currentCoroutineContext().ensureActive()
                AppLog.put("换源失败\n$it", it, true)
            }
        }
    }

    // 恢复跳转前进度对话框的交互结果 (对照原版 ReadBookActivity.confirmRestoreProcess:
    // Activity 字段, null=未表态 / true=总是恢复 / false=不再恢复; 不持久化, 退出阅读页
    // ScreenModel 销毁重建时自然重置, 换书不重置与原版一致)
    var confirmRestoreProcess: Boolean? = null

    /** 跳转前进度快照 (对照原版 ReadBook.lastBookProgress) */
    val lastBookProgress: BookProgress? get() = readBook.lastBookProgress

    /** 存跳转前进度快照 (对照原版 ReadBook.saveCurrentBookProgress, 已有快照时不覆盖) */
    fun saveCurrentBookProgress() = readBook.saveCurrentBookProgress()

    /**
     * 恢复并清空快照 (对照原版 ReadBook.restoreLastBookProgress)。
     *
     * 落位走 [ReadBookViewModelShared.setProgress]：只有它会排版并回填滑窗。
     */
    fun restoreLastBookProgress() {
        val progress = readBook.lastBookProgress ?: return
        readBook.lastBookProgress = null
        viewModel.markUserChapterSelection()
        viewModel.setProgress(progress)
    }

    /** 放弃快照 (对照原版 restoreLastBookProcess 的 noButton/onCancelled 分支) */
    fun clearLastBookProgress() {
        readBook.lastBookProgress = null
    }

    /**
     * 返回键恢复跳转前进度入口 (对照原版 ReadBookActivity.restoreLastBookProcess 三态):
     * true=总是恢复直接恢复; null=未表态弹确认框; false=不再恢复无动作 (返回键进入条件已排除)。
     */
    fun restoreLastBookProcess() {
        when {
            confirmRestoreProcess == true -> restoreLastBookProgress()
            confirmRestoreProcess == null ->
                postDialogEvent(ReaderDialogEvent.RestoreProcessConfirm)
        }
    }

    // region 对话框事件 (书签/正文编辑/日志, 由 AndroidReaderMenuState 触发, ReaderRoute 渲染)
    /**
     * 对话框槽位值: [event] 待渲染的对话框, [token] 本轮打开的代次。
     *
     * 面板关闭回调 (退出动画结束、异步落库完成) 与下一轮打开存在竞态: 到达时槽里可能已是
     * 别的面板, 同类面板重开时事件值又完全相同, 分得清两轮的标识只有打开时的 [token]。
     */
    data class DialogSlot(val event: ReaderDialogEvent, val token: Long)

    /** 打开代次来源 (原子自增: post 可能来自平台回调线程) */
    private val dialogTokenSeq = atomic(0L)
    private val _dialogSlot = MutableStateFlow<DialogSlot?>(null)
    /** 当前待渲染的对话框 (null = 无) */
    val dialogSlot: StateFlow<DialogSlot?> = _dialogSlot.asStateFlow()

    /** 打开对话框; 该对话框已在显示时不重开 (代次只在真正打开时递增) */
    fun postDialogEvent(event: ReaderDialogEvent) {
        if (_dialogSlot.value?.event == event) return
        _dialogSlot.value = DialogSlot(event, dialogTokenSeq.incrementAndGet())
    }

    /** 关闭 [token] 那一轮打开的对话框; 槽里已是别的轮次时本次调用不改动槽位 */
    fun clearDialogEvent(token: Long) {
        if (_dialogSlot.value?.token == token) _dialogSlot.value = null
    }
    // endregion

    /** 显示阅读菜单（对照 app 端 ReadBookActivity.showActionMenu:749-755 的四段顺序：
     *  朗读运行中 → 朗读面板；自动翻页 → AutoRead 面板；搜索态 → 搜索菜单；否则常规菜单） */
    fun showMenu() {
        val controller = acceptedController ?: return
        when {
            ReadBookPlatforms.get().isReadAloudRun ->
                postDialogEvent(ReaderDialogEvent.ReadAloud)

            controller.state.autoPage -> postDialogEvent(ReaderDialogEvent.AutoRead)
            isShowingSearchResult -> searchMenuState.runMenuIn()
            else -> controller.showMenu()
        }
    }

    /** 弹菜单（对照原版 showActionMenu，含搜索态分支；供搜索页回传与其它入口复用） */
    fun showActionMenu() = showMenu()

    /**
     * 跳转到指定章节位置 (对照 app 端 ReadBook.openChapter + applyBookmarkPosition)。
     * 供 Toc/书签结果回传后调用。
     */
    fun openChapter(index: Int, pos: Int? = null) {
        // 走 VM.openChapter (对照原版 ReadBookActivity 的 viewModel.openChapter): 跳章位置
        // 与装载一起进 VM, 由装载任务在装载前落位; 直调 loadChapter 会丢这条语义。
        // 页内选章是最新接纳者: 与提交事务同一门禁排序, 使在飞目录选章 handoff 请求失权
        readBook.progressGate().withLockBlocking { readBook.tocRequestGeneration = null }
        viewModel.openChapter(index, durChapterPos = pos ?: 0)
    }

    override fun onPreRemoved() {
        // 导航 pop 动画开始前先落库 (对照原版返回键按下即 onPause → ReadBook.saveRead):
        // 不等动画播完后的 retain → onCleared, 退出阅读回书架立即可见最新进度。
        // 只落库不 WebDav 上传: 上传由 onCleared 的 uploadProgress 触发一次, 避免双上传;
        // 落库幂等, onCleared 再落一次无害
        viewModel.saveProgress()
    }

    override fun onCleared() {
        // 本页最后一份 UI 绑定随模型一起收: 成对交回 provider (停订阅/自动翻页),
        // 业务状态随模型一同消失, 不在这里复位别的页面
        val controller = acceptedController
        val hostBinding = binding
        binding = null
        acceptedController = null
        if (controller != null && hostBinding != null) {
            hostBinding.provider.releaseMenuController(this, controller)
        }
        // 对照原版 ReadBookActivity.onDestroy: 立即结束阅读计时 (不等待 end 的延迟结算)。
        // 阅读计时与朗读计时独立 (朗读期由朗读侧另记 READ_ALOUD), 朗读豁免期同样立即结束,
        // 避免页面退出后阅读时长虚增
        readerMenuLayoutVisible = false
        ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.READ_BOOK)
        viewModel.onCleared(pageCleanup = {
            ActiveReadBookRegistry.detach(readBook)
            // 同一已生效内容本活跃期已上传过就不再上传: 每次上传都是一次真实 WebDav PUT。
            // 宿主整体销毁等没走 [onPause] 的路径在此补一次, 不丢进度
            viewModel.saveProgressOnExit(
                upload = progressUploadedIdentity != viewModel.publishedIdentity,
            )
            scope.cancel()
        })
    }

    /**
     * 离开活跃期（对照 app 端 ReadBookActivity.onPause）：被压栈 / 退到后台 / 出栈时,
     * 由 ReaderRoute 的 [io.legado.app.ui.root.OnRouteLifecycle] 调用。完成：
     * - 落库并上传当前阅读进度（对照原版 onPause 的 `ReadBook.saveRead()` + `uploadProgress()`，
     *   [ReadBookViewModelShared.uploadProgress] 内部先落库再按配置上传，走独立 progressSyncScope）
     * - 取消预下载任务（对照原版 `ReadBook.cancelPreDownloadTask()`）
     */
    fun onPause() {
        // 对照原版 ReadBookActivity.onPause: 结束阅读计时
        ReadTimeRecorder.end(ReadTimeRecorder.Source.READ_BOOK)
        // 只有产生实际保存目标才记本活跃期已传, 事实归属本次上传的内容身份
        progressUploadedIdentity = if (viewModel.uploadProgress()) viewModel.publishedIdentity else null
        viewModel.cancelPreDownloadTask()
    }

    /**
     * 本次活跃期已上传进度的内容身份 (null = 未传): [onPause] 上传后置位, [onResume]/换内容重开。
     * [onCleared] 只在同一已生效内容已传过时跳过重复上传 (进度落库幂等, WebDav PUT 不幂等)。
     */
    private var progressUploadedIdentity: BookContentKey? = null

    /**
     * 进入活跃期（对照 app 端 ReadBookActivity.onResume）：本页在栈顶且 app 在前台时,
     * 由 ReaderRoute 的 [io.legado.app.ui.root.OnRouteLifecycle] 调用。
     *
     * - 开始阅读计时 (原版 onResume 首行 ReadTimeRecorder.start(READ_BOOK))
     * - web 端阅读时, app 处于阅读界面, 本地记录会覆盖 web 保存的进度, 在此处恢复
     *   (原版 onResume else 分支: webBookProgress?.let { setProgress; 置 null })
     *
     * 网络监听/广播注册/时间刷新等由平台 actual 接入。
     */
    fun onResume() {
        progressUploadedIdentity = null
        ReadTimeRecorder.start(
            ReadTimeRecorder.Source.READ_BOOK,
            readBook.book.value?.name ?: ""
        )
        readBook.webBookProgressValue?.let {
            // 排版路径落位, 见 restoreLastBookProgress
            viewModel.markUserChapterSelection()
            viewModel.setProgress(it)
            readBook.updateWebBookProgress(null)
        }
    }

    // region 选中文字动作回调（T1: app/desktop 两端 onReplace/onBookmark/onSearchContent 提为共享）

    /**
     * 替换选中文本回调（对照原版 menu_replace）：打开替换规则编辑页,
     * pattern=选中文本(去行首尾空白), scope=书名;书源URL。
     * 由 app/desktop 的浮动/对话框菜单 `onReplace` 槽引用, 两端不再各自实现。
     */
    fun replaceTextCallback(): (String) -> Unit = { text ->
        val book = viewModel.book.value
        AppNavigatorProviders.get().push(
            AppRoute.ReplaceEdit(
                pattern = text.lineSequence().joinToString("\n") { it.trim() },
                scope = listOfNotNull(book?.name, book?.origin).joinToString(";"),
            ),
            // 带 resultKey 回传替换规则变更, 触发 replaceRuleChanged 重载当前章 (对照原版 replaceActivity)
            resultKey = RouteResults.REPLACE_EDIT,
        )
    }

    /**
     * 书签回调（对照原版 menu_bookmark）：用选中文本建书签, 弹 BookmarkDialog
     * （ReaderRoute 处理 [ReaderDialogEvent.AddBookmark]）。由 app/desktop 的
     * 浮动/对话框菜单 `onBookmark` 槽引用。
     */
    fun bookmarkTextCallback(): (String) -> Unit = onBookmark@{ text ->
        val book = viewModel.book.value ?: return@onBookmark
        val bookmark = Bookmark(bookName = book.name, bookAuthor = book.author).apply {
            chapterIndex = viewModel.durChapterIndex.value
            chapterPos = viewModel.durChapterPos.value
            chapterName = currentChapter?.title ?: ""
            bookText = text.trim()
        }
        postDialogEvent(ReaderDialogEvent.AddBookmark(bookmark))
    }

    /**
     * 批注回调：以选区折算的章内区间存 Bookmark(type = 1)，成功后即弹批注气泡。
     *
     * 气泡锚点 = 菜单请求定格的文字区域快照 (全窗坐标，选区文字的完整投影并集，不含手柄)，
     * 与轻点批注路径 (锚定批注投影并集，下沿即文字行底) 同口径同源；不从已变化/清空的
     * 选区反算，也不退回含游标的菜单矩形 —— 几何失效的选区弹不出菜单，本回调拿到的
     * 恒是弹菜单那一刻的文字几何。
     *
     * 偏移与原文同源 ([PageSelectionState.selectedChapterRange] 同一账本遍历), 口径同
     * TextLine.chapterPosition (净化/替换/简繁后的排版输入文本); 章号取区间自身所属章
     * (滚动模式下选区可含下一章页, 与当前阅读章不一定同章); 回显由 ChapterHighlightState
     * 重锚投影, 跳转无需额外处理。菜单收尾 (关菜单 + 取消选择) 由 ReaderTextActionMenu
     * 的 entry(onFinally) 统一完成。
     *
     * 跨章选区无单章区间可存, 折算返回 null, 此处提示用户后放弃本次批注。
     */
    fun underlineTextCallback(): (text: String, anchor: Rect) -> Unit = onUnderline@{ _, textArea ->
        val book = viewModel.book.value ?: return@onUnderline
        val range = selection.selectedChapterRange()
        if (range == null) {
            Toasters.get().toast(appString(AppStringKey.underline_cross_chapter_unsupported))
            return@onUnderline
        }
        val bubbleAnchor = textArea
        scope.launch {
            val bookmark = Bookmark(bookName = book.name, bookAuthor = book.author).apply {
                chapterIndex = range.chapterIndex
                chapterPos = range.start
                endPos = range.endExclusive
                chapterName = chapterTitleOf(range.chapterIndex)
                bookText = range.text
                type = Bookmark.TYPE_UNDERLINE
            }
            runCatching { AppDbProviders.get().bookmarkDao.insert(bookmark) }
                .onSuccess {
                    underlineBubble = UnderlineBubbleState(bookmark, bubbleAnchor)
                }
                .onFailure { AppLog.put("保存批注失败\n${it.message}", it) }
        }
    }

    /** 章号对应的目录标题 (目录未装载或越界时为空串, 与批注书签的章名落库口径一致) */
    private fun chapterTitleOf(chapterIndex: Int): String =
        viewModel.chapterList.value.getOrNull(chapterIndex)?.title ?: ""

    // region 批注气泡 (轻点命中批注区域弹出, 长按菜单创建后也自动弹出; 样式/内容改动气泡保持)

    /**
     * 批注气泡状态 (null = 不显示)。快照式: 弹出时定格命中实体与锚点矩形,
     * 编辑/换色/上色/换线型/删除都以此快照的 bookmark.time 为目标 (time 是主键, 恒可定位)。
     */
    var underlineBubble by mutableStateOf<UnderlineBubbleState?>(null)
        private set

    /** 轻点命中已批注区域 (ReadViewComposable.onTapAt 命中分发回调): 弹气泡 */
    fun onUnderlineTap(bookmark: Bookmark, anchor: Rect) {
        underlineBubble = UnderlineBubbleState(bookmark, anchor)
    }

    fun dismissUnderlineBubble() {
        underlineBubble = null
    }

    /**
     * 换色/上色/换线型/编辑均直接 PATCH 落 BookmarkDao, 回显由 ChapterHighlightState 订阅的
     * DAO flow 自动刷新; 气泡保持不关 (快照回写新值供气泡自身回显, 可连着改)。
     * 快照实体与回显 flow 里是同一个实例, 故一律 copy 出新实例, 不原地改 var 字段。
     */
    fun changeUnderlineColor(color: Int?) {
        val bubble = underlineBubble ?: return
        underlineBubble = bubble.copy(bookmark = bubble.bookmark.copy(color = color))
        scope.launch {
            runCatching {
                AppDbProviders.get().bookmarkDao.updateColor(bubble.bookmark.time, color)
            }.onFailure { AppLog.put("批注换色失败\n${it.message}", it) }
        }
    }

    fun changeUnderlineLineStyle(lineStyle: Int) {
        val bubble = underlineBubble ?: return
        underlineBubble = bubble.copy(bookmark = bubble.bookmark.copy(lineStyle = lineStyle))
        scope.launch {
            runCatching {
                AppDbProviders.get().bookmarkDao.updateLineStyle(bubble.bookmark.time, lineStyle)
            }.onFailure { AppLog.put("批注换线型失败\n${it.message}", it) }
        }
    }

    fun saveUnderlineNote(content: String) {
        val bubble = underlineBubble ?: return
        underlineBubble = bubble.copy(bookmark = bubble.bookmark.copy(content = content))
        scope.launch {
            runCatching {
                AppDbProviders.get().bookmarkDao.updateContent(bubble.bookmark.time, content)
            }.onFailure { AppLog.put("保存批注失败\n${it.message}", it) }
        }
    }

    fun deleteUnderline() {
        val bubble = underlineBubble ?: return
        underlineBubble = null
        scope.launch {
            runCatching { AppDbProviders.get().bookmarkDao.delete(bubble.bookmark) }
                .onFailure { AppLog.put("删除批注失败\n${it.message}", it) }
        }
    }

    // endregion

    /**
     * 全文搜索回调（对照原版 menu_search_content）：设置搜索词后走既有搜索路由。
     * 由各端浮动菜单 `onSearchContent` 槽引用。
     */
    fun searchContentTextCallback(): (String) -> Unit = { text ->
        searchContentQuery = text
        menuStateOrNull?.clickSearch()
    }

    /**
     * 朗读选中文字回调（对照原版 menu_aloud）：`contentSelectSpeakMod == 1` 从选中处朗读整章，
     * 否则一次性朗读选中段。
     */
    fun readAloudTextCallback(): (String) -> Unit = { text ->
        if (PreferenceProviders.get().getInt(PreferKey.contentSelectSpeakMod, 0) == 1) {
            val start = selection.start
            scope.launch { readAloudFromSelection(start) }
        } else {
            selectionTts.speak(text)
        }
    }

    /**
     * 从选区起点朗读（对照原版 `ReadView.aloudStartSelect`）：选区可能落在下一/下下页，
     * 先把阅读位置翻到那一页，再按行列换算成章内偏移交给朗读。
     */
    private suspend fun readAloudFromSelection(start: PageSelPos) {
        if (!start.isValid) {
            readBook.readAloud()
            return
        }
        var pagePos = start.pagePos
        while (pagePos > 0) {
            // 走 VM 的翻页/切章 (与其余所有翻页入口同一条路径): 切章经三章滑窗,
            // 目标章已排版则立即可取页, 未排版则由 VM 的装载任务补上, 下面取不到页时
            // 自然回落"从当前进度读"
            if (!viewModel.nextPage()) viewModel.moveToNextChapter(userAction = false)
            pagePos--
        }
        // 翻页后新章尚未排完时取不到页, 退回从当前进度读 (与 startPos=0 同义)
        val page = readBook.curChapter?.getPage(readBook.durPageIndexValue)
            ?: return readBook.readAloud()
        readBook.readAloud(startPos = page.getPosByLineColumn(start.lineIndex, start.columnIndex))
    }

    // endregion

    // region 进度条抬手跳转（T5: app/desktop 统一 page 跳页 + 章节跳转确认推导）

    /** 章节跳转确认标志: 首次拖动弹确认, 确认后不再弹 (对照原版 ReadMenu.confirmSkipToChapter)。
     *  未持久化, 退出阅读页 ScreenModel 销毁重建时自然重置。 */
    private var confirmSkipToChapter = false

    /**
     * 进度条抬手跳转（对照 app 端 ReadMenu.onSeekStop）：
     * - `progressBarBehavior == "page"`: 直接按页跳转 [ReadBookViewModelShared.skipToPage]
     * - 否则: 首次弹「章节跳转确认」（由 [ReaderDialogEvent.ChapterJumpConfirm] 经 Route 层
     *   渲染四端通用对话框, 确认走 [confirmChapterJump]）; 已确认过则直接跳。
     *   平台 `ReadMenuState.onSeekStop(progress)` 调用本方法。
     */
    fun onSeekStop(progress: Int) {
        val behavior = PreferenceProviders.get()
            .getString(PreferKey.progressBarBehavior, "page")
        when (behavior) {
            // 对照原版 onStopTrackingTouch "page" 分支: 直接按页跳转 (原版 page 分支不存快照)
            "page" -> viewModel.skipToPage(progress)

            // 对照原版 "chapter" 分支: 首次拖动弹"章节跳转确认", 取消/关闭恢复原进度;
            // 确认后走原版 skipToChapter 语义: 先存跳转前进度快照再跳章 (返回键可恢复)
            else -> {
                if (confirmSkipToChapter) {
                    viewModel.markUserChapterSelection()
                    saveCurrentBookProgress()
                    viewModel.loadChapter(progress, null, false)
                } else {
                    postDialogEvent(ReaderDialogEvent.ChapterJumpConfirm(progress))
                }
            }
        }
    }

    /** 确认跳章 (ChapterJumpConfirm 确认回调): 关本轮对话框 + 记住选择 + 存跳转前快照 + 跳章 */
    fun confirmChapterJump(progress: Int, token: Long) {
        clearDialogEvent(token)
        confirmSkipToChapter = true
        viewModel.markUserChapterSelection()
        saveCurrentBookProgress()
        viewModel.loadChapter(progress, null, false)
    }

    // endregion

    init {
        // 请求流与本次修改的全部字段均已初始化后才开始收集
        observeContentRequests()
    }
}

/** 阅读页对话框事件 (由平台菜单状态触发, Route 层渲染对应 shared Composable 对话框) */
sealed interface ReaderDialogEvent {
    /** 添加书签 (携带预填充的 Bookmark) */
    data class AddBookmark(val bookmark: Bookmark) : ReaderDialogEvent

    /** 编辑正文 */
    object EditContent : ReaderDialogEvent

    /** 查看日志 */
    object Log : ReaderDialogEvent

    /** 朗读控制面板 (对照原版 ReadMenu 朗读按钮长按 → showReadAloudDialog) */
    object ReadAloud : ReaderDialogEvent

    /** 首启阅读菜单帮助 (对照原版 ReadMenu.menuInListener.onAnimationEnd → ReadBookActivity.showHelp("readMenuHelp")) */
    object ReadMenuHelp : ReaderDialogEvent

    /** 更多设置 (对照原版 设置按钮 → MoreConfigDialog) */
    object MoreConfig : ReaderDialogEvent

    /** 界面/样式设置 (对照原版 界面按钮 → ReadStyleDialog) */
    object ReadStyle : ReaderDialogEvent

    /** 起效的替换规则 (对照原版 替换按钮 → EffectiveReplacesDialog) */
    object EffectiveReplaces : ReaderDialogEvent

    /** 朗读设置 (对照原版 朗读面板设置按钮 → ReadAloudConfigDialog) */
    object ReadAloudConfig : ReaderDialogEvent

    /** 章节购买确认 (对照原版 ReadBookActivity.payAction 的 alert 确认, 确认后执行 payAction JS) */
    data object ChapterPay : ReaderDialogEvent

    /** 返回键恢复跳转前进度确认 (对照原版 restoreLastBookProcess 的 alert:
     *  是=恢复并以后总是恢复, 否/关闭=放弃快照并以后不再询问) */
    data object RestoreProcessConfirm : ReaderDialogEvent

    /** 未入架书退出确认 (对照原版 BaseReadActivity.finish 的"加入书架"弹窗, 确定=入架保留进度, 取消=删除) */
    data object AddToShelfConfirm : ReaderDialogEvent

    /** 目录 (对照原版 目录按钮 → TocDialog, 全高底部弹窗) */
    object Toc : ReaderDialogEvent

    /** 整书换源 (对照原版 换源按钮 → ChangeBookSourceDialog, 全高底部弹窗) */
    object ChangeSource : ReaderDialogEvent

    /** 自动翻页控制面板 (对照原版 自动翻页运行时点屏幕 → AutoReadDialog: 速度滑条面板) */
    object AutoRead : ReaderDialogEvent

    /** 章节换源 (对照原版 换源图标长按 → ChangeChapterSourceDialog, 全高底部弹窗) */
    object ChangeChapterSource : ReaderDialogEvent

    // ===== 溢出菜单选择器 (iOS/鸿蒙/desktop 共用, 对照 app 端 ReadMenu 的 selector/alert 弹窗) =====

    /** 模拟追读配置 (对照原版 menu_simulated_reading → showSimulatedReading) */
    data object SimulatedReading : ReaderDialogEvent

    /** 图片样式 4 项选择器 (对照原版 menu_image_style) */
    data object ImageStyle : ReaderDialogEvent

    /** 离线缓存起止章节 (对照原版 menu_download → showDownloadDialog) */
    data object Download : ReaderDialogEvent

    /** 文本编码选择器 (对照原版 menu_set_charset → showCharsetConfig) */
    data object SetCharset : ReaderDialogEvent

    /** 章节跳转确认 (对照原版 ReadMenu onStopTrackingTouch "chapter" 分支首次拖动的 alert:
     *  确定=记住选择并存跳转前快照后跳章, 取消/关闭=复位进度条不跳) */
    data class ChapterJumpConfirm(val progress: Int) : ReaderDialogEvent
}

/** 选中文字朗读用的一次性引擎: OneShotTts 每 new 一个都会在共享引擎上再套一层进度监听, 故单实例。 */
private val selectionTts = OneShotTts()

/**
 * 刷新单张正文图 (对照原版 ReadBookViewModel.refreshImage): 删该图磁盘缓存文件 +
 * 清共享内存缓存 + 重载当前章。只清内存缓存会立刻从磁盘读回同一份旧字节, 两处都得删。
 */
fun refreshReaderImage(book: Book?, chapter: BookChapter?, src: String) {
    if (book != null && chapter != null) {
        BookImageStorageProviders.get().getImagePath(book, chapter, src)
            ?.let { BackupFileOps.delete(it) }
    }
    ReaderImageCache.clear()
    ReadBookEvents.postConfig(ReadConfigChange.LOAD_CONTENT)
}
