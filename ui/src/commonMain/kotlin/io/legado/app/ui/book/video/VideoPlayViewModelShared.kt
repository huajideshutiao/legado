package io.legado.app.ui.book.video

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.VideoResolution
import io.legado.app.data.entities.VideoSource
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.TocActiveProgress
import io.legado.app.help.book.resolveWebDavPlayable
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.model.ResourceUrlPreloader
import io.legado.app.model.analyzeRule.AnalyzeUrlCore
import io.legado.app.model.analyzeRule.AnalyzeUrlFactories
import io.legado.app.model.chapter.ChapterLoadState
import io.legado.app.model.chapter.ChapterLoadingGuard
import io.legado.app.model.chapter.ChapterProgressSnapshot
import io.legado.app.model.chapter.ChapterProgressSnapshotTicket
import io.legado.app.model.chapter.ChapterProgressWriteGate
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.chapter.ChapterPositionAt
import io.legado.app.model.chapter.SelectionCommitResult
import io.legado.app.model.chapter.ChapterTocUpdater
import io.legado.app.model.chapter.resolveChapter
import io.legado.app.model.chapter.updateResourceUrl
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.root.VideoPlayTarget
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.screenModelScope
import io.legado.app.model.video.VideoMediaParser
import io.legado.app.utils.postEvent
import io.legado.app.utils.systemCurrentTimeMillis
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 视频播放 VM 共享核心 (KMP 版, commonMain)。
 *
 * # 背景
 *
 * 对照 desktop 端 `io.legado.desktop.ui.book.video.VideoPlayerViewModel` (自实现 VM)
 * 与 app 端 `io.legado.app.ui.book.video.VideoViewModel` (继承 BaseReadViewModel):
 * - 两端业务流程一致 (initData → loadChapter → parseVideoContent → saveRead,
 *   moveToNextChapter / moveToPrevChapter / refreshChapter),
 *   仅在协程 scope 来源 / 状态暴露 (StateFlow vs LiveData) / 字符串 i18n 上有平台差异。
 * - desktop VM 当前自实现整套逻辑, 与 app 端大量重复; 本类把业务流程下沉到 commonMain,
 *   供 desktop / iOS / 鸿蒙 复用。
 * - app 端 VideoViewModel 因继承 BaseReadViewModel (重 Android 依赖), 暂不强制迁移,
 *   后续可由 app 端自行薄壳化。
 *
 * # 与 desktop VM 的差异
 *
 * - **协程 scope**: 由构造函数注入 (desktop = Compose `rememberCoroutineScope`, 与原 desktop VM 一致)
 * - **状态暴露**: 用 [MutableStateFlow] (与 desktop VM 一致), Compose `collectAsState()` 订阅
 * - **字符串 i18n**: 错误消息与日志走硬编码中文 + [AppLog] (参考 `BookController` /
 *   `ReadBookViewModelShared` 模式); 后续如需 i18n 可迁移到 `appString` 通道
 * - **进度持久化**: 用 [io.legado.app.data.dao.BookDao.updateProgress] PATCH 进度字段
 *   (参考 `ReadBookViewModelShared.saveProgress`), 避免整行 update 冲掉后台
 *   updateToc/refreshBookInfo 写入的最新元数据 (原 desktop VM 用 `bookDao.update(book)`
 *   整行更新, 行为等价但 PATCH 更安全)
 * - **视频源解析**: 直接复用本文件同包的 [parseVideoSource] + [extractVideoUrlAndReferer]
 *   (已下沉工具函数, 与 app 端 VideoViewModel.parseVideoContent 解析逻辑一致)
 *
 * # 状态暴露
 *
 * - [videoUrl]: 当前播放视频的 [AnalyzeUrlCore] (含 URL + header), null = 加载中或失败
 * - [videoSource]: 多分辨率源 (null = 单一直链)
 * - [resolutions]: 分辨率列表 (空 = 单一直链或未加载)
 * - [currentResolutionIndex]: 当前分辨率索引
 * - [curChapterIndex]: 当前章节序号 (0-based)
 * - [chapterSize]: 总章节数
 * - [curChapterTitle]: 当前章节标题 (标题栏显示)
 * - [loading]: 加载中标记 (覆盖层显示/隐藏)
 * - [error]: 加载失败消息 (null = 无错误)
 */
/** 同书轻量定位请求 (章节序号 + 章内位置, 位置 0 = 本章开头)。 */
data class ChapterLocate(val chapterIndex: Int, val chapterPos: Int = 0)

/** 一次媒体输入的身份与播放信息；每次发布使用独立实例。 */
class VideoPlaybackIdentity(
    val input: AnalyzeUrlCore,
    val url: String,
    val headers: Map<String, String>,
    val key: String,
    val title: String,
    val episodeName: String,
    val mediaToken: Any = Any(),
)

class VideoPlayViewModelShared(
    private val scope: CoroutineScope,
) {
    /** 进度同步专用作用域: 不随 UI scope 取消 (对照 ReadBookViewModelShared.progressSyncScope) */
    private val progressSyncScope = screenModelScope("视频进度同步", IoDispatcher)

    /** 当前内容代次: 挂起结束后的发布前对账 (取消是协作式的, 光靠 cancel 拦不住已跑完的同步段) */
    @Volatile
    var contentEpoch = 0
        private set

    /** 本代内容已发布的媒体输入所属代次 (-1 = 本代尚未发布输入)。 */
    private var mediaInputEpoch = -1

    /** 共享回显 (curBook/目录/标题) 所属内容代次 (-1 = 无)。 */
    private var publishedEpoch = -1

    /** 共享回显是否属于当前代 (旧代内容不得抢回 B 的标题/目录)。 */
    val isCurrentContentPublished: Boolean get() = publishedEpoch == contentEpoch

    /** 本代媒体输入是否已真正发布 (小窗发起/消费的就绪前提之一)。 */
    val hasCurrentInput: Boolean get() = mediaInputEpoch == contentEpoch

    /** 普通进度快照的选择意图门禁: 切章/换内容与普通写入按视频内容会话串行。 */
    private val progressWriteGate = ChapterProgressWriteGate()

    fun progressGate(): ChapterProgressWriteGate = progressWriteGate

    fun <T> progressSnapshot(
        bypassSelection: Boolean = false,
        block: (ChapterProgressSnapshotTicket) -> T,
    ): T = progressWriteGate.snapshotBlocking(bypassSelection, block)

    /**
     * 当前内容 (一本书或一条直投地址) 的任务子树。
     *
     * 目录更新/预解析/章节装载/初始化都跑在这里; 换成另一个目标时整体取消, 旧内容的晚到结果
     * 因此拿不到发布权 (字段已换新, 连同 [contentEpoch] 一起校验)。
     */
    private var contentScope: CoroutineScope = newContentScope()

    /** 前后各一章的直链预解析器 (窗口写死 ±1, 不读 preDownloadNum); 跟随 [contentScope] 寿命 */
    private var preloader = ResourceUrlPreloader(contentScope)

    /** 当前初始化任务 (每个内容目标只保留一个) */
    private var initJob: Job? = null

    private fun newContentScope(): CoroutineScope =
        screenModelScope("视频内容", parent = scope.coroutineContext[Job])

    private fun newTocUpdater(): ChapterTocUpdater {
        val epoch = contentEpoch
        return ChapterTocUpdater(
            scope = contentScope,
            onUpdated = { _, chapters ->
                // 旧书的目录拉取完成后不得覆盖新内容 (换代即失效)
                if (contentEpoch == epoch) {
                    val currentUrl = activeChapterUrl
                    if (currentUrl != null) {
                        if (staleProgressChapterUrl != null) {
                            // 已 detach: 目录只换列表, URL 重现也不能自动复活
                            if (chapters.none { it.url == currentUrl }) {
                                staleProgressChapterUrl = currentUrl
                            }
                        } else {
                            val mapped = chapters.indexOfFirst { it.url == currentUrl }
                            if (mapped >= 0) {
                                _curChapterIndex.value = mapped
                                _curChapterTitle.value = chapters[mapped].title
                            } else {
                                // 新目录删了当前章: 会话保持当前媒体, 关闭前不再回写旧进度
                                staleProgressChapterUrl = currentUrl
                                val oldIndex = chapterList
                                    ?.firstOrNull { it.url == currentUrl }?.index
                                staleProgressLoadJob = oldIndex?.let { loadGuard.currentJob(it) }
                            }
                        }
                    }
                    chapterList = chapters
                    _chapterSize.value = chapters.size
                }
            },
        )
    }

    /** 发布前对账: 本次任务仍是当前内容代次。 */
    private fun isCurrentContent(epoch: Int): Boolean = contentEpoch == epoch

    /** 当前是否有初始化在跑 (同书后到的定位要等这次目录就绪后应用, 不再启动第二次装载) */
    val isInitializing: Boolean get() = initJob?.isActive == true

    /** 当前书籍 (initData 写入, 退出时清空) */
    var curBook: Book? = null
        private set

    /** 当前书源 (按 book.origin 查 DB, 拉取章节内容用) */
    var curBookSource: BookSource? = null
        private set

    /**
     * 外部直投目标 (null = 由书进入的常规视频书)。
     *
     * 直投态下 [curBook] / [curBookSource] / 章节列表恒为空: 外部给的已经是可播地址,
     * 不存在“书”也不存在“书源规则”, 因此不查库、不拉目录、不落进度、不写书签。
     */
    var directTarget: VideoPlayTarget.Direct? = null
        private set

    /** 是否外部直投播放 (页面据此隐藏上架/书签/刷新等依赖书的能力) */
    val isDirect: Boolean get() = directTarget != null

    /** 章节列表 (内存缓存, 首次加载章节内容时拉取, 后续章节切换直接查) */
    private var chapterList: List<BookChapter>? = null

    /** 章节列表只读视图 (供选集网格渲染, 随 [chapterSize] 变更一并刷新) */
    val chapters: List<BookChapter> get() = chapterList.orEmpty()

    /**
     * 书源编辑保存后刷新书源引用 (对照原版 VideoViewModel.onUpSource:
     * curBookSource = book.getBookSource(); 这里直接采用回传的已保存对象, 不查库)。
     */
    fun upBookSource(source: BookSource) {
        curBookSource = source
    }

    // ---- 章节状态 (UI 订阅) ----

    private val _curChapterIndex = MutableStateFlow(0)
    /** 当前章节序号 (0-based) */
    val curChapterIndex: StateFlow<Int> = _curChapterIndex.asStateFlow()

    /** 旧章不在新目录时抑制进度保存; 切到新目录里的章后解除。 */
    private var staleProgressChapterUrl: String? = null

    /** detach 发生时的章节装载 Job; 同 Job 的迟到媒体发布不得解除 detach。 */
    private var staleProgressLoadJob: Job? = null

    val isProgressDetached: Boolean get() = staleProgressChapterUrl != null

    /** 已接纳视频正文的章地址; 目录交换后按地址判断当前媒体归属。 */
    var activeChapterUrl: String? = null
        private set

    private val _chapterSize = MutableStateFlow(0)
    /** 总章节数 */
    val chapterSize: StateFlow<Int> = _chapterSize.asStateFlow()

    private val _curChapterTitle = MutableStateFlow("")
    /** 当前章节标题 (标题栏显示) */
    val curChapterTitle: StateFlow<String> = _curChapterTitle.asStateFlow()

    // ---- 视频源状态 (UI 订阅) ----

    private val _videoUrl = MutableStateFlow<AnalyzeUrlCore?>(null)
    /**
     * 当前播放视频的 [AnalyzeUrlCore] (含 URL + header / cookie / charset / JS 解析)。
     *
     * null = 加载中或加载失败; UI 层订阅此状态后, 调用底层播放器 (mpv / ExoPlayer /
     * AVPlayer 等) 加载 [AnalyzeUrlCore.url] 并带 [AnalyzeUrlCore.headerMap] 发请求。
     */
    val videoUrl: StateFlow<AnalyzeUrlCore?> = _videoUrl.asStateFlow()

    /** 当前输入对应的冻结播放信息；与输入引用一起核对。 */
    @Volatile
    var playbackIdentity: VideoPlaybackIdentity? = null
        private set

    private fun publishVideoInput(input: AnalyzeUrlCore) {
        val key = directTarget?.url ?: activeChapterUrl
        playbackIdentity = key?.let {
            VideoPlaybackIdentity(
                input = input,
                url = input.url,
                headers = input.headerMap.toMap(),
                key = it,
                title = curBook?.name ?: directTarget?.displayTitle.orEmpty(),
                episodeName = _curChapterTitle.value,
            )
        }
        _videoUrl.value = input
    }

    private val _videoSource = MutableStateFlow<VideoSource?>(null)
    /** 多分辨率源 (null = 单一直链, 不显示分辨率切换钮) */
    val videoSource: StateFlow<VideoSource?> = _videoSource.asStateFlow()

    private val _resolutions = MutableStateFlow<List<VideoResolution>>(emptyList())
    /** 分辨率列表 (空 = 单一直链或未加载); TVBox 时 = 当前线路的清晰度档 */
    val resolutions: StateFlow<List<VideoResolution>> = _resolutions.asStateFlow()


    /**
     * 当前分辨率索引 (切换分辨率时更新)。
     *
     * 必须是 StateFlow: 上一版是普通 var，而回显它的 combine 只 listen
     * resolutions/videoSource，切档后无任何上游发射 → 钮文字与对话框高亮停在旧档。
     */
    private val _currentResolutionIndex = MutableStateFlow(0)
    val currentResolutionIndex: StateFlow<Int> = _currentResolutionIndex.asStateFlow()

    /**
     * 下一次装载的起播位置 ms (对照原版 `VideoViewModel.position`)。
     *
     * 与 [_videoUrl] 一同下发 (先写位置再写 url)：UI 层在订阅到 url 时取这里读，
     * 不再在组合期快照 `book.durChapterPos` (那样会快照到上一次重组的旧值，
     * 与切章位置重置赛跑 → 新章从上一章位置起播)。约定：装载消费后归 0，
     * 所以切章自然从头播，只有显式传了 seekPositionMs 的入口才恢复位置。
     */
    private val _startPositionMs = MutableStateFlow(0L)
    val startPositionMs: StateFlow<Long> = _startPositionMs.asStateFlow()

    /**
     * 本次装载是否无条件起播 (与 [_videoUrl] 同拍下发: 先写本值再写 url, UI 收到 url 后读它)。
     *
     * 装载新章节内容 (切章/换书定位/换源/刷新/错误重试/直投) 恒 true —— 对齐原版
     * `refreshPlayer`: 新地址一律 prepare + play, 不看上一章是否暂停 (否则暂停被新章继承)。
     * 手选清晰度 (见 [switchResolution]) 为 false: 同一条流换档保持用户当前暂停意图
     * (对齐原版 `if (oldPlayer.isPlaying) newPlayer.play()`)。
     */
    private val _autoPlay = MutableStateFlow(true)
    val autoPlay: StateFlow<Boolean> = _autoPlay.asStateFlow()

    /**
     * [loadChapter] 入口传入的待用位置，由 [parseVideoContent] 在写 [_videoUrl] 前
     * 搬到 [_startPositionMs] 并消耗 (保证“位置与 url 同拍到达”，UI 无需比较时间戳)。
     */
    private var pendingSeekMs = 0L

    // ---- 加载状态 (UI 订阅) ----

    /**
     * 章节加载状态 ([ChapterLoadState], 视频与漫画模式共用)。
     *
     * 初值 Loading (对齐漫画侧 `MangaReaderViewModelShared`): 进入页面到首次
     * [loadChapter] 之间要跑 `getBookInfoAwait` + 拉目录 (可数秒)，上一版初值 Idle
     * 使那整段黑屏且无任何转圈提示。
     */
    private val _loadState = MutableStateFlow<ChapterLoadState>(ChapterLoadState.Loading)
    val loadState: StateFlow<ChapterLoadState> = _loadState.asStateFlow()

    /** 播放错误已重试标记 (配合 [retryOnPlayError] 仅首次重试) */
    private var hasRetriedOnError = false

    /** 本次媒体输入来自缓存副本 (播不出来时首次重试改走直链, 不重试同一坏缓存)。 */
    private var playingFromCache = false

    /** 已确认播不出的缓存章节 (书址+章节地址): 本章后续装载不再优先缓存。 */
    private var cacheBypassKey: String? = null

    /**
     * 章节装载守卫 (四模式共用, 见 [ChapterLoadingGuard])。
     *
     * 视频引擎一次只播一章, 每次装载先 [ChapterLoadingGuard.clear] 作废上一轮 ——
     * 语义等价于原先的 loadChapterToken 计数, 但作废是真取消 (旧一轮的网络请求不再空跑),
     * 且与其余三模式共用同一套记账。随 [contentScope] 换代, 旧任务读到的已是新实例。
     */
    private var loadGuard = ChapterLoadingGuard(contentScope)

    /** 当前内容的目录自动更新 (跟随 [contentScope] 寿命; 旧目录回调不得覆盖新内容) */
    private var tocUpdater = newTocUpdater()

    /**
     * 接纳新目标并开始装载 (书: 对账 + 目录 + 首章; 直投: 直接装载地址)。
     *
     * 交接顺序固定为: 换代并退休旧内容子树 → 本类保存尾等旧初始化/旧内容子树完整退休与旧进度落库 →
     * 主线程核权后清旧目标业务状态并发布新加载态 → 装载新内容。装载中的每次发布先校验本次代次,
     * 被取代的任务不发布、不报错。
     *
     * @param target 已接纳的目标 (书或直投地址)
     * @param isSearchBook 书来自搜索/发现列表 (装载入口做来源对账)
     * @param startChapterIndex 只在“目录为空时重装”用: 指定起播章; null = 取书籍进度
     * @param persistProgress 首次装载是否落库进度 (默认 false: 不得回写刚取到的进度)
     * @param locateProvider 同书后到的定位: 目录就绪后取最新一次 (不借旧 ready 提前执行;
     *   目录选章时等进度提交完成后才返回最新选择)
     * @param tocCommit 目录选章进度提交载荷 (旧内容保存与退休完成后、装载前提交; null = 无)
     * @param outgoingSnapshot 旧内容的进度快照 (由调用方在旧内容仍生效时拍下; 直投/未装载为 null)
     */
    fun acceptTarget(
        target: VideoPlayTarget,
        isSearchBook: Boolean,
        startChapterIndex: Int? = null,
        persistProgress: Boolean = false,
        locateProvider: suspend () -> ChapterLocate? = { null },
        routeLocateIsCurrent: (ChapterLocate?) -> Boolean = { true },
        outgoingSnapshot: ChapterProgressSnapshot? = null,
        tocCommit: TocCommitRequest? = null,
        onAccepted: () -> Unit = {},
    ) {
        val direct = target as? VideoPlayTarget.Direct
        launchContent(
            outgoingSnapshot = outgoingSnapshot,
            tocCommit = tocCommit,
            onAccepted = onAccepted,
        ) { epoch ->
            withContext(mainDispatcher) {
                ensureActive()
                if (!isCurrentContent(epoch)) return@withContext
                resetForNewContent(direct, epoch)
            }
            if (!isCurrentContent(epoch)) return@launchContent
            when (target) {
                is VideoPlayTarget.Direct -> publishDirect(target, epoch)
                is VideoPlayTarget.FromBook -> loadBookContent(
                    book = target.book.asBook(),
                    isSearchBook = isSearchBook,
                    startChapterIndex = startChapterIndex,
                    persistProgress = persistProgress,
                    locateProvider = locateProvider,
                    epoch = epoch,
                    routeLocateIsCurrent = routeLocateIsCurrent,
                )
            }
        }
    }

    /**
     * 换内容的统一执行器: 同步先作废旧内容 (换代, 旧任务之后一切发布均无效); 新内容任务等到
     * 旧初始化/旧内容子树完整退休与 (若有快照的) 旧进度本地落库真正完成, 再在主线程核权接纳
     * (卸旧媒体/发新加载态) 并装载。
     */
    private fun launchContent(
        outgoingSnapshot: ChapterProgressSnapshot?,
        tocCommit: TocCommitRequest? = null,
        onAccepted: () -> Unit = {},
        block: suspend (epoch: Int) -> Unit,
    ) {
        val previousInit = initJob
        previousInit?.cancel()
        // 同步换代: 目录/预解析/章节装载的旧任务从这一刻起不再有发布权 (不等它们自己退场)
        val retiredContent = retireContentTasks()
        // 本次内容代次在换代后立即冻结: 等待末端不重读最新代次冒充本次身份
        val epoch = contentEpoch
        initJob = scope.launch {
            // 1) 旧初始化与旧内容子树真正退休 (含在途普通保存)
            previousInit?.join()
            retiredContent?.join()
            // 2) 最后一次进度快照落库: 很小的不可取消段, 内部切 IO; 网络不进本段
            if (outgoingSnapshot != null && staleProgressChapterUrl == null) {
                withContext(NonCancellable) {
                    withContext(IoDispatcher) { ChapterProgressStore.save(outgoingSnapshot) }
                }
                postEvent(EventBus.UP_BOOKSHELF, outgoingSnapshot.book.bookUrl)
                uploadHandoffProgress(outgoingSnapshot)
            }
            // 目录选章进度提交: 旧内容保存与退休完成后、新内容装载前——owner 门禁
            // 临界段一次性线性化: 被更新选择取代则零写退出, 真实活动章已是所选则零写
            // 保持; 提交失败沿既有错误通道反馈 (旧活动章保持有效)
            if (tocCommit != null) {
                when (val committed = commitTocSelection(
                    tocCommit.bookUrl,
                    tocCommit.locate.chapterIndex,
                    tocCommit.locate.chapterPos,
                    tocCommit.generation,
                )) {
                    SelectionCommitResult.Superseded -> return@launch
                    is SelectionCommitResult.SameChapter, SelectionCommitResult.Committed -> {}
                    is SelectionCommitResult.Failed -> {
                        if (!isCurrentContent(epoch)) return@launch
                        AppLog.put("提交选章进度失败\n${committed.error.message}", committed.error)
                        _loadState.value = ChapterLoadState.Error("提交选章进度失败: ${committed.error.message}")
                        return@launch
                    }
                }
            }
            if (!isCurrentContent(epoch)) return@launch
            // Main 接纳边界: 旧进度已落库、旧任务已退休, 才卸旧媒体/清旧回显/发新加载态
            withContext(mainDispatcher) {
                ensureActive()
                if (!isCurrentContent(epoch)) return@withContext
                onAccepted()
            }
            if (!isCurrentContent(epoch)) return@launch
            block(epoch)
        }
    }

    /** 作废旧内容的全部子树: 换代 + 换作用域/守卫, 旧任务读到的已是新实例, 不再有发布权。 */
    private fun retireContentTasks(): Job? {
        val retired = contentScope
        val retiredJob = retired.coroutineContext[Job]
        // 退休状态变更与换代在同一 owner 门禁段同一发布点: 旧快照无票, 新快照读不到
        // 旧当前章; provider 的代次绑定判据以本段为唯一内存顺序点
        progressWriteGate.withStateBlocking {
            playbackIdentity = null
            activeChapterUrl = null
            contentEpoch++
        }
        // 旧一代发布的媒体输入随换代作废 (小窗发起/消费要以本代已发布输入为前提)
        mediaInputEpoch = -1
        publishedEpoch = -1
        contentScope = newContentScope()
        preloader = ResourceUrlPreloader(contentScope)
        loadGuard = ChapterLoadingGuard(contentScope)
        tocUpdater = newTocUpdater()
        retired.cancel()
        return retiredJob
    }

    /** 清旧目标的业务状态并发布新目标的加载态 (旧章节/清晰度/错误一并清掉)。 */
    private fun resetForNewContent(direct: VideoPlayTarget.Direct?, epoch: Int) {
        progressWriteGate.withStateBlocking {
        curBook = null
        curBookSource = null
        directTarget = direct
        chapterList = null
        activeChapterUrl = null
        staleProgressChapterUrl = null
        staleProgressLoadJob = null
        // 本代已发布内容 (暂无书/目录): 共享回显只属于当前代才可合入
        publishedEpoch = epoch
        pendingSeekMs = 0L
        hasRetriedOnError = false
        playingFromCache = false
        cacheBypassKey = null
        _chapterSize.value = 0
        _curChapterIndex.value = 0
        _curChapterTitle.value = direct?.displayTitle.orEmpty()
        _videoSource.value = null
        _resolutions.value = emptyList()
        _currentResolutionIndex.value = 0
        playbackIdentity = null
        _videoUrl.value = null
        _startPositionMs.value = 0L
        _loadState.value = ChapterLoadState.Loading
        }
    }

    /**
     * 外部直投起播: 把地址直接喂给播放器, 跳过 书 → 书源 → 章节 → 规则解析 整条装载链。
     *
     * 直投不做任何解析与持久化: 不查书源、不拉章节、不落进度、不进阅读计时、不写书签。
     */
    private fun publishDirect(target: VideoPlayTarget.Direct, epoch: Int) {
        if (!isCurrentContent(epoch)) return
        progressWriteGate.withLockBlocking {
            if (!isCurrentContent(epoch)) return@withLockBlocking
            directTarget = target
            _curChapterTitle.value = target.displayTitle
            // 直投装载恒起播 (与 loadChapter 同一语义)
            _autoPlay.value = true
            // 地址已是可直接交给播放器的 URI, 不得再过 AnalyzeUrl 的规则/JS 解析:
            // 那会把 content:// 地址里的 ',' ':' 等当规则语法切掉。与内存 m3u8 分支同一写法
            // (先建对象再直填 url + header)。
            publishVideoInput(AnalyzeUrlFactories.create("").apply {
                url = target.url
                headerMap.putAll(target.headers)
            })
            // 本代媒体输入已发布 (小窗发起/消费的前提之一)
            mediaInputEpoch = epoch
            publishedEpoch = epoch
            _loadState.value = ChapterLoadState.Idle
        }
    }

    /** 书的装载: 对账 + 目录 + 首章定位 (在内容代次校验后发布)。 */
    private suspend fun loadBookContent(
        book: Book,
        isSearchBook: Boolean,
        startChapterIndex: Int?,
        persistProgress: Boolean,
        locateProvider: suspend () -> ChapterLocate?,
        epoch: Int,
        routeLocateIsCurrent: (ChapterLocate?) -> Boolean = { true },
    ) {
        directTarget = null
        var failure: Throwable? = null
        val result = try {
            BookChapterLoader.upBook(book, isSearchBook = isSearchBook)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 正常取消/已被取代不报业务错; 校验后才记录、发布
            currentCoroutineContext().ensureActive()
            if (!isCurrentContent(epoch)) return
            failure = e
            AppLog.put("加载书籍失败\n${e.message}", e)
            null
        }
        // 对账装载含同步 DB/文件读, 取消要等它跑完才可见: 发布或报错前先校验
        currentCoroutineContext().ensureActive()
        if (!isCurrentContent(epoch)) return
        val publishedResult = progressWriteGate.withLockBlocking {
            if (contentEpoch != epoch) return@withLockBlocking null
            val loaded = result ?: run {
                _loadState.value = ChapterLoadState.Error("加载书籍失败: ${failure?.message}")
                return@withLockBlocking null
            }
            curBook = loaded.book
            curBookSource = loaded.source
            chapterList = loaded.chapterList
            publishedEpoch = epoch
            _chapterSize.value = loaded.chapterList.size
            progressWriteGate.markStateChangedLocked()
            if (loaded.chapterList.isEmpty()) {
                _loadState.value = ChapterLoadState.Error("章节列表为空")
                return@withLockBlocking null
            }
            ReadTimeRecorder.setBook(ReadTimeRecorder.Source.VIDEO, loaded.book.name)
            ReadTimeRecorder.start(ReadTimeRecorder.Source.VIDEO, loaded.book.name)
            loaded
        } ?: return
        // 目录已就绪: 取这一刻最新一次定位 (同书初始化期间后到的定位在这里生效)。
        // 片尾编码 -1 被 coerce 抹成 0 = 从头播 (对照原版 position 取 durChapterPos.coerceAtLeast(0))
        val latestLocate = locateProvider()
        if (latestLocate != null) {
            publishedResult.book.durChapterIndex = latestLocate.chapterIndex
            publishedResult.book.durChapterPos = latestLocate.chapterPos
            saveRead(
                publishedResult.book,
                latestLocate.chapterIndex,
                latestLocate.chapterPos.toLong(),
                resolveChapter(publishedResult.book, latestLocate.chapterIndex, publishedResult.chapterList),
            )
        }
        val targetIndex = (latestLocate?.chapterIndex ?: startChapterIndex ?: publishedResult.book.durChapterIndex)
            .coerceIn(0, (publishedResult.chapterList.size - 1).coerceAtLeast(0))
        val seekMs = latestLocate?.chapterPos?.toLong()
            ?: publishedResult.book.durChapterPos.coerceAtLeast(0).toLong()
        loadChapter(targetIndex, persistProgress, seekPositionMs = seekMs,
            requestIsCurrent = { routeLocateIsCurrent(latestLocate) },
            expectedContentEpoch = epoch)
        // 书架书自动同步阅读进度
        if (!publishedResult.book.isNotShelf) {
            progressWriteGate.withLockBlocking {
                if (contentEpoch == epoch) {
                    progressSyncScope.launch {
                        AppWebDavShared.syncProgress(
                            book = publishedResult.book,
                            manual = false,
                        )
                    }
                }
            }
        }
    }

    /** 仅当加载态是本方案进度提交错误 (前缀匹配) 时复位 Idle: Retry SameChapter 后
     *  已解决的进度错误不得遮罩; 媒体错误不在此列, 由调用方保证只在 SameChapter 调用 */
    fun clearTocSelectionError() {
        val state = _loadState.value
        if (state is ChapterLoadState.Error && state.message.startsWith("提交选章进度失败")) {
            _loadState.value = ChapterLoadState.Idle
        }
    }
    /**
     * 同书轻量定位 (路由后到的章/位置): 走既有书签/目录回传同一条路径 —— 只改写定位并落库、
     * 不重抓目录。目录还未就绪时不执行 (由当前初始化在目录就绪后按最新值应用)。
     */
    fun locateChapter(locate: ChapterLocate, expectedGeneration: Long? = null) {
        // 普通/TOC 的失权与后继注册全部并入 loadChapter 同一门禁段 (expectedGeneration
        // 非空 = TOC 施加, 代次核验与覆盖写/登记在同一门禁内; null = 普通页内选择,
        // 门内实际接受时失权), 消除检查与登记之间的插入间隙
        if (isDirect) return
        val book = curBook ?: return
        val chapters = chapterList
        if (chapters.isNullOrEmpty() || locate.chapterIndex !in chapters.indices) return
        loadChapter(
            locate.chapterIndex,
            persistProgress = false,
            seekPositionMs = locate.chapterPos.toLong(),
            clearTocRequest = expectedGeneration == null,
            overrideBook = book,
            overridePos = locate.chapterPos,
            selectionGeneration = expectedGeneration,
        )
    }

    /** 直投目标只有标题变化: 只更新显示, 不重装媒体 (地址/请求头/mime 未变)。 */
    fun updateDirectTitleOnly(target: VideoPlayTarget.Direct) {
        val current = playbackIdentity
        val input = _videoUrl.value
        val previousTarget = directTarget
        val sameMedia = current != null && input != null && input === current.input &&
            previousTarget != null && current.url == input.url && current.headers == input.headerMap &&
            current.key == target.url && current.url == target.url &&
            current.headers == target.headers && previousTarget.url == target.url &&
            previousTarget.headers == target.headers && previousTarget.mime == target.mime
        directTarget = target
        _curChapterTitle.value = target.displayTitle
        if (current != null) {
            playbackIdentity = if (sameMedia) {
                VideoPlaybackIdentity(
                    input = current.input,
                    url = current.url,
                    headers = current.headers,
                    key = current.key,
                    title = target.displayTitle,
                    episodeName = target.displayTitle,
                    mediaToken = current.mediaToken,
                )
            } else null
        }
    }

    /** 书名变化只更新播放信息快照，不触发同媒体重装。 */
    suspend fun updateBookTitleOnly(book: Book, expectedEpoch: Int): Boolean =
        progressWriteGate.withLock {
            if (contentEpoch != expectedEpoch || curBook !== book || isDirect) return@withLock false
            val current = playbackIdentity
            if (current != null && _videoUrl.value === current.input && current.title != book.name) {
                playbackIdentity = VideoPlaybackIdentity(
                    input = current.input,
                    url = current.url,
                    headers = current.headers,
                    key = current.key,
                    title = book.name,
                    episodeName = current.episodeName,
                    mediaToken = current.mediaToken,
                )
            }
            true
        }

    /** 内存目录里的章 (进度快照/书签取章名用)。 */
    fun chapterAt(index: Int): BookChapter? = chapterList?.getOrNull(index)

    /** 本书当前实际活动章地址对应的章号 (无活动章返回 null; 目录选章同章 no-op 判据)。 */
    fun activeChapterIndex(): Int? {
        val url = activeChapterUrl ?: return null
        return chapterList?.firstOrNull { it.url == url }?.index
    }

    /** 一次目录选章提交载荷 (完整请求身份 = 书址+章位+fresh 交接代次)。 */
    data class TocCommitRequest(
        val bookUrl: String,
        val locate: ChapterLocate,
        val generation: Long,
    )

    /** 最新目录选章请求的交接代次 (fresh 固定槽消费才设置; 普通 locator 作废)。
     *  owner 链在提交前/后核验它仍是当前载荷的代次, 快速 A/B 按代次排序而非 gate 先到。 */
    @Volatile
    var tocRequestGeneration: Long? = null

    @Volatile var acceptedLocate: ChapterLocate? = null

    /** 目录选章进度提交: owner 门禁内核验本请求仍是最新接纳、真实活动章已是所选则零写
     *  保持; 否则 await 两列 PATCH, 成功同锁内失效旧活动章并把旧章登记 stale (旧装载任务
     *  的迟到发布经 acceptPublishedChapterLocked 按 stale 拦截), 失败内存状态完全不改并
     *  返回 [Failed]。锁内不碰 loadGuard 清退 (cancel 会同线程直跑收尾回调重入门禁):
     *  旧任务由发布拦截与 locateChapter 的 loadGuard.launch 替换收尾。 */
    suspend fun commitTocSelection(
        bookUrl: String,
        index: Int,
        pos: Int,
        generation: Long?,
        /** 活动媒体真实章内位置编码; 调用方须从控制器所属线程采样 */
        livePos: Int? = null,
    ): SelectionCommitResult = ChapterProgressStore.commitChapterSelection(
        progressWriteGate,
        isLatestRequest = { generation == null || tocRequestGeneration == generation },
        isRealSameChapter = {
            val mapped = activeChapterIndex()
            val currentBook = curBook
            if (mapped != null && currentBook != null && mapped == index &&
                activeChapterUrl != null && isCurrentContentPublished && hasCurrentInput
            ) {
                ChapterPositionAt(mapped, livePos ?: currentBook.durChapterPos)
            } else {
                null
            }
        },
        write = { AppDbProviders.get().bookDao.upDurChapter(bookUrl, index, pos) },
        onCommittedLocked = {
            val oldUrl = chapterList?.getOrNull(index)?.url
            if (oldUrl != null) {
                staleProgressChapterUrl = oldUrl
                staleProgressLoadJob = loadGuard.currentJob(index)
            }
            playbackIdentity = null
            activeChapterUrl = null
        },
    )

    /** 缓存章节的键: 书名+章址, 跨书同地址不串。 */
    private fun mediaCacheKey(book: Book?, chapter: BookChapter): String =
        "${book?.bookUrl}\u0000${chapter.url}"

    /**
     * 本章可用的缓存媒体副本 (线上音视频书才有); 已确认播不出的章节不再命中。
     *
     * 文件名规则与缓存下载队列同源: [BookHelpShared.chapterMediaSuffixes] 白名单后缀 +
     * 章节基名; 文件引用由 [BookStorageProviders] 给出本端可播形态。
     */
    private fun cachedMediaUri(book: Book, chapter: BookChapter): String? {
        if (cacheBypassKey == mediaCacheKey(book, chapter)) return null
        if (!BookHelpShared.isChapterMediaBook(book)) return null
        val storage = BookStorageProviders.get()
        for (suffix in BookHelpShared.chapterMediaSuffixes) {
            val fileName = chapter.getFileName(suffix)
            if (storage.hasCacheFile(book, fileName)) {
                return storage.getCacheFileUri(book, fileName)
            }
        }
        return null
    }

    /**
     * 交接快照落库后的云端收尾: 独立 scope, 不进入新内容装载等待 (时机与次数同原交接)。
     */
    private fun uploadHandoffProgress(snapshot: ChapterProgressSnapshot) {
        if (snapshot.book.isNotShelf) return
        progressSyncScope.launch {
            AppWebDavShared.syncProgress(book = snapshot.book, manual = false)
        }
    }

    /**
     * 用外部已加载的章节列表初始化状态 (供 app 端 [io.legado.app.base.BaseReadViewModel.upBook] 后注入)。
     *
     * 与 [acceptTarget] 的书路径区别: 不查书源 / 不拉章节列表 (调用方已通过 BaseReadViewModel.upBook
     * 拉到 `chapterListData`), 直接注入 [book] / [source] / [chapters] 后加载初始章节。
     * 与换目标同一套交接: 旧内容任务随换代取消 (换源后旧目录/预解析不得再动新内容)。
     *
     * @param book 待播放的视频书
     * @param source 书源 (app 端 BaseReadViewModel.curBookSource)
     * @param chapters 章节列表 (app 端 BaseReadViewModel.chapterListData.value)
     * @param initialChapterIndex 初始章节序号
     */
    fun initWithExternalChapters(
        book: Book,
        source: BookSource,
        chapters: List<BookChapter>,
        initialChapterIndex: Int = book.durChapterIndex,
    ) {
        launchContent(outgoingSnapshot = null) { epoch ->
            withContext(mainDispatcher) {
                ensureActive()
                if (!isCurrentContent(epoch)) return@withContext
                resetForNewContent(direct = null, epoch = epoch)
            }
            if (!isCurrentContent(epoch)) return@launchContent
            val published = progressWriteGate.withLockBlocking {
                if (contentEpoch != epoch) {
                    false
                } else {
                    curBook = book
                    curBookSource = source
                    chapterList = chapters
                    publishedEpoch = epoch
                    _chapterSize.value = chapters.size
                    progressWriteGate.markStateChangedLocked()
                    true
                }
            }
            if (!published) return@launchContent
            val targetIndex = initialChapterIndex.coerceIn(0, chapters.lastIndex.coerceAtLeast(0))
            loadChapter(
                targetIndex,
                persistProgress = false,
                seekPositionMs = book.durChapterPos.coerceAtLeast(0).toLong(),
                expectedContentEpoch = epoch,
            )
        }
    }

    /**
     * 为直投重载预备装载参数 (只服务直投态, 由书进入的刷新/重试一律不经过这里)。
     *
     * 与 [refreshChapter] / [retryOnPlayError] 的分工: 后两者是「重拉章节内容 + 重跑解析规则」,
     * 直投没有章节可重拉 (故在 isDirect 下早退是原设计); 本方法是直投专属的另一条腿 ——
     * 地址不变、请求头不变, 只把「下一次起播从哪开始」与「页面不再停在错误态」两件事定下来,
     * 真正的重装由调用方交给控制器上的 `VideoPlayerController.reload`。
     *
     * 为什么这里清错误态而不是置 Loading: 直投没有任何后台装载任务会把它收回去,
     * 停在 Loading 就是错误遮罩换成了永久转圈。清成 [ChapterLoadState.Idle] 后,
     * 起播等待由播放引擎自己报 (平台侧的 `PlaybackSnapshot.isBuffering`),
     * 再次失败时平台侧会重新 [reportPlayError] 写回错误。
     *
     * @param seekPositionMs 重装后的起播位置 (调用方必须在 reload **前**从播放器现取)
     */
    fun prepareDirectReload(seekPositionMs: Long) {
        if (!isDirect) return
        // 与首次 playDirect 同口径: 不允许把旧进度当作负数喂给引擎 (片尾编码 -1 不在此链上)
        _startPositionMs.value = seekPositionMs.coerceAtLeast(0L)
        if (_loadState.value is ChapterLoadState.Error) {
            _loadState.value = ChapterLoadState.Idle
        }
    }

    /**
     * 加载指定章节 (对照 desktop `VideoPlayerViewModel.loadChapter` /
     * app `VideoViewModel.initChapter`)。
     *
     * 内部流程:
     * 1. 调 [WebBook.getContentAwait] 拉取章节内容 (视频源 JSON / URL 字符串)
     * 2. 用 [parseVideoContent] 解析为 [AnalyzeUrlCore] (视频直链) 或 [VideoSource] (多分辨率)
     * 3. 更新 [_videoUrl] / [_videoSource] / [_resolutions] / [_curChapterIndex] / [_curChapterTitle]
     * 4. 持久化阅读进度
     *
     * @param index 章节序号 (0-based)
     * @param persistProgress 是否在加载完成后持久化章节进度 (调用 [saveRead])。
     *   默认 true (desktop 行为); app 端 BaseReadViewModel 已自行调用 `Book.saveRead()`
     *   保存 durChapterPos, 传 false 避免shared VM 用 durChapterPos=0 覆盖 app 端写入的位置。
     * @param seekPositionMs 装载完成后起播位置 ms (0 = 从头播)。只有显式入口 (首次进页恢复
     *   进度、书签/目录定位、刷新/重试续播) 会传非 0; 切章不传 = 新章从头播。
     */
    fun loadChapter(
        index: Int,
        persistProgress: Boolean = true,
        seekPositionMs: Long = 0L,
        clearTocRequest: Boolean = false,
        /** 非空 = 本选择已实际接受: 覆盖写该书的章节/原始位置 */
        overrideBook: Book? = null,
        /** 覆盖写进 Book.durChapterPos 的原始位置 (保留片尾负值编码); null = 用 seekPositionMs */
        overridePos: Int? = null,
        /** 目录选章施加资格: 与本次登记同一门禁内核验仍是最新请求 (null = 不核验) */
        selectionGeneration: Long? = null,
        /** route-provider 装载的现行性核验 (闭包捕获 provider 返回定位, null 亦核);
         *  失败在副作用前零动作, 其余入口不传 */
        requestIsCurrent: (() -> Boolean)? = null,
        /** provider 装载绑定的内容代次 (仅 provider 传值): 换代后旧 provider 零动作 */
        expectedContentEpoch: Int? = null,
    ) {
        // 直投态没有章节可言: 入口 UI (选集网格 / 上下一条 / 刷新) 已按 isDirect 隐藏,
        // 快捷键等旁路调到这里就直接返回, 不得去读不存在的书源与章节表
        if (isDirect) return
        val book = curBook ?: return
        // 内容代次入口快照: 注册判据用它拦截"换内容已换代仍写新书"的过期普通请求
        val epochAtEntry = contentEpoch
        // 章选择/同章重装: 副作用与错误态发布集中在同一 owner 门禁段, 后继注册判据
        // (请求代次/现行性/内容代次/书身份) 在任何 mutation 之前, 被取代则零动作退出;
        // 旧任务清理与 guarded 登记同锁内 (gate→guard 单向, 收尾回调不回调门禁)
        var accepted = false
        progressWriteGate.withStateBlocking {
            if (requestIsCurrent?.invoke() == false ||
                (requestIsCurrent != null && initJob?.isActive != true)
            ) return@withStateBlocking
            // 2) 真实书身份/换代一律核: 捕获 book 后 epoch 已更新、或 curBook 引用已变
            // (换内容/换源接管) 的旧请求不得向新内容发布; provider 装载额外绑定其内容
            // 代次, 通过 gate 后才换代被取代的旧装载不得借新 loadGuard 发布
            if (contentEpoch != epochAtEntry || curBook !== book ||
                (expectedContentEpoch != null && contentEpoch != expectedContentEpoch)
            ) return@withStateBlocking
            // 3) source/list 守卫 (过期请求不发布错误态)
            val source = curBookSource ?: if (book.isLocal) null else run {
                _loadState.value = ChapterLoadState.Error("书源不存在")
                return@withStateBlocking
            }
            val chapters = chapterList ?: run {
                _loadState.value = ChapterLoadState.Error("章节列表未加载")
                return@withStateBlocking
            }
            if (chapters.isEmpty()) {
                _loadState.value = ChapterLoadState.Error("章节列表为空")
                return@withStateBlocking
            }
            // 4) 目录选章施加资格: 与覆盖写/登记同一门禁内核验仍是最新请求
            if (selectionGeneration != null && tocRequestGeneration != selectionGeneration) {
                return@withStateBlocking
            }
            // 5) 本次用户章节选择实际被接受时, 在同一门禁段覆盖目标书章位并
            // 使在飞 TOC handoff 失权 (重试/刷新等非新选择入口不传 override)
            overrideBook?.let { target ->
                if (curBook !== target) return@withStateBlocking
                applyChapterOverrideLocked(target, index, overridePos ?: seekPositionMs.toInt())
            }
            if (clearTocRequest) tocRequestGeneration = null
            // 直接章节选择接管 provider 后续；目录已就绪，不重启目录装载。
            if (requestIsCurrent == null && clearTocRequest) {
                initJob?.cancel()
            }
            // 6) 旧任务清理: 旧解析的每次状态发布都要过 loadGuard.withCurrentJob, 资格在
            // 切换起点就没了 —— 若排在清空之后, 旧解析可插在两步之间把上一章的清晰度
            // 重新发布回来
            loadGuard.clear()
        // 标记加载中, 清空旧视频地址与旧章清晰度 (都只是「没有新源」的数据状态, 停旧媒体由
        // 渲染层观察 null 后调 controller.stop() 完成 —— 不清会让上一章一直响到新章解析完)。
        // 清晰度三件套必须一并作废: 留着上一章的档位, 装载期间换档会取消本轮装载并把上一章
        // 的流重新装回播放器; 新章数据到达后由解析结果重新发布
        _loadState.value = ChapterLoadState.Loading
        playbackIdentity = null
        _videoUrl.value = null
        _videoSource.value = null
        _resolutions.value = emptyList()
        _currentResolutionIndex.value = 0
        pendingSeekMs = seekPositionMs
        _curChapterIndex.value = index
        _curChapterTitle.value = chapters.getOrNull(index)?.title.orEmpty()
        activeChapterUrl = null
        // 7) 开解当前章前先作废上一轮预解析: 两者共用书源, 并行跑会拖慢用户等的这一章
        preloader.cancel()
        // 8) loadGuard.launch 同章替换 + 前述 clear 作废其它章: 视频一次只播一章, 连点切章时
        // 旧一轮被真取消 (原先用 loadChapterToken 只是让旧一轮不写状态, 网络请求仍空跑完);
        // provider 绑定其内容代次, gate 释放后才换代的旧任务不得借新守卫发布
        val epoch = expectedContentEpoch ?: contentEpoch
        loadGuard.launch(index) {
            val currentJob = currentCoroutineContext()[Job]
            // 本轮仍是当前内容且仍是本章当前任务: 预解析/进度/目录等副作用前校验;
            // UI 状态回写一律走下面的 commitIfCurrent
            fun stillCurrent(): Boolean = isCurrentContent(epoch) && loadGuard.isCurrentJob(index, currentJob)
            // 旧任务的状态回写统一走原子提交: 身份校验与写入同处守卫锁内, 切章/换内容的
            // 作废写不会插在两者之间 (晚到的标题/序号/错误/加载态不得覆盖新一轮)
            fun commitIfCurrent(block: () -> Unit): Boolean =
                loadGuard.withCurrentJob(index, currentJob) {
                    if (!isCurrentContent(epoch)) return@withCurrentJob false
                    block()
                    true
                } ?: false
            try {
                // 拉取管线挪 IO: getContentAwait 内部无 withContext (AnalyzeUrl 构造 +
                // header @js: 求值 + 规则解析均同步), 跑主线程会卡住进入转场窗口。
                // StateFlow 写入线程安全, withContext 返回后 finally 在主线程落 loadState。
                withContext(IoDispatcher) {
                    // 内存目录优先, 库兜底 (实现已收敛至 resolveChapter, 四模式共用)
                    var chapterIndex = index
                    var chapter = resolveChapter(book, chapterIndex, chapters) ?: run {
                        commitIfCurrent {
                            _loadState.value = ChapterLoadState.Error("章节不存在: $index")
                        }
                        return@withContext
                    }
                    // 卷头 (TVBox 线路分组头) 不可播: 恢复播放位置等入口可能落在卷头上,
                    // 顺延到本线路下一可播集 (与 nextPlayable 跳卷口径一致)
                    if (chapter.isVolume) {
                        val next = chapters.nextPlayable(chapterIndex + 1, +1)
                        if (next == null) {
                            commitIfCurrent {
                                _loadState.value = ChapterLoadState.Error("分组无剧集: ${chapter.title}")
                            }
                            return@withContext
                        }
                        chapterIndex = next.index
                        chapter = next
                    }
                    // 卷头顺延后的序号与标题同一次提交: 旧任务晚到的写入不得覆盖新一轮
                    val committed = commitIfCurrent {
                        if (chapterIndex != index) _curChapterIndex.value = chapterIndex
                        _curChapterTitle.value = chapter.title
                    }
                    if (!committed) return@withContext

                    // 有效缓存副本优先: 离线/断网也能直接起播; 清晰度选择在缓存态下不可用,
                    // 播不出时首次重试改走直链并恢复源配置
                    cachedMediaUri(book, chapter)?.let { cachedUri ->
                        publishCachedVideo(cachedUri, index, currentJob, epoch, chapter.url)
                        if (source != null && stillCurrent()) {
                            preloader.preload(
                                book = book,
                                chapters = chapters,
                                centerIndex = chapterIndex,
                                inBookshelf = !book.isNotShelf,
                            ) { target ->
                                WebBook.getContentAwait(
                                    source,
                                    book,
                                    target,
                                    chapters.nextPlayable(target.index + 1, +1)?.url,
                                    needSave = false
                                )
                            }
                        }
                        if (persistProgress && stillCurrent()) {
                            saveRead(book, _curChapterIndex.value, 0L, chapter)
                        }
                        if (stillCurrent()) {
                            upToc()
                        }
                        return@withContext
                    }

                    // 拉章节内容 (needSave=false: 视频内容是 URL 字符串非文件, 不写本地缓存)
                    val nextChapterUrl = chapters.nextPlayable(chapterIndex + 1, +1)?.url
                    val content = runCatching {
                        if (book.isLocal) {
                            chapter.url
                        } else if (source != null) {
                            // 复用已解析的直链 (原版 VideoViewModel.initChapter 同款口径):
                            // 上次播放与 [preloader] 都把结果写在 resourceUrl 上, 命中就不再跑一遍书源规则
                            chapter.resourceUrl ?: WebBook.getContentAwait(
                                source,
                                book,
                                chapter,
                                nextChapterUrl,
                                needSave = false
                            )
                        } else {
                            null
                        }
                    }.onFailure {
                        if (it is CancellationException) throw it
                        AppLog.put("加载章节内容出错: ${it.message}", it)
                        commitIfCurrent {
                            _loadState.value = ChapterLoadState.Error("加载失败: ${it.message}")
                        }
                    }.getOrNull()
                    if (content == null) {
                        return@withContext
                    }
                    if (content.isEmpty()) {
                        commitIfCurrent {
                            _loadState.value = ChapterLoadState.Error("未获取到资源链接")
                        }
                        return@withContext
                    }
                    // 直链回写 + 在架书 PATCH 落库 (实现已收敛至 updateResourceUrl, 音视频共用)
                    if (!book.isLocal) {
                        chapter.updateResourceUrl(content, inBookshelf = !book.isNotShelf)
                    }
                    // 视频书的章节地址是 WebDav 引用: 换成播放器能直连的地址与凭据
                    // (非 WebDav 引用原样使用, 不改其他本地书行为)
                    val isWebDavRef = content.startsWith(BookType.webDavTag)
                    val playable = if (isWebDavRef) resolveWebDavPlayable(content) else null
                    if (isWebDavRef && playable == null) {
                        commitIfCurrent {
                            // 归一失败有三种原因 (服务器已删 / 凭据为空 / 地址转不成 http), 不归咎于凭据
                            _loadState.value =
                                ChapterLoadState.Error("加载失败: WebDav 地址或凭据不可用")
                        }
                        return@withContext
                    }
                    // 解析视频源 (复用同包工具函数)。守卫与 finally 同口径:
                    // 本轮已被切章替换/被加载中切档/被换内容取消时不得再写 _videoUrl/_resolutions,
                    // 否则晚到的解析结果会把新一轮的选择覆盖回默认档
                    parseVideoContent(
                        content = playable?.first ?: content,
                        source = source,
                        index = index,
                        currentJob = currentJob,
                        epoch = epoch,
                        extraHeaders = playable?.second.orEmpty(),
                        chapterUrl = chapter.url,
                    )
                    // 当前章就绪后再预解析前后各一章 (对标小说 contentLoadFinish → preDownload 的时机)
                    if (source != null && stillCurrent()) {
                        preloader.preload(
                            book = book,
                            chapters = chapters,
                            centerIndex = chapterIndex,
                            inBookshelf = !book.isNotShelf,
                        ) { target ->
                            WebBook.getContentAwait(
                                source,
                                book,
                                target,
                                chapters.nextPlayable(target.index + 1, +1)?.url,
                                needSave = false
                            )
                        }
                    }
                    // 持久化阅读进度 (固定本次的章参数, 不读之后可能的当前书)
                    if (persistProgress && stillCurrent()) {
                        saveRead(book, _curChapterIndex.value, 0L, chapter)
                    }
                    // 播到目录尾部时检查新章 (四模式共用 [ChapterTocUpdater]; 原版音视频没有此步,
                    // 追更书播到末章就停, 属缺陷)
                    if (stillCurrent()) {
                        upToc()
                    }
                }
            } catch (e: CancellationException) {
                // 取消不是错误: 对照原版 Coroutine.dispatchCallback 的 !scope.isActive 早退,
                // 被取消的 execute{} 不会走到 onError 弹提示
                throw e
            } catch (e: Exception) {
                AppLog.put("加载章节出错: ${e.message}", e)
                commitIfCurrent {
                    _loadState.value = ChapterLoadState.Error("加载出错: ${e.message}")
                }
            } finally {
                // 成功/失败都收掉加载态; 失败分支的 Error 已在上面写入, 不覆盖。
                // 与身份校验同锁提交: 被替换/换内容的一轮不得把新一轮的 Loading 打成 Idle
                commitIfCurrent {
                    if (_loadState.value is ChapterLoadState.Loading) {
                        _loadState.value = ChapterLoadState.Idle
                    }
                }
            }
        }
            accepted = true
        }
        if (!accepted) return
    }

    /**
     * 目录提交边界读取当前已发布媒体输入的真实章地址与同一目标位置。
     *
     * 冻结创建时的内容代次与实际 [AnalyzeUrlCore] 输入对象, 执行时只验证同一所有者;
     * 旧内容/同 URL 新媒体的迟到结果都不能复用旧资格。
     */
    private fun activeProgressFor(book: Book, expectedEpoch: Int): () -> TocActiveProgress {
        val ownerInput = _videoUrl.value
        val ownerEpoch = expectedEpoch.toLong()
        return {
            val current = curBook
            val chapterUrl = activeChapterUrl
            val index = _curChapterIndex.value
            val chapter = chapterList?.firstOrNull { it.url == chapterUrl }
            if (current == null || current.bookUrl != book.bookUrl ||
                current.origin != book.origin ||
                contentEpoch != expectedEpoch ||
                ownerInput == null ||
                _videoUrl.value !== ownerInput
            ) {
                TocActiveProgress.Preserve
            } else if (chapterUrl == null) {
                TocActiveProgress.Preserve
            } else if (staleProgressChapterUrl != null) {
                // 首次缺章: 只上报真实旧 URL, 由目录事务按旧表仍含该 URL 判定一次重置;
                // 重置提交后旧表不再含该 URL, 后续扫描自动回到 Preserve。
                TocActiveProgress.Reset(chapterUrl, ownerEpoch)
            } else if (chapter != null && chapter.index != index) {
                TocActiveProgress.Preserve
            } else {
                TocActiveProgress.Active(chapterUrl, current.durChapterPos, ownerEpoch)
            }
        }
    }

    /**
     * 播到目录尾部时检查目录有无新章 (四模式共用 [ChapterTocUpdater])。
     *
     * @param force 跳过 canUpdate / 剩余章数 / 节流三重守卫
     */
    fun upToc(force: Boolean = false) {
        val book = curBook ?: return
        val epoch = contentEpoch
        val updater = tocUpdater
        updater.upToc(
            book = book,
            bookSource = curBookSource,
            chapterSize = _chapterSize.value,
            durChapterIndex = _curChapterIndex.value,
            force = force,
            activeProgress = activeProgressFor(book, epoch),
            requestOwner = {
                isCurrentContent(epoch) && tocUpdater === updater &&
                    curBook?.bookUrl == book.bookUrl
            },
            activeGate = { progressWriteGate },
        )
    }

    /** 调用方已持 owner 门禁: 媒体输入发布时按真实章址同步展示序号; 目录已换位时
     *  不能沿用请求时的旧序号。 */
    private fun acceptPublishedChapterLocked(chapterUrl: String, requestJob: Job? = null): Boolean {
        // 同 URL 的旧装载 Job: 其与 detach 发生时登记的 Job 相同, 不能解除 stale;
        // 用户显式重选会由 loadGuard.launch 换新 Job, 新输入发布才允许恢复。
        if (staleProgressChapterUrl == chapterUrl &&
            requestJob != null &&
            staleProgressLoadJob === requestJob
        ) return false
        activeChapterUrl = chapterUrl
        val mapped = chapterList?.firstOrNull { it.url == chapterUrl }
        if (mapped != null) {
            _curChapterIndex.value = mapped.index
            _curChapterTitle.value = mapped.title
            staleProgressChapterUrl = null
            staleProgressLoadJob = null
        } else {
            // 已 detach 时目录暂空也不得自动复活; 只有新目录 mapped 命中才解除。
            val keepDetached = staleProgressChapterUrl != null || chapterList != null
            staleProgressChapterUrl = if (keepDetached) chapterUrl else null
            staleProgressLoadJob = if (keepDetached) requestJob else null
        }
        return true
    }

    /** 缓存副本起播: 清掉上一轮的清晰度入口, 只发布本地媒体引用。 */
    private suspend fun publishCachedVideo(
        cachedUri: String,
        index: Int,
        currentJob: Job?,
        epoch: Int,
        chapterUrl: String,
    ) {
        // 锁序单向 progressGate→loadGuard: 章接纳与媒体状态写入同一门禁段内原子完成,
        // 守卫锁内不得回调门禁 (loading 收尾会重入门禁, 反向嵌套互等)
        progressWriteGate.withLock {
            loadGuard.withCurrentJob(index, currentJob) {
                if (!isCurrentContent(epoch)) return@withCurrentJob
                // 本代媒体输入已真正发布 (守卫与代次在同一点成立): 旧 Job 不得先写 url 再被拒
                if (!acceptPublishedChapterLocked(chapterUrl, currentJob)) return@withCurrentJob
                _videoSource.value = null
                _resolutions.value = emptyList()
                _currentResolutionIndex.value = 0
                _startPositionMs.value = pendingSeekMs
                pendingSeekMs = 0L
                playingFromCache = true
                _autoPlay.value = true
                publishVideoInput(AnalyzeUrlFactories.create("").apply { url = cachedUri })
                mediaInputEpoch = epoch
                progressWriteGate.markStateChangedLocked()
            }
        }
    }

    /** 一次解析的产物 (data 层 [VideoMediaParser]), 在守卫锁外算好, 提交时整体写入。 */
    private fun buildParsedVideo(
        content: String,
        source: BookSource?,
        extraHeaders: Map<String, String> = emptyMap(),
    ): VideoMediaParser.ParsedVideoMedia = VideoMediaParser.parse(content, source, extraHeaders)

    /**
     * 解析视频源内容 (对照 desktop `VideoPlayerViewModel.parseVideoContent` /
     * app `VideoViewModel.parseVideoContent`)。
     *
     * 三段式解析 (与两端完全一致, 保证视频源识别行为对齐):
     *
     * 1. **JSON 对象**: 尝试解析为 [VideoSource] (含 resolutions 列表), 命中则取默认分辨率 URL
     * 2. **`name::url\n` 多分辨率**: 逐行解析 `name::url` 为 [VideoResolution] 列表, 取首个
     * 3. **直接 URL / 内存 m3u8**:
     *    - `http` 开头: 当作直链, 用 [AnalyzeUrlCore] 包装 (带书源 header)
     *    - 其他: 当作内存 m3u8 内容, 用 fakeUrl `https://example.com/memory.m3u8` 作 Referer
     *    - `#BASE:` 前缀: 提取真正的 Referer (前缀行), 余下为 m3u8 内容
     *
     * 解析算法委托 data 层 [VideoMediaParser] (播放页与缓存下载队列共用);
     * 解析在守卫锁外完成, 状态写入整体放在 [ChapterLoadingGuard.withCurrentJob] 内 ——
     * 校验与写入同锁, 切章/加载中切档的作废写不会插在"校验通过 → 写入"之间, 否则晚到的
     * 解析结果会把用户刚选的清晰度覆盖回默认档。
     *
     * @param content 章节正文 (JSON / `name::url\n` 多行 / URL / m3u8 内容)
     * @param source 书源 (AnalyzeUrlCore 构造用)
     * @param index 本章序号 (守卫轮次校验用)
     * @param currentJob 本装载任务的 Job (守卫轮次校验用)
     * @param epoch 本次装载所属的内容代次 (换内容后旧任务不得再写)
     */
    private suspend fun parseVideoContent(
        content: String,
        source: BookSource?,
        index: Int,
        currentJob: Job?,
        epoch: Int,
        extraHeaders: Map<String, String> = emptyMap(),
        chapterUrl: String,
    ) {
        // 早退省一次无谓解析 (权威校验在提交时再做一次, 见下)
        if (!isCurrentContent(epoch) || !loadGuard.isCurrentJob(index, currentJob)) return
        val parsed = buildParsedVideo(content, source, extraHeaders)
        // 锁序单向 progressGate→loadGuard: 章接纳与媒体状态写入同一门禁段内原子完成,
        // 守卫锁内不得回调门禁 (loading 收尾会重入门禁, 反向嵌套互等)
        progressWriteGate.withLock {
            loadGuard.withCurrentJob(index, currentJob) {
                if (!isCurrentContent(epoch)) return@withCurrentJob
                val parsedError = parsed.error
                if (parsedError != null) {
                    playingFromCache = false
                    _videoSource.value = parsed.videoSource
                    _resolutions.value = parsed.resolutions
                    _currentResolutionIndex.value = parsed.resolutionIndex
                    _loadState.value = ChapterLoadState.Error(parsedError)
                    return@withCurrentJob
                }
                val parsedUrl = checkNotNull(parsed.url) { "Successful video parse must provide a URL" }
                // 旧 Job 的迟到解析不得先写 url/分辨率再被拒; 先按真实章址接纳。
                if (!acceptPublishedChapterLocked(chapterUrl, currentJob)) return@withCurrentJob
                // 写序必须先改状态源再发 url: 上一版把 currentResolutionIndex 排在两个 flow
                // 之后且它根本不是状态源, 收集器抢跑时只能读到刚被 loadChapter 重置的 0
                // → defaultIndex>0 的源「钮显示第 1 档、实际播第 N 档」。
                _videoSource.value = parsed.videoSource
                _resolutions.value = parsed.resolutions
                _currentResolutionIndex.value = parsed.resolutionIndex
                _startPositionMs.value = pendingSeekMs
                pendingSeekMs = 0L
                playingFromCache = false
                _autoPlay.value = true
                publishVideoInput(parsedUrl)
                mediaInputEpoch = epoch
                progressWriteGate.markStateChangedLocked()
            }
        }
    }

    /**
     * 切换清晰度 (对照 desktop `VideoPlayerViewModel.switchResolution` /
     * app `VideoPlayActivity.switchResolution`): 当前流列表内换档, 不回源不重跑取数。
     *
     * 加载中切档: 先取消在途装载 (真取消) 并把加载态归 Idle, 起播等待改由播放器
     * isBuffering 口径表达 (与 [prepareDirectReload] 同一先例); 续播位置以在途装载
     * 已记的待用点为准 —— 控制器此刻已停, 调用方从控制器现取的位置恒为 0。
     *
     * 注: app 端切换分辨率会重建 ExoPlayer 并 seekTo 原位置; desktop 端因播放库不同,
     * 本 VM 只更新 [videoUrl] State, UI 层订阅后自行处理播放器重建与 seek。
     *
     * @param index 清晰度索引 (0-based)
     * @param seekPositionMs 切换后跳转到的位置 (毫秒, 0 = 从头播)。与 [_videoUrl] 同拍写入，
     *   渲染层订阅新 url 时从 [startPositionMs] 取到它就是它。
     */
    fun switchResolution(index: Int, seekPositionMs: Long = 0L) {
        progressWriteGate.withLockBlocking {
            val source = _videoSource.value ?: return@withLockBlocking
            val resolution = source.getResolution(index) ?: return@withLockBlocking
            val startMs = cancelInFlightLoad(seekPositionMs)
            // 手选清晰度即明确不走缓存副本 (缓存件只对应下载时的那一档)
            playingFromCache = false
            _currentResolutionIndex.value = index
            // 同一条流换档: 保持用户当前暂停意图, 不强制起播
            _autoPlay.value = false
            _startPositionMs.value = startMs
            publishVideoInput(AnalyzeUrlFactories.create(
                rawUrl = resolution.url,
                // 本地书无书源 (loadChapter 对 null source 已明确容忍), 此处不得提前 return:
                // 上一版 `curBookSource ?: return` 使本地多分辨率书点清晰度完全无反应
                source = curBookSource,
                headerMapF = resolution.headers.ifEmpty { source.headers },
            ))
        }
    }

    /** 下一个可播章节 (跳过卷头: isVolume 是 TVBox 线路分组头, 不可播); 无可播返回 null。 */
    private fun List<BookChapter>.nextPlayable(fromIndex: Int, step: Int): BookChapter? {
        var index = fromIndex
        while (index in indices) {
            val chapter = get(index)
            if (!chapter.isVolume) return chapter
            index += step
        }
        return null
    }

    /** 加载中切档的前置: 取消在途装载并把加载态归 Idle (真取消), 返回续播位置 (毫秒)。 */
    private fun cancelInFlightLoad(seekPositionMs: Long): Long {
        // 加载中切档必须在写状态源前取消在途装载, 否则其解析完成时会写 _videoUrl
        // 把刚选的档覆盖回默认档 (loadGuard.clear 为真取消; 被取消任务的 finally 因
        // isCurrentJob 不成立不会来改写加载态)
        val loading = _loadState.value is ChapterLoadState.Loading
        if (loading) {
            loadGuard.clear()
            _loadState.value = ChapterLoadState.Idle
        }
        val startMs = if (loading) pendingSeekMs.coerceAtLeast(0L) else seekPositionMs
        pendingSeekMs = 0L
        return startMs
    }

    /**
     * 刷新当前章节 (对照 desktop `VideoPlayerViewModel.refreshChapter` /
     * app `VideoViewModel.refreshChapter`)。
     *
     * 清空当前视频源并重新加载 (用于播放出错时重试)。
     * 若章节列表尚未加载或为空，走完整内容装载 (目录重新拉取)。
     *
     * 先清 [BookChapter.resourceUrl] 再重拉 (原版 VideoViewModel.refreshChapter 同款):
     * 不清的话 [loadChapter] 会命中缓存拿到同一条失效直链, 重试等于空转。
     *
     * @param persistProgress 是否持久化章节进度, 透传给 [loadChapter]; app 端传 false
     *   避免覆盖已保存的播放位置。
     * @param seekPositionMs 刷新后从哪续播 (调用方从播放器现取当前位置; 0 = 从头)。
     */
    fun refreshChapter(persistProgress: Boolean = true, seekPositionMs: Long = 0L) {
        // 直投地址就是一条固定 URI, 没有“重新拉取章节内容”可做 (刷新钮在直投态不渲染)
        if (isDirect) return
        val book = curBook
        if (book != null && chapterList.isNullOrEmpty()) {
            // 目录还没拉到: 同一本书重新走完整装载 (不涉内容交接, 不需保存旧内容)
            val startIndex = _curChapterIndex.value
            launchContent(outgoingSnapshot = null) { epoch ->
                withContext(mainDispatcher) {
                    ensureActive()
                    if (!isCurrentContent(epoch)) return@withContext
                    resetForNewContent(direct = null, epoch = epoch)
                }
                if (!isCurrentContent(epoch)) return@launchContent
                loadBookContent(
                    book = book,
                    isSearchBook = false,
                    startChapterIndex = startIndex,
                    persistProgress = persistProgress,
                    locateProvider = { null },
                    epoch = epoch,
                )
            }
            return
        }
        chapterList?.getOrNull(_curChapterIndex.value)?.resourceUrl = null
        loadChapter(_curChapterIndex.value, persistProgress, seekPositionMs)
    }

    /**
     * 播放器错误统一重试策略 (仅首次重试)。
     *
     * 供 app 端 onPlayerError / desktop 端 mpv 播放失败事件复用, 消除两端重复实现。
     * 未重试过则置标记并刷新章节 (重新拉取章节内容), 已重试过返回 false 由调用方自行处理。
     *
     * 标记重置时机对齐原版 (VideoPlayActivity listener): 播放器真正进入 STATE_READY
     * (播放成功) 才由调用方经 [resetRetryOnPlayError] 重置; 链接不可用时播放器永不
     * READY, 标记不再被重置, 同一章节只自动重试一次, 避免无限重试循环 (双重进度条闪烁)。
     *
     * @param seekPositionMs 重试时续播位置 (调用方从播放器现取; 0 = 从头)。
     * @return true 已触发重试, false 已重试过需调用方自行处理
     */
    fun retryOnPlayError(seekPositionMs: Long = 0L): Boolean {
        // 直投态的“重试”等于重新解析章节内容, 而直投根本没有章节可重新解析:
        // 这里必须返回 false 让平台层把错误真报给用户, 严禁返回 true 把错误静默吞成一次空重试。
        // （不=直投无救: 报错后遮罩上的「重新加载」走 prepareDirectReload + 控制器 reload,
        //  按原地址与原请求头重新起播; 不做成自动重试是为了避开“无人接管的失败循环”）
        if (isDirect) return false
        if (hasRetriedOnError) return false
        hasRetriedOnError = true
        // 缓存副本播不出: 本次重试改走直链, 不拿同一条坏缓存再试一遍
        if (playingFromCache) {
            chapterAt(_curChapterIndex.value)?.let { chapter ->
                cacheBypassKey = mediaCacheKey(curBook, chapter)
            }
            playingFromCache = false
        }
        refreshChapter(persistProgress = false, seekPositionMs = seekPositionMs)
        return true
    }

    /**
     * 重置播放错误重试标记 (对齐原版 VideoPlayActivity: STATE_READY 时置回 false)。
     *
     * 播放器真正开始播放 (READY) 后调用, 允许后续再次出错时再自动重试一次;
     * 由平台层播放器监听 STATE_READY 回调驱动, 内容解析成功不重置 (见 [retryOnPlayError])。
     */
    fun resetRetryOnPlayError() {
        hasRetriedOnError = false
    }

    /**
     * 播放侧错误上报为加载失败 ([ChapterLoadState.Error]) —— [loadState] 的唯一写入口。
     *
     * 上一版由 ScreenModel 直接写 `UiState.loadState`，而 combine 每次发射都用本 VM 的
     * loadState 覆盖回去 → 错误占位会被下一次无关发射无声抹掉 (黑屏无重试钮)。
     */
    fun reportPlayError(message: String) {
        // 直投态的失败与「章节加载失败」不是一回事: 没有书源规则可重跑, 也没有新直链可拿,
        // 遮罩上那颗钮只会按原地址重新起播 —— 不说清楚, 用户会以为它能“刷新出”一条新地址
        _loadState.value = if (isDirect) {
            ChapterLoadState.Error(
                "$message\n外部地址无章节可重新解析：重新加载 = 按原地址与原请求头重新起播"
            )
        } else {
            ChapterLoadState.Error(message)
        }
    }

    /**
     * 切换到下一章 (对照 desktop `VideoPlayerViewModel.moveToNextChapter` /
     * app `VideoPlayActivity.playNextChapter`)。
     *
     * 切章重置视频播放位置为 0: [loadChapter] 默认 persistProgress=true → saveRead(index, 0)
     * (对照 app `VideoViewModel.changeChapter`: `position = 0L; saveRead(0L)`),
     * 避免下次进入新章节误 seek 到旧位置。
     *
     * @return true 切换成功, false 已到末章
     */
    fun moveToNextChapter(): Boolean {
        val cur = _curChapterIndex.value
        val size = _chapterSize.value
        if (isDirect) return false
        if (cur >= size - 1) return false
        // 卷头 (TVBox 线路分组头) 不可播: 连播跳到下一个可播章节 (目录未在内存时按序号直取, 行为同旧版)
        val next = chapterList?.nextPlayable(cur + 1, +1)?.index ?: (cur + 1).takeIf { it < size }
        if (next == null) return false
        loadChapter(next, clearTocRequest = true)
        return true
    }

    /**
     * 切换到上一章 (对照 desktop `VideoPlayerViewModel.moveToPrevChapter` /
     * app `VideoPlayActivity.playPrevChapter`)。
     *
     * 切章重置视频播放位置为 0: 同 [moveToNextChapter], 由 [loadChapter] 持久化。
     *
     * @return true 切换成功, false 已到首章
     */
    fun moveToPrevChapter(): Boolean {
        if (isDirect) return false
        val cur = _curChapterIndex.value
        if (cur <= 0) return false
        val prev = chapterList?.nextPlayable(cur - 1, -1)?.index ?: (cur - 1).takeIf { it >= 0 }
        if (prev == null) return false
        loadChapter(prev, clearTocRequest = true)
        return true
    }

    /**
     * 持久化阅读进度 (对照 desktop `VideoPlayerViewModel.saveRead` /
     * app `VideoViewModel.saveRead` + `Book.saveRead` 扩展)。
     *
     * PATCH books 表进度字段 (durChapterIndex / durChapterPos / durChapterTime / durChapterTitle),
     * 避免整行 update 冲掉后台 updateToc/refreshBookInfo 写入的最新元数据
     * (参考 `ReadBookViewModelShared.saveProgress`)。
     *
     * 同步回写 [curBook] 内存字段, 供 [uploadProgress] 构造 [BookProgress] 使用。
     *
     * @param index 当前章节序号
     * @param positionMs 视频位置 (毫秒, 转 Int 写入 durChapterPos; 默认 0 = 章节切换重置)
     */
    private suspend fun saveRead(book: Book, index: Int, positionMs: Long, chapter: BookChapter?) {
        val snapshot = progressWriteGate.snapshotBlocking { ticket ->
            if (staleProgressChapterUrl != null) return@snapshotBlocking null
            val chapterUrl = activeChapterUrl ?: return@snapshotBlocking null
            if (chapter?.url != chapterUrl) return@snapshotBlocking null
            val currentChapter = chapterList?.firstOrNull { it.url == chapterUrl }
                ?: return@snapshotBlocking null
            if (currentChapter.index != index) return@snapshotBlocking null
            if (_videoUrl.value == null) return@snapshotBlocking null
            ChapterProgressSnapshot(
                book = book,
                durChapterIndex = index,
                durChapterPos = positionMs.toInt(),
                chapter = currentChapter,
                chapterUrl = chapterUrl,
                stillCurrent = { staleProgressChapterUrl == null },
                writeTicket = ticket,
            )
        } ?: return
        runCatching {
            ChapterProgressStore.save(snapshot)
        }.onFailure {
            AppLog.put("保存阅读进度出错: ${it.message}", it)
        }
    }

    /**
     * 应用目录回传的章节定位 (对照 app `VideoViewModel.initData` override 分支:
     * curBook.durChapterIndex = overrideIndex; curBook.durChapterPos = overridePos;
     * saveRead(overridePos.toLong()))。
     *
     * 只记录目标定位; 实际媒体输入发布后才由保存链落库。书签/路由带入的定位不走这里 ——
     * 它们由 [initData] 的 `chapterIndexOverride` 在对账之后统一施加。
     *
     * @param book 当前书籍 (与 [curBook] 同一引用)
     * @param chapterIndex 章节序号
     * @param chapterPos 视频位置 (Int, 对齐 Book.durChapterPos 精度; 负值 = 片尾编码)
     */
    /** 调用方已持 owner 门禁: 章节覆盖的纯内存部分 (进度字段与 curBook 绑定)。 */
    private fun applyChapterOverrideLocked(book: Book, chapterIndex: Int, chapterPos: Int) {
        curBook = book
        book.durChapterIndex = chapterIndex
        book.durChapterPos = chapterPos
        playbackIdentity = null
        activeChapterUrl = null
    }

    /**
     * 上传阅读进度到 WebDav (对照 app `BaseReadViewModel.uploadProgress` +
     * `ReadBookViewModelShared.uploadProgressAwait`)。
     *
     * 走 [progressSyncScope] (不随 UI scope 取消), 先读 DB 最新行再上传,
     * 避免内存 book 实体与 DB 不一致。仅在书架内 (非 notShelf) 且开启同步时上传。
     */
    fun uploadProgress() {
        val book = curBook ?: return
        if (book.isNotShelf) return
        progressSyncScope.launch {
            AppWebDavShared.syncProgress(
                book = book,
                manual = false,
            )
        }
    }

    /** 进入活跃期 (对照原版 VideoPlayActivity.onResume): 开始阅读计时。 */
    fun onResume() {
        // 直投不进阅读计时 (外部分享一个链接不构成任何一本书的阅读行为)
        if (isDirect) return
        ReadTimeRecorder.start(ReadTimeRecorder.Source.VIDEO, curBook?.name ?: "")
    }

    /**
     * 离开活跃期 / 退出时保存真实进度 (对照 app `VideoPlayActivity.onPause`:
     * saveRead + uploadProgress)。
     *
     * 两步编排:
     * 1. [saveRead] books 表存 durChapterPos (片尾 -1 编码"停在章末", 对照 app)
     * 2. [uploadProgress] WebDav 上传 (书架内且开启同步时)
     *
     * @param positionMs 当前播放位置 (毫秒)
     * @param durationMs 媒体总时长 (毫秒, 0 = 未知时长按原位置存)
     */
    /** 视频位置的书内编码: 接近片尾存 -1 (停在章末, 下次从头播), 否则当前毫秒 (对照 app onPause)。 */
    fun encodedLivePosition(positionMs: Long, durationMs: Long): Int {
        val atEnd = durationMs > 0 && positionMs > durationMs - 1000L
        return (if (atEnd) -1L else positionMs).toInt()
    }

    fun onExit(positionMs: Long, durationMs: Long) {
        // 直投不留痕: 既不存进度也不上传, 还不通知书架刷新
        if (isDirect) return
        // 退出时固定书/章/位置参数: 异步落库/上传不得回头读“当前书”(单页换内容后已是新书)
        val book = curBook ?: return
        // 结束视频计时 (对照 app onPause: ReadTimeRecorder.end)
        ReadTimeRecorder.end(ReadTimeRecorder.Source.VIDEO)
        ReadTimeRecorder.flushAll()
        val snapshot = progressWriteGate.snapshotBlocking { ticket ->
            val chapterUrl = activeChapterUrl ?: return@snapshotBlocking null
            val index = _curChapterIndex.value
            val chapter = chapterList?.firstOrNull { it.url == chapterUrl }
                ?: return@snapshotBlocking null
            if (chapter.index != index) return@snapshotBlocking null
            ChapterProgressSnapshot(
                book,
                index,
                encodedLivePosition(positionMs, durationMs),
                chapter,
                chapterUrl,
                stillCurrent = { staleProgressChapterUrl == null },
                writeTicket = ticket,
            )
        } ?: return
        // books 表 durChapterPos + 通知书架 + WebDav 上传; 走 progressSyncScope, 不随 UI scope 取消。
        // 先落库再上传 (与 old onPause 同顺序), 上传不阻塞退出
        progressSyncScope.launch {
            if (staleProgressChapterUrl == null) ChapterProgressStore.save(snapshot)
            postEvent(EventBus.UP_BOOKSHELF, snapshot.book.bookUrl)
            if (!snapshot.book.isNotShelf) {
                AppWebDavShared.syncProgress(book = snapshot.book, manual = false)
            }
        }
    }

    /**
     * 构造视频书签 (不写库, 由调用方决定是否落库)。
     *
     * 供 app 端 addBookmark / desktop 端书签入口复用, 消除两端重复构造逻辑。
     * 字段映射参考 app 端 addBookmark, 视频场景 chapterPos=0 / bookText=""。
     *
     * @param positionMs 当前播放位置 (毫秒, 写入 content 显示用)
     * @param durationMs 媒体总时长 (毫秒, 写入 content 显示用)
     * @param bookName 书名 (调用方取 curBook.name)
     * @param chapterIndex 章节序号
     * @param chapterName 章节标题
     * @return 构造好的 [Bookmark], curBook 为 null 时返回 null
     */
    fun createBookmark(
        positionMs: Long,
        durationMs: Long,
        bookName: String,
        chapterIndex: Int,
        chapterName: String,
    ): Bookmark? {
        val book = curBook ?: return null
        return Bookmark(
            time = systemCurrentTimeMillis(),
            bookName = bookName,
            bookAuthor = book.author,
            chapterIndex = chapterIndex,
            // 记真实播放位置 (毫秒): 点书签要回到这个位置, 而不是从头播
            chapterPos = positionMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
            chapterName = chapterName,
            bookText = "",
            content = "${positionMs / 1000}s / ${durationMs / 1000}s",
        )
    }
}
