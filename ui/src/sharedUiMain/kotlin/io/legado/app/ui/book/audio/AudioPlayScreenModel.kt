package io.legado.app.ui.book.audio

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.Status
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.TocHandoffConsumer
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.chapter.SelectionCommitResult
import io.legado.app.model.Lrc
import io.legado.app.model.audioCoverFallback
import io.legado.app.model.chapter.ChapterProgressSnapshot
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.FlowBus
import io.legado.app.utils.postEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

    private companion object {
        /** 目录回源拉取超时 (防止挂起阻塞初始化)。 */
        const val DIRECTORY_FETCH_TIMEOUT_MS = 30_000L
    }

    // 自管 scope (ScreenModelStore 调 onCleared 时取消); 异常兜底见 screenModelScope
    private val scope = screenModelScope("音频播放") {
        postEvent(EventBus.AUDIO_LOADING, false)
    }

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

    // region 路由接纳 (AudioPlayRoute 唯一入口; 定位一律在目录提交后施加)
    /** 路由接纳的内容身份 (冻结书址+来源, 由路由快照拍下, 即本页唯一的最新请求身份)。 */
    private var acceptedContentKey: BookContentKey? = null

    /** 已接纳的书请求 (目录装载失败时用现有播放钮重装本目标目录)。 */
    private var acceptedRequest: BookRef? = null

    /** 已接纳目标目录装载的业务结果: true = 失败/空目录 (可重试)。 */
    @Volatile
    private var catalogLoadFailed = false

    /** 本目标最新待定位 (目录未就绪时暂存, 到齐后取最新一次施加)。 */
    private var pendingLocateIndex: Int? = null
    private var pendingLocatePos = 0


    /** 当前直投音频地址 (null = 书籍音频态)。 */
    private var directUrl: String? = null

    /** 详情页目录选章交接门禁 (每实例独立, 不同目标页互不吞请求)。 */
    private val tocHandoffConsumer = TocHandoffConsumer()

    /** 详情页目录选章交接: 新代次才读固定槽 (读取即删), 同内容键才交出选中章位。 */
    fun takeTocHandoff(handoff: Long, key: BookContentKey): Pair<Int, Int>? =
        tocHandoffConsumer.take(handoff, key)

    /**
     * 路由目标 + 定位接纳。
     *
     * 换书: 冻结内容键、作废旧定位、按本次定位暂存后完整装载 (初始定位同经待定位字段)；
     * 同书无定位: 保持当前播放; 同书新定位: 目录已提交则直接定位, 否则暂存最新一次。
     * 非空 [tocGeneration] 表示详情目录选章：实际同章保持原位，异章先保存再定位。
     */
    suspend fun acceptRouteContent(
        book: BookRef,
        key: BookContentKey,
        chapterIndex: Int?,
        chapterPos: Int?,
        /** 本次目录选章的交接代次 (fresh 固定槽消费成功才有值; 请求身份, 非持久化) */
        tocGeneration: Long? = null,
    ) {
        directUrl = null
        val locateIndex = chapterIndex?.takeIf { it >= 0 }
        val locatePos = if (locateIndex != null) chapterPos ?: 0 else 0
        val replaceTarget = acceptedContentKey != key
        if (!replaceTarget && locateIndex == null) return
        AudioPlayShared.progressGate().withLockBlocking {
            acceptedContentKey = key
            AudioPlayShared.tocRequestGeneration = tocGeneration
            pendingLocateIndex = locateIndex
            pendingLocatePos = locatePos
            pendingLocateGeneration = tocGeneration
        }
        val catalogReady = locateIndex != null && isCatalogReadyFor(key) &&
            locateIndex in AudioPlayShared.chapterList.orEmpty().indices
        if (replaceTarget || (tocGeneration != null && !catalogReady)) {
            acceptedRequest = book
            catalogLoadFailed = false
            dispatch(
                AudioPlayUiEvent.Init(
                    book, replaceContent = true,
                    tocCommit = locateIndex?.takeIf { tocGeneration != null }?.let { it to locatePos },
                    tocGeneration = tocGeneration,
                )
            )
            return
        }
        if (catalogReady && tocGeneration != null) {
            // 目录选章: 门禁内一次性线性化 (取代零写/同章零写), 提交成功才施加既有定位
            val commitGeneration = tocGeneration
            scope.launch {
                when (val committed = AudioPlayShared.commitTocSelection(
                    book.asBook().bookUrl, locateIndex, locatePos, commitGeneration,
                )) {
                    SelectionCommitResult.Committed -> {
                        currentCoroutineContext().ensureActive()
                        AudioPlayShared.skipTo(locateIndex, locatePos, commitGeneration)
                        if (pendingLocateGeneration == commitGeneration) {
                            pendingLocateIndex = null
                            pendingLocatePos = 0
                            pendingLocateGeneration = null
                        }
                    }
                    is SelectionCommitResult.SameChapter -> {
                        if (pendingLocateGeneration == commitGeneration) {
                            pendingLocateIndex = null
                            pendingLocatePos = 0
                            pendingLocateGeneration = null
                        }
                        book.asBook().let {
                            it.durChapterIndex = committed.actual.index
                            it.durChapterPos = committed.actual.pos ?: it.durChapterPos
                        }
                    }
                    SelectionCommitResult.Superseded -> {
                        if (pendingLocateGeneration == commitGeneration) {
                            pendingLocateIndex = null
                            pendingLocateGeneration = null
                        }
                    }
                    is SelectionCommitResult.Failed -> {
                        AppLog.put("提交选章进度失败\n${committed.error.message}", committed.error)
                        Toasters.get().toast("提交选章进度失败: ${committed.error.message}")
                    }
                }
            }
        } else if (catalogReady) {
            takePendingLocate()?.let { (index, pos, fromToc) ->
                applyLocate(index, pos, fromToc)
            }
        }
    }

    /** 本书当前实际活动章 (READY 会话 + 活动地址 + 目录映射) 是否就是 [index]。 */
    /** pending 目录定位所属请求的交接代次 (重试装载核验用; 消费/作废时清空)。 */
    private var pendingLocateGeneration: Long? = null

    /** 目录已在本目标上提交 (数据归属按冻结内容键 + 当前已装载书址, 不看加载态)。 */
    private fun isCatalogReadyFor(key: BookContentKey): Boolean =
        AudioPlayShared.chapterList.orEmpty().isNotEmpty() &&
            AudioPlayShared.book?.let { BookContentKey(it.bookUrl, it.origin) } == key

    /** 取本目标最新待定位并清空 (目录已就绪时才调用)。 */
    private fun takePendingLocate(): Triple<Int, Int, Boolean>? {
        val fromToc = pendingLocateGeneration != null
        pendingLocateGeneration = null
        val index = pendingLocateIndex ?: return null
        pendingLocateIndex = null
        return Triple(index, pendingLocatePos, fromToc)
    }

    /** 现有轻量定位路径: 切章跳转 / 仅位置调整; READY 真同章已在接纳入口去重,
     *  提交后的目录选章即使章号与预置值相等也实际启动 (不把预置数字当 no-op)。
     *  [expectedGeneration] 非空时由 skipTo 在门禁段内原子认领施加资格。 */
    private fun applyLocate(index: Int, pos: Int, fromToc: Boolean, expectedGeneration: Long? = null) {
        when {
            index != AudioPlayShared.durChapterIndex ->
                AudioPlayShared.skipTo(index, pos, expectedGeneration)
            fromToc -> AudioPlayShared.skipTo(index, pos, expectedGeneration)
            pos != AudioPlayShared.durChapterPos -> AudioPlayShared.adjustProgress(pos)
        }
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
        // 直投替换在退休前先关闭旧书普通写权与待执行的选章; 交接票据仍完成最后保存。
        AudioPlayShared.invalidateProgressWrite(retireTocSelection = true)
        previousInit?.cancel()
        initJob = scope.launch {
            previousInit?.join()
            if (handoffSnapshot != null) {
                withContext(NonCancellable) {
                    AudioPlayShared.saveReadSnapshot(handoffSnapshot)
                }
            }
            withContext(mainDispatcher) {
                ensureActive()
                acceptedContentKey = null
                acceptedRequest = null
                catalogLoadFailed = false
                pendingLocateIndex = null
                pendingLocateGeneration = null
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
                // 对照原版 AudioPlayViewModel.initData: upBook(挂起等目录齐, 在架且来自搜索/发现
                // 列表的书并回库里那本) → 设 chapterList → upData/resetData →
                // if (status == STOP) loadOrUpPlayUrl。
                // 目录必须先于 resetData 就位, 否则 upDurChapter 拿不到 durChapter,
                // AudioPlayManager.loadPlayUrl 会静默 return 而界面死在"数据加载中"。
                // 换书交接 (S1): 旧音频书仍是实际生效内容时固定它的进度快照, 交进程级作用域保存;
                // 同书同源只重新进入/定位, 不在此保存。新书初始化 join 这次保存后才读进度。
                val incoming = event.book.asBook()
                val isSearchBook = event.book is BookRef.Search
                // 本目标冻结内容键 (接纳入口已落账; 决定定位归属与待定位施加)
                val routeKey = acceptedContentKey
                // 请求身份: 路由冻结键 (无键时按请求书快照)
                val requestKey = routeKey ?: BookContentKey(incoming.bookUrl, incoming.origin)
                // 已有单例内容属于同一冻结键时不重置媒体; 失败目录/新目标走完整换内容
                val replaceContent = event.replaceContent &&
                    AudioPlayShared.acceptedIdentity != requestKey
                // 交接归属取自旧『实际已就绪身份』; 章只按冻结 URL 回当前目录定位
                val readyIdentity = AudioPlayShared.readyIdentity
                val readyAttempt = AudioPlayShared.readyAttemptIdentity
                val readyUrl = AudioPlayShared.readyChapterUrlIdentity
                val handoffSnapshot = if (replaceContent && readyIdentity != null &&
                    readyIdentity != requestKey && readyUrl != null && readyAttempt != null
                ) {
                    val readyChapterUrl = readyUrl
                    AudioPlayShared.progressSnapshotState(bypassSelection = true) { ticket ->
                        if (AudioPlayShared.progressDetached) return@progressSnapshotState null
                        AudioPlayShared.book
                            ?.takeIf { readyIdentity.bookUrl == it.bookUrl }
                            ?.let { previous ->
                                val chapter = AudioPlayShared.chapterList
                                    ?.firstOrNull { it.url == readyChapterUrl }
                                if (chapter == null ||
                                    chapter.index != AudioPlayShared.durChapterIndex ||
                                    AudioPlayShared.activeChapterUrl != readyChapterUrl
                                ) {
                                    null
                                } else ChapterProgressSnapshot(
                                    book = previous,
                                    durChapterIndex = chapter.index,
                                    durChapterPos = AudioPlayShared.durChapterPos,
                                    chapter = chapter,
                                    chapterUrl = readyChapterUrl,
                                    stillCurrent = { !AudioPlayShared.progressDetached },
                                    writeTicket = ticket,
                                )
                            }
                    }
                } else {
                    null
                }
                val previousInitJob = initJob
                // 换内容时先关闭旧普通写权; 交接票据仍完成旧内容最后保存。
                if (replaceContent) AudioPlayShared.invalidateProgressWrite()
                previousInitJob?.cancel()
                initJob = scope.launch {
                    // 1) 旧初始化真正退休 (含其在飞装载/挂起云拉取)
                    previousInitJob?.join()
                    // 2) 最后一次进度快照落库: 很小的不可取消段, 内部切 IO; 网络不进本段
                    if (handoffSnapshot != null) {
                        withContext(NonCancellable) {
                            AudioPlayShared.saveReadSnapshot(handoffSnapshot)
                        }
                    }
                    // 目录选章进度提交: 旧内容保存与退休完成后、新书装载前——owner 门禁
                    // 临界段 (退休旧采样+冻结选定地址+await 两列 PATCH, 失败同门禁恢复旧采样
                    // 后沿既有错误通道); 提交前/后按 fresh 代次核验仍是最新请求
                    val chainGeneration = event.tocGeneration
                    event.tocCommit?.let { (commitIndex, commitPos) ->
                        when (val committed = AudioPlayShared.commitTocSelection(
                            incoming.bookUrl, commitIndex, commitPos, chainGeneration,
                            isNewContent = replaceContent,
                        )) {
                            SelectionCommitResult.Superseded -> return@launch
                            is SelectionCommitResult.Failed -> {
                                ensureActive()
                                withContext(mainDispatcher) {
                                    if (routeKey != null && acceptedContentKey != routeKey) return@withContext
                                    AppLog.put("提交选章进度失败\n${committed.error.message}", committed.error)
                                    catalogLoadFailed = true
                                    postEvent(EventBus.AUDIO_LOADING, false)
                                    Toasters.get().toast("提交选章进度失败: ${committed.error.message}")
                                }
                                return@launch
                            }
                            is SelectionCommitResult.SameChapter -> {
                                AudioPlayShared.progressGate().withLockBlocking {
                                    if (AudioPlayShared.tocRequestGeneration == chainGeneration) {
                                        incoming.durChapterIndex = committed.actual.index
                                        committed.actual.pos?.let { incoming.durChapterPos = it }
                                        takePendingLocate()
                                    }
                                }
                                return@launch
                            }
                            SelectionCommitResult.Committed -> {}
                        }
                        AudioPlayShared.progressGate().withLockBlocking {
                            if (pendingLocateGeneration == chainGeneration) {
                                pendingLocateGeneration = null
                            }
                        }
                    }
                    // 3) Main 卸旧 A (纯内存, 只停媒体, 不碰服务) — 在任何 B 网络/DB 读取之前
                    if (replaceContent) {
                        withContext(mainDispatcher) {
                            ensureActive()
                            if (routeKey != null && acceptedContentKey != routeKey) return@withContext
                            AudioPlayShared.beginContentSwitch(incoming)
                            _state.update {
                                it.copy(
                                    title = incoming.name,
                                    inShelf = false,
                                    prevEnabled = false,
                                    nextEnabled = false,
                                )
                            }
                            postEvent(EventBus.AUDIO_LOADING, true)
                        }
                    }
                    var failure: Throwable? = null
                    // 2) IO: 对账书源 + 拉目录 + 章数 (同步 DB/网络全在这里)
                    val prepared = withContext(IoDispatcher) {
                        try {
                            val payload = withTimeoutOrNull(DIRECTORY_FETCH_TIMEOUT_MS) {
                                BookChapterLoader.upBook(
                                    incoming,
                                    isSearchBook = isSearchBook,
                                )
                            }
                            val book = payload?.book
                                ?: BookChapterLoader.resolveShelfBook(incoming, isSearchBook)
                            val source = payload?.source ?: AudioPlayShared.bookSourceOf(book)
                            Triple(book, source, payload?.chapterList.orEmpty())
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            ensureActive()
                            if (routeKey != null && acceptedContentKey != routeKey) {
                                return@withContext null
                            }
                            failure = e
                            AppLog.put("加载书籍失败\n${e.message}", e)
                            null
                        }
                    }
                    val preparedContent = prepared
                    if (preparedContent == null) {
                        // 装载失败 (非取消): Main 核权后按本次请求反馈真实错误, 不接纳空书
                        withContext(mainDispatcher) {
                            ensureActive()
                            if (routeKey != null && acceptedContentKey != routeKey) return@withContext
                            catalogLoadFailed = true
                            postEvent(EventBus.AUDIO_LOADING, false)
                            Toasters.get().toast(
                                failure?.message?.let { "获取目录失败: $it" } ?: "获取目录失败"
                            )
                        }
                        return@launch
                    }
                    val book = preparedContent.first
                    val loadedSource = preparedContent.second
                    val list = preparedContent.third
                    // 3) Main 核权后成组接纳 (无 DB/文件 IO); 目录没有就不接纳, 不拿空目录静默 play
                    val accepted = withContext(mainDispatcher) {
                        ensureActive()
                        if (routeKey != null && acceptedContentKey != routeKey) return@withContext false
                        if (list.isEmpty()) {
                            catalogLoadFailed = true
                            postEvent(EventBus.AUDIO_LOADING, false)
                            Toasters.get().toast(
                                failure?.message?.let { "获取目录失败: $it" } ?: "获取目录失败"
                            )
                            return@withContext false
                        }
                        catalogLoadFailed = false
                        AudioPlayShared.acceptContent(requestKey)
                        AudioPlayShared.bookSource = loadedSource
                        AudioPlayShared.inBookshelf = !book.isNotShelf
                        if (replaceContent) {
                            // 目录与书籍身份一起在 resetData 的 owner 门禁内发布
                            AudioPlayShared.resetData(book, loadedSource, loadedChapterList = list)
                            // 新书立即以书籍默认封面占位, 覆盖 sticky 旧书封面残留; 就绪后 musicCover 再覆盖
                            book.audioCoverFallback()?.let {
                                postEvent(EventBus.AUDIO_COVER, it)
                            }
                        } else {
                            // 同内容重入: 目录更新走同一 owner 门禁; 计数不提前重算,
                            // upData 判定时 chapterSize/durChapter 仍是旧事实;
                            AudioPlayShared.applyLoadedChapterList(list)
                            // 显式定位先成为有效目标进判定, 无定位/越界保持实时位置, 末尾仍由 pendingLocate 施加
                            val locateLimit = if (book.readSimulating()) {
                                book.simulatedTotalChapterNum()
                            } else {
                                list.size
                            }
                            val locateIndex = pendingLocateIndex?.takeIf { it in 0..<locateLimit }
                            book.durChapterIndex = locateIndex ?: AudioPlayShared.durChapterIndex
                            book.durChapterPos = if (locateIndex != null) {
                                pendingLocatePos
                            } else {
                                AudioPlayShared.durChapterPos
                            }
                            AudioPlayShared.upData(book, loadedSource)
                            AudioPlayShared.updateChapterList(list)
                        }
                        _state.update {
                            it.copy(
                                title = book.name,
                                inShelf = AudioPlayShared.inBookshelf,
                                prevEnabled = AudioPlayShared.durChapterIndex > 0,
                                nextEnabled = AudioPlayShared.durChapterIndex <
                                    AudioPlayShared.simulatedChapterSize - 1,
                            ).withSourceEntries()
                        }
                        if (AudioPlayShared.status == Status.STOP) {
                            postEvent(EventBus.AUDIO_LOADING, false)
                            AudioPlayShared.loadOrUpPlayUrl()
                        }
                        true
                    }
                    if (!accepted) return@launch
                    // 同步云端进度: 挂本次初始化的子任务, 被新初始化取代时随之取消, 旧云结果不能改新书
                    if (AudioPlayShared.inBookshelf) {
                        launch {
                            AppWebDavShared.syncProgress(
                                book = book,
                                manual = false,
                                onNewProgress = { progress ->
                                    if (AudioPlayShared.book?.bookUrl == book.bookUrl &&
                                        progress.durChapterIndex < book.simulatedTotalChapterNum()
                                    ) {
                                        AudioPlayShared.setProgress(progress)
                                        Toasters.get().toast("已同步最新音频播放进度")
                                    }
                                }
                            )
                        }
                    }
                    // 书签/路由定位: 目录已提交且本目标仍是当前内容时, 取最新一次待定位施加
                    // (初始定位与后到的同书定位走同一字段; 被新初始化取代后不施加)
                    if (routeKey != null && acceptedContentKey == routeKey) {
                        val pendingToc = pendingLocateGeneration != null && pendingLocateIndex != null
                        if (pendingToc) {
                            // 目录选章: 本 owner 任务内门禁临界段一次性线性化; 重试载荷核验
                            // pending 所属代次仍是最新 (被更新选择取代则零写退出)
                            val commitIndex = pendingLocateIndex ?: return@launch
                            val commitGeneration = pendingLocateGeneration ?: return@launch
                            when (val committed = AudioPlayShared.commitTocSelection(
                                book.bookUrl, commitIndex, pendingLocatePos, commitGeneration,
                            )) {
                                SelectionCommitResult.Committed -> {}
                                is SelectionCommitResult.SameChapter, SelectionCommitResult.Superseded -> return@launch
                                is SelectionCommitResult.Failed -> {
                                    AppLog.put("提交选章进度失败\n${committed.error.message}", committed.error)
                                    Toasters.get().toast("提交选章进度失败: ${committed.error.message}")
                                    return@launch
                                }
                            }
                            if (pendingLocateGeneration == commitGeneration && pendingLocateIndex == commitIndex) {
                                takePendingLocate()?.let { (index, pos, fromToc) ->
                                    applyLocate(index, pos, fromToc)
                                }
                            }
                        } else {
                            takePendingLocate()?.let { (index, pos, fromToc) ->
                                applyLocate(index, pos, fromToc)
                            }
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

            // 详情页返回后书名/书源可能已改: 用最新快照刷新展示字段, 不重启动装载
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
     * 确保目录就绪 (打开目录弹窗前调用; 内存 → 本地库 → 回源), 与装载入口的目录顺序一致。
     */
    suspend fun ensureChapterList(book: Book): List<BookChapter> {
        val list = withTimeoutOrNull(DIRECTORY_FETCH_TIMEOUT_MS) {
            runCatching {
                BookChapterLoader.loadChapterList(
                    book,
                    AudioPlayShared.bookSourceOf(book),
                )
            }.getOrDefault(emptyList())
        }.orEmpty()
        AudioPlayShared.applyLoadedChapterList(list.ifEmpty { null })
        if (list.isNotEmpty()) AudioPlayShared.updateChapterList(list)
        return list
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
        // status != PLAY 即停止 (含 LOADING, 否则后台继续加载可能自动开播)
        val status = AudioPlayShared.status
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
        scope.cancel()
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
        /** 完整换内容 (冻结身份含来源变化): 媒体重置; 同内容重入保持现有媒体 */
        val replaceContent: Boolean = false,
        /** 目录选章进度提交载荷: 旧内容保存与退休完成后、装载前提交 */
        val tocCommit: Pair<Int, Int>? = null,
        /** 该载荷对应的目录选章请求代次 (链内核权用; 重试载荷为 null 不核权) */
        val tocGeneration: Long? = null,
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
