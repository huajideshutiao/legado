package io.legado.app.ui.book.audio

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.Status
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.Lrc
import io.legado.app.model.audioCoverFallback
import io.legado.app.model.session.BookSessionStore
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.contentKey
import io.legado.app.ui.root.screenModelScope
import io.legado.app.ui.root.toRouteRef
import io.legado.app.utils.FlowBus
import io.legado.app.utils.postEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * 音频播放页 shared ScreenModel。
 *
 * 下沉自 app 端 [AudioPlayActivity] 的状态持有与命令派发:
 * - 播放状态 (title/subTitle/coverUrl/isPlaying/playMode 等) 由本类托管; 位置/缓冲/时长三项
 *   单独走 [progress] (每秒都变, 进聚合状态会让整页逐秒重组),
 *   通过订阅 [FlowBus] sticky 事件更新 (对照 Activity.observeLiveBus)
 * - 播放命令 (togglePlay/prev/next/seek/setTimer/setSpeed/changePlayMode) 通过 [dispatch]
 *   派发到 [AudioPlayShared], 由其经 AudioPlayCommander 转发到平台 Service/Player
 *
 * 页面另持自己的内容会话绑定 ([pageOwner]): 目录/详情返回按页面目标取目录, 与播放侧绑定
 * 互不影响 —— 播放 A 退出界面仍活跃, 打开 B 的页面不会改到 A 的绑定; 页面清理由
 * [onCleared] 释放, 播放侧由音频会话终结释放。
 *
 * 平台专属部分 (coverSlot/blurBgSlot/lrcSlot/timerDialogSlot/speedDialogSlot/titleBarTrailingSlot)
 * 由 [AudioPlayRoute] 注入占位实现, 各端宿主可按需覆盖 (对照 [AudioPlayScreenContent] 参数)。
 *
 * 模式参考 [io.legado.app.ui.book.read.review.ReviewPostScreenModel]。
 */
interface AudioPlayPlatformProvider {
    @Composable
    fun Content(
        state: AudioPlayUiState,
        /** 位置/缓冲/时长子状态: 只有进度区订阅, 不进 [state] */
        progress: StateFlow<AudioPlayProgress>,
        onBack: () -> Unit,
        /** 点顶栏标题进书籍详情 */
        onOpenBookInfo: () -> Unit,
        onOpenToc: () -> Unit,
        onOpenBookSourceEdit: (String) -> Unit,
        onOpenReview: () -> Unit,
        overflowActions: AudioPlayOverflowActions,
        onEvent: (AudioPlayUiEvent) -> Unit,
        /** 宽屏右侧面板 (0=窄屏不启用; 见 [AudioPlaySidePanelKind])。 */
        sidePanelWidth: Dp = 0.dp,
        sidePanelVisible: Boolean = false,
        sidePanelKind: AudioPlaySidePanelKind? = null,
        sidePanelSlot: @Composable (AudioPlaySidePanelKind) -> Unit = {},
        /** 点击左侧内容区空白处时回调 (面板打开时点击外部关闭; 窄屏端不传)。 */
        onTapOutsideSidePanel: (() -> Unit)? = null,
        /** 封面长按: 浏览全屏大图 (由 Route 经 navigator.showOverlay 驱动)。 */
        onOpenCover: () -> Unit = {},
    )
}

/**
 * 溢出菜单动作集合 (下沉自 app 端 AudioOverflowMenu)。
 *
 * 各端宿主不再自行实现溢出菜单, 统一由 shared [AudioPlayScreenContent] 渲染,
 * 通过本接口注入回调。
 */
data class AudioPlayOverflowActions(
    val onLogin: () -> Unit,
    val onCopyAudioUrl: () -> Unit,
    val onSetSourceVariable: () -> Unit,
    val onSetBookVariable: () -> Unit,
    val onEditBookSource: () -> Unit,
    val onAddBookmark: () -> Unit,
    val onShowAppLog: () -> Unit,
    /** 是否显示登录项 (取自页面状态, 随书源就绪刷新) */
    val hasLogin: Boolean,
    /** 动态文本辉光开关是否显示 (仅 Android: 该开关会改解码通路, 其余端没有这个取舍) */
    val showGlowToggle: Boolean = false,
    /** 动态文本辉光当前是否开启 */
    val glowEnabled: Boolean = false,
    /** 切换动态文本辉光 */
    val onToggleGlow: () -> Unit = {},
    /** 边缘光效当前是否开启 (四端都可控; 安卓端同样会占住 PCM, 与文本辉光同等) */
    val edgeGlowEnabled: Boolean = true,
    /** 切换边缘光效 */
    val onToggleEdgeGlow: () -> Unit = {},
    /** 本端是否有桌面歌词浮窗落点 (仅 Android/Desktop 接入, 其余端隐藏入口) */
    val showLyricOverlayToggle: Boolean = false,
    /** 本次播放会话的桌面歌词开关是否开启 */
    val lyricOverlayEnabled: Boolean = false,
    /** 切换桌面歌词 (未授权时走可见页面的既有权限通道并保持关) */
    val onToggleLyricOverlay: () -> Unit = {},
    /** 打开歌词外观设置 (iOS/鸿蒙浮窗自身没有设置按钮时由音频页菜单提供) */
    val onOpenLyricOverlayStyle: (() -> Unit)? = null,
    /** 选择本地歌词文件 (仅本地音频书提供; null = 本端/本书不显示该入口) */
    val onPickLrc: (() -> Unit)? = null,
    /** 外部直投音频页: 隐藏依赖书籍/书源的菜单项 */
    val isDirect: Boolean = false,
)

object AudioPlayPlatformProviders {
    @Volatile
    private var impl: AudioPlayPlatformProvider? = null

    fun register(provider: AudioPlayPlatformProvider) {
        impl = provider
    }

    fun getOrNull(): AudioPlayPlatformProvider? = impl
}

class AudioPlayScreenModel : ScreenModel {

    // 自管 scope (ScreenModelStore 调 onCleared 时取消); 异常兜底见 screenModelScope
    private val scope = screenModelScope("音频播放") {
        postEvent(EventBus.AUDIO_LOADING, false)
    }

    /** 本页内容会话绑定所有者: 只在页面目标上装载/取目录, 不动播放侧绑定。 */
    private val pageOwner = Any()

    /** 当前初始化任务: 每页只保留一个, 新 Init 取代并等旧任务真正退休。 */
    private var initJob: Job? = null

    private val _state = MutableStateFlow(AudioPlayUiState())
    val state: StateFlow<AudioPlayUiState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(AudioPlayProgress())
    val progress: StateFlow<AudioPlayProgress> = _progress.asStateFlow()

    init {
        observeAudioEvents()
    }

    /** 订阅音频播放 sticky 事件 */
    private fun observeAudioEvents() {
        // 播放状态: PLAY/PAUSE/STOP/LOADING。只驱动界面显示 —— 共享播放状态由会话写
        // (事件与共享字段两个真源会互相覆盖: sticky 重放的旧事件能把当前状态改回去)
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_STATE).collect { value ->
                if (value is Int) {
                    _state.update { it.copy(isPlaying = value == Status.PLAY) }
                }
            }
        }
        // 副标题 (章节名) + 上下章可用性
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_SUB_TITLE).collect { value ->
                if (value is String) {
                    _state.update {
                        it.copy(
                            subTitle = value,
                            prevEnabled = AudioPlayShared.durChapterIndex > 0,
                            nextEnabled = AudioPlayShared.durChapterIndex <
                                AudioPlayShared.simulatedChapterSize - 1,
                        )
                    }
                }
            }
        }
        // 总时长
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_SIZE).collect { value ->
                if (value is Int) _progress.update { it.copy(durationMs = value) }
            }
        }
        // 播放进度
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_PROGRESS).collect { value ->
                if (value is Int) _progress.update { it.copy(progressMs = value) }
            }
        }
        // 缓冲进度
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_BUFFER_PROGRESS).collect { value ->
                if (value is Int) _progress.update { it.copy(bufferMs = value) }
            }
        }
        // 播放速率
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_SPEED).collect { value ->
                if (value is Float) _state.update { it.copy(speed = value) }
            }
        }
        // 定时分钟
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_DS).collect { value ->
                if (value is Int) _state.update { it.copy(timerMinute = value) }
            }
        }
        // 加载中
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_LOADING).collect { value ->
                if (value is Boolean) _state.update { it.copy(loading = value) }
            }
        }
        // 封面 URL
        scope.launch {
            FlowBus.withSticky(EventBus.AUDIO_COVER).collect { value ->
                if (value is String) _state.update { it.copy(coverUrl = value) }
            }
        }
        // 歌词数据 (StateFlow: 订阅即拿当前值, 不经事件总线, 没有类型擦除与陈旧重放)。
        // 当前高亮行不在此处托管 —— 它是 (歌词, 播放位置) 的派生量, 由 rememberLrcIndex 自适应精准延时调度。
        scope.launch {
            AudioPlayShared.durLrc.collect { lrc ->
                _state.update { it.copy(lrc = lrc) }
            }
        }
        // 播放模式
        scope.launch {
            FlowBus.withSticky(EventBus.PLAY_MODE_CHANGED).collect { value ->
                if (value is AudioPlayShared.PlayMode) {
                    _state.update { it.copy(playMode = value) }
                }
            }
        }
        // 媒体按钮: 收到 true 触发播放/暂停切换 (对照 Activity.observeLiveBus MEDIA_BUTTON)
        scope.launch {
            FlowBus.with(EventBus.MEDIA_BUTTON).collect { value ->
                if (value is Boolean && value) dispatch(AudioPlayUiEvent.TogglePlay)
            }
        }
    }

    // region 路由接纳 (AudioPlayRoute 唯一入口)
    /** 路由接纳的内容身份 (冻结书址+来源, 由路由快照拍下, 即本页唯一的最新请求身份)。 */
    private var acceptedContentKey: BookContentKey? = null

    /** 已接纳的书请求 (目录装载失败时用现有播放钮重装本目标目录)。 */
    private var acceptedRequest: BookRef? = null

    /** 已接纳目标目录装载的业务结果: true = 失败/空目录 (可重试)。 */
    @Volatile
    private var catalogLoadFailed = false

    /** 本目标最新待定位: 目录选章按冻结章址, 外部定位/书签按序号 (目录未就绪时暂存最新一次)。 */
    private var pendingTocSelection: Pair<String, Int>? = null
    private var pendingLocateIndex: Int? = null
    private var pendingLocatePos = 0

    /** 当前直投音频地址 (null = 书籍音频态)。 */
    private var directUrl: String? = null

    /**
     * 路由目标 + 定位接纳。
     *
     * 换书: 冻结内容键、作废旧定位、按本次定位暂存后完整装载 (初始定位同经待定位字段);
     * 同书无定位: 保持当前播放; 同书新定位: 目录已提交则直接定位, 否则暂存最新一次。
     * 非空 [tocSelection] 表示详情目录/目录弹窗章节点击: 按点击时冻结的章址定位。
     */
    suspend fun acceptRouteContent(
        book: BookRef,
        key: BookContentKey,
        chapterIndex: Int?,
        chapterPos: Int?,
        /** 详情页目录章节点击: 章址+章内位置由本页按真实章址提交 */
        tocSelection: ChapterSelection? = null,
    ) {
        directUrl = null
        val locateIndex = chapterIndex?.takeIf { it >= 0 }
        // 目录点击只受理属于本目标书的冻结章址; 别的书的旧点击不改本页
        val toc = tocSelection?.takeIf { it.bookKey == key }
        val tocUrl = toc?.chapterUrl
        val tocPos = toc?.position ?: 0
        if (acceptedContentKey == key && locateIndex == null && tocUrl == null) return
        val replaceTarget = acceptedContentKey != key
        acceptedContentKey = key
        pendingTocSelection = tocUrl?.let { it to tocPos }
        pendingLocateIndex = locateIndex
        pendingLocatePos = if (locateIndex != null) chapterPos ?: 0 else 0
        // 页面自己的绑定: 目录/详情返回按本页目标取会话, 与播放侧绑定互不影响
        BookSessionStore.bind(pageOwner, book)
        val catalogReady = isCatalogReadyFor(key)
        if (replaceTarget || (tocUrl != null && !catalogReady)) {
            acceptedRequest = book
            catalogLoadFailed = false
            dispatch(AudioPlayUiEvent.Init(book, replaceContent = replaceTarget))
            return
        }
        if (tocUrl != null) {
            // 目录就绪: 本次直接施加, 清掉暂存 (避免后续初始化重放旧选择)
            pendingTocSelection = null
            selectTocChapterInternal(tocUrl, tocPos)
            return
        }
        takePendingLocate()?.let { (index, pos) -> applyLocate(index, pos) }
    }

    /** 当前页接纳的内容是否就是 [book] (换源/编辑后的导航种子跟随判定)。 */
    fun isAcceptedContent(book: Book): Boolean =
        acceptedContentKey == BookContentKey(book.bookUrl, book.origin)

    /** 目录已在本目标上提交 (数据归属按冻结内容键 + 当前已接纳身份)。 */
    private fun isCatalogReadyFor(key: BookContentKey): Boolean =
        AudioPlayShared.acceptedIdentity == key &&
            !AudioPlayShared.chapterList.isNullOrEmpty()

    /** 取本目标最新待定位序号并清空 (目录已就绪时才调用)。 */
    private fun takePendingLocate(): Pair<Int, Int>? {
        val index = pendingLocateIndex ?: return null
        pendingLocateIndex = null
        return index to pendingLocatePos
    }

    /** 外部定位/书签序号路径: 切章跳转 / 仅位置调整。 */
    private fun applyLocate(index: Int, pos: Int) {
        when {
            index != AudioPlayShared.durChapterIndex -> AudioPlayShared.skipTo(index, pos)
            pos != AudioPlayShared.durChapterPos -> AudioPlayShared.adjustProgress(pos)
        }
    }

    /**
     * 目录选章 (宽窄屏面板/弹窗与详情返回同一入口): 章址在点击时冻结, 只按真实章址定位。
     *
     * 章址不在当前目标目录时拒绝本次选择 (不退回旧序号), 写库失败沿既有提示/日志通道。
     * @return false = 本次选择被拒绝或写库失败 (宽屏/窄屏据此决定是否关闭目录)
     */
    suspend fun selectTocChapter(chapterUrl: String, pos: Int): Boolean =
        selectTocChapterInternal(chapterUrl, pos)

    private suspend fun selectTocChapterInternal(chapterUrl: String, pos: Int): Boolean {
        val accepted = try {
            AudioPlayShared.selectChapter(chapterUrl, pos)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("提交选章进度失败\n${e.message}", e)
            Toasters.get().toast("提交选章进度失败: ${e.message}")
            return false
        }
        if (!accepted) AppLog.put("目录选章: 章址不在当前目录\n$chapterUrl")
        return accepted
    }

    /**
     * 接纳外部直投音频 (无书、不查书源、不落进度): 换掉原书籍内容, 地址直接交播放会话。
     *
     * 同地址重入只刷新标题, 不重起播 (与书籍音频页的同内容重入同一口径)。
     */
    fun acceptDirect(route: AppRoute.AudioDirect) {
        if (directUrl == route.url) {
            _state.update { it.copy(title = route.displayTitle) }
            return
        }
        directUrl = route.url
        // 与书籍目标交接同一顺序: 先捕获旧书最后进度 → 旧初始化退休 → 落库 → 接纳直投 → 起播
        val handoffSnapshot = AudioPlayShared.progressSnapshot(forHandoff = true)
        val previousInit = initJob
        initJob = scope.launch {
            previousInit?.cancel()
            previousInit?.join()
            if (handoffSnapshot != null) {
                withContext(NonCancellable) { AudioPlayShared.saveReadSnapshot(handoffSnapshot) }
            }
            withContext(mainDispatcher) {
                ensureActive()
                acceptedContentKey = null
                acceptedRequest = null
                catalogLoadFailed = false
                pendingTocSelection = null
                pendingLocateIndex = null
                // 直投无书: 页面绑定不再指向任何目标 (播放侧绑定由直投接纳内解绑)
                BookSessionStore.release(pageOwner)
                AudioPlayShared.beginDirectContent(route.url, route.displayTitle)
                _state.value = AudioPlayUiState(
                    title = route.displayTitle,
                    inShelf = false,
                    loading = true,
                    prevEnabled = false,
                    nextEnabled = false,
                    isDirect = true,
                )
            }
            AudioPlayShared.play()
        }
    }
    // endregion

    fun dispatch(event: AudioPlayUiEvent) {
        when (event) {
            is AudioPlayUiEvent.Init -> {
                // 换书/首次装载: 先接通内容会话并拉目录 (旧初始化先退休), 再由会话工作副本接管;
                // 目录到货后施加本目标最新待定位, 最后按播放态决定起播或保持。
                val incoming = event.book.asBook()
                val previousInitJob = initJob
                previousInitJob?.cancel()
                initJob = scope.launch {
                    previousInitJob?.join()
                    withContext(mainDispatcher) {
                        ensureActive()
                        _state.update { it.copy(title = incoming.name, loading = true) }
                    }
                    postEvent(EventBus.AUDIO_LOADING, true)
                    val payload = try {
                        // 媒体停播/换绑等平台动作在主线程执行 (与切章/停播同线程口径);
                        // 目录装载在会话内部自行切 IO, 不在主线程阻塞
                        withContext(mainDispatcher) { AudioPlayShared.openPlayback(event.book) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        withContext(mainDispatcher) {
                            ensureActive()
                            // 失败旧任务不接管: 已被后来的请求/解绑取代时直接收场
                            if (acceptedContentKey != event.book.contentKey) return@withContext
                            catalogLoadFailed = true
                            postEvent(EventBus.AUDIO_LOADING, false)
                            AppLog.put("加载书籍失败\n${e.message}", e)
                            Toasters.get().toast("获取目录失败: ${e.message}")
                        }
                        return@launch
                    }
                    // 装载期间已被后来的播放请求/解绑接管: 本任务不得再改 UI 或起播
                    val loaded = payload ?: return@launch
                    withContext(mainDispatcher) {
                        ensureActive()
                        catalogLoadFailed = false
                        _state.update {
                            it.copy(
                                title = loaded.book.name,
                                inShelf = AudioPlayShared.inBookshelf,
                                prevEnabled = AudioPlayShared.durChapterIndex > 0,
                                nextEnabled = AudioPlayShared.durChapterIndex <
                                    AudioPlayShared.simulatedChapterSize - 1,
                            ).withSourceEntries()
                        }
                        if (event.replaceContent) {
                            // 新书立即以书籍默认封面占位, 覆盖 sticky 旧书封面残留; 就绪后 musicCover 再覆盖
                            loaded.book.audioCoverFallback()?.let {
                                postEvent(EventBus.AUDIO_COVER, it)
                            }
                        }
                        // 目录到货: 施加本目标最新待定位 (章址优先, 其次外部序号)
                        val toc = pendingTocSelection
                        val locateIndex = pendingLocateIndex
                        val locatePos = pendingLocatePos
                        pendingTocSelection = null
                        pendingLocateIndex = null
                        pendingLocatePos = 0
                        if (toc != null) {
                            // 选章自己会切章/重开/定位 (异常沿既有提示通道)
                            selectTocChapterInternal(toc.first, toc.second)
                        } else if (locateIndex != null) {
                            applyLocate(locateIndex, locatePos)
                        }
                        postEvent(EventBus.AUDIO_LOADING, false)
                        // 按播放态起播: 选章路径已切章/重开时直链已在装载, 这里按目录守卫去重
                        // (同章同址重复装载被 ChapterLoadingGuard 拦下), 被拒绝的选章也回到当前章
                        if (AudioPlayShared.status == Status.STOP) {
                            AudioPlayShared.loadOrUpPlayUrl()
                        }
                    }
                    // 同步云端进度: 挂本次初始化的子任务, 被新初始化取代时随之取消, 旧云结果不能改新书
                    if (AudioPlayShared.inBookshelf) {
                        launch {
                            AppWebDavShared.syncProgress(
                                book = loaded.book,
                                manual = false,
                                onNewProgress = { progress ->
                                    if (AudioPlayShared.book?.bookUrl == loaded.book.bookUrl &&
                                        progress.durChapterIndex <
                                        loaded.book.simulatedTotalChapterNum()
                                    ) {
                                        AudioPlayShared.setProgress(progress)
                                        Toasters.get().toast("已同步最新音频播放进度")
                                    }
                                },
                            )
                        }
                    }
                }
            }

            AudioPlayUiEvent.TogglePlay -> {
                // 对照 viewModel.togglePlay: PLAY→pause / PAUSE→resume / else→载入；
                // 已接纳目标目录未提交且初始化在飞时不发第二次目录/URL 装载;
                // 目录装载失败且无在飞初始化时用播放钮显式重装本目标目录 (不经路由同键去重)
                when (AudioPlayShared.status) {
                    Status.PLAY -> AudioPlayShared.pause()
                    Status.PAUSE -> AudioPlayShared.resume()
                    else -> {
                        val request = acceptedRequest
                        val catalogPending = acceptedContentKey?.let { !isCatalogReadyFor(it) } == true
                        if (catalogPending && initJob?.isActive == true) {
                            // 当前目标目录仍在装: 不再发第二次目录/URL 装载
                        } else if (catalogLoadFailed && request != null && initJob?.isActive != true) {
                            dispatch(AudioPlayUiEvent.Init(request, replaceContent = true))
                        } else {
                            AudioPlayShared.loadOrUpPlayUrl()
                        }
                    }
                }
            }

            AudioPlayUiEvent.Prev -> AudioPlayShared.prev()

            AudioPlayUiEvent.Next -> AudioPlayShared.next()

            AudioPlayUiEvent.ChangePlayMode -> AudioPlayShared.changePlayMode()

            is AudioPlayUiEvent.Seek -> AudioPlayShared.adjustProgress(event.positionMs)

            is AudioPlayUiEvent.SetTimer -> AudioPlayShared.setTimer(event.minute)

            is AudioPlayUiEvent.SetSpeed -> AudioPlayShared.adjustSpeed(event.speed)

            // adjustProgress + PAUSE 时 resume
            is AudioPlayUiEvent.LrcClick -> {
                AudioPlayShared.adjustProgress(event.time)
                if (AudioPlayShared.status == Status.PAUSE) AudioPlayShared.resume()
                // 跳转目标随跳转信号一并发布, 歌词调度当帧即按目标位置重定位
            }

            AudioPlayUiEvent.CoverClick -> _state.update { it.copy(coverVisible = false) }

            // 换源后书源已切换, 登录/评论入口显隐一并刷新
            is AudioPlayUiEvent.UpdateInShelf -> _state.update {
                it.copy(inShelf = event.inShelf).withSourceEntries()
            }

            // 详情页返回后书名/书源可能已改: 用最新会话快照刷新展示字段, 不重启动装载
            is AudioPlayUiEvent.UpdateBook -> _state.update {
                it.copy(title = event.book.name).withSourceEntries()
            }
        }
    }

    /**
     * 书源相关入口显隐 (登录/评论) 同源计算: 两处一起随当前书源刷新。
     */
    private fun AudioPlayUiState.withSourceEntries(): AudioPlayUiState {
        val source = AudioPlayShared.bookSource
        return copy(
            hasLogin = source?.hasLogin() == true,
            hasReview = source?.reviewRule?.reviewUrl.isNullOrBlank() == false,
        )
    }

    /**
     * 确保页面目标目录就绪 (打开目录弹窗前调用): 目录装载归内容会话 (内存 → 本地库 → 回源),
     * 与播放侧同一份数据, 不在页面里另拼装载链。
     */
    suspend fun ensureChapterList(book: Book): List<BookChapter> {
        val key = BookContentKey(book.bookUrl, book.origin)
        AudioPlayShared.chapterList?.takeIf {
            AudioPlayShared.acceptedIdentity == key && it.isNotEmpty()
        }?.let { return it }
        val session = BookSessionStore.bind(pageOwner, book.toRouteRef())
        return try {
            session.ensureChapterList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("加载目录失败\n${e.message}", e)
            emptyList()
        }
    }

    override fun onPreRemoved() {
        // 导航 pop 动画开始前先落库音频进度 (对照原版返回键按下即保存): 不等动画播完后的
        // retain → onCleared; 音频后台继续播时此处存的是退出界面瞬间进度, onCleared 的
        // saveRead 幂等再存一次无害, 书架 150ms 兜底重查读到的已是新进度
        if (AudioPlayShared.inBookshelf) {
            AudioPlayShared.book?.let { AudioPlayShared.saveRead() }
        }
    }

    override fun onCleared() {
        // 退出前固定实际已生效目标的进度快照
        val snapshot = AudioPlayShared.progressSnapshot()
        val status = AudioPlayShared.status
        // 先取消本页初始化/加载任务: 取消中的旧请求在 openPlayback 内自行清理绑定,
        // 不会在下面解绑之后又把内容绑回来
        scope.cancel()
        // status != PLAY 即停止 (含 LOADING, 否则后台继续加载可能自动开播)
        if (status != Status.PLAY) {
            AudioPlayShared.stop()
        }
        // 在书架时把固定快照交本地保存尾, 再上传 WebDav (走进程级 scope, 不随 VM 取消)
        if (AudioPlayShared.inBookshelf && snapshot != null) {
            Coroutine.async {
                // 退出最终落库: 很小的不可取消段 (只写库), 之后才上云
                withContext(NonCancellable) { AudioPlayShared.saveReadSnapshot(snapshot) }
                AppWebDavShared.syncProgress(book = snapshot.book, manual = false)
            }.onError {
                AppLog.put("上传音频进度失败\n${it.message}", it)
            }
        }
        // 页面退出只释放本页绑定: 播放侧绑定归音频会话寿命, 后台继续播的 A 书不受影响
        BookSessionStore.release(pageOwner)
        // 仅浏览/起播失败/暂停退出 (非在播) 不把播放侧内容绑定永久留给无媒体的页面
        if (status != Status.PLAY) AudioPlayShared.releasePlayback()
    }
}

/**
 * 音频播放页 UI 状态 (对照 [AudioPlayScreenContent] 同名参数)。
 *
 * 歌词只托管数据 ([lrc]); 当前高亮行由 [rememberLrcIndex] 自适应精准延时派生, 配色由
 * [rememberAudioCoverPalette] 从封面取色, 都不进本状态。
 */
/**
 * 播放进度子状态: 位置、缓冲、时长三项。
 *
 * 三项都是"进度区"这一一个使用域的量, 单独成流后只有进度区订阅,
 * 标题/菜单/背景等不再随播放心跳重新经过整页组装。
 */
data class AudioPlayProgress(
    val progressMs: Int = 0,
    val bufferMs: Int = 0,
    val durationMs: Int = 0,
)

data class AudioPlayUiState(
    val title: String = "",
    val subTitle: String = "",
    val coverUrl: String? = null,
    val coverVisible: Boolean = true,
    val timerMinute: Int = 0,
    val speed: Float = 1f,
    val isPlaying: Boolean = false,
    val loading: Boolean = false,
    val playMode: AudioPlayShared.PlayMode = AudioPlayShared.PlayMode.LIST_END_STOP,
    val prevEnabled: Boolean = true,
    val nextEnabled: Boolean = true,
    val lrc: Lrc? = null,
    /** 是否在书架中 (退出时若 false 弹加书架确认) */
    val inShelf: Boolean = true,
    /** 书源是否配置了评论规则 (reviewUrl 判空, 决定右上角评论入口显隐) */
    val hasReview: Boolean = false,
    /** 书源是否配置了登录入口 (loginUrl/loginUi 非空, 决定右上角登录项显隐) */
    val hasLogin: Boolean = false,
    /** 外部直投音频页 (无书: 隐藏目录/书签/书源等入口) */
    val isDirect: Boolean = false,
)

/** 音频播放 UI 事件 (对照 [AudioPlayScreenContent] onXxx 回调) */
sealed interface AudioPlayUiEvent {
    /** 初始化书籍 (标题与目录装载; 定位经接纳入口的待定位字段施加) */
    data class Init(
        val book: BookRef,
        /** 完整换内容 (冻结身份含来源变化): 用书籍默认封面占位, 同内容重入保持现有封面 */
        val replaceContent: Boolean = false,
    ) : AudioPlayUiEvent

    /** 播放/暂停切换 (对照 onTogglePlay) */
    object TogglePlay : AudioPlayUiEvent

    /** 上一章 (对照 onPrev) */
    object Prev : AudioPlayUiEvent

    /** 下一章 (对照 onNext) */
    object Next : AudioPlayUiEvent

    /** 切换播放模式 (对照 onChangePlayMode) */
    object ChangePlayMode : AudioPlayUiEvent

    /** 进度跳转 (对照 onSeek) */
    data class Seek(val positionMs: Int) : AudioPlayUiEvent

    /** 设定定时 (对照 onSetTimer) */
    data class SetTimer(val minute: Int) : AudioPlayUiEvent

    /** 设定倍速 (对照 onSetSpeed) */
    data class SetSpeed(val speed: Float) : AudioPlayUiEvent

    /** 歌词点击跳播 (对照 onLrcClick: adjustProgress + PAUSE 时 resume) */
    data class LrcClick(val time: Int) : AudioPlayUiEvent

    /** 封面点击隐藏 (对照 onCoverClick) */
    object CoverClick : AudioPlayUiEvent

    /** 更新书架状态 (对照 Activity 上架/下架后回写 inBookshelf) */
    data class UpdateInShelf(val inShelf: Boolean) : AudioPlayUiEvent

    /** 详情页返回后刷新书名/书源 (不重启动装载) */
    data class UpdateBook(val book: Book) : AudioPlayUiEvent
}
