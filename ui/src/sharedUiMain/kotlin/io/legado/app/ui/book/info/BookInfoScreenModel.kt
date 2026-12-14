package io.legado.app.ui.book.info

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isLocalTxt
import io.legado.app.help.book.isMediaDirBook
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isRemoteVideo
import io.legado.app.help.book.isType
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.lib.webdav.ObjectNotFoundException
import io.legado.app.model.fileBook.FileBookProviders
import io.legado.app.model.fileBook.FileBookRemoteImportShared
import io.legado.app.model.fileBook.RemoteDirMetadata
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionState
import io.legado.app.model.session.BookSessionStore
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ImportStageOwner
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.screenModelScope
import io.legado.app.ui.root.toRouteRef
import io.legado.app.ui.widget.dialog.WaitDialogHandle
import io.legado.app.utils.ConvertUtils
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.error_get_book_info
import legado.ui.generated.resources.error_load_toc
import legado.ui.generated.resources.lasted_show
import legado.ui.generated.resources.no_group
import org.jetbrains.compose.resources.getString

/**
 * 书籍详情页 shared ScreenModel: 托管 [BookInfoUiState]。
 *
 * 页面数据以绑定到本实例的 [BookSession] 为唯一业务来源：本类只把已接纳书的
 * book/source/chapters/inBookshelf 映射到展示状态，页面动作仍经 Session 提交。
 */
@OptIn(ExperimentalAtomicApi::class)
class BookInfoScreenModel(
    initialBook: Book? = null,
    initialRef: BookRef? = null,
) : ScreenModel {

    private val appDb get() = AppDbProviders.get()

    // 自管 scope (对照 TocScreenModel, 由 ScreenModelStore 在 onCleared 取消)
    private val scope = screenModelScope("书籍详情")

    // 页面级请求的执行 scope = 本 Model 自管 scope: 真页退出 (ScreenModelStore.onCleared) 即撤,
    // 不把页面状态塞全局能力面, 也不为保留囚住旧 UI 对象。
    val pageScope: CoroutineScope get() = scope

    // 待交阅读导航: 每请求一条 (id → 路由), 真实分发后只消费本条, 不用序号补单槽
    private val _pendingReaderNavs = MutableStateFlow<Map<Long, AppRoute>>(emptyMap())
    val pendingReaderNavs: StateFlow<Map<Long, AppRoute>> = _pendingReaderNavs.asStateFlow()
    private val readerNavSeq = atomic(0L)

    /**
     * 交当前有效组合打开阅读路由 (不经旧成功闭包直接 push)。
     *
     * 编号在 [update] 之外发: `update` 的 lambda 可能被重试 (并发的 setter 竞争), 在里面自增会
     * 重复取号/撞号; atomicfu 的发号本身是原子的, 放进 lambda 也不会丢, 但纯 lambda 才可重试。
     */
    fun postReaderNav(route: AppRoute) {
        val id = readerNavSeq.incrementAndGet()
        _pendingReaderNavs.update { it + (id to route) }
    }

    fun consumeReaderNav(id: Long) {
        _pendingReaderNavs.update { it - id }
    }

    private val seedBook = initialBook ?: initialRef?.asBook()
    private val _state = MutableStateFlow(
        BookInfoUiState(
            book = seedBook,
            bookTick = 0,
            coverTick = 0,
            refreshing = false,
            inBookshelf = seedBook?.let { !it.isNotShelf } ?: false,
            groupName = "",
            // 目录文案初值 = 已入库的阅读进度 (零查询即知), 不在页面落定前显示假"加载中"
            tocText = seedBook?.durChapterTitle?.takeIf { it.isNotBlank() },
            // 最新章节需套本地化模板 (getString 是挂起函数), 首帧留空 —— 对照原版该控件首帧无文本
            lastedTitle = "",
            wordCountText = null,
            isLandscape = false,
            useDevFeat = false,
            isDarkTheme = false,
            menuState = BookInfoMenuState(
                // 与路由层同一口径 (origin 判定): 路由每次组合都会重算并覆盖本初值,
                // 两处语义不一就会出现"模型说本地书、菜单按非本地渲染"的错位
                isLocal = seedBook?.origin == BookType.localTag,
                isWebDav = seedBook?.origin?.startsWith(BookType.webDavTag) == true,
                hasSource = false,
                sourceHasLogin = false,
                sourceHasReviewRule = false,
                canUpdate = seedBook?.canUpdate ?: true,
                isLocalTxt = seedBook?.isLocalTxt == true,
                splitLongChapter = seedBook?.config?.splitLongChapter ?: false,
                bookUrl = seedBook?.bookUrl,
                tocUrl = seedBook?.tocUrl,
            ),
        )
    )
    val state: StateFlow<BookInfoUiState> = _state.asStateFlow()

    // webFile 等待框: 按归属句柄逐条保存 (原 app 端 waitDialogData 的显隐 + 归属)。
    // 句柄由能力面 (等待方) 创建并经 onWaitDialog 传入; 两条下载/导入交错时
    // 各自的框互不覆盖, 旧流程收框只动它自己的那个 handle。
    private val _waits = MutableStateFlow<Map<WaitDialogHandle, Boolean>>(emptyMap())
    val waits: StateFlow<Map<WaitDialogHandle, Boolean>> = _waits.asStateFlow()

    /**
     * 导入链用户选择阶段 (下载项候选 / 压缩包条目 / 不支持格式确认)。
     *
     * 随模型存活: 宿重建后新组合读到同一阶段就重显, 请求去留不靠"框还在不在"推断。
     */
    val importStages = ImportStageOwner()

    fun upWaitDialog(show: Boolean, handle: WaitDialogHandle) {
        _waits.update { current ->
            if (show) current + (handle to true)
            // 关闭只收确切 handle 的框: 不是本 handle 的在显框一概不动
            else if (current.containsKey(handle)) current - handle else current
        }
    }

    /**
     * 当前书源 (对照 app 端 `BookInfoViewModel.curBookSource`), 供菜单/登录/搜索限定当前书源。
     *
     * 随模型跨宿主重建保留: 落地加载只在首次开工时查一次源, 源若只存在组合里"重建后再也拿不回来",
     * 菜单与登录会误判"无当前书源"。读它即订阅重组 (Compose 状态)。
     */
    private val bookSourceState = androidx.compose.runtime.mutableStateOf<BookSource?>(null)
    var bookSource: BookSource?
        get() = bookSourceState.value
        set(value) {
            bookSourceState.value = value
        }

    /**
     * 当前书籍展示版本 (每次 [BookInfoUiEvent.ShowBook] 递增)。
     *
     * 落地加载的多条链工作线程不同, 而字数链是"先算后交", 算出值的线程与交回值的线程可能不同;
     * 用原子量保证"递增与读取"看到的是同一个先后顺序。
     */
    private val bookVersion = AtomicInt(0)

    /**
     * 供并行链开工时记版: 与目录链并行推进的字数计算结果上屏前要按此比对
     * (目录链完成时已换上刷新后的书, 再回填刷新前的字数会把新的覆盖掉),
     * 陈旧结果直接丢弃。
     */
    fun currentBookVersion(): Int = bookVersion.load()

    // 页面绑定。owner 为普通模型实例; Session 只登记目标, 不在此处同步 IO。
    private var boundRef: BookRef? = initialRef ?: initialBook?.toRouteRef()
    private var acceptedSession: BookSession? = null
    private var sessionObserver: Job? = null
    private var acceptedInitialized = false
    private var metaSignature: MetaSignature? = null

    /** 仅本页可见的 Session 引用; 不跨页面保存。 */
    val session: BookSession? get() = acceptedSession

    /** 当前会话已接纳的书; 首次状态到达前回退到展示初值。 */
    fun currentBook(): Book? = acceptedSession?.state?.value?.book ?: _state.value.book

    init {
        boundRef?.let(::bindSession)
    }

    private fun bindSession(ref: BookRef) {
        sessionObserver?.cancel()
        acceptedSession = BookSessionStore.bind(this, ref)
        sessionObserver = acceptedSession?.let { session ->
            scope.launch { session.state.collect { state -> onSessionState(state) } }
        }
    }

    /**
     * 换到另一个已导入目标 (WebFile 导入后的本地书)。
     *
     * 先撤旧观察者再重绑; 已退役目标的引擎收尾由 BookSessionStore 负责。
     */
    suspend fun rebind(ref: BookRef) {
        sessionObserver?.cancelAndJoin()
        sessionObserver = null
        boundRef = ref
        acceptedInitialized = false
        metaSignature = null
        bookSource = null
        acceptedSession = BookSessionStore.bind(this, ref)
        sessionObserver = acceptedSession?.let { session ->
            scope.launch { session.state.collect { state -> onSessionState(state) } }
        }
    }

    /**
     * 页面初装/重试/改址都复用正常装载; 已接纳且 ready 的 Session 自身零写返回。
     * 具体装载、对账与落库由 BookSession 负责, 失败沿既有错误通道提示; 取消必须重抛。
     */
    suspend fun ensureLoaded() {
        val session = acceptedSession ?: return
        try {
            session.awaitLoaded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            AppLog.put("获取书籍信息失败\n${e.message}", e)
            Toasters.get().toast(getString(Res.string.error_get_book_info))
            dispatch(
                BookInfoUiEvent.UpdateToc(
                    tocText = getString(Res.string.error_load_toc),
                    lastedTitle = null,
                )
            )
        }
    }

    private suspend fun onSessionState(sessionState: BookSessionState) {
        val accepted = sessionState.book
        val previous = _state.value
        val first = !acceptedInitialized
        val bookChanged = first || previous.book != accepted
        val lasted = lastedTitleOf(accepted)
        if (bookChanged) {
            dispatch(BookInfoUiEvent.ShowBook(accepted, lasted))
        }

        // 同址书源也可能换对象 (编辑规则/名称): 每次发布都以 Session 当前源为准, 不做同 key 早退
        bookSource = sessionState.source

        if (first || previous.inBookshelf != sessionState.inBookshelf) {
            dispatch(BookInfoUiEvent.UpdateBookshelf(sessionState.inBookshelf))
        }

        val tocText = when {
            sessionState.chapters.isNotEmpty() -> accepted.durChapterTitle.orEmpty()
            sessionState.error != null -> getString(Res.string.error_load_toc)
            sessionState.ready && !sessionState.loading -> getString(Res.string.error_load_toc)
            else -> previous.tocText
        }
        dispatch(
            BookInfoUiEvent.UpdateToc(
                tocText = tocText,
                lastedTitle = lasted.takeIf {
                    bookChanged || sessionState.chapters.isNotEmpty()
                },
            )
        )

        val signature = MetaSignature.of(accepted)
        if (first || signature != metaSignature) {
            metaSignature = signature
            refreshMeta(accepted)
        }
        acceptedInitialized = true
    }

    /** 分组名与字数随已接纳书的元数据变化更新; 进度变化不重复查库/读文件。 */
    private suspend fun refreshMeta(book: Book) {
        try {
            val groupName = try {
                appDb.bookGroupDao.getGroupNames(book.group).joinToString(",")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                ""
            }
            dispatch(
                BookInfoUiEvent.UpdateGroup(
                    groupName.takeIf { it.isNotEmpty() } ?: getString(Res.string.no_group)
                )
            )
            dispatch(
                BookInfoUiEvent.UpdateWordCount(
                    wordCountTextOf(book),
                    currentBookVersion(),
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            AppLog.put("刷新书籍信息失败\n${e.message}", e)
        }
    }

    fun dispatch(event: BookInfoUiEvent) {
        when (event) {
            // 只置刷新标志: 不再把 tocText 清成 null —— 同一个 null 曾被界面同时当成
            // "未加载完"与"刷新中", 导致每次刷新整页变"加载中"
            BookInfoUiEvent.Refresh -> _state.update { it.copy(refreshing = true) }
            // 书籍数据更新 (bookData observe 触发)。**不**顺带 bump coverTick:
            // 封面重载只由真换了封面驱动 (BumpCoverTick / getDisplayCover 变化后 remember 重启),
            // 否则每次刷新都销毁封面子树 → 首帧退回默认封面
            is BookInfoUiEvent.ShowBook -> {
                bookVersion.incrementAndFetch()
                _state.update {
                    it.copy(
                        book = event.book,
                        bookTick = it.bookTick + 1,
                        lastedTitle = event.lastedTitle,
                        // refreshing 不在这里复位: 收口在 [launchRefreshing] 的 finally,
                        // 否则刷新的两步 (ShowBook/UpdateToc) 各自复位一次, 只是重复
                    )
                }
            }

            is BookInfoUiEvent.UpdateToc -> _state.update {
                it.copy(
                    tocText = event.tocText,
                    lastedTitle = event.lastedTitle ?: it.lastedTitle,
                )
            }

            is BookInfoUiEvent.UpdateBookshelf -> _state.update {
                it.copy(inBookshelf = event.inBookshelf)
            }

            is BookInfoUiEvent.UpdateGroup -> _state.update {
                it.copy(groupName = event.groupName)
            }

            is BookInfoUiEvent.UpdateWordCount -> _state.update { cur ->
                if (event.bookVersion != bookVersion.load()) cur
                else cur.copy(wordCountText = event.text)
            }

            BookInfoUiEvent.RefreshDone -> _state.update {
                if (it.refreshing) it.copy(refreshing = false) else it
            }

            BookInfoUiEvent.BumpBookTick -> _state.update {
                it.copy(bookTick = it.bookTick + 1)
            }

            BookInfoUiEvent.BumpCoverTick -> _state.update {
                it.copy(coverTick = it.coverTick + 1)
            }
        }
    }

    /**
     * 刷新期协程: 统一挂 [BookInfoUiEvent.Refresh] 开工、无论成功/异常/取消都复位刷新标志。
     *
     * 叠跑按“后一次取代前一次”处理: 起新协程前先取消在飞那次, 被取代那次**不**派发
     * [BookInfoUiEvent.RefreshDone] (它的 finally 里 isActive 已为 false)。refreshing 是单一
     * 布尔、没有序号可对, 让被取代者照常收尾就会先把后一次的转圈提前掐掉。
     */
    private var refreshingJob: Job? = null

    private fun launchRefreshing(block: suspend () -> Unit) {
        refreshingJob?.cancel()
        dispatch(BookInfoUiEvent.Refresh)
        refreshingJob = scope.launch(IoDispatcher) {
            try {
                block()
            } finally {
                // 只让“仍在跑的那一次”收尾
                if (isActive) dispatch(BookInfoUiEvent.RefreshDone)
            }
        }
    }

    /**
     * WebDav 目录书刷新: 从目录原始侧车 (NFO/封面) 读非空字段; 不下载书籍本体,
     * 空字段保留旧值。仅处理远端 WebDav 目录, 本地目录不经过这里。
     *
     * 只改传给 Session 的工作副本; 书籍/目录字段由 refreshBook 统一提交,
     * 目录到达后派生的封面路径需在最新记录上单独补 coverUrl (由 [persistRefreshedCover] 完成)。
     */
    private suspend fun refreshWebDavDirInfo(book: Book): Boolean {
        var coverWritten = false
        try {
            val metadata = withContext(IoDispatcher) {
                RemoteDirMetadata.read(
                    book.bookUrl,
                    firstImageFallback = book.isImage,
                )
            }
            if (metadata != null) {
                metadata.name?.takeIf { it.isNotBlank() }?.let { book.name = it }
                metadata.intro?.takeIf { it.isNotBlank() }?.let { book.intro = it }
                metadata.kind?.takeIf { it.isNotBlank() }?.let { book.kind = it }
                metadata.coverBytes?.let {
                    coverWritten = withContext(IoDispatcher) {
                        FileBookRemoteImportShared.writeMediaDirCoverBytes(book, it)
                    }
                }
            }
            return coverWritten
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            AppLog.put("刷新目录书信息失败\n${e.message}", e)
            return false
        }
    }

    /**
     * 目录书刷新后补记封面: 封面路径是普通字段, 不能被 editBook 的
     * 书名/作者/书址/自定义封面字段子集吞掉。
     */
    private suspend fun persistRefreshedCover(book: Book) {
        val session = acceptedSession ?: return
        val cover = book.coverUrl ?: return
        session.updateMetadata(BookContentKey(book.bookUrl, book.origin)) { latest ->
            latest.coverUrl = cover
        }
    }

    /**
     * 详情页换封面: 在架/未入架都按当前接纳书合并到最新行或临时态。
     */
    fun applyCustomCover(coverUrl: String) {
        val session = acceptedSession ?: return
        scope.launch {
            try {
                val accepted = session.state.value.book
                session.updateMetadata(
                    BookContentKey(accepted.bookUrl, accepted.origin),
                ) { latest ->
                    latest.customCoverUrl = coverUrl
                }
                dispatch(BookInfoUiEvent.BumpCoverTick)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("保存封面失败\n${e.message}", e)
            }
        }
    }

    /** 侧车无封面时, 用本次已加载目录的首个媒体章补封面; 只改工作副本并返回是否变化。 */
    private suspend fun upWebDavDirCoverFromToc(
        book: Book,
        toc: List<BookChapter>,
        sideCoverWritten: Boolean,
    ): Boolean {
        if (sideCoverWritten || !book.isMediaDirBook ||
            !(book.isType(BookType.video) || book.isType(BookType.audio)) ||
            !book.bookUrl.startsWith(BookType.webDavTag)
        ) return false
        val firstRef = toc.firstOrNull { !it.isVolume }?.url ?: return false
        return try {
            withContext(IoDispatcher) {
                if (!book.customCoverUrl.isNullOrEmpty()) return@withContext false
                val coverPath = FileBookProviders.get().getCoverPath(book.bookUrl)
                val oldCover = book.coverUrl
                if (!oldCover.isNullOrEmpty() && oldCover != coverPath) return@withContext false
                val hadCache =
                    oldCover == coverPath && FileBookRemoteImportShared.mediaCoverCacheExists(book)
                if (hadCache) return@withContext false
                if (!FileBookRemoteImportShared.upMediaDirCover(book, firstRef)) {
                    return@withContext false
                }
                val cacheCreated = !hadCache && FileBookRemoteImportShared.mediaCoverCacheExists(book)
                oldCover != book.coverUrl || cacheCreated
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            AppLog.put("刷新目录书封面失败\n${e.message}", e)
            false
        }
    }

    /**
     * 详情页主动刷新。WebDAV/目录侧车等前置在工作副本上做, 章节与书籍落库由 Session 提交。
     */
    fun refreshBook(
        canReName: Boolean = true,
        runPreUpdateJs: Boolean = true,
        forceMediaDirReload: Boolean = false,
    ) {
        val session = acceptedSession ?: return
        launchRefreshing {
            var sideCoverWritten = false
            val source = bookSource ?: session.state.value.source
            try {
                val result = session.refreshBook(
                    canReName = canReName,
                    runPreUpdateJs = runPreUpdateJs,
                    forceMediaDirReload = forceMediaDirReload,
                    prepare = { copy ->
                        // 目录书源是整个目录 (且远端目录书没有可下载的单文件), 不参与“从 WebDav 拉更新”
                        // WebDav 目录书从原始目录侧车重读 (只处理远端目录, 不下载书籍本体)
                        if (copy.isLocal && copy.isMediaDirBook &&
                            copy.bookUrl.startsWith(BookType.webDavTag)
                        ) {
                            sideCoverWritten = refreshWebDavDirInfo(copy)
                        }
                        if (copy.isLocal && !copy.isImage && !copy.isRemoteVideo &&
                            !copy.isMediaDirBook
                        ) {
                            val capabilities = PlatformCapabilityProviders.get()
                            try {
                                capabilities.refreshWebDavBook(copy)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                // 对照 app 端 refreshBook.onError: 远端已删则退回本地书
                                if (e is ObjectNotFoundException) {
                                    copy.origin = BookType.localTag
                                } else {
                                    AppLog.put("下载远程书籍<${copy.name}>失败", e)
                                }
                            }
                        } else {
                            source?.let {
                                if (copy.originName != it.bookSourceName) copy.originName = it.bookSourceName
                            }
                        }
                    },
                )
                val coverChanged = upWebDavDirCoverFromToc(
                    result.book,
                    result.chapterList,
                    sideCoverWritten,
                )
                if (sideCoverWritten || coverChanged) {
                    try {
                        persistRefreshedCover(result.book)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        currentCoroutineContext().ensureActive()
                        AppLog.put("保存目录书封面失败\n${e.message}", e)
                    }
                    dispatch(BookInfoUiEvent.BumpCoverTick)
                }
                if (result.chapterList.isEmpty()) {
                    dispatch(
                        BookInfoUiEvent.UpdateToc(
                            tocText = getString(Res.string.error_load_toc),
                            lastedTitle = null,
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("获取书籍信息失败\n${e.message}", e)
                Toasters.get().toast(getString(Res.string.error_get_book_info))
                dispatch(
                    BookInfoUiEvent.UpdateToc(
                        tocText = getString(Res.string.error_load_toc),
                        lastedTitle = null,
                    )
                )
            }
        }
    }

    /**
     * 应用本地 TXT 目录规则/拆分长章开关: 规则解析与提交由 Session 一次性完成。
     */
    fun applyTocRule(tocUrl: String, splitLongChapter: Boolean) {
        val session = acceptedSession ?: return
        launchRefreshing {
            try {
                session.applyTocRule(tocUrl, splitLongChapter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("获取书籍信息失败\n${e.message}", e)
                Toasters.get().toast(getString(Res.string.error_get_book_info))
                dispatch(
                    BookInfoUiEvent.UpdateToc(
                        tocText = getString(Res.string.error_load_toc),
                        lastedTitle = null,
                    )
                )
            }
        }
    }

    /** 最新章节文案按 book 现值构造 (对照 Activity showBook/upLoading 每次读 curBook.latestChapterTitle)。 */
    suspend fun lastedTitleOf(book: Book): String =
        getString(Res.string.lasted_show, book.latestChapterTitle ?: "")

    /**
     * 字数文案 (对照 Activity upKinds 字数段): book.wordCount + 本地书文件大小, 逗号拼接。
     * 详情刷新会原地改写 book.wordCount, 未在架书不落库无 DB 观察者,
     * 需在每次 showBook 后重算 (对照 archive: bookData 观察 → showBook → upKinds)。
     */
    suspend fun wordCountTextOf(book: Book): String? {
        val wordCounts = arrayListOf<String>()
        book.wordCount?.takeIf { it.isNotBlank() }?.let { wordCounts.add(it) }
        if (book.isLocal) {
            // 目录书的 bookUrl 是目录引用, 不是可求大小的普通文件, 不按文件读取
            if (book.isType(BookType.mediaDir)) {
                return book.wordCount?.takeIf { it.isNotBlank() }.orEmpty()
            }
            // 能力面在块外取: try 只兜"读文件大小失败", 不该顺带吞掉 registry 未注册与协程取消
            val capabilities = PlatformCapabilityProviders.get()
            val size = try {
                if (book.bookUrl.startsWith("http", true) ||
                    book.bookUrl.startsWith("dav", true)
                ) 0L
                else capabilities.localBookFileSize(book.bookUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                0L
            }
            if (size > 0) wordCounts.add(ConvertUtils.formatFileSize(size))
        }
        return when {
            wordCounts.isNotEmpty() -> wordCounts.joinToString(",")
            book.isLocal -> ""
            else -> null
        }
    }

    override fun onCleared() {
        // 真页退出: 撤本页全部在途请求 (下载/导入/解包) 与待交结果, 再解除 Session 绑定
        scope.cancel()
        acceptedSession = null
        sessionObserver = null
        BookSessionStore.release(this)
        _pendingReaderNavs.value = emptyMap()
    }
}

private data class MetaSignature(
    val bookUrl: String,
    val name: String,
    val author: String,
    val group: Long,
    val wordCount: String?,
    val isLocal: Boolean,
    val lastCheckTime: Long,
) {
    companion object {
        fun of(book: Book) = MetaSignature(
            bookUrl = book.bookUrl,
            name = book.name,
            author = book.author,
            group = book.group,
            wordCount = book.wordCount,
            isLocal = book.isLocal,
            lastCheckTime = book.lastCheckTime,
        )
    }
}

sealed interface BookInfoUiEvent {
    /**
     * 开始刷新: 只置刷新标志 (驱动下拉指示器), **不清**已有目录文案。
     *
     * 旧实现把 tocText 置 null, 同一个 null 同时被当成"未加载完"与"刷新中",
     * 每次刷新整页变“加载中”。
     */
    object Refresh : BookInfoUiEvent

    /** 刷新流程收尾 (成功/失败/取消均发): 只复位刷新标志, 不动文案 */
    object RefreshDone : BookInfoUiEvent

    /** 书籍数据更新 (bookData observe 触发); 不驱动封面重载 */
    data class ShowBook(val book: Book, val lastedTitle: String) : BookInfoUiEvent

    /** 目录加载状态更新 (chapterListData observe / upLoading 触发) */
    data class UpdateToc(val tocText: String?, val lastedTitle: String?) : BookInfoUiEvent

    /** 书架状态更新 */
    data class UpdateBookshelf(val inBookshelf: Boolean) : BookInfoUiEvent

    /** 分组名更新 */
    data class UpdateGroup(val groupName: String) : BookInfoUiEvent

    /**
     * 字数信息更新。
     *
     * [bookVersion] 为计算开工时的 [currentBookVersion] 快照: 展示中的书已换代 (回源/换源/刷新回写了新书)
     * 时丢弃该陈旧结果。
     */
    data class UpdateWordCount(val text: String?, val bookVersion: Int) : BookInfoUiEvent

    /** book 原地可变后驱动重组 (toggleCanUpdate / toggleSplitLongChapter) */
    object BumpBookTick : BookInfoUiEvent

    /** 封面变更后驱动重载 (coverChangeTo) */
    object BumpCoverTick : BookInfoUiEvent
}
