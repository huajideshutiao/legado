package io.legado.app.model

import io.legado.app.constant.PageAnim
import io.legado.app.constant.PageAnim.scrollPageAnim
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.isImage
import io.legado.app.ui.root.BookContentKey
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isPdf
import io.legado.app.help.book.isSameNameAuthor
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.ReadBookConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.model.chapter.ChapterProgressSnapshot
import io.legado.app.model.chapter.ChapterProgressSnapshotTicket
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.chapter.ChapterProgressWriteGate
import io.legado.app.model.chapter.ChapterPositionAt
import io.legado.app.model.chapter.SelectionCommitResult
import io.legado.app.ui.book.read.ReadBookEvents
import io.legado.app.ui.book.read.ReadConfigChange
import io.legado.app.ui.book.read.page.entities.TextChapterShared
import io.legado.app.ui.root.screenModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.concurrent.Volatile

/**
 * 跨平台阅读状态核心（app 端 `io.legado.app.model.ReadBook` 单例下沉产物）。
 *
 * **只管状态，不管装载**：书籍 / 书源 / 目录 / 当前章号与章内位置 / 三章滑窗容器 /
 * 页内翻页 / 进度落库，平台差异经 provider 与 [ReadBookPlatform] 出口。
 *
 * 章节装载编排（三章窗口装载、切章、预下载、目录自动更新）全部在
 * [io.legado.app.ui.book.read.ReadBookViewModelShared]，公共部分见
 * `io.legado.app.model.chapter`（四模式共用）。本类曾并存一套同名的旧装载链
 * （loadContent / contentLoadFinish / preDownload / upToc / moveToNextChapter…），
 * 与 VM 那套形成两份引擎且零外部调用点，已整体删除。
 *
 * 三章滑窗以 [prevTextChapter] / [curTextChapter] / [nextTextChapter] 只读暴露，
 * 可写视图见 [prevChapter] / [curChapter] / [nextChapter]；其余状态字段一律
 * 「StateFlow 只读 + `xxxValue` 可写视图」双出口。排版产物由 VM 经
 * [updateTextChapter] 回填。
 */
@Suppress("MemberVisibilityCanBePrivate")
open class ReadBookShared : CoroutineScope {

    /**
     * 本书任务父 Job: Main/IO 书级任务都挂在它下, 换书时整树取消并可等真正结束。
     */
    private var bookJob = SupervisorJob()

    /** 书级 Main 任务 (对应 app 端 `ReadBook : CoroutineScope by MainScope()`)。 */
    private var mainScope = newBookScope("阅读书任务", mainDispatcher)

    final override val coroutineContext: CoroutineContext get() = mainScope.coroutineContext

    private fun newBookScope(name: String, context: CoroutineContext): CoroutineScope =
        screenModelScope(name, context, parent = bookJob)

    private val platform get() = ReadBookPlatforms.get()

    // region 状态字段: MutableStateFlow 内部可写, 外部只读 StateFlow (适配 Compose 重组)
    private val _book = MutableStateFlow<Book?>(null)
    val book: StateFlow<Book?> = _book.asStateFlow()

    /** app 端 `ReadBook.book` 可写视图 */
    var bookValue: Book?
        get() = _book.value
        set(value) {
            _book.value = value
        }

    private val _bookSource = MutableStateFlow<BookSource?>(null)
    val bookSource: StateFlow<BookSource?> = _bookSource.asStateFlow()

    /** app 端 `ReadBook.bookSource` 可写视图 */
    var bookSourceValue: BookSource?
        get() = _bookSource.value
        set(value) {
            _bookSource.value = value
        }

    private val _chapterList = MutableStateFlow<List<BookChapter>>(emptyList())
    val chapterList: StateFlow<List<BookChapter>> = _chapterList.asStateFlow()

    private var chapterListInternal: List<BookChapter>? = null

    /** app 端 `ReadBook.chapterList` 可写视图（null = 未加载/已失效，语义与 app 一致） */
    var chapterListValue: List<BookChapter>?
        get() = chapterListInternal
        set(value) {
            chapterListInternal = value
            _chapterList.value = value ?: emptyList()
        }

    /**
     * 目录更新删除了当前章: 会话保持当前正文, 关闭前不再落库进度。
     *
     * 按已接纳章的地址与新目录对比判定; 新章正文接纳后解除 ([acceptActiveChapter])。
     */
    private var staleProgressChapterUrl: String? = null
    val isProgressDetached: Boolean get() = staleProgressChapterUrl != null

    /** 已接纳正文对应的章节地址; 目录交换只用它判断当前内容归属。 */
    var activeChapterUrl: String? = null
        private set

    /** 普通进度快照的选择意图门禁: 切章/同 URL 重选与普通写入按 owner 串行。 */
    private val progressWriteGate = ChapterProgressWriteGate()

    /** 目录事务/目录更新读取同一 owner 门禁。 */
    fun progressGate(): ChapterProgressWriteGate = progressWriteGate

    /** 选择/内容状态变更在门禁内完成并换代。 */
    fun <T> progressState(block: () -> T): T =
        progressWriteGate.withStateBlocking(block)

    /** 目录选章进度提交临界段: owner 门禁内退休旧活动章采样资格并 await 两列 PATCH,
     *  失败在同一门禁内恢复旧采样后原样抛出 (调用方沿既有错误路径反馈)。
     *  整段在非 Main 调度器执行: gate 临界段持锁跨 IO, 避免 Main 段 withStateBlocking 的
     *  runBlocking 与本段互相等死锁。 */
    /** 锁内同章判据: 已发布活动章址与所选章址相同且书键一致 (目录选章同章 no-op 证据)。 */
    fun isPublishedSameChapter(key: BookContentKey, index: Int): Boolean {
        if (bookValue?.let { BookContentKey(it.bookUrl, it.origin) } != key) return false
        val url = activeChapterUrl ?: return false
        return chapterListValue?.getOrNull(index)?.url == url
    }

    /** 目录选章进度提交: owner 门禁内核验本请求仍是最新接纳、真实活动章已是所选则零写
     *  保持; 否则 await 两列 PATCH, 成功同锁内失效旧活动章身份并执行 [onCommittedLocked]
     *  (调用方换代选择资格), 失败内存状态完全不改并返回 [Failed]。整段在非 Main 调度器
     *  执行 (原语内切 Default): 锁跨 IO, 避免 Main 段 withStateBlocking 的 runBlocking 互等。 */
    suspend fun commitTocSelection(
        bookUrl: String,
        index: Int,
        pos: Int,
        generation: Long?,
        sameKey: BookContentKey?,
        onCommittedLocked: () -> Unit = {},
    ): SelectionCommitResult = ChapterProgressStore.commitChapterSelection(
        progressWriteGate,
        isLatestRequest = { generation == null || tocRequestGeneration == generation },
        isRealSameChapter = {
            if (sameKey != null && isPublishedSameChapter(sameKey, index)) {
                ChapterPositionAt(durChapterIndexValue, durChapterPosValue)
            } else {
                null
            }
        },
        write = { AppDbProviders.get().bookDao.upDurChapter(bookUrl, index, pos) },
        onCommittedLocked = {
            activeChapterUrl = null
            onCommittedLocked()
        },
    )

    /** 最新目录选章请求的交接代次 (fresh 固定槽消费才设置; 页内选章/普通 locator 作废)。 */
    @Volatile
    var tocRequestGeneration: Long? = null

    /** 普通快照的状态读取与票据在同一门禁内完成; 交接使用 bypass 票据。 */
    fun <T> progressSnapshot(
        bypassSelection: Boolean = false,
        block: (ChapterProgressSnapshotTicket) -> T,
    ): T = progressWriteGate.snapshotBlocking(bypassSelection, block)

    /** 旧内容退休: 同一门禁内换代并解除当前章归属, 退休后的普通快照因此无票可取。 */
    fun invalidateProgressWrite() = progressState {
        activeChapterUrl = null
    }

    /** 新章正文已接纳: 绑定地址并解除旧章删除造成的保存抑制。 */
    fun acceptActiveChapter(chapterUrl: String) = progressState {
        acceptActiveChapterLocked(chapterUrl)
    }

    /** 调用方已持 owner 门禁: 新章选择开始前解除旧章归属 (旧内容在后台仍可显示)。 */
    fun clearActiveChapterLocked() {
        activeChapterUrl = null
    }

    fun acceptActiveChapterLocked(chapterUrl: String) {
        // 由正文发布路径传入实际章址: 同 URL 的显式重选也是一次新接纳, 必须能解除 stale;
        // 旧装载任务的迟到发布由装载 Job/排版守卫在调用本函数前拦下, 不在 URL 上做黑名单。
        activeChapterUrl = chapterUrl
        // 排版/装载期间目录可能已换位: 按真实章节地址同步到当前目录的新序号,
        // 不沿用内容对象里的旧序号; 新目录没有该章则保持 stale, 关闭前不保存。
        val mapped = chapterListValue?.firstOrNull { it.url == chapterUrl }
        if (mapped != null) {
            durChapterIndexValue = mapped.index
            staleProgressChapterUrl = null
        } else {
            // 已 detach 的旧会话即便目录暂空也不得因本次正文发布自动复活; 只有 mapped 命中才解除。
            staleProgressChapterUrl =
                if (staleProgressChapterUrl != null || chapterListValue != null) chapterUrl else null
        }
    }

    private val _durChapterIndex = MutableStateFlow(0)
    val durChapterIndex: StateFlow<Int> = _durChapterIndex.asStateFlow()

    /** app 端 `ReadBook.durChapterIndex` 可写视图 */
    var durChapterIndexValue: Int
        get() = _durChapterIndex.value
        set(value) {
            _durChapterIndex.value = value
        }

    private val _durChapterPos = MutableStateFlow(0)
    val durChapterPos: StateFlow<Int> = _durChapterPos.asStateFlow()

    /**
     * 阅读位置与它的写入来源成对发布。
     *
     * 朗读推进与用户翻页写同一个位置字段; 两者分开记录会让值与来源在并发下错配
     * (朗读推进被当成用户翻页而重建会话), 所以位置与来源作为一个快照一起发出。
     */
    private val _positionSnapshot = MutableStateFlow(PositionSnapshot(0, PositionOrigin.User))

    /** 当前阅读位置与写入来源的配对快照。 */
    val positionSnapshot: StateFlow<PositionSnapshot> = _positionSnapshot.asStateFlow()

    /** app 端 `ReadBook.durChapterPos` 可写视图 */
    var durChapterPosValue: Int
        get() = _durChapterPos.value
        set(value) {
            writePosition(value, PositionOrigin.User)
        }

    /** 写入阅读位置并标明来源; 位置与来源在同一次发布里生效。 */
    fun writePosition(pos: Int, origin: PositionOrigin) {
        _positionSnapshot.value = PositionSnapshot(pos, origin)
        _durChapterPos.value = pos
        _durPageIndex.value = durPageIndexValue
    }

    /** 朗读推进写入阅读位置: 来源记为朗读, 位置监听据此不把它当作一次用户翻页。 */
    fun updateDurChapterPosByReadAloud(pos: Int) {
        writePosition(pos, PositionOrigin.ReadAloud)
    }

    private val _durPageIndex = MutableStateFlow(0)
    val durPageIndex: StateFlow<Int> = _durPageIndex.asStateFlow()

    private val _prevTextChapter = MutableStateFlow<TextChapterShared?>(null)
    val prevTextChapter: StateFlow<TextChapterShared?> = _prevTextChapter.asStateFlow()

    private val _curTextChapter = MutableStateFlow<TextChapterShared?>(null)
    val curTextChapter: StateFlow<TextChapterShared?> = _curTextChapter.asStateFlow()

    private val _nextTextChapter = MutableStateFlow<TextChapterShared?>(null)
    val nextTextChapter: StateFlow<TextChapterShared?> = _nextTextChapter.asStateFlow()

    /** app 端 `ReadBook.prevTextChapter` 可写视图 */
    var prevChapter: TextChapterShared?
        get() = _prevTextChapter.value
        set(value) {
            _prevTextChapter.value = value
        }

    /** app 端 `ReadBook.curTextChapter` 可写视图 */
    var curChapter: TextChapterShared?
        get() = _curTextChapter.value
        set(value) {
            _curTextChapter.value = value
            _durPageIndex.value = durPageIndexValue
        }

    /** app 端 `ReadBook.nextTextChapter` 可写视图 */
    var nextChapter: TextChapterShared?
        get() = _nextTextChapter.value
        set(value) {
            _nextTextChapter.value = value
        }

    private val _inBookshelf = MutableStateFlow(false)
    val inBookshelf: StateFlow<Boolean> = _inBookshelf.asStateFlow()

    /** app 端 `ReadBook.inBookshelf` 可写视图 */
    var inBookshelfValue: Boolean
        get() = _inBookshelf.value
        set(value) {
            _inBookshelf.value = value
        }

    private val _webBookProgress = MutableStateFlow<BookProgress?>(null)
    val webBookProgress: StateFlow<BookProgress?> = _webBookProgress.asStateFlow()

    /** app 端 `ReadBook.webBookProgress` 可写视图（web 端阅读进度记录） */
    var webBookProgressValue: BookProgress?
        get() = _webBookProgress.value
        set(value) {
            _webBookProgress.value = value
        }
    // endregion

    /** 章节总数 (对应 app 端 ReadBook.chapterSize) */
    var chapterSize: Int = 0

    /** 模拟章节总数 (对应 app 端 ReadBook.simulatedChapterSize) */
    var simulatedChapterSize: Int = 0

    var isLocalBook = true

    var chapterChanged = false

    var msg: String? = null

    /* 跳转进度前进度记录 */
    var lastBookProgress: BookProgress? = null

    /**
     * 回调接口。各平台注入实现 (Android = ReadBookActivity / 桌面 = Compose 适配器)。
     */
    var callback: ReadBookCallback? = null

    /** 书级 IO 任务 (进度落库等; 章节装载与预下载在 ReadBookViewModelShared)。 */
    private var backgroundScope = newBookScope("阅读书任务IO", IoDispatcher)

    // region 平台出口: app 端子类覆盖, 其余端用默认实现
    /**
     * 后台执行（app 端 `globalExecutor.execute`）。默认走 IO 调度器。
     */
    protected open fun runOnBackground(block: () -> Unit) {
        backgroundScope.launch { block() }
    }
    // endregion

    fun initData(book: Book) {
        val isDiffBook = bookValue?.bookUrl != book.bookUrl
        releaseAndCancel()
        val source = runBlockingInScope(EmptyCoroutineContext) {
            if (book.isLocal) null else AppDbProviders.get().bookSourceDao.getBookSource(book.origin)
        }
        val count = runBlockingInScope(EmptyCoroutineContext) {
            AppDbProviders.get().bookChapterDao.getChapterCount(book.bookUrl)
        }
        if (isDiffBook) {
            platform.clearTextFileCache()
        }
        acceptPreparedBook(book = book, source = source, chapters = null, chapterCount = count)
    }

    /**
     * 纯接纳 (准备数据已在手, 无 DB/文件 IO): 按与 [initData] 相同的状态算法接纳书/书源/目录/章数。
     *
     * @param chapters 已在手的目录 (null = 不注入目录)
     * @param chapterCount 章数 (目录为空时的上界)
     */
    fun acceptPreparedBook(
        book: Book,
        source: BookSource?,
        chapters: List<BookChapter>?,
        chapterCount: Int,
        isContentSwitch: Boolean = false,
    ) {
        progressWriteGate.withStateBlocking {
        val initState = calculateReadBookInitState(
            previousBookUrl = this.bookValue?.bookUrl,
            firstChapterBookUrl = chapterListValue?.firstOrNull()?.bookUrl,
            currentChapterIndex = durChapterIndexValue,
            incomingBook = book,
        )
        val isDiffBook = isContentSwitch || initState.isDifferentBook
        this.bookValue = book
        this.bookSourceValue = source
        applyImageStyle(book, source)
        if (isDiffBook) {
            ReadTimeRecorder.setBook(ReadTimeRecorder.Source.READ_BOOK, book.name)
        }
        if (initState.shouldDropChapterList) {
            chapterListValue = null
        }
        if (chapters != null) {
            chapterListValue = chapters
        }
        chapterSize = chapters?.size ?: chapterCount
        simulatedChapterSize = if (book.readSimulating()) book.simulatedTotalChapterNum()
        else chapterSize
        if (isDiffBook || initState.shouldResetProgress) {
            activeChapterUrl = null
            staleProgressChapterUrl = null
            durChapterIndexValue = initState.chapterIndex
            durChapterPosValue = initState.chapterPosition
            isLocalBook = book.isLocal
            clearTextChapter()
        }
        if (isDiffBook) {
            clearTextChapter()
            callback?.upContent()
            ReadBookEvents.postConfig(ReadConfigChange.PAGE_ANIM)
            lastBookProgress = null
            webBookProgressValue = null
        }

        ReadBookEvents.postMenuRefresh()
        callback?.onBookChanged(book)
        }
    }

    /**
     * 纯内存换内容清理 (Main): 卸旧正文/窗口与旧 Book/书源/目录归属, 只留请求书的轻量显示。
     * 不登记为已生效内容, 不碰文件/缓存/播放服务。
     */
    fun resetContentForSwitch(requestedBook: Book) {
        progressWriteGate.withStateBlocking {
        bookValue = requestedBook
        bookSourceValue = null
        chapterListValue = null
        chapterSize = 0
        simulatedChapterSize = 0
        isLocalBook = requestedBook.isLocal
        durChapterIndexValue = requestedBook.durChapterIndex
        durChapterPosValue = 0
        lastBookProgress = null
        webBookProgressValue = null
        activeChapterUrl = null
        staleProgressChapterUrl = null
        msg = null
        inBookshelfValue = false
        clearTextChapter()
        callback?.upContent()
        ReadBookEvents.postMenuRefresh()
        }
    }

    /** 换内容的既有文件缓存动作 (IO 阶段执行, 不在 Main 提交里做)。 */
    fun clearTextFileCacheForSwitch() = platform.clearTextFileCache()

    /** 换书/退出: 同步取消本书本轮全部 Main/IO 任务; 返回的 Job join 后即真正结束。 */
    fun retireBookTasks(): Job {
        val retired = bookJob
        bookJob = SupervisorJob()
        mainScope = newBookScope("阅读书任务", mainDispatcher)
        backgroundScope = newBookScope("阅读书任务IO", IoDispatcher)
        retired.cancel()
        return retired
    }

    /** 装载新书 / 切书（[initData] 的跨平台入口名，语义完全一致） */
    fun loadBook(book: Book) = initData(book)

    /** 读取该书来源并填充样式 (公开旧入口; 本地书来源为空)。 */
    fun upWebBook(book: Book) {
        val source = if (book.isLocal) null else runBlockingInScope(EmptyCoroutineContext) {
            AppDbProviders.get().bookSourceDao.getBookSource(book.origin)
        }
        bookSourceValue = source
        applyImageStyle(book, source)
    }

    /** 书封面/图片书的样式缺省填充 (纯状态, 无 DB 读取)。 */
    private fun applyImageStyle(book: Book, source: BookSource?) {
        if (book.isLocal) {
            if (book.config.imageStyle.isNullOrBlank() && (book.isImage || book.isPdf)) {
                book.config.imageStyle = Book.imgStyleFull
            }
            return
        }
        if (source == null) return
        if (book.config.imageStyle.isNullOrBlank()) {
            var imageStyle = source.contentRule.imageStyle
            if (imageStyle.isNullOrBlank() && (book.isImage || book.isPdf)) {
                imageStyle = Book.imgStyleFull
            }
            book.config.imageStyle = imageStyle
        }
    }

    //暂时保存跳转前进度
    fun saveCurrentBookProgress() {
        if (lastBookProgress != null) return //避免进度条连续跳转不能覆盖最初的进度记录
        lastBookProgress = bookValue?.let { BookProgress(it) }
    }

    fun clearTextChapter() {
        prevChapter = null
        curChapter = null
        nextChapter = null
    }


    fun upMsg(msg: String?) {
        if (this.msg != msg) {
            this.msg = msg
            callback?.upContent()
        }
    }

    fun moveToNextPage(origin: PositionOrigin = PositionOrigin.User): Boolean {
        var hasNextPage = false
        curChapter?.let {
            val nextPagePos = it.getNextPageLength(durChapterPosValue)
            if (nextPagePos >= 0) {
                hasNextPage = true
                writePosition(nextPagePos, origin)
                callback?.upContent()
            }
        }
        return hasNextPage
    }

    fun moveToPrevPage(): Boolean {
        var hasPrevPage = false
        curChapter?.let {
            val prevPagePos = it.getPrevPageLength(durChapterPosValue)
            if (prevPagePos >= 0) {
                hasPrevPage = true
                durChapterPosValue = prevPagePos
                callback?.upContent()
            }
        }
        return hasPrevPage
    }

    fun skipToPage(index: Int, success: (() -> Unit)? = null) {
        durChapterPosValue = curChapter?.getReadLength(index) ?: index
        callback?.upContent {
            success?.invoke()
        }
        syncReadAloudOnPageChanged()
    }

    /**
     * 页位跳变后同步朗读位置 (原版 curPageChanged 的朗读分支, 非滚动翻页那一支)。
     *
     * 原版该函数还带 `pageChanged` 参数: 滚动模式下由 `setPageIndex` 传 true 表示
     * 「用户滚动导致的页码变化」并改为暂停朗读。KMP 版滚动模式的页码变化不经本类
     * (VM 直接维护 durChapterPos), 唯一调用点 [skipToPage] 等价原版 pageChanged=false,
     * 故参数已删。原版此处还会触发预下载, 现由
     * [io.legado.app.ui.book.read.ReadBookViewModelShared] 在翻页/跳页/切章后统一触发。
     */
    private fun syncReadAloudOnPageChanged() {
        curChapter ?: return
        if (!platform.isReadAloudRun) return
        readAloud(!platform.isReadAloudPause)
    }

    /**
     * 朗读
     */
    fun readAloud(play: Boolean = true, startPos: Int = 0) {
        bookValue ?: return
        curChapter ?: return
        platform.playReadAloud(play, startPos)
    }

    /** 当前页数（对应 app 端 `ReadBook.durPageIndex` 计算属性） */
    val durPageIndexValue: Int
        get() = curChapter?.getPageIndexByCharIndex(durChapterPosValue) ?: durChapterPosValue

    val isScroll inline get() = pageAnim() == scrollPageAnim

    val contentLoadFinish get() = curChapter != null || msg != null

    fun pageAnim(): Int {
        val anim = ReadBookConfigProviders.get().pageAnim
        return if (bookValue?.config?.imageStyle
                .equals(Book.imgStyleSingle, true) && anim == scrollPageAnim
        ) {
            PageAnim.coverPageAnim
        } else {
            anim
        }
    }

    fun setCharset(charset: String) {
        bookValue?.let {
            it.charset = charset
            ReadBookEvents.postLoadChapterList(it)
        }
    }

    fun saveRead() {
        val snapshot = snapshotForSaveRead() ?: return
        runOnBackground { saveReadNow(snapshot) }
    }

    /**
     * [saveRead] 的可等待形式: 落库完成才返回。
     *
     * 供退出流程在结束进程前确保当前位置已写回库 (异步版会在进程结束前被截断)。
     */
    suspend fun saveReadAwait() {
        val snapshot = snapshotForSaveRead() ?: return
        withContext(IoDispatcher) { saveReadNow(snapshot) }
    }

    /** 调用当下固定书/章序/末页编码/已接纳章; 后台落库只写该快照。 */
    private fun snapshotForSaveRead(): ChapterProgressSnapshot? =
        progressWriteGate.snapshotBlocking { ticket ->
            if (isProgressDetached) return@snapshotBlocking null
            val book = bookValue ?: return@snapshotBlocking null
            val chapterUrl = activeChapterUrl ?: return@snapshotBlocking null
            val index = durChapterIndexValue
            val chapter = chapterListValue?.firstOrNull { it.url == chapterUrl }
                ?: return@snapshotBlocking null
            if (chapter.index != index) return@snapshotBlocking null
            ChapterProgressSnapshot(
            book = book,
            durChapterIndex = index,
            durChapterPos = durChapterPosValue *
                (if (curChapter?.isLastIndex(durPageIndexValue) == true) -1 else 1),
            chapter = chapter,
            chapterUrl = chapterUrl,
                stillCurrent = { !isProgressDetached },
                writeTicket = ticket,
            )
        }

    /** 阅读进度落库本体 (阻塞式 DB 写入, 由调用方选调度器)。 */
    private fun saveReadNow(snapshot: ChapterProgressSnapshot) {
        if (isProgressDetached) return
        runBlockingInScope(EmptyCoroutineContext) { ChapterProgressStore.save(snapshot) }
    }

    /**
     * 后台目录更新 (书架刷新 / 导出等) 通知当前阅读实例: 换新书实体 + 收敛越界章号。
     *
     * 不再触发装载: 原先无宿主时清滑窗、有宿主时调本类 loadContent —— 而本类的
     * contentLoadFinish 只做守卫不排版 (排版在 ReadBookViewModelShared), 那条路径实际只是
     * 经 CacheBookShared 预热磁盘缓存, 对显示无影响; 真正的三章窗口由 VM 独立维护。
     */
    fun onChapterListUpdated(newBook: Book) = progressState {
        if (newBook.isSameNameAuthor(bookValue)) {
            bookValue = newBook
            chapterSize = newBook.totalChapterNum
            simulatedChapterSize = newBook.simulatedTotalChapterNum()
            if (simulatedChapterSize > 0 && durChapterIndexValue > simulatedChapterSize - 1) {
                durChapterIndexValue = simulatedChapterSize - 1
            }
            ReadBookEvents.postMenuRefresh()
            if (callback == null) clearTextChapter()
        }
    }

    private fun releaseAndCancel() {
        msg = null
        retireBookTasks()
        platform.clearImageCache()
        if (!platform.isCacheBookServiceRun) {
            CacheBookShared.close()
        }
    }

    // region 跨平台消费方 (ReadBookViewModelShared / Compose) 使用的状态更新入口
    /** 加载完章节列表后调用, 同步 chapterSize 并通知 callback */
    fun updateChapterList(list: List<BookChapter>) = progressState {
        updateChapterListLocked(list)
    }

    /** 调用方已持 owner 门禁的目录提交使用; 不自行取门禁。 */
    fun updateChapterListLocked(list: List<BookChapter>) {
        activeChapterUrl?.let { currentUrl ->
            val mapped = list.indexOfFirst { it.url == currentUrl }
            if (staleProgressChapterUrl != null) {
                // 已经 detach 的旧会话只更新目录, 不能因 URL 在新目录重现而自动复活;
                // 只有正文/复用章真实接纳 ([acceptActiveChapter]) 才可解除。
                if (mapped < 0) staleProgressChapterUrl = currentUrl
            } else if (mapped >= 0) {
                durChapterIndexValue = mapped
            } else {
                // 新目录里没有已接纳章: 旧正文仍可看, 关闭前不再回写它的进度
                staleProgressChapterUrl = currentUrl
            }
        }
        chapterListValue = list
        chapterSize = list.size
        // 模拟阅读进度时按日解锁章节数 (原版 ReadBook.initData:114-115)
        simulatedChapterSize = bookValue?.takeIf { it.readSimulating() }
            ?.simulatedTotalChapterNum() ?: list.size
        callback?.onChapterListChanged(list)
    }

    /** 排版完成按滑窗位归位 (对照原版 contentLoadFinish 的 offset -1/0/+1 三分支) */
    fun updateTextChapter(offset: Int, textChapter: TextChapterShared?) {
        when (offset) {
            -1 -> prevChapter = textChapter
            0 -> {
                curChapter = textChapter
                callback?.onBookContentChanged()
            }

            1 -> nextChapter = textChapter
        }
    }

    /** 滑窗前移: prev=cur, cur=next, next=null (对照原版 moveToNextChapter 的窗口平移段) */
    fun slideTextChaptersNext() {
        prevChapter = curChapter
        curChapter = nextChapter
        nextChapter = null
        callback?.onBookContentChanged()
    }

    /** 滑窗后移: next=cur, cur=prev, prev=null (对照原版 moveToPrevChapter 的窗口平移段) */
    fun slideTextChaptersPrev() {
        nextChapter = curChapter
        curChapter = prevChapter
        prevChapter = null
        callback?.onBookContentChanged()
    }

    /** 解析到书源后调用 (对照原版 ReadBook.upWebBook 的 bookSource 赋值, 本地书传 null) */
    fun updateBookSource(source: BookSource?) {
        bookSourceValue = source
    }

    /** 切页时调用 (durChapterPos 变化) */
    fun updateDurChapterPos(pos: Int) {
        durChapterPosValue = pos
        callback?.onPageChanged()
    }

    /** 切章时调用 (durChapterIndex 变化) */
    fun updateDurChapterIndex(index: Int) {
        durChapterIndexValue = index
        callback?.onChapterChanged(index)
    }

    /** 书架状态变化时调用 */
    fun updateInBookshelf(value: Boolean) {
        inBookshelfValue = value
    }

    /** web 进度更新 (与 app 端 ReadBook.webBookProgress 对应) */
    fun updateWebBookProgress(progress: BookProgress?) {
        webBookProgressValue = progress
    }

    /**
     * 加载指定章节内容 (当前/前后一章)。
     * 消费方 (ReadBookViewModelShared) 自行完成 IO/排版后回填滑窗。
     */
    fun loadChapter(index: Int) {
        if (index < 0 || index >= chapterSize) return
        callback?.onChapterChanged(index)
    }

    /** 下一页 (对照 app 端 ReadBook.moveToNextPage)。false=已到章末需切章。 */
    fun nextPage(origin: PositionOrigin = PositionOrigin.User): Boolean {
        if (!moveToNextPage(origin)) return false
        callback?.onPageChanged()
        return true
    }

    /** 上一页 (对照 app 端 ReadBook.moveToPrevPage)。false=已到章首需切章。 */
    fun prevPage(): Boolean {
        if (!moveToPrevPage()) return false
        callback?.onPageChanged()
        return true
    }
    // endregion

    /**
     * 跨平台 ReadBook 回调接口 (app 端 `ReadBook.CallBack` 下沉)。
     *
     * 翻页渲染等同步性能敏感回调保持 app 原签名; 异步 UI 刷新类事件走 [ReadBookEvents]。
     * onBookChanged / onChapterChanged 等语义级事件供非 Android 端 Compose 适配器消费。
     */
    interface ReadBookCallback {

        /**
         * 视图刷新 (对照原版 ReadBook.CallBack.upContent → ReadBookActivity.upContent)。
         *
         * 原版带 relativePosition / resetPageOffset 两参: 前者告诉 Activity 刷的是哪一章
         * (滑窗偏移), 后者控制滚动位置是否归零。KMP 版页面流由 VM 自行按滑窗推导、
         * 滚动偏移由 VM 的 applyCurChapterPages 处理, 两参在所有调用点都取默认值, 已删。
         */
        fun upContent(success: (() -> Unit)? = null) {}

        /** 装载新书 / 切书后触发 ([initData] 完成) */
        fun onBookChanged(book: Book) {}

        /** durChapterIndex 变化 (切章) 后触发 */
        fun onChapterChanged(index: Int) {}

        /** durChapterPos / durPageIndex 变化 (翻页) 后触发 */
        fun onPageChanged() {}

        /** 章节列表刷新后触发 ([updateChapterList]) */
        fun onChapterListChanged(chapterList: List<BookChapter>) {}

        /** 当前章节正文加载完成 / 内容刷新后触发 ([updateTextChapter] 的当前章分支) */
        fun onBookContentChanged() {}
    }
}

/** 阅读位置的写入来源。 */
enum class PositionOrigin {
    /** 用户翻页/跳章等主动操作。 */
    User,

    /** 朗读自己推进进度。 */
    ReadAloud,
}

/** 阅读位置与写入来源的配对快照。 */
data class PositionSnapshot(
    val chapterPosition: Int,
    val origin: PositionOrigin,
)

/**
 * 阅读位置待定的编码: 要落的页尚未排版 (例如回上一章且该章未预载)。
 *
 * 排版完成后归一为实际页首, 不是在位数值域内的真实位置。
 */
const val POSITION_PENDING_PAGE: Int = Int.MAX_VALUE
