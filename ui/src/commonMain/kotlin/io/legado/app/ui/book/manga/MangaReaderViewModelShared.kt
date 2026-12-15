package io.legado.app.ui.book.manga

import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.TocActiveProgress
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.model.chapter.ChapterLoadState
import io.legado.app.model.chapter.ChapterLoadingGuard
import io.legado.app.model.chapter.ChapterPreDownloader
import io.legado.app.model.chapter.ChapterProgressSnapshot
import io.legado.app.model.chapter.ChapterProgressWriteGate
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.chapter.ChapterWindowSlot
import io.legado.app.model.chapter.chapterWindowIndices
import io.legado.app.model.chapter.chapterWindowSlotOf
import io.legado.app.model.chapter.resolveChapter as resolveChapterShared
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionState
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.manga.config.MangaColorFilterConfig
import io.legado.app.ui.book.manga.config.MangaFooterConfig
import io.legado.app.ui.book.manga.entities.BaseMangaPage
import io.legado.app.ui.book.manga.entities.MangaChapter
import io.legado.app.ui.book.manga.entities.MangaContent
import io.legado.app.ui.book.manga.entities.MangaPage
import io.legado.app.ui.book.manga.entities.ReaderLoading
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.book.changesource.onBookSourceChangeCommitted
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.mapIndexed
import io.legado.app.utils.postEvent
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/**
 * 漫画图片提取器跨平台抽象。
 *
 * 对应 app 端 [io.legado.app.help.book.BookHelp.flowImages], 该方法依赖
 * ChapterContentParser + AnalyzeUrl (重平台绑定), 留 app 端实现。actual 平台
 * 启动时注入实现, 供 [MangaReaderViewModelShared.getManageChapter] 调用。
 */
interface MangaImageExtractor {
    /**
     * 从章节正文提取图片 URL 流 (对应 app 端 `BookHelp.flowImages(bookChapter, content)`)。
     *
     * @param bookChapter 章节信息 (用于取书源 / baseUrl)
     * @param content 章节正文 (BookHelp.getContent / WebBook.getContentAwait 返回)
     * @return 图片 URL 流 (distinctUntilChanged 由调用方处理)
     */
    fun flowImages(bookChapter: BookChapter, content: String): Flow<String>
}

/**
 * 滚动跨章切章请求的 owner 快照: 登记时刻的批次身份 (书址/源址/装载代际) 与活动章。
 *
 * 中心页回调等锁期间 [setProgress]/[openChapter]/[changeSource] 可能已改活动状态,
 * 进锁后与实时状态核对, 任一不符整单拒绝, 旧请求不得把目标页应用到新活动章。
 */
data class ChapterMoveOwner(
    val bookUrl: String,
    /** 书源地址 (null 为有效值, 与当前无源状态相等) */
    val sourceUrl: String?,
    val generation: Int,
    val durChapterIndex: Int,
)

/**
 * 漫画阅读器配置 (actual 平台注入)。
 *
 * 封装 app 端 [io.legado.app.help.config.AppConfig] 中漫画相关配置项,
 * actual 平台 (Android / 桌面) 从各自 AppConfig 读取后注入。
 *
 * @param hideMangaTitle 是否隐藏漫画标题 (对应 AppConfig.hideMangaTitle), 默认 false
 * @param preDownloadNum 页级图片预载页数 (对应 AppConfig.mangaPreDownloadNum, 原版
 *   setRecyclerViewPreloader 的预载窗口; 0 表示数量不限制, 1..30 为有限窗口 (在途容量 1.5N);
 *   章节批量预下载原版走小说的 AppConfig.preDownloadNum, 不在本配置内,
 *   见 [MangaReaderViewModelShared.preDownload]), 默认 10
 * @param syncBookProgressPlus 是否启用增强版进度同步 (对应 AppConfig.syncBookProgressPlus), 默认 false
 * @param horizontal 横向翻页模式 (对应 Book.ReadConfig.mangaHorizontal), 默认 true
 * @param autoPageSpeed 自动翻页速度 (对应 AppConfig.mangaAutoPageSpeed), 默认 3
 * @param grayEnabled 灰度滤镜 (对应 AppConfig.enableMangaGray), 默认 false
 * @param colorFilterConfig 颜色滤镜矩阵 (对应 AppConfig.mangaColorFilter), 默认无操作
 * @param gifAutoNext GIF 播完自动翻页 (对应 AppConfig.enableMangaGifAutoNext), 默认 false
 * @param disablePageAnim 禁用翻页动画 (对应 AppConfig.disableMangaPageAnim), 默认 false
 * @param footerConfig 页脚信息条配置 (对应 AppConfig.mangaFooterConfig), 默认全显
 */
data class MangaReaderConfig(
    val hideMangaTitle: Boolean = false,
    val preDownloadNum: Int = 10,
    val syncBookProgressPlus: Boolean = false,
    val horizontal: Boolean = true,
    val autoPageSpeed: Int = 3,
    val grayEnabled: Boolean = false,
    val colorFilterConfig: MangaColorFilterConfig = MangaColorFilterConfig(),
    val gifAutoNext: Boolean = false,
    val disablePageAnim: Boolean = false,
    val footerConfig: MangaFooterConfig = MangaFooterConfig(),
) {
    companion object {
        val DEFAULT = MangaReaderConfig()
    }
}

/**
 * KMP 版漫画阅读 ViewModel: 用 StateFlow 替代 app 端 [io.legado.app.ui.book.manga.ReadMangaViewModel]
 * 的 LiveData, 业务逻辑原样下沉, 依赖经 provider 间接访问。
 *
 * 与 app 端 [io.legado.app.ui.book.manga.ReadMangaViewModel] 的对应:
 * - 状态流 [book]/[bookSource]/[chapterList]/[durChapterIndex]/[durChapter]/[durChapterPos]/
 *   [mangaContent]/[loadState] 对应 app 端 curBook/curBookSource/chapterListData/
 *   durChapterIndex/durChapterPos/upContentLiveData/loadFailLiveData/showLoadingLiveData
 * - [loadContent]/[contentLoadFinish]/[moveToNextChapter]/[moveToPrevChapter]/[saveRead]/
 *   [preDownload]/[cancelPreDownloadTask] 方法签名与 app 端一致
 * - BookHelp.getContent/hasContent/delContent → [BookStorageProviders.get];
 *   BookHelp.flowImages → [imageExtractor]; AppConfig.hideMangaTitle → [config]
 *
 * 三章窗口装载的公共部分已收敛至 `io.legado.app.model.chapter` (四模式共用):
 * 窗口判定 [io.legado.app.model.chapter.chapterWindowSlotOf]、装载守卫与任务表
 * [io.legado.app.model.chapter.ChapterLoadingGuard]、章节解析
 * [io.legado.app.model.chapter.resolveChapter]、预下载
 * [io.legado.app.model.chapter.ChapterPreDownloader]、目录自动更新
 * [io.legado.app.model.chapter.ChapterTocUpdater]、进度落库与云同步
 * [io.legado.app.model.chapter.ChapterProgressStore]。
 *
 * 不下沉部分 (留 app 端薄壳):
 * - initData(intent: Intent) 的 Intent 解包 (Android 特有)
 * - syncBookProgress (非 plus 路径, 云端新进度自动应用) / autoChangeSource (BaseReadViewModel 基类)
 * - changeSource/applyProgress 回调 (BaseReadViewModel 模板方法)
 *
 * @param scope 协程作用域, actual 平台注入 (Android=viewModelScope / 桌面=应用主作用域)
 * @param imageExtractor 漫画图片提取器 (actual 平台注入, 封装 BookHelp.flowImages)
 * @param config 漫画阅读器配置 (actual 平台从 AppConfig 读取后注入; 菜单项切换后由
 *   ScreenModel 经 [config] 刷新, 保证切章/重载时读到新值, 不是一次性快照)
 */
class MangaReaderViewModelShared(
    private val scope: CoroutineScope,
    private val imageExtractor: MangaImageExtractor,
    var config: MangaReaderConfig = MangaReaderConfig.DEFAULT,
) {
    /** Session 归属: 本引擎实例 (普通类, 不随书籍实体变化)。 */
    private val sessionOwner = this

    /** 本次绑定的书籍会话; null = 未绑定/已释放。 */
    private var session: BookSession? = null

    /** Session 状态订阅; 只对当前已接纳的书籍生效。 */
    private var sessionStateJob: Job? = null
    @Volatile
    private var sessionListenerOwner: BookSession? = null

    /** 路由已接纳的内容键与引擎已完成初始装载的内容键。 */
    private var acceptedKey: BookContentKey? = null
    private var engineKey: BookContentKey? = null
    private var acceptedRef: BookRef? = null

    /** 首次/加载中的目录选章按章址排队, 普通序号定位按最新一次覆盖。 */
    private var pendingTocSelection: ChapterSelection? = null
    private var pendingLocateIndex: Int? = null
    private var pendingLocatePos = 0

    /** 初始化请求处理中; 只用于避免同书选择重复发起初始化。 */
    @Volatile
    private var initializing = false

    /** 路由冷恢复种子: 当前已接纳书籍的快照 (复制后才交出)。 */
    private val _acceptedBookRef = MutableStateFlow<BookRef?>(null)
    val acceptedBookRef: StateFlow<BookRef?> = _acceptedBookRef.asStateFlow()
    val hasAcceptedRouteContent: Boolean get() = acceptedKey != null

    /** 统一的一次性定位请求出口 (由 ScreenModel 注入)。 */
    var onPositionRequested: ((chapterIndex: Int, page: Int) -> Unit)? = null

    /** 最近一次 Session 目录/书籍实例 (引用变化才接纳; 内容相同不重拷目录)。 */
    private var lastSessionChapters: List<BookChapter>? = null
    private var lastSessionBook: Book? = null

    // region 状态流: 外部只读 StateFlow, 适配 Compose 重组
    private val _book = MutableStateFlow<Book?>(null)
    val book: StateFlow<Book?> = _book.asStateFlow()

    private val _bookSource = MutableStateFlow<BookSource?>(null)
    val bookSource: StateFlow<BookSource?> = _bookSource.asStateFlow()

    private val _chapterList = MutableStateFlow<List<BookChapter>>(emptyList())
    val chapterList: StateFlow<List<BookChapter>> = _chapterList.asStateFlow()

    private val _durChapterIndex = MutableStateFlow(0)
    val durChapterIndex: StateFlow<Int> = _durChapterIndex.asStateFlow()

    private val _durChapter = MutableStateFlow<BookChapter?>(null)
    val durChapter: StateFlow<BookChapter?> = _durChapter.asStateFlow()

    private val _durChapterPos = MutableStateFlow(0)
    val durChapterPos: StateFlow<Int> = _durChapterPos.asStateFlow()

    private val _mangaContent = MutableStateFlow<MangaContent?>(null)
    val mangaContent: StateFlow<MangaContent?> = _mangaContent.asStateFlow()

    /**
     * 章节加载状态 (四模式共用类型 [ChapterLoadState])。
     *
     * 初值 Loading: 对照 app 端 activity_manga.xml 的 fl_loading 默认可见 / ReadMangaActivity
     * loadingVisible=true, 进入即转圈, 由 upContent 或加载失败置回。
     *
     * 旧实现是 `_loading: StateFlow<Boolean>` + `_error: SharedFlow<Pair<String, Boolean>>`
     * 两份状态: error 用 SharedFlow 是为了绕过 StateFlow 的去重 (同一错误重试后不再发 →
     * 转圈停不下来)。合并后不再需要该绕路: 重试先置 Loading 再置 Error, 两次变化必发。
     */
    private val _loadState = MutableStateFlow<ChapterLoadState>(ChapterLoadState.Loading)
    val loadState: StateFlow<ChapterLoadState> = _loadState.asStateFlow()

    /**
     * 前/后章装载状态 (列表首尾占位条: Loading 转圈, Error 文案 + 重新加载)。
     * 按槽位而非章号记: 窗口移位 (切章/换代/换书) 时整槽重置, 由随后的 [loadContent] 重新置 Loading。
     */
    private val _prevLoadState = MutableStateFlow<ChapterLoadState>(ChapterLoadState.Idle)
    val prevLoadState: StateFlow<ChapterLoadState> = _prevLoadState.asStateFlow()
    private val _nextLoadState = MutableStateFlow<ChapterLoadState>(ChapterLoadState.Idle)
    val nextLoadState: StateFlow<ChapterLoadState> = _nextLoadState.asStateFlow()

    /**
     * 内容重建身份号: [upContent] 每发布一次新内容自增。
     *
     * 供 UI 判定"这份内容是不是新的一份"。不能改用内容实例本身 —— [MangaContent] 与
     * [MangaPage] 都是 data class, 内容层 effect 以它为 key 时走 equals (`GapComposer.kt:842`):
     * 目录点当前章重载三章后逐元素相等, effect 不重启, 定位请求无人消费 (视口不动)。
     */
    private val _contentEpoch = MutableStateFlow(0)
    val contentEpoch: StateFlow<Int> = _contentEpoch.asStateFlow()

    /**
     * 装载代际: [clearMangaChapter] 每次换代自增。
     *
     * 定位请求发出时记录当时代际, 内容发布时标注当前代际 (同一快照写入 [MangaContent]):
     * 消费端据此拒绝旧代批次 —— combine 异步收集窗口内新请求可能先落在旧 items 上,
     * 靠内容自身代际识别, 不靠另读当前 book 冒充。
     */
    private val _generation = MutableStateFlow(0)
    val generation: Int get() = _generation.value
    // endregion

    // region 内部状态 (对应 app 端 ReadMangaViewModel 字段)
    /**
     * 章节总数上界 = 内存目录长度 ([_chapterList], 唯一真源)。
     *
     * 派生而非 var 快照: 目录补全、换源与 [resolveChapter] 的库兜底都直接改内存目录;
     * 独立计数不回写时上界会与真实目录脱节, openChapter 的 `index < chapterSize`、
     * 上一章/下一章的 simulatedChapterSize 判据会按旧值静默拒绝。
     *
     * 内存目录若偏短/未就绪, 由 [resolveChapter] 的库兜底顺带整表重载来自愈, 不在这里掺
     * 第二个真源 (原版靠 `?: getChapterCount(bookUrl)` 兜底, 是因为 LiveData 的 postValue
     * 让 `.value` 在此刻恒为 null; StateFlow 赋值同步, 主路径本就该是内存)。
     */
    val chapterSize: Int get() = _chapterList.value.size

    /** 模拟追读解锁上界; 未开启模拟阅读时等于 [chapterSize] (同样改为派生, 不再快照)。 */
    private val simulatedChapterSize: Int
        get() = _book.value?.takeIf { it.readSimulating() }?.simulatedTotalChapterNum()
            ?: chapterSize
    /** 已触发过云进度拉取的 bookUrl：每本书打开只拉一次 (原版 initManga 仅入口同步一次)。 */
    private var cloudSyncedBookUrl: String? = null
    /** 当前章节图片数 (对照 app 端 curMangaChapter.imageCount), 供 ScreenModel 信息条/书签使用 */
    val currentImageCount: Int get() = curMangaChapter?.imageCount ?: 0
    var chapterChanged = false
        private set
    private var prevMangaChapter: MangaChapter? = null
    private var curMangaChapter: MangaChapter? = null
    private var nextMangaChapter: MangaChapter? = null

    // region 当前书任务子树 (换书/换源时整树取消并等真正退休)
    private var contentScope: CoroutineScope = newContentScope()
    private var downloadScope: CoroutineScope = newDownloadScope()

    private fun newContentScope(): CoroutineScope =
        screenModelScope("漫画内容", parent = scope.coroutineContext[Job])

    private fun newDownloadScope(): CoroutineScope =
        screenModelScope("漫画预下载", IoDispatcher, parent = contentScope.coroutineContext[Job])

    /**
     * 作废当前书的任务子树 (装载/预下载), 重建下一本书的工具实例并返回退休 Job。
     *
     * 先在 owner 门禁内解除当前章归属, 再替换任务子树; 取消在替换段外执行。
     * Session 状态订阅不在这里取消: 换书/换源由各自的绑定或观察链单独接续。
     */
    private suspend fun retireBookContentTasks(): Job? {
        progressWriteGate.withStateBlocking {
            activeChapterUrl = null
            targetChapterUrl = null
        }
        val retired = withContext(mainDispatcher) {
            val old = contentScope.coroutineContext[Job]
            contentScope = newContentScope()
            downloadScope = newDownloadScope()
            loadGuard = ChapterLoadingGuard(contentScope)
            preDownloader = newPreDownloader()
            old
        }
        retired?.cancel()
        return retired
    }

    private fun resetContentForSwitch(requestedBook: Book) {
        val detach = progressWriteGate.withStateBlocking {
            _book.value = requestedBook
            _bookSource.value = null
            _chapterList.value = emptyList()
            lastSessionChapters = null
            _durChapterIndex.value = requestedBook.durChapterIndex
            _durChapterPos.value = 0
            _durChapter.value = null
            _loadState.value = ChapterLoadState.Loading
            // 旧内容不再是已生效内容
            publishedContentKey = null
            activeChapterUrl = null
            val cleanup = clearMangaChapterLocked()
            upContent()
            cleanup
        }
        detach()
    }
    // endregion

    /** 装载守卫 + 任务表 (四模式共用, 见 [ChapterLoadingGuard]); 同章新任务替换旧任务。 */
    private var loadGuard = ChapterLoadingGuard(contentScope)

    private fun newPreDownloader(): ChapterPreDownloader {
        // 守卫、触发作用域与下载作用域同批冻结: 旧预下载器迟到调用不得落进新子树
        val guard = loadGuard
        val triggerScope = contentScope
        val taskScope = downloadScope
        lateinit var preDownloader: ChapterPreDownloader
        preDownloader = ChapterPreDownloader(
            scope = triggerScope,
            downloadScope = taskScope,
            preDownloadNum = { AppConfigProviders.get().preDownloadNum },
            chapterSize = { chapterSize },
            durChapterIndex = { _durChapterIndex.value },
            isLocalBook = { _book.value?.isLocal == true },
            upToc = { force -> upToc(force) },
            resolveChapter = { index ->
                _book.value?.let { resolveChapter(it, index) }
            },
            hasContent = { chapter ->
                _book.value?.let { BookStorageProviders.get().hasContent(it, chapter) } == true
            },
            download = { chapter, semaphore ->
                // 预下载发起时刻即冻结身份: 书名址/书源/代际/守卫/预下载器一起交给本次任务
                val book = _book.value
                if (book != null && guard.tryAdd(chapter.index)) {
                    try {
                        download(
                            taskScope, chapter, semaphore, book = book,
                            source = _bookSource.value, generation = _generation.value,
                            preDownloader = preDownloader,
                        )
                    } finally {
                        // 下载与接纳都在本任务内完成后再还标记, 晚到的旧任务不会清掉新标记
                        guard.releaseNow(chapter.index)
                    }
                }
            },
        )
        return preDownloader
    }

    private var preDownloader = newPreDownloader()

    /** 退出时落库/上传专用作用域: UI scope 取消不打断 (对照 ReadBookViewModelShared.progressSyncScope) */
    private val progressSyncScope = screenModelScope("漫画进度同步", IoDispatcher)

    /** 一次固定的初始化请求 (不同内容键会替换前一个; 同书选择只排入待施加槽)。 */
    private class InitRequest(
        val book: BookRef,
        val key: BookContentKey,
    )

    private val initRequests = MutableStateFlow<InitRequest?>(null)

    init {
        scope.launch {
            initRequests.collectLatest { request ->
                if (request == null) return@collectLatest
                runInitRequest(request)
            }
        }
    }

    /**
     * 路由内容接纳 (MangaReaderRoute 唯一入口)。
     *
     * 换内容: 冻结目标键与最新一次目录选章/序号定位, 提交初始化; 同书目录选章:
     * 已初始化则按章址提交并重开, 未就绪则排入待施加槽由当前初始化消费; 同书普通
     * 定位按既有语义施加。定位只认 Session 的章址/目录, 不以路由旧序号改投。
     */
    fun acceptRouteContent(
        book: BookRef,
        key: BookContentKey,
        chapterIndex: Int?,
        chapterPos: Int?,
        tocSelection: ChapterSelection?,
    ) {
        val selection = tocSelection?.takeIf { it.bookKey == key }
        val locateIndex = chapterIndex?.takeIf { it >= 0 }
        if (acceptedKey != key) {
            acceptedKey = key
            acceptedRef = book
            pendingTocSelection = selection
            pendingLocateIndex = if (selection == null) locateIndex else null
            pendingLocatePos = if (selection == null) chapterPos ?: 0 else 0
            initRequests.value = InitRequest(book, key)
            return
        }
        if (selection != null) {
            submitTocSelection(selection)
            return
        }
        if (locateIndex != null) submitLocate(locateIndex, chapterPos ?: 0)
    }

    /** 页内目录/书签选章 (只冻结点击时的章址与位置)。 */
    fun selectTocChapter(chapterUrl: String, position: Int) {
        val key = acceptedKey ?: return
        submitTocSelection(ChapterSelection(key, chapterUrl, position))
    }

    private fun submitTocSelection(selection: ChapterSelection) {
        val key = acceptedKey ?: return
        if (selection.bookKey != key) return
        if (engineKey == key && session != null && _chapterList.value.isNotEmpty()) {
            scope.launch {
                runCatching { processTocSelection(selection) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        reportTocCommitError(it)
                    }
            }
        } else {
            pendingTocSelection = selection
            pendingLocateIndex = null
            pendingLocatePos = 0
            ensureInitInFlight()
        }
    }

    private fun ensureInitInFlight() {
        if (initializing) return
        val key = acceptedKey ?: return
        val ref = acceptedRef ?: return
        if (engineKey != key || _chapterList.value.isEmpty()) {
            initRequests.value = InitRequest(ref, key)
        }
    }

    private fun submitLocate(index: Int, pos: Int) {
        val key = acceptedKey ?: return
        if (engineKey == key && _chapterList.value.isNotEmpty()) {
            scope.launch { applyIndexLocate(index, pos) }
        } else {
            pendingLocateIndex = index
            pendingLocatePos = pos
            pendingTocSelection = null
            ensureInitInFlight()
        }
    }

    /** 错误页重试: 目录/正文未就绪则重做本目标初始化, 否则按真实目标章址补载。 */
    fun retry() {
        val key = acceptedKey ?: return
        val ref = acceptedRef ?: return
        if (engineKey != key || _chapterList.value.isEmpty()) {
            initRequests.value = InitRequest(ref, key)
        } else {
            val index = targetLoadIndex() ?: return
            onPositionRequested?.invoke(index, abs(_durChapterPos.value))
            loadOrUpContent(index)
        }
    }

    private suspend fun runInitRequest(request: InitRequest) {
        initializing = true
        try {
            val switch = engineKey != request.key || session == null
            if (!switch) {
                val s = session ?: return
                val st = try {
                    s.awaitLoaded()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (acceptedKey == request.key && session === s) syncSessionFailure(e)
                    return
                }
                currentCoroutineContext().ensureActive()
                if (acceptedKey != request.key || session !== s) return
                if (!st.ready || st.chapters.isEmpty()) {
                    syncSessionFailure(IllegalStateException(st.error?.message ?: "目录为空"))
                    return
                }
                applyInitialSessionState(s, st, request.key)
                return
            }

            // 换内容: 先取消旧观察并等旧内容任务收尾, 再保存一次旧进度, 然后绑定 Session。
            val oldListener = sessionStateJob
            sessionListenerOwner = null
            sessionStateJob = null
            oldListener?.cancel()
            val previousKey = engineKey
            val handoff = if (previousKey != null) {
                takeProgressSnapshot(forHandoff = true)
            } else null
            // 旧任务收尾与旧进度落库不可被替换请求截断; 之后 ensureActive 让取消透传且不绑新书。
            withContext(NonCancellable) {
                val retired = retireBookContentTasks()
                oldListener?.join()
                retired?.join()
                if (handoff != null) {
                    withContext(IoDispatcher) { ChapterProgressStore.save(handoff) }
                }
            }
            if (handoff != null) uploadHandoffProgress(handoff)
            currentCoroutineContext().ensureActive()
            if (acceptedKey != request.key) return

            val s = BookSessionStore.bind(sessionOwner, request.book)
            session = s
            s.attachReader(sessionOwner, progressWriteGate) { activeTocProgressLocked() }
            withContext(mainDispatcher) {
                ensureActive()
                if (acceptedKey != request.key || session !== s) return@withContext
                resetContentForSwitch(request.book.asBook().sessionCopy())
            }

            val st = try {
                s.awaitLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                if (acceptedKey == request.key && session === s) syncSessionFailure(e)
                return
            }
            currentCoroutineContext().ensureActive()
            if (acceptedKey != request.key || session !== s) return
            if (st.key != acceptedKey) {
                // Session 在初始化期间已成功换源: 以最新内容键接管, 不重复拉取/迁移。
                acceptedKey = st.key
                acceptedRef = BookRef.Stored(st.book.sessionCopy())
            }
            val targetKey = acceptedKey ?: return
            if (st.key != targetKey || !st.ready || st.chapters.isEmpty()) {
                syncSessionFailure(IllegalStateException(st.error?.message ?: "目录为空"))
                return
            }
            applyInitialSessionState(s, st, targetKey)
        } finally {
            initializing = false
        }
    }

    private suspend fun applyInitialSessionState(
        s: BookSession,
        st: BookSessionState,
        key: BookContentKey,
    ) {
        if (session !== s || acceptedKey != key || st.key != key) return
        var tocChanged = false
        var failure: Throwable? = null
        var initCleanup: (() -> Unit)? = null
        var openedIndex = -1
        var openedPage = 0
        progressWriteGate.withLock {
            if (session !== s || acceptedKey != key || st.key != key) return@withLock
            val chapters = sessionChaptersLocked(st)
            if (chapters.isEmpty()) {
                failure = IllegalStateException("章节列表为空")
                return@withLock
            }
            val book = mergeSessionBookLocked(
                st,
                current = if (engineKey == key) _book.value else null,
            )
            _book.value = book
            _bookSource.value = st.source?.copy()
            _chapterList.value = chapters
            val selection = pendingTocSelection?.takeIf { it.bookKey == key }
            val locateIndex = pendingLocateIndex
            val locatePos = pendingLocatePos
            pendingTocSelection = null
            pendingLocateIndex = null
            when {
                selection != null -> {
                    val index = chapters.indexOfFirst { it.url == selection.chapterUrl }
                    if (index >= 0) {
                        try {
                            ChapterProgressStore.writeSelection(
                                book, selection.chapterUrl, selection.position,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            failure = e
                        }
                        if (failure == null) {
                            // 目录选章是显式定位: 即使章号未变也不让入场云同步覆盖所选位置。
                            tocChanged = true
                            book.durChapterIndex = index
                            book.durChapterPos = selection.position
                            book.durChapterTitle = chapters[index].title
                        }
                    } else {
                        // 已知章址不在目标 Session 目录: 明确失败, 不按书内旧位置打开。
                        // 沿用 pendingTocSelection 保留本次选择, 待目录更新或重试按原章址恢复。
                        failure = IllegalStateException("章节已不在当前目录: ${selection.chapterUrl}")
                    }
                }

                locateIndex != null -> {
                    val index = locateIndex.coerceIn(0, chapters.lastIndex)
                    book.durChapterIndex = index
                    book.durChapterPos = locatePos
                    book.durChapterTitle = chapters[index].title
                }
            }
            if (failure == null) {
                initCleanup = initMangaDataLocked(book)
                engineKey = key
                publishedContentKey = null
                chapterChanged = tocChanged
                openedIndex = _durChapterIndex.value
                openedPage = abs(_durChapterPos.value)
            } else if (selection != null) {
                pendingTocSelection = selection
            }
        }
        initCleanup?.invoke()
        val error = failure
        if (error != null) {
            syncSessionFailure(error)
            return
        }
        if (engineKey != key || acceptedKey != key) return
        startSessionListener(s)
        publishAcceptedBookRef()
        // 写入初始选章进度期间到达的新定位优先，在同一页只装载最后的目标。
        val newerSelection = pendingTocSelection?.takeIf { it.bookKey == key }
        if (newerSelection != null) {
            pendingTocSelection = null
            processTocSelection(newerSelection)
            return
        }
        pendingLocateIndex?.let { index ->
            pendingLocateIndex = null
            applyIndexLocate(index.coerceIn(0, _chapterList.value.lastIndex), pendingLocatePos)
            return
        }
        loadContentWindow(clearBeforeLoad = false)
        if (!st.book.isNotShelf && !chapterChanged && cloudSyncedBookUrl != st.book.bookUrl) {
            cloudSyncedBookUrl = st.book.bookUrl
            pullCloudProgress(st.book.sessionCopy())
        }
        onPositionRequested?.invoke(openedIndex, openedPage)
    }

    private suspend fun processTocSelection(selection: ChapterSelection) {
        val s = session ?: return
        if (acceptedKey != selection.bookKey || engineKey != selection.bookKey) return
        val st = try {
            s.awaitLoaded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            if (session === s) reportTocCommitError(e)
            return
        }
        currentCoroutineContext().ensureActive()
        if (session !== s || acceptedKey != selection.bookKey) return
        if (st.key != selection.bookKey) return
        var failure: Throwable? = null
        var opened = false
        var accepted = false
        var selectedIndex = -1
        var windowUpdate: MangaWindowUpdate? = null
        progressWriteGate.withLock {
            if (session !== s || acceptedKey != selection.bookKey) return@withLock
            accepted = true
            val chapters = sessionChaptersLocked(st)
            windowUpdate = reconcileChapterWindowLocked(chapters)
            val book = mergeSessionBookLocked(st)
            _book.value = book
            _bookSource.value = st.source?.copy()
            selectedIndex = chapters.indexOfFirst { it.url == selection.chapterUrl }
            if (selectedIndex < 0) return@withLock
            try {
                ChapterProgressStore.writeSelection(book, selection.chapterUrl, selection.position)
                book.durChapterIndex = selectedIndex
                book.durChapterPos = selection.position
                book.durChapterTitle = chapters[selectedIndex].title
                activeChapterUrl = null
                targetChapterUrl = selection.chapterUrl
                _durChapterIndex.value = selectedIndex
                _durChapterPos.value = abs(selection.position)
                _durChapter.value = chapters[selectedIndex]
                _loadState.value = ChapterLoadState.Loading
                opened = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failure = e
            }
        }
        if (!accepted) return
        val update = windowUpdate
        if (opened) {
            update?.detach?.invoke()
            update?.resetPreDownloader?.reset()
            publishAcceptedBookRef()
            // 先清空旧批次，再为新一批图片登记定位，同章重开也不会消耗在旧画面上。
            loadContent()
            onPositionRequested?.invoke(selectedIndex, abs(selection.position))
            return
        }
        update?.let { applyWindowUpdate(it) }
        publishAcceptedBookRef()
        val error = failure
        when {
            error != null -> reportTocCommitError(error)
            selectedIndex < 0 -> AppLog.put("选章失败: 章节已不在当前目录 ${selection.chapterUrl}")
        }
    }

    private suspend fun applyIndexLocate(index: Int, pos: Int) {
        val key = acceptedKey ?: return
        if (engineKey != key || index !in _chapterList.value.indices) return
        // 普通定位同章保持实际阅读位置 (对照既有语义, 不重开); TOC 选章才走重开路径。
        if (activeChapterUrl != null && _durChapterIndex.value == index &&
            curMangaChapter != null
        ) {
            publishAcceptedBookRef()
            return
        }
        if (openChapter(index, pos)) {
            onPositionRequested?.invoke(_durChapterIndex.value, abs(_durChapterPos.value))
        }
    }

    private fun startSessionListener(s: BookSession) {
        sessionStateJob?.cancel()
        sessionListenerOwner = s
        sessionStateJob = scope.launch {
            s.state.collect { st ->
                onSessionState(s, st)
            }
        }
    }

    private suspend fun onSessionState(s: BookSession, st: BookSessionState) {
        if (sessionListenerOwner !== s || session !== s) return
        val accepted = acceptedKey ?: return
        if (st.key != engineKey) {
            if (!st.ready || st.chapters.isEmpty()) return
            if (st.key != accepted) {
                // Session 成功换源后的内容键变化: 按 Session 已接纳状态切换实际引擎。
                switchEngineToSessionState(s, st)
            }
            return
        }
        if (st.key != accepted) return

        var windowUpdate: MangaWindowUpdate? = null
        var publish = false
        progressWriteGate.withStateBlocking {
            if (session !== s || acceptedKey != accepted || engineKey != accepted || st.key != accepted) {
                return@withStateBlocking
            }
            if (st.chapters !== lastSessionChapters) {
                val chapters = sessionChaptersLocked(st)
                windowUpdate = reconcileChapterWindowLocked(chapters)
            }
            if (st.book !== lastSessionBook) {
                _book.value = mergeSessionBookLocked(st)
                publish = true
            }
            if (st.source !== _bookSource.value && st.source != _bookSource.value) {
                _bookSource.value = st.source?.copy()
                publish = true
            }
        }
        windowUpdate?.let { applyWindowUpdate(it) }
        if (publish) publishAcceptedBookRef()
    }

    private suspend fun switchEngineToSessionState(s: BookSession, st: BookSessionState) {
        val targetKey = st.key
        val retired = retireBookContentTasks()
        retired?.join()
        currentCoroutineContext().ensureActive()
        if (session !== s || sessionListenerOwner !== s) return
        if (acceptedKey != targetKey) {
            // 会话自己的换源发布 (调用方已让 Session 完成迁移/事务): 接管最新键。
            acceptedKey = targetKey
            acceptedRef = BookRef.Stored(st.book.sessionCopy())
        }
        var initCleanup: (() -> Unit)? = null
        var opened = false
        progressWriteGate.withStateBlocking {
            if (session !== s || acceptedKey != targetKey) return@withStateBlocking
            val chapters = sessionChaptersLocked(st)
            if (chapters.isEmpty()) return@withStateBlocking
            val book = mergeSessionBookLocked(st, current = null)
            _book.value = book
            _bookSource.value = st.source?.copy()
            _chapterList.value = chapters
            publishedContentKey = null
            activeChapterUrl = null
            _loadState.value = ChapterLoadState.Loading
            initCleanup = initMangaDataLocked(book)
            engineKey = targetKey
            opened = true
        }
        initCleanup?.invoke()
        if (!opened) return
        chapterChanged = false
        publishAcceptedBookRef()
        loadContentWindow(clearBeforeLoad = false)
        onPositionRequested?.invoke(_durChapterIndex.value, abs(_durChapterPos.value))
    }

    private fun syncSessionFailure(e: Throwable) {
        AppLog.put("初始化数据失败\n${e.message}", e)
        _loadState.value = ChapterLoadState.Error("初始化数据失败\n${e.message}")
    }

    /** 会话目录引用变化时接纳; 与上次会话目录内容相同则复用现有引擎目录。 */
    private fun sessionChaptersLocked(st: BookSessionState): List<BookChapter> {
        val previous = lastSessionChapters
        if (st.chapters === previous) return _chapterList.value
        lastSessionChapters = st.chapters
        if (previous != null && previous == st.chapters && _chapterList.value == st.chapters) {
            return _chapterList.value
        }
        return st.chapters.map { it.copy() }
    }

    private class MangaWindowUpdate(
        val detach: () -> Unit,
        val reloadIndices: List<Int>,
        val reposition: Boolean,
        val resetPreDownloader: ChapterPreDownloader?,
    )

    /**
     * 目录更新后按章址重对三章窗口 (调用方已持门禁, 仅改内存状态)。
     *
     * 活动章仍在目录时按新序号重定位并保留 URL 相同的有效正文 (仅同步章序号/章数/章名),
     * 摘除 URL 失配的邻章; 活动章消失时清空整个旧窗口, 不把旧邻章提升为当前章。
     * 任务只在门禁外取消, 缺失槽位由 [MangaWindowUpdate.reloadIndices] 门外补载。
     */
    private fun reconcileChapterWindowLocked(chapters: List<BookChapter>): MangaWindowUpdate? {
        if (chapters === _chapterList.value) return null
        val previous = _chapterList.value
        val previousIndex = _durChapterIndex.value
        val activeUrl = activeChapterUrl
        val targetUrl = targetChapterUrl ?: activeUrl ?: previous.getOrNull(previousIndex)?.url
        // 原序号是否仍一一对应原章址; 否则预下载的按序号计数/在途任务属于失配邻章, 门外清退。
        val indicesReusable = chapters.size >= previous.size && previous.indices.all { i ->
            val old = previous[i]
            val new = chapters[i]
            old.url == new.url && old.index == new.index
        }
        val resetPreDownloader = if (indicesReusable) null else preDownloader
        _chapterList.value = chapters
        val detach = loadGuard.detachOutside(0, clearAll = true)
        _generation.update { it + 1 }
        resetAdjacentLoadState()
        val mapped = targetUrl?.let { url -> chapters.indexOfFirst { it.url == url } } ?: -1
        if (mapped < 0) {
            // 目标章址已从新目录移除: 清空三槽并取消无效正文/发布关联, 不按旧序号自动打开别章。
            prevMangaChapter = null
            curMangaChapter = null
            nextMangaChapter = null
            activeChapterUrl = null
            targetChapterUrl = targetUrl
            publishedContentKey = null
            _durChapter.value = null
            _loadState.value = ChapterLoadState.Error("当前章节已移除")
            return MangaWindowUpdate(detach, emptyList(), reposition = false, resetPreDownloader)
        }
        val center = chapters[mapped]
        val wasError = _loadState.value is ChapterLoadState.Error
        _durChapterIndex.value = mapped
        _durChapter.value = center
        targetChapterUrl = targetUrl
        val oldCur = curMangaChapter
        val keptCur = oldCur?.takeIf {
            activeUrl != null && activeUrl == targetUrl && it.chapter.url == activeUrl
        }?.rebaseMangaChapter(center, chapters.size)
        curMangaChapter = keptCur
        if (keptCur == null) activeChapterUrl = null
        prevMangaChapter = chapters.getOrNull(mapped - 1)?.let { target ->
            prevMangaChapter?.takeIf { it.chapter.url == target.url }
                ?.rebaseMangaChapter(target, chapters.size)
        }
        nextMangaChapter = chapters.getOrNull(mapped + 1)?.let { target ->
            nextMangaChapter?.takeIf { it.chapter.url == target.url }
                ?.rebaseMangaChapter(target, chapters.size)
        }
        if (keptCur == null) _loadState.value = ChapterLoadState.Loading
        val reload = chapterWindowIndices(mapped).filter { index ->
            if (index !in chapters.indices) return@filter false
            when (index - mapped) {
                -1 -> prevMangaChapter == null
                0 -> curMangaChapter == null
                else -> nextMangaChapter == null
            }
        }
        val reposition = mapped != previousIndex ||
            (keptCur != null && oldCur?.chapter?.index != center.index) ||
            (activeUrl != null && keptCur == null) ||
            (keptCur == null && wasError)
        return MangaWindowUpdate(detach, reload, reposition, resetPreDownloader)
    }

    /** 保留已装载图片与页序, 只把章信息与页内章序号/章数同步到新目录。 */
    private fun MangaChapter.rebaseMangaChapter(target: BookChapter, chapterSize: Int): MangaChapter {
        var changed = chapter != target
        val rebasedPages = pages.map { page ->
            when (page) {
                is MangaPage -> {
                    if (page.chapterIndex == target.index && page.chapterSize == chapterSize &&
                        page.mChapterName == target.title
                    ) {
                        page
                    } else {
                        changed = true
                        page.copy(
                            chapterIndex = target.index,
                            chapterSize = chapterSize,
                            mChapterName = target.title,
                        ).also { it.imageCount = page.imageCount }
                    }
                }
                is ReaderLoading -> {
                    val message = when {
                        page.mMessage == "阅读 ${chapter.title}" -> "阅读 ${target.title}"
                        page.isVolume && page.mMessage == chapter.title -> target.title
                        else -> page.mMessage
                    }
                    if (page.chapterIndex == target.index && message == page.mMessage) page else {
                        changed = true
                        page.copy(chapterIndex = target.index, mMessage = message)
                    }
                }
                else -> page
            }
        }
        return if (changed) copy(chapter = target, pages = rebasedPages) else this
    }

    /** 目录更新后的任务取消与补载都在门禁外执行。 */
    private fun applyWindowUpdate(update: MangaWindowUpdate) {
        update.detach()
        update.resetPreDownloader?.reset()
        upContent()
        update.reloadIndices.forEach { loadContent(it) }
        if (update.reposition) {
            onPositionRequested?.invoke(_durChapterIndex.value, abs(_durChapterPos.value))
        }
    }

    /**
     * 会话书籍字段合入引擎副本; 漫画的实时页位置按当前阅读状态回灌后再合并。
     *
     * @param current 需要保留引擎进度的当前书; null = 新内容, 按 Session 已迁移进度。
     */
    private fun mergeSessionBookLocked(
        st: BookSessionState,
        current: Book? = _book.value,
    ): Book {
        val base = current ?: st.book
        if (current != null && current !== st.book) {
            current.durChapterIndex = _durChapterIndex.value
            current.durChapterPos = chapterPosFor(_durChapterIndex.value)
            current.durChapterTitle = _durChapter.value?.title ?: current.durChapterTitle
        }
        lastSessionBook = st.book
        return st.mergeInto(base)
    }

    /** 刷新路由冷恢复种子; 只提交当前已接纳书籍的独立快照。 */
    private fun publishAcceptedBookRef() {
        val book = _book.value ?: return
        acceptedKey ?: return
        _acceptedBookRef.value = BookRef.Stored(book.sessionCopy())
    }

    /** 普通本地保存: 写入当前书内容任务, 换内容/退出随子树退休。 */
    private fun launchLocalSave(snapshot: ChapterProgressSnapshot): Job =
        contentScope.launch(IoDispatcher) { saveReadAwait(snapshot) }

    /** 普通进度快照的选择意图门禁: 切章/刷新与普通写入按 owner 串行。 */
    private val progressWriteGate = ChapterProgressWriteGate()

    /** 施加点同章 no-op 判据与施加资格核验使用的 owner 门禁。 */
    fun progressGate(): ChapterProgressWriteGate = progressWriteGate

    /** 已接纳当前图片正文的章地址; 目录交换后用地址判断内容归属。 */
    private var activeChapterUrl: String? = null

    /** 当前内容冻结的目标章址; 正文未发布或目标已被目录移除时保留, 重试/目录接纳按它定位而非旧序号。 */
    private var targetChapterUrl: String? = null

    /** 本书里当前图片正文真实发布时的书键 (半初始化/失败的书不登记)。 */
    private var publishedContentKey: BookContentKey? = null

    /** 同书选章提交失败的既有错误通道 (错误页 + 日志), 目标保留待用户重新选择。 */
    fun reportTocCommitError(error: Throwable) {
        AppLog.put("提交选章进度失败\n${error.message}", error)
        _loadState.value = ChapterLoadState.Error("提交选章进度失败\n${error.message}")
    }

    /**
     * 交接快照落库后的云端收尾: 独立 scope, 不进入新书装载等待 (时机与次数同原交接)。
     */
    private fun uploadHandoffProgress(snapshot: ChapterProgressSnapshot) {
        progressSyncScope.launch {
            postEvent(EventBus.UP_BOOKSHELF, snapshot.book.bookUrl)
            if (snapshot.book.isNotShelf) return@launch
            if (config.syncBookProgressPlus) {
                AppWebDavShared.syncProgress(book = snapshot.book, manual = false)
            } else {
                uploadProgressAwait(snapshot.book.bookUrl)
            }
        }
    }

    /**
     * 初始化漫画阅读数据 (对应 app 端 ReadMangaViewModel.initMangaData)。
     *
     * 同步 DB 章节计数/durChapterIndex/durChapterPos (章节数上界已改为派生属性),
     * 清空 manga 章节缓存 + loading/download 状态。
     *
     * @param book 当前书籍
     * @return 门禁外执行的先清退旧任务、再复位本批预下载器的动作
     */
    private fun initMangaDataLocked(book: Book): () -> Unit {
        activeChapterUrl = null
        _book.value = book
        ReadTimeRecorder.setBook(ReadTimeRecorder.Source.MANGA, book.name)
        // chapterSize/simulatedChapterSize 是派生属性, 随 _chapterList 自动跟进, 无需在此同步
        _durChapterIndex.value = book.durChapterIndex
        _durChapterPos.value = book.durChapterPos * (if (book.durChapterPos < 0) -1 else 1)
        val detach = clearMangaChapterLocked()
        // `> 0` 守卫: 目录还没装载时上界为 0, 无守卫会把进度直接抹成第一章并落库
        // (口径同 onChapterListUpdated 里的 simulatedChapterSize > 0)
        if (simulatedChapterSize > 0 && _durChapterIndex.value !in 0 until simulatedChapterSize) {
            book.durChapterIndex = 0
            _durChapterIndex.value = 0
            _durChapterPos.value = 0
        }
        targetChapterUrl = _chapterList.value.getOrNull(_durChapterIndex.value)?.url
        val downloader = preDownloader
        return {
            detach()
            downloader.reset()
        }
    }

    fun clearMangaChapter() {
        val detach = progressWriteGate.withStateBlocking { clearMangaChapterLocked() }
        detach()
    }

    /** 调用方已持 owner 门禁时使用; 只清理状态并摘下旧任务, 返回的取消动作须在门禁外执行。 */
    fun clearMangaChapterLocked(): () -> Unit {
        prevMangaChapter = null
        curMangaChapter = null
        nextMangaChapter = null
        resetAdjacentLoadState()
        // 换代自增 (内容保持已发布批次, 原版旧内容在加载覆盖层下可见): 已发布批次的代际
        // 落后于新请求, 消费端凭内容自身代际拒绝旧批, 不靠清空 items 修时序
        _generation.update { it + 1 }
        // 换代后同步摘下旧装载标记与在途 loader: 标记留到新代会永久堵住该章的重试。
        // 放在换代之后, 旧回调的释放与发布都先被代际拦住; 取消动作由调用方在门禁外执行
        return loadGuard.detachOutside(0, clearAll = true)
    }

    /** 窗口移位/换代时清空前后章占位态 (旧槽位含义已失效)。 */
    private fun resetAdjacentLoadState() {
        _prevLoadState.value = ChapterLoadState.Idle
        _nextLoadState.value = ChapterLoadState.Idle
    }

    /**
     * 当前可装载的目标章序号: 已知目标章址按址在新目录定位, 已失配返回 null;
     * 尚无目标章址 (无已知章址首次进入) 时才沿用当前目录序号。
     */
    private fun targetLoadIndex(): Int? {
        val targetUrl = targetChapterUrl ?: return _durChapterIndex.value.takeIf { it >= 0 }
        val index = _durChapterIndex.value
        return index.takeIf { _chapterList.value.getOrNull(it)?.url == targetUrl }
    }

    /**
     * 加载当前章 + 前后章 (对应 app 端 ReadMangaViewModel.loadContent())。
     */
    fun loadContent() {
        loadContentWindow(clearBeforeLoad = true)
    }

    private fun loadContentWindow(clearBeforeLoad: Boolean) {
        var detach: (() -> Unit)? = null
        val center = progressWriteGate.withStateBlocking {
            val index = targetLoadIndex() ?: return@withStateBlocking null
            if (clearBeforeLoad) detach = clearMangaChapterLocked()
            index
        } ?: return
        detach?.invoke()
        for (index in chapterWindowIndices(center)) {
            if (index < 0 || index >= chapterSize) continue
            loadContent(index)
        }
    }

    /**
     * 加载或刷新当前章 (对应 app 端 ReadMangaViewModel.loadOrUpContent)。
     */
    fun loadOrUpContent() {
        loadOrUpContent(targetLoadIndex() ?: return)
    }

    private fun loadOrUpContent(center: Int) {
        if (curMangaChapter == null) {
            // 对照原版 "重新加载" 按钮: 先显示加载中再重载 (原版 loadingRowVisible=true → retryVisible=false → loadOrUpContent);
            // 漏置加载态会导致失败页点击重载后 error 消失、转圈也不出现 → 无任何反馈
            _loadState.value = ChapterLoadState.Loading
            loadContent(center)
        } else upContent()
        if (nextMangaChapter == null) loadContent(center + 1)
        if (prevMangaChapter == null) loadContent(center - 1)
    }

    /**
     * 解析第 [index] 章: **内存目录优先, 库兜底** (实现已收敛至
     * [io.legado.app.model.chapter.resolveChapter], 四模式共用)。
     */
    private suspend fun resolveChapter(book: Book, index: Int): BookChapter? =
        resolveChapterShared(book, index, _chapterList.value)

    /**
     * 加载指定章节正文 (对应 app 端 ReadMangaViewModel.loadContent(index))。
     *
     * 优先读本地缓存 (BookStorageProviders.getContent), 未命中则联网下载 (download)。
     * 经 [loadGuard] 记账: 同章新任务取消并替换旧任务, 窗口外的在途任务切章时被取消。
     */
    private fun loadContent(index: Int) {
        // 负章号无章可装: 查不到章节会落到 upToc(true) 强制刷目录
        if (index < 0) return
        // 任务发起代际: 回调结果以此与 [contentLoadFinish] 对账, 换代后的旧回调不得冒充新代发布
        val generation = _generation.value
        // 本次任务实际持有的守卫: 换代/换书后 [loadGuard] 会被换掉, 释放必须回到旧实例,
        // 否则旧任务会清掉新代同章任务的装载标记, 使其永久堵住
        val guard = loadGuard
        val contentTaskScope = contentScope
        // 发起身份冻结: 书名址/书源/代际在发起时定死, 结果回调不得再读活字段当发起源
        val book = _book.value ?: return
        val source = _bookSource.value
        // 预下载器同样冻结: 旧轮次的完成回调不得改到换代后的新实例计数
        val preDownloader = this.preDownloader
        // 同一章已有装载任务时不重复启动 (原版 addLoading 失败即放弃)。
        // 任务寿命覆盖缓存读取、下载与结果收尾, 装载标记随任务结束自然清理
        guard.launchIfNoJob(index) {
            try {
                val chapter = resolveChapter(book, index)
                    ?: run {
                        if (index < simulatedChapterSize) {
                            upToc(true)
                        }
                        return@launchIfNoJob
                    }
                // 前/后章装载中占位: 在主线程按此刻槽位置态 (与切章门禁内的整槽重置同线程串行,
                // 异步线程按发起时槽位写会与切章重置交错而卡在 Loading); 解析失败/越界/旧代不置态
                val stillLaunch = withContext(mainDispatcher) {
                    progressWriteGate.withLock {
                        if (!isSameLaunchOrigin(book, source, generation)) return@withLock false
                        when (chapterWindowSlotOf(index, _durChapterIndex.value)) {
                            ChapterWindowSlot.PREV -> _prevLoadState.value = ChapterLoadState.Loading
                            ChapterWindowSlot.NEXT -> _nextLoadState.value = ChapterLoadState.Loading
                            ChapterWindowSlot.CUR, null -> Unit
                        }
                        true
                    }
                }
                if (!stillLaunch) return@launchIfNoJob
                // 本地书 (含媒体/漫画目录书) 的正文按需解析/列举目录, 是同步磁盘/远程目录读取:
                // 不能占主线程 (iOS/鸿蒙主线程同步桥会直接失败), 与文本正文读取同走 IO
                val cached = withContext(IoDispatcher) { BookStorageProviders.get().getContent(book, chapter) }
                if (cached != null) {
                    contentLoadFinish(chapter, cached, book, source, generation)
                } else {
                    // 直接在本任务里等下载跑完: 任务结束即代表这章装载结束; 正文挂内容任务,
                    // 不随后台预下载取消
                    download(
                        contentTaskScope, chapter, book = book, source = source,
                        generation = generation, preDownloader = preDownloader,
                    )
                }
            } catch (e: CancellationException) {
                // 切章/切书作废不是错误: 旧代码用 runCatching 整包, 把取消当成失败打了
                // 错误页 (连点切章必现), 此处必须原样抛出
                throw e
            } catch (e: Exception) {
                AppLog.put("加载正文出错\n${e.message}", e)
                // 关键路径: 当前章加载失败必须可见 (错误页可重试), 否则 UI 永久转圈/空白无提示;
                // prev/next 章失败进列表首尾占位条, 不影响当前显示
                // 是否算"当前章"按提交时的状态判定, 不用入口时算出的章位
                publishErrorForSlot(
                    bookUrl = book.bookUrl,
                    source = source,
                    index = index,
                    generation = generation,
                    state = ChapterLoadState.Error("加载正文出错\n${e.message}"),
                )
            }
        }
    }

    /**
     * 内容加载完成处理 (对应 app 端 ReadMangaViewModel.contentLoadFinish)。
     *
     * 根据章节与当前章的 offset (前一章/当前章/后一章) 写入 prevMangaChapter/
     * curMangaChapter/nextMangaChapter, 并触发 [upContent] 刷新 [_mangaContent]。
     */
    suspend fun contentLoadFinish(
        chapter: BookChapter,
        content: String?,
        book: Book,
        source: BookSource?,
        generation: Int,
        errorMsg: String = "加载内容失败",
    ) {
        handleContentLoaded(chapter, content, errorMsg, book, source, generation)
    }

    private suspend fun handleContentLoaded(
        chapter: BookChapter,
        content: String?,
        errorMsg: String,
        book: Book,
        source: BookSource?,
        generation: Int,
    ) {
        // 发起身份 (书名址 + 书源 + 代际) 已不是当前身份即整批作废: 同 URL 换源也据此拦下
        if (!isSameLaunchOrigin(book, source, generation)) return
        // 入口槽位只用于早退, 不决定发布位置: 相邻切章不换代, 提交时当前章可能已变
        if (chapterWindowSlotOf(chapter.index, _durChapterIndex.value) == null) return
        if (content == null) {
            publishErrorForSlot(
                chapter.bookUrl, source, chapter.index, generation, ChapterLoadState.Error(errorMsg)
            )
            return
        }
        if (content.isEmpty() && !chapter.isVolume) {
            publishErrorForSlot(
                chapter.bookUrl, source, chapter.index, generation, ChapterLoadState.Error("正文内容为空")
            )
            return
        }
        val mangaChapter = getManageChapter(chapter, content, book, source)
        if (mangaChapter.imageCount == 0 && !chapter.isVolume) {
            publishErrorForSlot(
                chapter.bookUrl, source, chapter.index, generation, ChapterLoadState.Error("正文没有图片")
            )
            return
        }
        // 接受生成章节 + 发布: 同一主线程段内重核归属/代次与槽位, 并与目录接纳/切章串行
        // (入口槽位可能已被相邻切章改写, 旧章或已摘除邻章的结果不得占当前窗口)
        withContext(mainDispatcher) {
            progressWriteGate.withLock {
                if (!isSameLaunchOrigin(book, source, generation)) return@withLock
                when (chapterWindowSlotOf(chapter.index, _durChapterIndex.value)) {
                    ChapterWindowSlot.CUR -> {
                        if (!acceptLoadedChapterLocked(chapter)) return@withLock
                        curMangaChapter = mangaChapter
                        // 当前图片正文真实发布: 登记本书已生效身份 (同书切章不清, 换书/换源才换);
                        // 用本批固定的书, 不读活字段冒充本批
                        publishedContentKey = BookContentKey(book.bookUrl, book.origin)
                        upContent()
                    }

                    ChapterWindowSlot.PREV, ChapterWindowSlot.NEXT -> {
                        if (chapter.index < _durChapterIndex.value) {
                            prevMangaChapter = mangaChapter
                            _prevLoadState.value = ChapterLoadState.Idle
                        } else {
                            nextMangaChapter = mangaChapter
                            _nextLoadState.value = ChapterLoadState.Idle
                        }

                        // 当前章尚未加载完成时, 不触发 upContent, 避免 submitList 只含 prev/next 内容
                        // 导致 RecyclerView 自动定位到 position=0 (prev/next 首页),
                        // 误触发 onScrolled -> moveToPrevChapter/Next, 造成章节错位 (清缓存后复现)
                        if (curMangaChapter != null) {
                            upContent()
                        }
                    }

                    // 提交时已不在三章窗口内 (连点切章跨了多章): 结果作废
                    null -> Unit
                }
            }
        }
    }

    /**
     * 发起身份是否仍是当前身份: 书名址 + 书源 + 代际。
     *
     * 三者在 [loadContent] 发起时冻结, 结果回调不再读活字段当发起源 —— 同 URL 换源只换
     * 书源时仅靠书名址与代际拦不住旧回调。
     */
    private fun isSameLaunchOrigin(book: Book, source: BookSource?, generation: Int): Boolean =
        book.bookUrl == _book.value?.bookUrl &&
            source?.bookSourceUrl == _bookSource.value?.bookSourceUrl &&
            generation == _generation.value

    /**
     * 主线程提交段内按槽位发布失败态。
     *
     * 相邻切章不换代, 入口时算出的槽位可能已过期: 以提交时的槽位为准, 归属与代次未变的失败
     * 才发布 —— 当前章进整页错误页, 前/后章进列表首尾占位条; 窗口外与旧章失败不发布。
     */
    private suspend fun publishErrorForSlot(
        bookUrl: String,
        source: BookSource?,
        index: Int,
        generation: Int,
        state: ChapterLoadState.Error,
    ) {
        withContext(mainDispatcher) {
            progressWriteGate.withLock {
                if (bookUrl != _book.value?.bookUrl) return@withLock
                if (source?.bookSourceUrl != _bookSource.value?.bookSourceUrl) return@withLock
                if (generation != _generation.value) return@withLock
                val target = when (chapterWindowSlotOf(index, _durChapterIndex.value)) {
                    ChapterWindowSlot.CUR -> _loadState
                    ChapterWindowSlot.PREV -> _prevLoadState
                    ChapterWindowSlot.NEXT -> _nextLoadState
                    null -> return@withLock
                }
                target.value = state
            }
        }
    }

    /**
     * 构造当前 mangaContent (对应 app 端 ReadMangaViewModel.buildMangaContent)。
     *
     * 合并 prev/cur/next 三章的 pages, 计算 pos (含 hideMangaTitle 偏移),
     * coerce durChapterPos 到 cur 章节范围内。
     */
    fun buildMangaContent(): MangaContent {
        // 先取代际再读章节: 与 clearMangaChapter 竞态时, 旧章节只会被标旧代 (消费端拒绝),
        // 反序则会把旧章节标成新代冒充新批
        val generation = _generation.value
        // 冻结三章引用: items 与归属都从这同一批引用取, 之后不再读字段 —— 换源/换书会改写字段,
        // 重新读取会把新书的章节与书源冒充旧批
        val prevChapter = prevMangaChapter
        val curChapter = curMangaChapter
        val nextChapter = nextMangaChapter
        val items = arrayListOf<BaseMangaPage>()
        var pos = 0
        var curFinish = false
        prevChapter?.let {
            pos += it.pages.size
            items.addAll(it.pages)
        }
        curChapter?.let {
            curFinish = true
            items.addAll(it.pages)
            _durChapterPos.value = if (it.imageCount > 0) {
                _durChapterPos.value.coerceIn(0, it.imageCount - 1)
            } else {
                0
            }
            pos += _durChapterPos.value
            if (!config.hideMangaTitle && it.imageCount > 0) {
                pos++
            }
        }
        nextChapter?.let {
            items.addAll(it.pages)
        }
        // 归属来自产出 items 的同一份章节快照 (三代同书, 异书结果已在 contentLoadFinish 拒收);
        // 按 cur/prev/next 顺序挑, 空批为 null
        val owner = curChapter ?: prevChapter ?: nextChapter
        val bookUrl = owner?.chapter?.bookUrl ?: ""
        return MangaContent(
            bookUrl = bookUrl,
            generation = generation,
            pos = pos,
            items = items,
            curFinish = curFinish,
            book = owner?.book,
            source = owner?.source,
        )
    }

    /**
     * 加载下一章 (对应 app 端 ReadMangaViewModel.moveToNextChapter)。
     *
     * @param targetPos 目标章的页位置 (null 不指定); 仅滚动跨章 (toFirst=false) 且 owner
     *   进锁核验通过时应用, 与章索引切换一起写入, 其后的切章保存快照即目标章目标页;
     *   显式切章 toFirst=true 无条件归零, 即使同时传入 targetPos
     * @param owner 滚动跨章请求的 owner 快照 ([ChapterMoveOwner]); 非空时与实时状态核对,
     *   任一不符拒绝切章; targetPos 非空必须携带完整 owner
     * @return true 已触发切章; false 已到末章 / owner 不符 / 携带 targetPos 却无 owner
     */
    fun moveToNextChapter(
        toFirst: Boolean = false,
        targetPos: Int? = null,
        owner: ChapterMoveOwner? = null,
    ): Boolean {
        if (targetPos != null && owner == null) return false
        val accepted = progressWriteGate.withLockBlocking {
            // 进锁后实时核对: 等锁期间 setProgress/openChapter/changeSource 可能已改
            // 活动状态, 旧中心页请求不得把目标页应用到新活动章
            val ownerMatches = owner == null || matchesOwner(owner)
            val current = targetLoadIndex()
            if (ownerMatches && current != null && current < simulatedChapterSize - 1) {
                val nextIndex = current + 1
                if (toFirst) {
                    _loadState.value = ChapterLoadState.Loading
                    _durChapterPos.value = 0
                } else if (targetPos != null) {
                    _durChapterPos.value = targetPos
                }
                _durChapterIndex.value = nextIndex
                prevMangaChapter = curMangaChapter
                curMangaChapter = nextMangaChapter
                nextMangaChapter = null
                resetAdjacentLoadState()
                curMangaChapter?.chapter?.let { acceptLoadedChapterLocked(it) }
                if (curMangaChapter == null) {
                    activeChapterUrl = null
                    targetChapterUrl = _chapterList.value.getOrNull(nextIndex)?.url
                }
                true
            } else {
                false
            }
        }
        if (!accepted) return false
        if (curMangaChapter == null) {
            _loadState.value = ChapterLoadState.Loading
            loadContent(_durChapterIndex.value)
        } else {
            upContent()
        }
        loadContent(_durChapterIndex.value + 1)
        saveRead()
        curPageChanged()
        return true
    }

    /**
     * 加载上一章 (对应 app 端 ReadMangaViewModel.moveToPrevChapter)。
     *
     * @param targetPos 目标章的页位置 (null 不指定); 仅滚动跨章 (toFirst=false) 且 owner
     *   进锁核验通过时应用, 与章索引切换一起写入, 其后的切章保存快照即目标章目标页;
     *   显式切章 toFirst=true 无条件归零, 即使同时传入 targetPos
     * @param owner 滚动跨章请求的 owner 快照 ([ChapterMoveOwner]); 非空时与实时状态核对,
     *   任一不符拒绝切章; targetPos 非空必须携带完整 owner
     * @return true 已触发切章; false 已到首页 / owner 不符 / 携带 targetPos 却无 owner
     */
    fun moveToPrevChapter(
        toFirst: Boolean = false,
        targetPos: Int? = null,
        owner: ChapterMoveOwner? = null,
    ): Boolean {
        if (targetPos != null && owner == null) return false
        val accepted = progressWriteGate.withLockBlocking {
            val ownerMatches = owner == null || matchesOwner(owner)
            val current = targetLoadIndex()
            if (ownerMatches && current != null && current > 0) {
                val prevIndex = current - 1
                if (toFirst) {
                    _loadState.value = ChapterLoadState.Loading
                    _durChapterPos.value = 0
                } else if (targetPos != null) {
                    _durChapterPos.value = targetPos
                }
                _durChapterIndex.value = prevIndex
                nextMangaChapter = curMangaChapter
                curMangaChapter = prevMangaChapter
                prevMangaChapter = null
                resetAdjacentLoadState()
                curMangaChapter?.chapter?.let { acceptLoadedChapterLocked(it) }
                if (curMangaChapter == null) {
                    activeChapterUrl = null
                    targetChapterUrl = _chapterList.value.getOrNull(prevIndex)?.url
                }
                true
            } else {
                false
            }
        }
        if (!accepted) return false
        if (curMangaChapter == null) {
            loadContent(_durChapterIndex.value)
        } else {
            upContent()
        }
        loadContent(_durChapterIndex.value - 1)
        saveRead()
        return true
    }

    fun curPageChanged() {
        preDownload()
    }

    /**
     * 保存阅读进度 (对应 app 端 ReadMangaViewModel.saveRead)。
     *
     * 内联 app 端 `book.saveRead()` 逻辑 (updateProgress + ReadTimeRecorder.flushAll),
     * 因 shared 无 Book.saveRead 扩展 (其依赖 runBlocking + appDb, 已由 provider 替代)。
     */
    /** 本章进度位置: 末图停留时取负编码"停在章末" (口径同文字模式的末页编码)。 */
    private fun chapterPosFor(index: Int): Int = _durChapterPos.value * (
        if (curMangaChapter?.imageCount == _durChapterPos.value + 1) -1 else 1
        )

    /** 目录事务提交边界读取真实活动章 (调用方已持 owner 门禁, 不再取锁)。 */
    private fun activeTocProgressLocked(): TocActiveProgress? {
        val key = engineKey ?: return null
        if (publishedContentKey != key) return null
        val chapterUrl = activeChapterUrl ?: return null
        val index = _durChapterIndex.value
        val chapter = _chapterList.value.firstOrNull { it.url == chapterUrl } ?: return null
        if (chapter.index != index) return null
        // 真实已发布正文才报活动章; 预下载/占位章节不参与目录提交
        if (curMangaChapter?.chapter?.url != chapterUrl) return null
        return TocActiveProgress(chapterUrl, chapterPosFor(index))
    }

    private fun acceptLoadedChapterLocked(chapter: BookChapter): Boolean {
        activeChapterUrl = chapter.url
        targetChapterUrl = chapter.url
        _chapterList.value.indexOfFirst { it.url == chapter.url }
            .takeIf { it >= 0 }
            ?.let { mapped -> _durChapterIndex.value = mapped }
        _durChapter.value = chapter
        return true
    }

    /** 调用时固定的进度快照 (书/章序/末图编码/已接纳章), 之后的异步保存不再回读当前状态。 */
    private fun takeProgressSnapshot(forHandoff: Boolean = false): ChapterProgressSnapshot? =
        progressWriteGate.snapshotBlocking {
            val book = _book.value ?: return@snapshotBlocking null
            // 只保存当前已生效内容: 换书半初始化/失败期间不把请求书当实际进度落库
            if (publishedContentKey?.bookUrl != book.bookUrl) return@snapshotBlocking null
            val chapterUrl = activeChapterUrl ?: return@snapshotBlocking null
            val expectedChapter = curMangaChapter ?: return@snapshotBlocking null
            if (expectedChapter.chapter.url != chapterUrl) return@snapshotBlocking null
            val index = _durChapterIndex.value
            val chapter = _chapterList.value.firstOrNull { it.url == chapterUrl }
                ?: return@snapshotBlocking null
            if (chapter.index != index) return@snapshotBlocking null
            val snapshotPos = chapterPosFor(index)
            ChapterProgressSnapshot(
                book = book,
                durChapterIndex = index,
                durChapterPos = snapshotPos,
                chapter = chapter,
                chapterUrl = chapterUrl,
                // 普通保存落库前复核活动章与页位; 交接固定快照, 不再回读退役后的活动状态
                stillCurrent = {
                    forHandoff || (activeChapterUrl == chapterUrl && chapterPosFor(index) == snapshotPos)
                },
                resolveCurrentChapter = {
                    if (forHandoff) chapter else _chapterList.value.firstOrNull { it.url == chapterUrl }
                },
                gate = progressWriteGate,
            )
        }

    /**
     * 保存阅读进度 (对应 app 端 ReadMangaViewModel.saveRead)。
     *
     * 书/章/位置在调用时固定, 异步落库只使用快照 —— 之后的换书不会让这次保存写到新书上。
     */
    fun saveRead() {
        val snapshot = takeProgressSnapshot() ?: return
        snapshot.chapter?.let { _durChapter.value = it }
        launchLocalSave(snapshot)
    }

    /** [saveRead] 的 suspend 核心, 按快照落库 (供退出时"先落库再上传"复用)。 */
    private suspend fun saveReadAwait(snapshot: ChapterProgressSnapshot) {
        try {
            ChapterProgressStore.save(snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("保存漫画阅读进度信息出错\n$e", e)
        }
        publishAcceptedBookRef()
    }

    /** 进入活跃期 (对照 app 端 ReadMangaActivity.onResume): 开始阅读计时。 */
    fun onEnter() {
        ReadTimeRecorder.start(ReadTimeRecorder.Source.MANGA, _book.value?.name ?: "")
    }

    /**
     * 离开活跃期 (对照 app 端 ReadMangaActivity.onPause)：被压栈 / 退到后台 / 出栈时,
     * 结束阅读计时 → 在架的书落库并上传进度 → 取消预下载。
     *
     * 走进程级 [progressSyncScope]，UI 侧 scope 取消不打断本次落库/上传
     * (口径同 [io.legado.app.ui.book.read.ReadBookViewModelShared.onLeaveReader])。
     */
    fun onLeave() {
        ReadTimeRecorder.end(ReadTimeRecorder.Source.MANGA)
        // 书/章/位置在调用时固定: 退出期间换书(或被新初始化接管)也不会把旧进度写到新书上
        val snapshot = takeProgressSnapshot()
        if (snapshot != null && !snapshot.book.isNotShelf) {
            snapshot.chapter?.let { _durChapter.value = it }
            progressSyncScope.launch {
                saveReadAwait(snapshot)
                // 通知书架刷新: 落库后 books 表 durChapterTime 已更新,
                // UP_BOOKSHELF 让书架重查 (双保险; Room 灰发推送实证正常, 见 Book.kt equals 定案)
                // (对齐阅读器 uploadProgress 行为, 回归 2026-08)。
                postEvent(EventBus.UP_BOOKSHELF, snapshot.book.bookUrl)
                // 原版 onPause: syncBookProgressPlus → syncProgress() 三路比对 (云端较新则不上传,
                // 避免旧进度覆盖云端); 未开启 → 无条件上传
                if (config.syncBookProgressPlus) {
                    syncProgressOnLeave(snapshot.book)
                } else {
                    uploadProgressAwait(snapshot.book.bookUrl)
                }
            }
        }
        cancelPreDownloadTask()
    }

    /**
     * 退出阅读时的云进度比对 (原版 ReadMangaActivity.onPause 的 syncProgress() 无 newProgressAction):
     * 云端无进度或本地较新 → 上传; 云端较新/相等 → 不上传。
     */
    private suspend fun syncProgressOnLeave(book: Book) {
        AppWebDavShared.syncProgress(
            book = book,
            manual = false,
        )
    }

    /**
     * 拉云进度三路比对 (实现已收敛至 [ChapterProgressStore.pullCloud], 四模式共用):
     * 云端较新 → 发 [ReadBookEvents.newProgressConfirm] 确认事件, UI 弹窗后由
     * [confirmSyncProgress] / [dismissSyncProgress] 收尾。
     */
    private fun pullCloudProgress(book: Book) {
        // 入场云拉取跟当前书子树: 换书即取消, 旧书云结果不得弹到新书上
        ChapterProgressStore.pullCloud(
            scope = contentScope,
            book = book,
            enabled = config.syncBookProgressPlus,
            onNewProgress = { ReadBookEvents.postConfirmNewProgress(it) },
        )
    }

    /**
     * 用户确认同步云端进度 (原版 ReadMangaActivity.sureNewProgress okButton → viewModel.setProgress)：
     * 清事件 replay 缓存后按云端进度跳转。
     *
     * @return 同 [setProgress]: false 表示进度被守卫拒绝, 调用方不得发定位请求
     */
    fun confirmSyncProgress(progress: BookProgress): Boolean {
        ReadBookEvents.clearNewProgressConfirm()
        return setProgress(progress)
    }

    /** 用户取消同步云端进度：仅清事件 replay 缓存，避免 UI 重建时重复弹窗。 */
    fun dismissSyncProgress() {
        ReadBookEvents.clearNewProgressConfirm()
    }

    /** 上传进度 (实现已收敛至 [ChapterProgressStore.uploadAwait], 四模式共用)。 */
    private suspend fun uploadProgressAwait(bookUrl: String) {
        ChapterProgressStore.uploadAwait(bookUrl)
    }

    /**
     * 拉取并接纳一章正文: 全程挂起在调用方任务里, 取消原样向上传播。
     *
     * 装载标记由调用方任务的结束收尾 (不再有独立租约): 下载与结果处理都在同一任务内完成,
     * 任务活着就代表这章还在装载, 不存在"启动任务已结束、回调却拿不到释放资格"的缺口。
     */
    private suspend fun download(
        scope: CoroutineScope,
        chapter: BookChapter,
        semaphore: Semaphore? = null,
        book: Book,
        source: BookSource?,
        generation: Int,
        preDownloader: ChapterPreDownloader,
    ) {
        if (source == null) {
            contentLoadFinish(
                chapter, null, book = book, source = null, generation = generation,
                errorMsg = "加载内容失败 没有书源",
            )
            return
        }
        val result = downloadNetworkContent(source, scope, chapter, book, semaphore)
        result.fold(
            onSuccess = { content ->
                progressWriteGate.withStateBlocking {
                    if (isSameLaunchOrigin(book, source, generation)) {
                        preDownloader.markDownloaded(chapter.index)
                    }
                }
                contentLoadFinish(chapter, content, book, source, generation)
            },
            onFailure = {
                progressWriteGate.withStateBlocking {
                    if (isSameLaunchOrigin(book, source, generation)) {
                        preDownloader.markFailed(chapter.index)
                    }
                }
                contentLoadFinish(chapter, null, book, source, generation)
            },
        )
    }

    /**
     * 联网拉取正文 (对应 app 端 ReadMangaViewModel.downloadNetworkContent)。
     *
     * 用 [Coroutine.async] (LAZY + semaphore) 包装 [WebBook.getContentAwait],
     * onSuccess/onError/onCancel 回调与 app 端一致。
     */
    private suspend fun downloadNetworkContent(
        bookSource: BookSource,
        scope: CoroutineScope,
        chapter: BookChapter,
        book: Book,
        semaphore: Semaphore?,
    ): Result<String> {
        val nextChapterUrl = _chapterList.value.getOrNull(chapter.index + 1)?.url
        return suspendCancellableCoroutine { cont ->
            val task = Coroutine.async(
                scope,
                start = CoroutineStart.LAZY,
                semaphore = semaphore
            ) {
                WebBook.getContentAwait(bookSource, book, chapter, nextChapterUrl)
            }
            task.onSuccess { content -> if (cont.isActive) cont.resume(Result.success(content)) }
            task.onError { e -> if (cont.isActive) cont.resume(Result.failure(e)) }
            task.onCancel { if (cont.isActive) cont.cancel(CancellationException("manga download canceled")) }
            cont.invokeOnCancellation { task.cancel() }
            task.start()
        }
    }

    /**
     * 预下载前后章节 (实现已收敛至 [ChapterPreDownloader], 与文字模式共用一份)。
     *
     * 章节批量预下载读小说的 AppConfig.preDownloadNum (原版同款, 2026-08-29 对齐):
     * 漫画自己的 mangaPreDownloadNum 只管页级图片预载页数 (setRecyclerViewPreloader /
     * renderState.preloadCount), 不控制本方法。
     */
    fun preDownload() {
        if (targetChapterUrl != null && targetLoadIndex() == null) return
        preDownloader.preDownload()
    }

    /**
     * 取消预下载任务 (对应 app 端 ReadMangaViewModel.cancelPreDownloadTask)。
     *
     * 不带原版的 "当前章+下一章均就绪" 守卫: 该守卫会让 "停在最后一章" 或
     * "下一章加载失败" 时离开阅读页也不取消, 预下载继续跑到跑完。
     */
    fun cancelPreDownloadTask() {
        preDownloader.cancel()
    }

    /**
     * 目录自动更新 (仅向 Session 发请求; 目录结果由 state 订阅一次接纳)。
     *
     * force=false 时 Session 负责 canUpdate / 剩余章数 / 600s 节流; 失败只在当前
     * 内容仍有效时发布可见错误。
     */
    fun upToc(force: Boolean = false) {
        val s = session ?: return
        val key = engineKey ?: return
        if (acceptedKey != key || s !== session) return
        val index = targetLoadIndex() ?: return
        s.autoUpdateToc(index, force) { error ->
            AppLog.put("目录更新失败\n${error.message}", error)
            scope.launch(mainDispatcher) {
                if (acceptedKey == key && engineKey == key && session === s) {
                    _loadState.value = ChapterLoadState.Error("目录加载失败")
                }
            }
        }
    }

    /**
     * 设置阅读进度 (对应 app 端 ReadMangaViewModel.setProgress)。
     *
     * 进度变化时刷新 durChapterIndex/durChapterPos, 同章仅刷 pos, 跨章重载内容。
     * 章号守卫收口为合法区间: 原版只判上界, 负数同样通过 —— 那会写入非法章号,
     * 且调用方 (云进度确认) 据此发出的定位请求永远无人消费。
     *
     * @return true = 进度已被接受; false = 章号越界或位置未变, 调用方不得据此发定位请求
     */
    fun setProgress(progress: BookProgress): Boolean {
        if (progress.durChapterIndex in 0 until chapterSize &&
            (_durChapterIndex.value != progress.durChapterIndex ||
                _durChapterPos.value != progress.durChapterPos)
        ) {
            if (targetChapterUrl != null && targetLoadIndex() == null) return false
            _loadState.value = ChapterLoadState.Loading
            if (progress.durChapterIndex == _durChapterIndex.value) {
                progressWriteGate.withStateBlocking {
                    _durChapterPos.value = progress.durChapterPos
                }
                upContent()
            } else {
                progressWriteGate.withStateBlocking {
                    _durChapterIndex.value = progress.durChapterIndex
                    activeChapterUrl = null
                    targetChapterUrl = _chapterList.value.getOrNull(progress.durChapterIndex)?.url
                    _durChapterPos.value = progress.durChapterPos
                }
                loadContent()
            }
            saveRead()
            return true
        }
        return false
    }

    /**
     * 打开指定章节 (对应 app 端 ReadMangaViewModel.openChapter)。
     *
     * 章号守卫收口为合法区间: 原版只判上界, 负数同样通过 (会写入非法章号并让定位请求悬空)。
     *
     * @return true = 已切到目标章 (调用方可按新章发定位请求); false = 章号越界被拒绝
     */
    fun openChapter(index: Int, durChapterPos: Int = 0): Boolean =
        openChapter(index, durChapterPos, expectedUrl = null)

    private fun openChapter(index: Int, durChapterPos: Int, expectedUrl: String?): Boolean {
        var opened = false
        progressWriteGate.withStateBlocking {
            val actualIndex = if (expectedUrl != null) {
                if (targetChapterUrl != expectedUrl) return@withStateBlocking
                targetLoadIndex() ?: return@withStateBlocking
            } else {
                if (index !in _chapterList.value.indices) return@withStateBlocking
                index
            }
            activeChapterUrl = null
            targetChapterUrl = _chapterList.value[actualIndex].url
            _loadState.value = ChapterLoadState.Loading
            _durChapterIndex.value = actualIndex
            _durChapterPos.value = abs(durChapterPos)
            opened = true
        }
        if (!opened) return false
        saveRead()
        loadContent()
        return true
    }

    /**
     * 刷新当前章节内容 (对应 app 端 ReadMangaViewModel.refreshContentDur)。
     *
     * 删除当前章缓存后重新加载。
     */
    fun refreshContentDur(book: Book, onReloading: () -> Unit) {
        scope.launch {
            val targetUrl = targetChapterUrl ?: return@launch
            val index = progressWriteGate.withLock { targetLoadIndex() } ?: return@launch
            resolveChapter(book, index)
                ?.takeIf { it.url == targetUrl }
                ?.let { chapter ->
                    BookStorageProviders.get().delContent(book, chapter)
                    if (openChapter(index, _durChapterPos.value, expectedUrl = targetUrl)) {
                        // 换代边界之后才回调: 定位请求必须在清空发布之后发出, 否则请求会在
                        // 异步清空前的旧批次上被消费 (对照 initData 的 success 回调模式)
                        onReloading()
                    }
                }
        }
    }

    /**
     * 页内整书换源: 固定当前真实进度并交给 Session 完成迁移、事务、转绑与发布。
     *
     * 不再调用 changeSourceTo/自行落库; 换源成功后的实际引擎切换由 Session state
     * 的 key 变化统一接续 (不重新拉取目录、不再迁移)。
     */
    suspend fun changeSource(
        source: BookSource,
        newBook: Book,
        toc: List<BookChapter>,
    ) {
        val s = session ?: return
        // 换源提交前固定旧书身份: 成功后按它移交换源搜索会话归属, 失败/取消不调。
        val oldBook = (_book.value ?: s.state.value.book).sessionCopy()
        val snapshot = takeProgressSnapshot(forHandoff = true)
        if (snapshot != null) {
            withContext(NonCancellable) {
                withContext(IoDispatcher) { ChapterProgressStore.save(snapshot) }
            }
        }
        currentCoroutineContext().ensureActive()
        val loaded = s.changeSource(source, newBook, toc)
        onBookSourceChangeCommitted(oldBook, loaded.book)
    }

    /**
     * 当前共享 owner 是否与期望一致 (只读: 仅读共享当前值, 不持锁/不递增 token/无 IO)。
     * 供曳动定位 resolve 生效一刻校真实当前 owner, 也供中心事件入口整条丢弃迟到事件。
     */
    fun matchesOwner(owner: ChapterMoveOwner): Boolean =
        owner.bookUrl == _book.value?.bookUrl &&
            owner.sourceUrl == _bookSource.value?.bookSourceUrl &&
            owner.generation == _generation.value &&
            owner.durChapterIndex == _durChapterIndex.value

    /**
     * 受 owner 保护的章内页位置提交 (中心页同步/拖动定位的最终写入口):
     * 同锁内核验 owner (书址/源址含 null/装载代际/活动章) 与当前章真实图片数范围。
     * 返回 true 即 owner 有效且页号范围有效 (位置未变也如此, 调用方可安全提交显示
     * 状态与预下载); 仅位置真的变化才写入 (旧位置的保存由落库前的活动章复核拦截,
     * 不靠版本号); owner 不符/页号越界返回 false 且零状态副作用。
     */
    fun setDurChapterPos(pos: Int, owner: ChapterMoveOwner): Boolean =
        progressWriteGate.withLockBlocking {
            val ownerMatches = matchesOwner(owner)
            val imageCount = curMangaChapter?.imageCount ?: 0
            if (ownerMatches && pos in 0 until imageCount) {
                if (pos != _durChapterPos.value) {
                    _durChapterPos.value = pos
                }
                true
            } else {
                false
            }
        }

    /**
     * 持锁核验 owner 是否与当前共享状态一致 (无状态/token 副作用):
     * 无页位写入的中心事件 (章节标题/卷页) 触发预下载前的核验入口。
     */
    fun isCurrentOwner(owner: ChapterMoveOwner): Boolean =
        progressWriteGate.withLockBlocking { matchesOwner(owner) }

    /**
     * VM 销毁时清理资源 (对应 app 端 ReadMangaViewModel.onCleared + Activity.onDestroy)。
     *
     * actual 平台在 ViewModel.onCleared / DisposableEffect.onDispose 中调用。
     */
    fun onCleared() {
        // 对照原版 ReadMangaActivity.onDestroy: 立即结束阅读计时 (不等 end 的延迟结算)
        ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.MANGA)
        cancelPreDownloadTask()
        // 退出前先固定一次当前真实进度; Session 绑定成对释放 (自动摘除活动章提供者)
        saveRead()
        session = null
        sessionListenerOwner = null
        sessionStateJob?.cancel()
        sessionStateJob = null
        BookSessionStore.release(sessionOwner)
    }

    /**
     * 构造 MangaChapter (对应 app 端 ReadMangaViewModel.getManageChapter)。
     *
     * 用 [imageExtractor.flowImages] 提取图片 URL, 构造 [MangaPage] 列表;
     * hideMangaTitle=true 时不含 ReaderLoading 头, 否则在首页插入 ReaderLoading。
     */
    private suspend fun getManageChapter(
        chapter: BookChapter,
        content: String,
        book: Book?,
        source: BookSource?,
    ): MangaChapter {
        val list = imageExtractor.flowImages(chapter, content)
            .distinctUntilChanged().mapIndexed { index, src ->
                MangaPage(
                    chapterIndex = chapter.index,
                    chapterSize = chapterSize,
                    mImageUrl = src,
                    index = index,
                    mChapterName = chapter.title
                )
            }.toList()

        val imageCount = list.size

        list.forEach {
            it.imageCount = imageCount
        }

        if (config.hideMangaTitle && imageCount > 0) {
            return MangaChapter(chapter, list, imageCount, book, source)
        }

        val pages = mutableListOf<BaseMangaPage>()

        if (imageCount == 0 && chapter.isVolume) {
            pages.add(ReaderLoading(chapter.index, -1, chapter.title, true))
        } else {
            pages.add(ReaderLoading(chapter.index, -1, "阅读 ${chapter.title}"))
            pages.addAll(list)
        }

        return MangaChapter(chapter, pages, imageCount, book, source)
    }

    /**
     * 刷新 [_mangaContent] (对应 app 端 upContentLiveData.postValue(Unit) 触发的 UI 刷新)。
     *
     * app 端用 LiveData 通知 Activity 调 buildMangaContent; shared 版本直接在 VM 内
     * 调 [buildMangaContent] 并写入 StateFlow, 减少 UI/VM 往返。
     */
    private fun upContent() {
        val content = buildMangaContent()
        _mangaContent.value = content
        _contentEpoch.value++
        // 对照原版 ReadMangaActivity.upContent: 仅当前章加载完成 (curFinish) 才收起整页
        // loading; 无条件收起会在当前章未就绪时提前暴露空白列表
        // (如 setProgress 同章刷新时 cur 尚未加载完成)
        if (content.curFinish) _loadState.value = ChapterLoadState.Idle
    }
}
