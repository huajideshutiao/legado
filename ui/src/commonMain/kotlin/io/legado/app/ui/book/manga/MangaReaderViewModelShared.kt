package io.legado.app.ui.book.manga

import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.TocActiveProgress
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isSameNameAuthor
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
import io.legado.app.model.chapter.ChapterPositionAt
import io.legado.app.model.chapter.SelectionCommitResult
import io.legado.app.model.chapter.ChapterTocUpdater
import io.legado.app.model.chapter.ChapterWindowSlot
import io.legado.app.model.chapter.chapterWindowIndices
import io.legado.app.model.chapter.chapterWindowSlotOf
import io.legado.app.model.chapter.resolveChapter as resolveChapterShared
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.manga.config.MangaColorFilterConfig
import io.legado.app.ui.book.manga.config.MangaFooterConfig
import io.legado.app.ui.book.manga.entities.BaseMangaPage
import io.legado.app.ui.book.manga.entities.MangaChapter
import io.legado.app.ui.book.manga.entities.MangaContent
import io.legado.app.ui.book.manga.entities.MangaPage
import io.legado.app.ui.book.manga.entities.ReaderLoading
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.mapIndexed
import io.legado.app.utils.postEvent
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
 * 中心页回调等锁期间 [setProgress]/[openChapter]/[onSourceChanged] 可能已改活动状态,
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
 * - onSourceChanged/applyProgress 回调 (BaseReadViewModel 模板方法)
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
     * 派生而非 var 快照: 旧代码只在 initMangaData 赋值一次, 之后 fetchChapterList / upToc /
     * onSourceChanged / [resolveChapter] 把目录补全都不会回写, 上界与真实目录长期脱节 ——
     * openChapter 的 `index < chapterSize`、上一章/下一章的 simulatedChapterSize 判据全都按
     * 旧值静默拒绝 (目录里看得见的章节点不开)。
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
     * 作废当前书的任务子树 (装载/预下载/目录更新), 重建下一本书的工具实例并返回退休 Job。
     *
     * 先在 owner 门禁内解除当前章归属, 再替换任务子树; 目录回调也持同一门禁发布内存态,
     * 旧回调不可能在"已过核验、尚未替换"之间再启动旧树任务。取消在替换段外执行。
     */
    private suspend fun retireBookContentTasks(retireTocSelection: Boolean = false): Job? {
        progressWriteGate.withStateBlocking {
            if (retireTocSelection) tocRequestGeneration = null
            activeChapterUrl = null
        }
        val retired = withContext(mainDispatcher) {
            val old = contentScope.coroutineContext[Job]
            contentScope = newContentScope()
            downloadScope = newDownloadScope()
            loadGuard = ChapterLoadingGuard(contentScope)
            preDownloader = newPreDownloader()
            tocUpdater = newTocUpdater()
            old
        }
        retired?.cancel()
        return retired
    }

    private fun resetContentForSwitch(requestedBook: Book) {
        progressWriteGate.withStateBlocking {
        _book.value = requestedBook
        _bookSource.value = null
        _chapterList.value = emptyList()
        _durChapterIndex.value = requestedBook.durChapterIndex
        _durChapterPos.value = 0
        _durChapter.value = null
        _loadState.value = ChapterLoadState.Loading
        // 旧内容不再是已生效内容
        publishedContentKey = null
        staleProgressChapterUrl = null
        staleProgressGeneration = -1
        activeChapterUrl = null
        clearMangaChapterLocked()
        upContent()
        }
    }
    // endregion

    /** 装载守卫 + 任务表 (四模式共用, 见 [ChapterLoadingGuard]); 同章新任务替换旧任务。 */
    private var loadGuard = ChapterLoadingGuard(contentScope)

    private fun newPreDownloader(): ChapterPreDownloader {
        // 守卫与预下载器同批创建: 释放口径必须回到构造时的实例 (换书/换源会整批换掉)
        val guard = loadGuard
        lateinit var preDownloader: ChapterPreDownloader
        preDownloader = ChapterPreDownloader(
            scope = contentScope,
            downloadScope = downloadScope,
            guard = guard,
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
            download = { chapter, semaphore, lease ->
                // 预下载发起时刻即冻结身份: 书名址/书源/代际/守卫/预下载器一起交给本次任务
                val book = _book.value
                if (book == null || lease == null) {
                    lease?.release()
                } else {
                    download(
                        downloadScope, chapter, semaphore, book = book,
                        source = _bookSource.value, generation = _generation.value,
                        lease = lease, preDownloader = preDownloader,
                    )
                }
            },
        )
        return preDownloader
    }

    private var preDownloader = newPreDownloader()

    /** 目录自动更新 (与文字模式共用实现)。 */
    private fun newTocUpdater(): ChapterTocUpdater {
        // 回调只认当前这个目录更新器与它创建时的代次: 换书/换源撤销发布资格后, 旧源的
        // 成功/失败结果都写不进新源目录或错误页
        val requestSeq = tocRequestSeq.value
        lateinit var updater: ChapterTocUpdater
        updater = ChapterTocUpdater(
            scope = contentScope,
            onUpdated = { book, chapters ->
                // 核权与状态写入在同一 owner 门禁内完成 (调用方已持 gate); 不再切 Main,
                // 否则 Main 上的阻塞快照等待 gate 会与这里等待 Main 形成死锁。
                if (tocUpdater === updater && tocRequestSeq.value == requestSeq) {
                    val currentUrl = activeChapterUrl
                    if (currentUrl != null) {
                        if (staleProgressChapterUrl != null) {
                            // 已 detach: 目录只换列表, URL 重现也不能自动复活
                            if (chapters.none { it.url == currentUrl }) {
                                // 已是 detach: 保留首次 detach 的装载代际, 用户显式重选
                                // 换代后的新正文不能被这里改写成当前代而误拒。
                                staleProgressChapterUrl = currentUrl
                            }
                        } else {
                            val mapped = chapters.indexOfFirst { it.url == currentUrl }
                            if (mapped >= 0) {
                                _durChapterIndex.value = mapped
                                _durChapter.value = chapters[mapped]
                            } else {
                                // 新目录删了当前章: 会话保持当前页, 关闭前不再回写旧进度
                                staleProgressChapterUrl = currentUrl
                                staleProgressGeneration = _generation.value
                            }
                        }
                    }
                    _chapterList.value = chapters
                    val shouldLoad = onChapterListUpdatedLocked(book, false)
                    if (shouldLoad) {
                        scope.launch(mainDispatcher) { loadContent(_durChapterIndex.value + 1) }
                    }
                }
            },
            onError = {
                // 非挂起回调: 用父 scope 派到 Main 再核权提交 (不挂在即将取消的旧 contentScope 上)
                scope.launch(mainDispatcher) {
                    if (tocUpdater === updater && tocRequestSeq.value == requestSeq) {
                        _loadState.value = ChapterLoadState.Error("目录加载失败")
                    }
                }
            },
        )
        return updater
    }

    /**
     * 目录请求代次: [revokeTocPublish] 递增, 每个目录更新器捕获创建时的代次。
     *
     * 单一原子值, 任意线程可读可增; 旧更新器的回调在提交前核对代次, 不匹配即整条丢弃。
     * 声明在 [tocUpdater] 之前: 后者初始化时会经 [newTocUpdater] 读取本值。
     */
    private val tocRequestSeq = atomic(0)

    private var tocUpdater = newTocUpdater()

    /**
     * 入口同步撤销当前目录更新器的发布资格 (可在任意线程调用, 不挂起)。
     *
     * 换源在调用返回时就已撤权, 之后旧源的目录成功/失败回调无论何时排到 Main 都写不进状态;
     * 退休段随后重建的更新器捕获新代次。已发布正文与加载态都不动。
     */
    fun revokeTocPublish() {
        tocRequestSeq.incrementAndGet()
    }

    /** 退出时落库/上传专用作用域: UI scope 取消不打断 (对照 ReadBookViewModelShared.progressSyncScope) */
    private val progressSyncScope = screenModelScope("漫画进度同步", IoDispatcher)

    /** 一次固定的初始化请求 (最新一个由 [initRequests] 的 collectLatest 独占处理)。 */
    private class InitRequest(
        val book: BookRef,
        val overrideIndex: Int,
        val overridePos: Int,
        val key: BookContentKey,
        /** 详情目录选章进度提交: 旧内容退休与旧快照落库后、装载前提交所选章位。 */
        val tocCommit: Boolean,
        /** 该载荷对应的目录选章请求代次 (链内核权用; 重试载荷为 null 不核权) */
        val tocGeneration: Long?,
        val success: () -> Unit,
    )

    /** 最新固定的初始化请求; 新请求取消并等旧处理真正结束。 */
    private val initRequests = MutableStateFlow<InitRequest?>(null)

    init {
        scope.launch {
            initRequests.collectLatest { request ->
                // 空初值 = 尚无请求; 有请求才进入装载链
                if (request == null) return@collectLatest
                runInitRequest(request)
            }
        }
    }

    /** 已触发过云进度拉取的 bookUrl：每本书打开只拉一次 (原版 initManga 仅入口同步一次)。 */
    private var cloudSyncedBookUrl: String? = null
    val hasNextChapter: Boolean get() = _durChapterIndex.value < simulatedChapterSize - 1
    // endregion

    /** 当前章节图片数 (对照 app 端 curMangaChapter.imageCount), 供 ScreenModel 信息条/书签使用 */
    val currentImageCount: Int get() = curMangaChapter?.imageCount ?: 0

    /**
     * 初始化数据 (对应 app 端 ReadMangaViewModel.initData)。
     *
     * app 端从 Intent 解包 chapterChanged/chapterIndex/chapterPos, shared 版本改为
     * 参数注入 (actual 平台薄壳解包 Intent 后调用本方法)。book 取自路由引用 [book],
     * 在架且来自搜索/发现列表时由装载入口并回库里那本。chapterChanged 由目录选章提交结果推导。
     *
     * @param book 路由持有的书籍引用 (来源信息保留在 [BookRef] 里, 供装载入口做来源对账)
     * @param overrideIndex 覆盖章节索引, -1 表示不覆盖 (对应 intent.getIntExtra("chapterIndex", -1))
     * @param overridePos 覆盖章节位置 (对应 intent.getIntExtra("chapterPos", 0))
     * @param requestKey 路由冻结的内容身份 (决定换内容判定与交接归属)
     * @param success 成功回调 (对应 app 端 onSuccess)
     */
    fun initData(
        book: BookRef,
        overrideIndex: Int = -1,
        overridePos: Int = 0,
        requestKey: BookContentKey? = null,
        tocCommit: Boolean = false,
        tocGeneration: Long? = null,
        success: () -> Unit = {},
    ) {
        val incoming = book.asBook()
        // 只提交一个固定请求: 新请求取消并等旧处理真正结束 (装载/交接/接纳全在执行链内)
        initRequests.value = InitRequest(
            book = book,
            overrideIndex = overrideIndex,
            overridePos = overridePos,
            key = requestKey ?: BookContentKey(incoming.bookUrl, incoming.origin),
            tocCommit = tocCommit,
            tocGeneration = tocGeneration,
            success = success,
        )
    }

    private suspend fun runInitRequest(request: InitRequest) {
        val incoming = request.book.asBook()
        val isSearchBook = request.book is BookRef.Search
        val requestContentKey = request.key
        // 归属取自旧『已生效身份』, 不从当前 Book 字段反推
        val previousIdentity = publishedContentKey
        val isContentSwitch = previousIdentity != requestContentKey
        val handoffSnapshot = if (isContentSwitch && previousIdentity != null) {
            progressWriteGate.snapshotBlocking(bypassSelection = true) { ticket ->
                // 只拍旧已生效身份对应的书, 不从当前字段反推
                val previous = _book.value?.takeIf { it.bookUrl == previousIdentity.bookUrl }
                val handoffChapter = curMangaChapter
                if (staleProgressChapterUrl != null || previous == null || handoffChapter == null) {
                    null
                } else {
                    val index = _durChapterIndex.value
                    activeChapterUrl?.let { chapterUrl ->
                        val chapter = _chapterList.value.firstOrNull { it.url == chapterUrl }
                        if (chapter == null || chapter.index != index) {
                            null
                        } else ChapterProgressSnapshot(
                            book = previous,
                            durChapterIndex = index,
                            // 末图停留时位置取负编码"停在章末"; 章按已接纳地址取
                            durChapterPos = chapterPosFor(index),
                            chapter = chapter,
                            chapterUrl = chapterUrl,
                            stillCurrent = { staleProgressChapterUrl == null },
                            writeTicket = ticket,
                        )
                    }
                }
            }
        } else {
            null
        }
        // 1) 旧书内容子树整体取消, 并等它真正结束 (在途普通保存在此退休)
        retireBookContentTasks()?.join()
        // 2) 最后一次进度快照落库: 很小的不可取消段, 内部切 IO; 网络不进本段
        if (handoffSnapshot != null && staleProgressChapterUrl == null) {
            withContext(NonCancellable) {
                withContext(IoDispatcher) { ChapterProgressStore.save(handoffSnapshot) }
            }
            uploadHandoffProgress(handoffSnapshot)
        }
        // 目录选章进度提交: 旧内容退休与旧快照落库完成后、新内容装载前——owner 门禁
        // 临界段 (退休旧采样+await 两列 PATCH, 失败同门禁内恢复旧采样), 发布既有错误并
        // 终止本请求, 不调 success —— 选择留在请求载荷待重试
        // 云同步跳过判据: 取“点击前真实旧章”。新页无共享运行态, 同书类型互斥且同类页
        // 复用, 此时库进度即真实旧进度; 复用页取共享当前章 (比库更实时); 换书一律视为异章。
        // 退出时落库为异步一次本地写, 正常操作间隔远大于该窗口。
        // 仅在目录选章请求上取旧章 (普通新页/恢复无需该判据, 不查库)。
        var tocChapterChanged = false
        if (request.tocCommit) {
            val previousDurIndex = when {
                previousIdentity == null -> withContext(IoDispatcher) {
                    AppDbProviders.get().bookDao.getBook(incoming.bookUrl)?.durChapterIndex
                }
                previousIdentity.bookUrl == requestContentKey.bookUrl -> _durChapterIndex.value
                else -> null
            }
            tocChapterChanged = previousDurIndex == null || request.overrideIndex != previousDurIndex
        }
        if (request.tocCommit) {
            when (val committed = commitTocSelection(
                incoming.bookUrl,
                request.overrideIndex,
                request.overridePos,
                request.tocGeneration,
                if (request.tocGeneration != null) request.key else null,
            )) {
                SelectionCommitResult.Superseded -> return
                is SelectionCommitResult.Failed -> {
                    withContext(mainDispatcher) {
                        reportTocCommitError(committed.error)
                    }
                    return
                }
                is SelectionCommitResult.SameChapter -> tocChapterChanged = false
                SelectionCommitResult.Committed -> {}
            }
        }
        this@MangaReaderViewModelShared.chapterChanged = tocChapterChanged
        // 3) Main 卸旧 A (纯内存) — 在任何 B 网络/DB 读取之前
        if (isContentSwitch) {
            withContext(mainDispatcher) {
                ensureActive()
                resetContentForSwitch(incoming)
            }
        }
        try {
            // 4) IO 读取对账后的书/来源/目录 (同步 DB 查询都在这里)
            var failure: Throwable? = null
            val prepared = withContext(IoDispatcher) {
                try {
                    BookChapterLoader.upBook(incoming, isSearchBook = isSearchBook)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    ensureActive()
                    failure = e
                    AppLog.put("初始化数据失败\n${e.message}", e)
                    null
                }
            }
            // 5) Main 核权后成组接纳 (无 DB/文件 IO); 失败只发布 B 错误, 不继续旧书
            val accepted = withContext(mainDispatcher) {
                ensureActive()
                if (prepared == null) {
                    _loadState.value = ChapterLoadState.Error(
                        failure?.message?.let { "初始化数据失败\n$it" } ?: "初始化数据失败"
                    )
                    return@withContext false
                }
                if (prepared.chapterList.isEmpty()) {
                    // 目录为空: 发布真实目录失败, 不接纳空目录 (不调用 success)
                    _loadState.value = ChapterLoadState.Error("目录为空")
                    return@withContext false
                }
                val isSameBook = !isContentSwitch && previousIdentity == requestContentKey
                _book.value = prepared.book
                _bookSource.value = prepared.source
                onBookSourceChanged()
                _chapterList.value = prepared.chapterList
                // upBook 结束后 _book 已是 Book, 这里再改 durChapter*, 让 initMangaData 走清缓存分支
                if (request.overrideIndex >= 0) {
                    prepared.book.durChapterIndex = request.overrideIndex
                    prepared.book.durChapterPos = request.overridePos
                }

                initManga(prepared.book, isSameBook)
                true
            }
            if (accepted) request.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            withContext(mainDispatcher) {
                ensureActive()
                AppLog.put("初始化数据失败\n${e.message}", e)
                _loadState.value = ChapterLoadState.Error("初始化数据失败\n${e.message}")
            }
        }
    }

    /** 普通本地保存: 写入当前书内容任务, 换内容/退出随子树退休。 */
    private fun launchLocalSave(snapshot: ChapterProgressSnapshot): Job =
        contentScope.launch(IoDispatcher) { saveReadAwait(snapshot) }

    /** 旧章不在新目录时抑制进度保存; 切到新目录里的章后解除。 */
    private var staleProgressChapterUrl: String? = null

    /** 普通进度快照的选择意图门禁: 切章/刷新与普通写入按 owner 串行。 */
    private val progressWriteGate = ChapterProgressWriteGate()

    /** 施加点同章 no-op 判据与施加资格核验使用的 owner 门禁。 */
    fun progressGate(): ChapterProgressWriteGate = progressWriteGate

    /** detach 发生时的装载代际; 同代旧图片正文迟到发布不得解除 detach。 */
    private var staleProgressGeneration = -1

    /** 已接纳当前图片正文的章地址; 目录交换后用地址判断内容归属。 */
    private var activeChapterUrl: String? = null

    /** 本书里当前图片正文真实发布时的书键 (半初始化/失败的书不登记)。 */
    private var publishedContentKey: BookContentKey? = null

    /** 本书当前图片正文是否真实发布且处于 [index] 章 (目录选章同章 no-op 的发布身份证据)。 */
    fun isPublishedSameChapter(key: BookContentKey, index: Int): Boolean {
        if (publishedContentKey != key || curMangaChapter == null) return false
        val url = activeChapterUrl ?: return false
        val chapter = _chapterList.value.firstOrNull { it.url == url } ?: return false
        return chapter.index == index
    }

    /** 目录选章进度提交: owner 门禁内核验本请求仍是最新接纳、真实已发布章已是所选则
     *  零写保持; 否则 await 两列 PATCH, 成功同锁内把旧章登记 stale (旧装载任务的迟到
     *  发布经 acceptLoadedChapterLocked 按 stale+代际拦截)、失效旧发布身份并把选中章设
     *  为当前目标; 失败内存状态完全不改并返回 [Failed]。锁内不碰 loadGuard 清退 (cancel
     *  会同线程直跑收尾回调重入门禁): 旧 loader 由 stale/代际拦与 openChapter 装载替换收尾。 */
    suspend fun commitTocSelection(
        bookUrl: String,
        index: Int,
        pos: Int,
        generation: Long?,
        sameKey: BookContentKey?,
    ): SelectionCommitResult = ChapterProgressStore.commitChapterSelection(
        progressWriteGate,
        isLatestRequest = { generation == null || tocRequestGeneration == generation },
        isRealSameChapter = {
            if (sameKey == null || !isPublishedSameChapter(sameKey, index)) {
                null
            } else {
                val url = activeChapterUrl
                val mapped = _chapterList.value.firstOrNull { it.url == url }
                if (mapped != null) ChapterPositionAt(mapped.index, durChapterPos.value) else null
            }
        },
        write = { AppDbProviders.get().bookDao.upDurChapter(bookUrl, index, pos) },
        onCommittedLocked = {
            // 登记目标章旧地址为 stale: 旧装载任务的迟到发布经 acceptPublishedChapterLocked 拦截
            val staleUrl = _chapterList.value.getOrNull(index)?.url
            if (staleUrl != null) {
                staleProgressChapterUrl = staleUrl
                staleProgressGeneration = _generation.value
            }
            // 三章清/换代/旧代租约收回复用既有 locked helper (clearMangaChapterLocked
            // 自带 loadGuard.clear, 与页内 openChapter→loadContent 的清退同一口径)
            clearMangaChapterLocked()
            _durChapterIndex.value = index
            _durChapterPos.value = pos * (if (pos < 0) -1 else 1)
            _loadState.value = ChapterLoadState.Loading
        },
    )

    /** 同书选章提交失败的既有错误通道 (错误页 + 日志), 目标保留待用户重新选择。 */
    fun reportTocCommitError(error: Throwable) {
        AppLog.put("提交选章进度失败\n${error.message}", error)
        _loadState.value = ChapterLoadState.Error("提交选章进度失败\n${error.message}")
    }

    /** 最新目录选章请求的交接代次 (fresh 固定槽消费才设置; 普通 locator 作废)。 */
    @Volatile
    var tocRequestGeneration: Long? = null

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

    /** 书源变更回调 (对应 app 端 BaseReadViewModel.onBookSourceChanged), 子类可扩展。 */
    private fun onBookSourceChanged() {
        // app 端重新构造 rateLimiter, shared 版本暂不下沉 ConcurrentRateLimiter (无核心业务依赖)
    }

    /**
     * 初始化漫画阅读数据 (对应 app 端 ReadMangaViewModel.initMangaData)。
     *
     * 同步 DB 章节计数/durChapterIndex/durChapterPos (章节数上界已改为派生属性),
     * 清空 manga 章节缓存 + loading/download 状态。
     *
     * @param book 当前书籍
     * @param isDiffBook 是否不同书 (true 时清缓存 + 重置 ReadTimeRecorder)
     */
    private suspend fun initMangaData(
        book: Book,
        isDiffBook: Boolean = _book.value?.bookUrl != book.bookUrl,
    ) = progressWriteGate.withState {
        initMangaDataLocked(book, isDiffBook)
    }

    private suspend fun initMangaDataLocked(
        book: Book,
        isDiffBook: Boolean = _book.value?.bookUrl != book.bookUrl,
    ) {
        if (isDiffBook) {
            staleProgressChapterUrl = null
            staleProgressGeneration = -1
            activeChapterUrl = null
        }
        _book.value = book
        if (isDiffBook) {
            ReadTimeRecorder.setBook(ReadTimeRecorder.Source.MANGA, book.name)
        }
        // chapterSize/simulatedChapterSize 是派生属性, 随 _chapterList 自动跟进, 无需在此同步
        if (isDiffBook || _durChapterIndex.value != book.durChapterIndex) {
            _durChapterIndex.value = book.durChapterIndex
            _durChapterPos.value = book.durChapterPos * (if (book.durChapterPos < 0) -1 else 1)
            clearMangaChapterLocked()
        }
        // `> 0` 守卫: 目录还没装载时上界为 0, 无守卫会把进度直接抹成第一章并落库
        // (口径同 onChapterListUpdated 里的 simulatedChapterSize > 0)
        if (simulatedChapterSize > 0 && _durChapterIndex.value !in 0 until simulatedChapterSize) {
            book.durChapterIndex = 0
            _durChapterIndex.value = 0
            _durChapterPos.value = 0
        }
        loadGuard.clear()
        preDownloader.reset()
    }

    /**
     * 初始化漫画 (对应 app 端 ReadMangaViewModel.initManga)。
     *
     * 调用 [initMangaData] 同步状态, 然后根据 isSameBook 决定首次加载或刷新,
     * 最后处理章节跳转 / 进度同步 / 自动换源 (后者留 app 端薄壳)。
     */
    private suspend fun initManga(book: Book, isSameBook: Boolean) {
        initMangaData(book, isDiffBook = !isSameBook)
        // 开始加载内容
        if (!isSameBook) loadContent()
        else loadOrUpContent()

        if (chapterChanged) {
            // 有章节跳转不同步阅读进度
            chapterChanged = false
        } else if (!book.isNotShelf) {
            // 进度同步 (对照 app 端 initManga: syncBookProgressPlus → syncProgress 三路比对 + 确认框;
            // 非 plus 路径的 syncBookProgress 自动应用仍留 app 端薄壳)
            if (cloudSyncedBookUrl != book.bookUrl) {
                cloudSyncedBookUrl = book.bookUrl
                pullCloudProgress(book)
            }
        }
        // 自动换源留 app 端薄壳 (autoChangeSource 依赖 BaseReadViewModel)
    }

    fun clearMangaChapter() = progressWriteGate.withStateBlocking {
        clearMangaChapterLocked()
    }

    /** 调用方已持 owner 门禁时使用。 */
    fun clearMangaChapterLocked() {
        prevMangaChapter = null
        curMangaChapter = null
        nextMangaChapter = null
        resetAdjacentLoadState()
        // 换代自增 (内容保持已发布批次, 原版旧内容在加载覆盖层下可见): 已发布批次的代际
        // 落后于新请求, 消费端凭内容自身代际拒绝旧批, 不靠清空 items 修时序
        _generation.update { it + 1 }
        // 换代后同步清退旧装载标记与在途 loader: 标记留到新代会永久堵住该章的重试。
        // 放在换代之后, 旧回调的释放与发布都先被代际拦住
        loadGuard.clear()
    }

    /** 窗口移位/换代时清空前后章占位态 (旧槽位含义已失效)。 */
    private fun resetAdjacentLoadState() {
        _prevLoadState.value = ChapterLoadState.Idle
        _nextLoadState.value = ChapterLoadState.Idle
    }

    /**
     * 加载当前章 + 前后章 (对应 app 端 ReadMangaViewModel.loadContent())。
     */
    fun loadContent() {
        clearMangaChapter()
        for (index in chapterWindowIndices(_durChapterIndex.value)) {
            if (index < 0 || index >= chapterSize) continue
            loadContent(index)
        }
    }

    /**
     * 加载或刷新当前章 (对应 app 端 ReadMangaViewModel.loadOrUpContent)。
     */
    fun loadOrUpContent() {
        if (curMangaChapter == null) {
            // 对照原版 "重新加载" 按钮: 先显示加载中再重载 (原版 loadingRowVisible=true → retryVisible=false → loadOrUpContent);
            // 漏置加载态会导致失败页点击重载后 error 消失、转圈也不出现 → 无任何反馈
            _loadState.value = ChapterLoadState.Loading
            loadContent(_durChapterIndex.value)
        } else upContent()
        if (nextMangaChapter == null) loadContent(_durChapterIndex.value + 1)
        if (prevMangaChapter == null) loadContent(_durChapterIndex.value - 1)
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
        // 发起身份冻结: 书名址/书源/代际在发起时定死, 结果回调不得再读活字段当发起源
        val book = _book.value ?: return
        val source = _bookSource.value
        // 预下载器同样冻结: 旧轮次的完成回调不得改到换代后的新实例计数
        val preDownloader = this.preDownloader
        // launchIfIdleLeased (不做同章替换): 本任务只负责启动下载 (download 内部的
        // Coroutine.async 跑在独立 downloadScope 上, 不随本任务取消), 装载标记必须
        // 活到 [contentLoadFinish] 回调 —— 原版同款 (removeLoading 只在 contentLoadFinish 入口)
        guard.launchIfIdleLeased(index) { lease ->
            // 未交接给下载/contentLoadFinish 的路径 (早退 / 抛错 / 取消) 必须自己释放标记,
            // 否则该章永久堵住: 后续 loadContent 与重试按钮全被装载权挡下
            var handedOff = false
            try {
                val chapter = resolveChapter(book, index)
                    ?: run {
                        if (index < simulatedChapterSize) {
                            upToc(true)
                        }
                        return@launchIfIdleLeased
                    }
                // 前/后章装载中占位: 在主线程按此刻槽位置态 (与切章门禁内的整槽重置同线程串行,
                // 异步线程按发起时槽位写会与切章重置交错而卡在 Loading); 解析失败/越界不置态
                withContext(mainDispatcher) {
                    when (chapterWindowSlotOf(index, _durChapterIndex.value)) {
                        ChapterWindowSlot.PREV -> _prevLoadState.value = ChapterLoadState.Loading
                        ChapterWindowSlot.NEXT -> _nextLoadState.value = ChapterLoadState.Loading
                        ChapterWindowSlot.CUR, null -> Unit
                    }
                }
                // 本地书 (含媒体/漫画目录书) 的正文按需解析/列举目录, 是同步磁盘/远程目录读取:
                // 不能占主线程 (iOS/鸿蒙主线程同步桥会直接失败), 与文本正文读取同走 IO
                val cached = withContext(IoDispatcher) { BookStorageProviders.get().getContent(book, chapter) }
                if (cached != null) {
                    contentLoadFinish(chapter, cached, book, source, generation, lease)
                    handedOff = true
                } else {
                    download(
                        downloadScope, chapter, book = book, source = source,
                        generation = generation, lease = lease, preDownloader = preDownloader,
                    )
                    handedOff = true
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
            } finally {
                // 交接给结果处理的路径由那条链路在解析/发布完成后归还; 其余路径在这里还
                if (!handedOff) lease.release()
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
        lease: ChapterLoadingGuard.LoadLease,
        errorMsg: String = "加载内容失败",
        canceled: Boolean = false,
    ) {
        try {
            handleContentLoaded(chapter, content, errorMsg, canceled, book, source, generation)
        } finally {
            // 标记活到正文解析与成功/失败/取消/早退全部处理完; 只有本任务租约能归还
            lease.release()
        }
    }

    private suspend fun handleContentLoaded(
        chapter: BookChapter,
        content: String?,
        errorMsg: String,
        canceled: Boolean,
        book: Book,
        source: BookSource?,
        generation: Int,
    ) {
        // 发起身份 (书名址 + 书源 + 代际) 已不是当前身份即整批作废: 同 URL 换源也据此拦下
        if (!isSameLaunchOrigin(book, source, generation)) return
        if (canceled) return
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
        // 接受生成章节 + 发布: 同一主线程段内重核归属/代次, 并按提交时的当前章重算槽位
        // (入口槽位可能已被相邻切章改写, 旧章结果不得占新章当前位)
        withContext(mainDispatcher) {
            if (!isSameLaunchOrigin(book, source, generation)) return@withContext
            when (chapterWindowSlotOf(chapter.index, _durChapterIndex.value)) {
                ChapterWindowSlot.CUR -> {
                    val accepted = progressWriteGate.withStateBlocking {
                        if (!acceptLoadedChapterLocked(chapter, generation)) return@withStateBlocking false
                        curMangaChapter = mangaChapter
                        // 当前图片正文真实发布: 登记本书已生效身份 (同书切章不清, 换书/换源才换);
                        // 用本批固定的书, 不读活字段冒充本批
                        publishedContentKey = BookContentKey(book.bookUrl, book.origin)
                        true
                    }
                    if (!accepted) return@withContext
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
            if (bookUrl != _book.value?.bookUrl) return@withContext
            if (source?.bookSourceUrl != _bookSource.value?.bookSourceUrl) return@withContext
            if (generation != _generation.value) return@withContext
            val target = when (chapterWindowSlotOf(index, _durChapterIndex.value)) {
                ChapterWindowSlot.CUR -> _loadState
                ChapterWindowSlot.PREV -> _prevLoadState
                ChapterWindowSlot.NEXT -> _nextLoadState
                null -> return@withContext
            }
            target.value = state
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
            // 进锁后实时核对: 等锁期间 setProgress/openChapter/onSourceChanged 可能已改
            // 活动状态, 旧中心页请求不得把目标页应用到新活动章
            val ownerMatches = owner == null || matchesOwner(owner)
            if (ownerMatches && _durChapterIndex.value < simulatedChapterSize - 1) {
                // 普通章节翻动实际获接受时，同段使在飞 TOC handoff 失权
                tocRequestGeneration = null
                if (toFirst) {
                    _loadState.value = ChapterLoadState.Loading
                    _durChapterPos.value = 0
                } else if (targetPos != null) {
                    _durChapterPos.value = targetPos
                }
                _durChapterIndex.value++
                prevMangaChapter = curMangaChapter
                curMangaChapter = nextMangaChapter
                nextMangaChapter = null
                resetAdjacentLoadState()
                curMangaChapter?.chapter?.let { acceptLoadedChapterLocked(it) }
                    ?: run { activeChapterUrl = null }
                // 章/页确实变更后才换代: 拒绝路径不得使在途保存票据过期
                progressWriteGate.markStateChangedLocked()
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
            if (ownerMatches && _durChapterIndex.value > 0) {
                // 普通章节翻动实际获接受时，同段使在飞 TOC handoff 失权
                tocRequestGeneration = null
                if (toFirst) {
                    _loadState.value = ChapterLoadState.Loading
                    _durChapterPos.value = 0
                } else if (targetPos != null) {
                    _durChapterPos.value = targetPos
                }
                _durChapterIndex.value--
                nextMangaChapter = curMangaChapter
                curMangaChapter = prevMangaChapter
                prevMangaChapter = null
                resetAdjacentLoadState()
                curMangaChapter?.chapter?.let { acceptLoadedChapterLocked(it) }
                    ?: run { activeChapterUrl = null }
                // 章/页确实变更后才换代: 拒绝路径不得使在途保存票据过期
                progressWriteGate.markStateChangedLocked()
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

    /** 目录提交边界读取当前已展示图片章节的真实地址与同一目标位置; 换书/换源/换代后返回 null。 */
    private fun activeProgressFor(
        book: Book,
        expectedUpdater: ChapterTocUpdater,
        expectedSeq: Int,
    ): () -> TocActiveProgress {
        // 冻结短票据: 装载代际 + 已生效书键 + updater/seq; 活动章在提交边界现读。
        val ownerGeneration = _generation.value
        val ownerPublished = publishedContentKey
        return {
            if (_book.value?.bookUrl != book.bookUrl ||
                _book.value?.origin != book.origin ||
                !contentScope.isActive ||
                tocUpdater !== expectedUpdater ||
                tocRequestSeq.value != expectedSeq ||
                ownerPublished?.bookUrl != book.bookUrl ||
                ownerPublished.origin != book.origin ||
                publishedContentKey != ownerPublished ||
                _generation.value != ownerGeneration
            ) {
                TocActiveProgress.Preserve
            } else {
                val chapterUrl = activeChapterUrl
                if (chapterUrl == null) {
                    TocActiveProgress.Preserve
                } else if (staleProgressChapterUrl != null) {
                    // 首次缺章: 只上报真实旧 URL; 目录事务据 writer 内当前 DB 判定一次重置。
                    TocActiveProgress.Reset(chapterUrl, ownerGeneration.toLong())
                } else {
                    val index = _durChapterIndex.value
                    val chapter = _chapterList.value.firstOrNull { it.url == chapterUrl }
                    // 章已从当前目录消失时仍上报真实 URL; 序号不一致时保持进度不动。
                    if (chapter != null && chapter.index != index) {
                        TocActiveProgress.Preserve
                    } else {
                        TocActiveProgress.Active(
                            chapterUrl, _durChapterPos.value, ownerGeneration.toLong()
                        )
                    }
                }
            }
        }
    }

    private fun acceptLoadedChapterLocked(chapter: BookChapter, requestGeneration: Int? = null): Boolean {
        // 同 URL 的旧装载任务: 其代际与 detach 发生时相同, 不能解除 stale; 用户显式重选
        // 会由 clearMangaChapter 换代, 新一轮真实正文发布才允许恢复。
        if (staleProgressChapterUrl == chapter.url &&
            requestGeneration != null &&
            requestGeneration == staleProgressGeneration
        ) return false
        activeChapterUrl = chapter.url
        val mapped = _chapterList.value.indexOfFirst { it.url == chapter.url }
        if (mapped >= 0) {
            _durChapterIndex.value = mapped
            staleProgressChapterUrl = null
            staleProgressGeneration = -1
        } else if (staleProgressChapterUrl != null || _chapterList.value.isNotEmpty()) {
            // 新目录已删该章 (或目录暂空): 保留实际内容与 detach, 不把旧序号当成新进度
            staleProgressChapterUrl = chapter.url
            staleProgressGeneration = _generation.value
        } else {
            staleProgressChapterUrl = null
            staleProgressGeneration = -1
        }
        _durChapter.value = chapter
        return true
    }

    /** 调用时固定的进度快照 (书/章序/末图编码/已接纳章), 之后的异步保存不再回读当前状态。 */
    private fun takeProgressSnapshot(): ChapterProgressSnapshot? =
        progressWriteGate.snapshotBlocking { ticket ->
            if (staleProgressChapterUrl != null) return@snapshotBlocking null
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
            ChapterProgressSnapshot(
                book = book,
                durChapterIndex = index,
                durChapterPos = chapterPosFor(index),
                chapter = chapter,
                chapterUrl = chapterUrl,
                stillCurrent = { staleProgressChapterUrl == null },
                writeTicket = ticket,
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
        if (staleProgressChapterUrl != null) return
        runCatching {
            ChapterProgressStore.save(snapshot)
        }.onFailure {
            AppLog.put("保存漫画阅读进度信息出错\n$it", it)
        }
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
     * 联网下载章节正文 (对应 app 端 ReadMangaViewModel.downloadNetworkContent + download)。
     *
     * 使用 shared [Coroutine.async] (LAZY + semaphore) 编排, 与 app 端一致;
     * 成功 → saveImages + contentLoadFinish; 失败 → 累计失败次数 + contentLoadFinish(null);
     * 取消 → contentLoadFinish(null, canceled=true)。
     */
    private fun download(
        scope: CoroutineScope,
        chapter: BookChapter,
        semaphore: Semaphore? = null,
        book: Book,
        source: BookSource?,
        generation: Int,
        lease: ChapterLoadingGuard.LoadLease,
        preDownloader: ChapterPreDownloader,
    ) {
        if (source != null) {
            try {
                downloadNetworkContent(source, scope, chapter, book, semaphore, success = { content ->
                    // 计数与结果都归本次发起时捕获的实例, 旧轮次不污染换代后的新实例
                    preDownloader.markDownloaded(chapter.index)
                    contentLoadFinish(chapter, content, book, source, generation, lease)
                }, error = {
                    preDownloader.markFailed(chapter.index)
                    contentLoadFinish(chapter, null, book, source, generation, lease)
                }, cancel = {
                    contentLoadFinish(chapter, null, canceled = true, book = book, source = source, generation = generation, lease = lease)
                })
            } catch (e: Throwable) {
                // 启动即失败时没有任何回调接手, 本任务自己归还租约
                lease.release()
                throw e
            }
        } else {
            // contentLoadFinish 是 suspend, download 非 suspend, 借 scope 启动
            scope.launch {
                contentLoadFinish(
                    chapter, null, book = book, source = source, generation = generation,
                    lease = lease, errorMsg = "加载内容失败 没有书源",
                )
            }
        }
    }

    /**
     * 联网拉取正文 (对应 app 端 ReadMangaViewModel.downloadNetworkContent)。
     *
     * 用 [Coroutine.async] (LAZY + semaphore) 包装 [WebBook.getContentAwait],
     * onSuccess/onError/onCancel 回调与 app 端一致。
     */
    private fun downloadNetworkContent(
        bookSource: BookSource,
        scope: CoroutineScope,
        chapter: BookChapter,
        book: Book,
        semaphore: Semaphore?,
        success: suspend (String) -> Unit = {},
        error: suspend () -> Unit = {},
        cancel: suspend () -> Unit = {},
    ) {
        val nextChapterUrl = _chapterList.value.getOrNull(chapter.index + 1)?.url
        Coroutine.async(
            scope,
            start = CoroutineStart.LAZY,
            semaphore = semaphore
        ) {
            WebBook.getContentAwait(bookSource, book, chapter, nextChapterUrl)
        }.onSuccess { content ->
            success.invoke(content)
        }.onError {
            error.invoke()
        }.onCancel {
            cancel.invoke()
        }.start()
    }

    /**
     * 预下载前后章节 (实现已收敛至 [ChapterPreDownloader], 与文字模式共用一份)。
     *
     * 章节批量预下载读小说的 AppConfig.preDownloadNum (原版同款, 2026-08-29 对齐):
     * 漫画自己的 mangaPreDownloadNum 只管页级图片预载页数 (setRecyclerViewPreloader /
     * renderState.preloadCount), 不控制本方法。
     */
    fun preDownload() {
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
     * 同步目录 (实现已收敛至 [ChapterTocUpdater], 四模式共用一份)。
     *
     * 拉取最新章节列表, 若章节增多则更新 DB + 刷新 _chapterList + 加载下一章。
     * force=false 时受 canUpdate / 章节余量 / lastCheckTime 限制。
     */
    fun upToc(force: Boolean = false) {
        val book = _book.value ?: return
        val updater = tocUpdater
        val requestSeq = tocRequestSeq.value
        updater.upToc(
            book = book,
            bookSource = _bookSource.value,
            chapterSize = chapterSize,
            durChapterIndex = _durChapterIndex.value,
            force = force,
            activeProgress = activeProgressFor(book, updater, requestSeq),
            requestOwner = {
                tocUpdater === updater && tocRequestSeq.value == requestSeq &&
                    contentScope.isActive && _book.value?.bookUrl == book.bookUrl
            },
            activeGate = { progressWriteGate },
        )
    }

    /**
     * 章节列表更新后的处理 (对应 app 端 ReadMangaViewModel.onChapterListUpdated)。
     *
     * 同名同作者时刷新 curBook, 收敛越界的 durChapterIndex, 可选触发 loadContent。
     */
    fun onChapterListUpdated(newBook: Book, loadContent: Boolean = true) {
        val shouldLoad = progressWriteGate.withStateBlocking {
            onChapterListUpdatedLocked(newBook, loadContent)
        }
        if (shouldLoad) loadContent()
    }

    /** 调用方已持 owner 门禁时使用; 返回是否需要由调用方在解锁后补载。 */
    private fun onChapterListUpdatedLocked(newBook: Book, loadContent: Boolean): Boolean {
        if (newBook.isSameNameAuthor(_book.value)) {
            _book.value = newBook
            // chapterSize/simulatedChapterSize 是派生属性, upToc 刚写完 _chapterList 就已生效,
            // 不再需要 (也不能) 在此写快照 —— 旧代码把赋值门在 `chapterSize == 0 || loadContent`
            // 里, upToc 追加新章时 loadContent=false, 上界就停在旧值 (目录里看得见、点了没反应)
            if (simulatedChapterSize > 0 && _durChapterIndex.value > simulatedChapterSize - 1) {
                _durChapterIndex.value = simulatedChapterSize - 1
            }
            // curMangaChapter 为空 = 当前什么都没显示 (对应旧代码 chapterSize == 0 的强制加载分支);
            // 已 detach 的旧会话只更新目录, 不自动装载（保留旧页/不按新目录跳章）
            return staleProgressChapterUrl == null && (loadContent || curMangaChapter == null)
        }
        return false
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
            _loadState.value = ChapterLoadState.Loading
            if (progress.durChapterIndex == _durChapterIndex.value) {
                progressWriteGate.withStateBlocking {
                    // 云进度确认接管阅读位置: 位置确实变化才走到这里, 同段失权在飞 TOC
                    tocRequestGeneration = null
                    _durChapterPos.value = progress.durChapterPos
                }
                upContent()
            } else {
                progressWriteGate.withStateBlocking {
                    // 云进度确认跨章是语义章选择: 实际切换时在同一门禁段使在飞 TOC 失权
                    tocRequestGeneration = null
                    _durChapterIndex.value = progress.durChapterIndex
                    activeChapterUrl = null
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
    fun openChapter(index: Int, durChapterPos: Int = 0, expectedGeneration: Long? = null): Boolean {
        var claimed = false
        if (index in 0 until chapterSize) {
            progressWriteGate.withStateBlocking {
                if (expectedGeneration != null) {
                    // post-commit 施加资格: 本请求仍是最新接纳才认领施加, 被更新选择
                    // 取代则不写状态不清最新代次 (其提交接手施加)
                    if (tocRequestGeneration != expectedGeneration) return@withStateBlocking
                } else {
                    // 页内选章是最新接纳者: 与提交事务同一门禁排序, 使在飞目录选章 handoff 请求失权
                    tocRequestGeneration = null
                }
                activeChapterUrl = null
                _loadState.value = ChapterLoadState.Loading
                _durChapterIndex.value = index
                _durChapterPos.value = durChapterPos * (if (durChapterPos < 0) -1 else 1)
                claimed = true
            }
            if (!claimed) return false
            saveRead()
            loadContent()
            return true
        }
        return false
    }

    /**
     * 刷新当前章节内容 (对应 app 端 ReadMangaViewModel.refreshContentDur)。
     *
     * 删除当前章缓存后重新加载。
     */
    fun refreshContentDur(book: Book, onReloading: () -> Unit = {}) {
        scope.launch {
            runCatching {
                resolveChapter(book, _durChapterIndex.value)
                    ?.let { chapter ->
                        BookStorageProviders.get().delContent(book, chapter)
                        if (openChapter(_durChapterIndex.value, _durChapterPos.value)) {
                            // 换代边界之后才回调: 定位请求必须在清空发布之后发出, 否则请求会在
                            // 异步清空前的旧批次上被消费 (对照 initData 的 success 回调模式)
                            onReloading()
                        }
                    }
            }
        }
    }

    /**
     * 章节列表 + 书源就绪回调 (对应 app 端 ReadMangaViewModel.onSourceChanged)。
     *
     * actual 平台薄壳在书源加载完成后调用本方法, 直接触发 initMangaData + loadContent
     * (规避 StateFlow 异步时序, 与 app 端 initManga 同类修复)。
     */
    /**
     * 页内换源/换书前退休旧任务子树并等其真正结束。
     *
     * 调用方必须在改库 (changeSourceTo) 之前调用: 旧目录更新器/预下载/装载任务到此已失去发布
     * 资格且已终止, 迁移期间与之后都不会再写旧源结果; 之后发布新源目录/正文复用退休后新建的子树。
     */
    suspend fun retireContentTasksForSourceChange() {
        retireBookContentTasks(retireTocSelection = true)?.join()
    }

    suspend fun onSourceChanged(book: Book, toc: List<BookChapter>, source: BookSource? = null) {
        progressWriteGate.withState {
            // 页内换源: 不同内容在新正文发布前不记为已生效
            val requestContentKey = BookContentKey(book.bookUrl, book.origin)
            if (publishedContentKey != requestContentKey) {
                publishedContentKey = null
            }
            staleProgressChapterUrl = null
            staleProgressGeneration = -1
            activeChapterUrl = null
            if (source != null) _bookSource.value = source
            _chapterList.value = toc
            initMangaDataLocked(book)
        }
        loadContent()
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
     * 状态与预下载); 仅位置真的变化才写入并换代 (使拍旧位置的旧票据失效,
     * 防旧值覆盖新位置); owner 不符/页号越界返回 false 且零状态/token 副作用。
     */
    fun setDurChapterPos(pos: Int, owner: ChapterMoveOwner): Boolean =
        progressWriteGate.withLockBlocking {
            val ownerMatches = matchesOwner(owner)
            val imageCount = curMangaChapter?.imageCount ?: 0
            if (ownerMatches && pos in 0 until imageCount) {
                if (pos != _durChapterPos.value) {
                    _durChapterPos.value = pos
                    progressWriteGate.markStateChangedLocked()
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
