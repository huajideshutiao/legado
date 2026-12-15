package io.legado.app.ui.book.toc

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionState
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.book.video.buildChapterDisplayList
import io.legado.app.ui.book.video.defaultCollapsedVolumes
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ScreenModel
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.screenModelScope
import io.legado.app.ui.root.toRouteRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 目录页 shared ScreenModel：托管 [TocUiState] 与多协程管理，通过 [dispatch] 处理 UI 事件。
 *
 * 目录数据以绑定到本实例的 BookSession 为唯一来源：完整目录只观察 Session,
 * 搜索与模拟追读上界只是展示派生，不反向写回目录。
 *
 * @param getChapterFiles 平台专属: 列出书籍已缓存章节文件名
 *   (app 端用 `BookHelp.getChapterFiles(book)`)
 */
class TocScreenModel(
    private val getChapterFiles: (Book) -> Set<String>,
) : ScreenModel {

    private val appDb get() = AppDbProviders.get()

    // 自管 scope 固定在主线程: 会话观察、UI 事件与批量结果在同一线程串行提交,
    // 避免旧观察/后台结果覆盖搜词与折叠等 UI 状态; 耗时计算在后台完成后回主线程交付。
    // (app 端无 ScreenModelStore 时由宿主 DisposableEffect 调 onCleared)
    private val scope = screenModelScope("目录", mainDispatcher)

    private val _state = MutableStateFlow(TocUiState.Empty)
    val state: StateFlow<TocUiState> = _state.asStateFlow()

    // waitDialog 仅显隐状态, 实例由宿主 Activity 持有
    private val _waitDialog = MutableStateFlow(false)
    val waitDialog: StateFlow<Boolean> = _waitDialog.asStateFlow()

    // 净化标题内部累积, 批量 flush 到 state
    private val displayTitles = linkedMapOf<String, String>()

    // 多协程管理: Session 观察 / 净化标题 / 书签订阅
    private var sessionJob: Job? = null
    private var displayTitleJob: Job? = null
    private var bookmarkJob: Job? = null
    private var cacheFileJob: Job? = null

    private var session: BookSession? = null
    private var collapseInitialized = false
    private var cleared = false

    fun dispatch(event: TocUiEvent) {
        when (event) {
            is TocUiEvent.SetBook -> bind(event.book.toRouteRef())
            is TocUiEvent.SetSearchMode -> setSearchMode(event.active)
            is TocUiEvent.SetQuery -> setQuery(event.query)
            is TocUiEvent.ToggleVolume -> toggleVolume(event.volume)
            is TocUiEvent.ReverseChapterList -> reverseChapterList()
            TocUiEvent.ToggleUseReplace -> toggleUseReplace()
            TocUiEvent.ToggleCountWords -> toggleCountWords()
            is TocUiEvent.AddCacheFile -> addCacheFile(event.name)
            is TocUiEvent.UpBookTocRule -> upBookTocRule(event.book)
        }
    }

    // ===== 书籍绑定 =====

    /**
     * 绑定/重绑目录目标。owner 固定为本模型实例; 每次绑定都重置派生展示并重新观察 Session。
     */
    fun bind(ref: BookRef) {
        sessionJob?.cancel()
        sessionJob = null
        // 旧标题批次可能在后台算完才回主线程: 重绑时先撤, 不让它把旧书标题写进新目录
        displayTitleJob?.cancel()
        displayTitleJob = null
        // 缓存名按接纳后的实际书扫, 路由种子不能定归属: 先撤旧扫描任务
        cacheFileJob?.cancel()
        cacheFileJob = null
        collapseInitialized = false
        displayTitles.clear()
        // 展示使用隔离副本: 展示端读取 config 等惰性字段只写副本, 不写 Session 发布的共享书
        val initialBook = ref.asBook().sessionCopy()
        _state.update {
            it.copy(
                book = initialBook,
                durChapterIndex = initialBook.durChapterIndex,
                searching = false,
                searchKey = "",
                chapters = emptyList(),
                fullChapters = emptyList(),
                collapsedVolumes = emptySet(),
                displayTitleMap = emptyMap(),
                cacheFileNames = emptySet(),
                bookmarks = emptyList(),
                chapterScroll = TocScrollCmd(0, it.chapterScroll.tick + 1),
                useReplace = AppConfigProviders.get().tocUiUseReplace,
                countWords = AppConfigProviders.get().tocCountWords,
                isLocalBook = initialBook.isLocal,
            )
        }
        val current = BookSessionStore.bind(this, ref)
        session = current
        upBookmarks()
        sessionJob = scope.launch {
            current.state.collect { sessionState -> applySessionState(sessionState) }
        }
        // 普通目录装载复用 BookSession 的公共结果; 失败沿目录既有日志通道
        scope.launch {
            try {
                current.awaitLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("LoadTocError:${e.message}", e)
            }
        }
    }

    /**
     * 完整目录只由 Session 发布; 这里只把完整目录按搜索词/模拟追读上界派生为展示列表。
     *
     * 滚动定位与卷折叠只在本次绑定首次拿到目录时初始化; 之后不论进度、搜索、反转还是
     * 目录更新都保持现状, 不重置用户已折叠的卷和已定位的滚动位置。
     */
    private suspend fun applySessionState(sessionState: BookSessionState) {
        // 展示使用隔离副本: 后续展示派生/菜单读取 config 等惰性字段只写副本, 不写 Session 的只读书
        val book = sessionState.book.sessionCopy()
        val full = sessionState.chapters
        val previous = _state.value
        val oldBook = previous.book
        val newBook = oldBook == null ||
            oldBook.bookUrl != book.bookUrl ||
            oldBook.origin != book.origin
        if (newBook) {
            collapseInitialized = false
            displayTitles.clear()
        }
        // 完整目录初次出现 (含重绑/换书后重置) 即缓存归属的起点, 复用折叠初始化同一判定
        val firstFull = full.isNotEmpty() && !collapseInitialized

        val shown = displayedChapters(full, book, previous.searchKey)
        var collapsed = previous.collapsedVolumes
        var chapterScroll = previous.chapterScroll
        var displayTitleMap = previous.displayTitleMap
        val chaptersChanged = newBook || full != previous.fullChapters || shown != previous.chapters
        if (firstFull) {
            collapsed = defaultCollapsedVolumes(shown, book.durChapterIndex)
            val display = buildChapterDisplayList(shown, collapsed)
            var scrollPos = 0
            for ((position, chapter) in display.withIndex()) {
                if (chapter.index >= book.durChapterIndex) break
                scrollPos = position
            }
            chapterScroll = TocScrollCmd(scrollPos, previous.chapterScroll.tick + 1)
            collapseInitialized = true
        }
        if (chaptersChanged) {
            displayTitles.clear()
            displayTitleMap = emptyMap()
        }
        // 缓存名归属只随接纳书变: 完整目录到达后, 首次/换书源/改名/本地类型或在架资格变化才清结果并重扫。
        // 普通进度与搜索不改这些字段, 不重扫也不按进度算缓存目录; 目录未到前不改结果也不扫。
        val cacheRebound = full.isNotEmpty() && (
            firstFull ||
                oldBook?.name != book.name ||
                oldBook?.isLocal != book.isLocal ||
                oldBook?.isNotShelf != book.isNotShelf
            )
        _state.update {
            it.copy(
                book = book,
                durChapterIndex = book.durChapterIndex,
                chapters = shown,
                fullChapters = full,
                collapsedVolumes = collapsed,
                displayTitleMap = displayTitleMap,
                chapterScroll = chapterScroll,
                isLocalBook = book.isLocal,
                // 归属变化时同次清空旧缓存名, 扫描期间 SAVE_CONTENT 增量可安全并入
                cacheFileNames = if (cacheRebound) emptySet() else it.cacheFileNames,
            )
        }
        // 归属变化都过一遍扫描入口: 正式在线书才真正启动, 试读/本地书在此撤旧任务
        if (cacheRebound) {
            initCacheFileNames(book)
        }
        if (chaptersChanged) {
            upDisplayTitles(chapterScroll.pos)
        }
        if (newBook || oldBook?.name != book.name || oldBook?.author != book.author) {
            upBookmarks()
        }
    }

    private fun setSearchMode(active: Boolean) {
        _state.update { it.copy(searching = active) }
        if (!active && _state.value.searchKey.isNotEmpty()) setQuery("")
    }

    private fun setQuery(query: String) {
        val previous = _state.value
        val book = previous.book ?: return
        val shown = displayedChapters(previous.fullChapters, book, query)
        val changed = shown != previous.chapters
        _state.update {
            it.copy(
                searchKey = query,
                chapters = shown,
                displayTitleMap = if (changed) emptyMap() else it.displayTitleMap,
            )
        }
        if (changed) {
            displayTitles.clear()
            upDisplayTitles(_state.value.chapterScroll.pos)
        }
        upBookmarks()
    }

    // ===== 目录展示派生 =====

    /** 可读范围 (模拟追读解锁上界); 章数未回填时不裁剪, 零解锁时无可读章。 */
    private fun visibleChapters(list: List<BookChapter>, book: Book): List<BookChapter> {
        if (!book.readSimulating() || book.totalChapterNum <= 0) return list
        val end = (book.simulatedTotalChapterNum()) - 1
        if (end < 0) return emptyList()
        return list.take(minOf(end + 1, list.size))
    }

    /** 展示范围 = 可读范围后再搜索 (先截断再搜索, 与原版同序)。 */
    private fun displayedChapters(
        full: List<BookChapter>,
        book: Book,
        searchKey: String,
    ): List<BookChapter> {
        val visible = visibleChapters(full, book)
        return if (searchKey.isBlank()) visible
        else visible.filter { it.title.contains(searchKey) }
    }

    private fun toggleVolume(volume: BookChapter) {
        _state.update {
            val cur = it.collapsedVolumes
            it.copy(
                collapsedVolumes = if (volume.index in cur) cur - volume.index else cur + volume.index
            )
        }
    }

    /**
     * 净化标题计算: 耗时转换留在后台线程, 批量结果回主线程交付;
     * 任务取消后旧批次不再写入状态, 搜词/折叠等主线程更新不被旧值覆盖。
     */
    private fun upDisplayTitles(startIndex: Int) {
        displayTitleJob?.cancel()
        val book = _state.value.book ?: return
        val items = _state.value.chapters
        if (items.isEmpty()) return
        // 后台只访问自用隔离副本, 不写展示/会话共享书的 config; 已有已完成标题在主线程取快照
        val titleBook = book.sessionCopy()
        val useReplaceEnabled = AppConfigProviders.get().tocUiUseReplace
        val computed = displayTitles.keys.toHashSet()
        displayTitleJob = scope.launch(Dispatchers.Default) {
            val replaceRules = ContentProcessorProviders.get().getTitleReplaceRules(titleBook)
            val useReplace = useReplaceEnabled && titleBook.getUseReplaceRule()
            val pending = linkedMapOf<String, String>()
            suspend fun flush() {
                if (pending.isEmpty()) return
                currentCoroutineContext().ensureActive()
                val batch = HashMap(pending)
                pending.clear()
                withContext(mainDispatcher) {
                    ensureActive()
                    displayTitles.putAll(batch)
                    _state.update { it.copy(displayTitleMap = displayTitles.toMap()) }
                }
            }

            val start = startIndex.coerceIn(0, items.size - 1)
            val order = (start until items.size) + (start - 1 downTo 0)
            for (i in order) {
                ensureActive()
                val item = items[i]
                if (!computed.add(item.title)) continue
                pending[item.title] = item.getDisplayTitle(replaceRules, useReplace)
                if (pending.size >= 50) flush()
            }
            flush()
        }
    }

    /**
     * 同步缓存名归属: 先撤旧扫描 (换试读/本地书也要撤), 再按是否正式在线决定是否启动。
     * 正式在线书的扫描结果与同一绑定期间 SAVE_CONTENT 的增量合并, 不覆盖新值;
     * 归属变化由 [applySessionState] 在同次状态更新清空旧名后调用。
     */
    private fun initCacheFileNames(book: Book) {
        cacheFileJob?.cancel()
        cacheFileJob = null
        // 本地书/卷头恒可读, 试读无持久缓存: 两者只需撤旧任务, 不扫
        if (book.isLocal || book.isNotShelf) return
        val scanBook = book.sessionCopy()
        cacheFileJob = scope.launch {
            val names = withContext(IoDispatcher) { getChapterFiles(scanBook) }
            ensureActive()
            _state.update { it.copy(cacheFileNames = it.cacheFileNames + names) }
        }
    }

    private fun addCacheFile(name: String) {
        _state.update { it.copy(cacheFileNames = it.cacheFileNames + name) }
    }

    // ===== 菜单开关 =====

    private fun toggleUseReplace() {
        // 对照 Activity: 先写 AppConfig, 再同步 state, 只重算标题展示, 不重读目录
        val newValue = !AppConfigProviders.get().tocUiUseReplace
        AppConfigProviders.get().setTocUiUseReplace(newValue)
        _state.update { it.copy(useReplace = newValue, displayTitleMap = emptyMap()) }
        displayTitles.clear()
        upDisplayTitles(_state.value.chapterScroll.pos)
    }

    private fun toggleCountWords() {
        // 对照 Activity: 先写 AppConfig, 再同步 state
        val newValue = !AppConfigProviders.get().tocCountWords
        AppConfigProviders.get().setTocCountWords(newValue)
        _state.update { it.copy(countWords = newValue) }
    }

    /** 反转章节列表: 解析/重编号/持久化全部交给 Session, 这里只发请求。 */
    fun reverseChapterList() {
        val st = _state.value
        // 搜索状态下列表只是展示子集: 反转它会发布残缺目录并重编号
        if (st.searching || st.searchKey.isNotBlank()) return
        val current = session ?: return
        scope.launch {
            try {
                current.reverseChapters()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("反转目录失败\n${e.message}", e)
            }
        }
    }

    /**
     * 应用 TXT 目录规则/拆分长章开关: Session 只解析一次并提交, 成功后返回已接纳书。
     * 调用方据此通知阅读页只重排, 不再二次解析目录。
     */
    suspend fun applyTocRule(tocUrl: String, splitLongChapter: Boolean): Book? {
        val current = session ?: return null
        _waitDialog.value = true
        return try {
            current.applyTocRule(tocUrl, splitLongChapter)
            val accepted = current.state.value.book
            upBookmarks()
            accepted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            AppLog.put("LoadTocError:${e.message}", e)
            null
        } finally {
            _waitDialog.value = false
        }
    }

    fun toggleSplitLongChapter() {
        val book = _state.value.book ?: return
        val newValue = !(book.readConfig?.splitLongChapter ?: true)
        scope.launch { applyTocRule(book.tocUrl, newValue) }
    }

    private fun upBookTocRule(book: Book) {
        // 兼容旧事件: 只按传入规则发起一次 Session 解析, 不写书实体
        val splitLongChapter = book.readConfig?.splitLongChapter ?: true
        scope.launch { applyTocRule(book.tocUrl, splitLongChapter) }
    }

    // ===== 书签 =====

    private fun upBookmarks() {
        val book = _state.value.book ?: return
        val searchKey = _state.value.searchKey
        bookmarkJob?.cancel()
        bookmarkJob = scope.launch {
            when {
                searchKey.isBlank() -> appDb.bookmarkDao.flowByBook(book.name, book.author)
                else -> appDb.bookmarkDao.flowSearch(book.name, book.author, searchKey)
            }.catch {
                AppLog.put("目录界面获取书签数据失败\n${it.message}", it)
            }.flowOn(IoDispatcher).collect { list ->
                _state.update { cur ->
                    var scrollPos = 0
                    for ((position, bookmark) in list.withIndex()) {
                        if (bookmark.chapterIndex >= cur.durChapterIndex) break
                        scrollPos = position
                    }
                    cur.copy(
                        bookmarks = list,
                        bookmarkScroll = TocScrollCmd(scrollPos, cur.bookmarkScroll.tick + 1),
                    )
                }
            }
        }
    }

    override fun onCleared() {
        if (cleared) return
        cleared = true
        scope.cancel()
        session = null
        BookSessionStore.release(this)
    }
}

/** TocScreen 可下沉处理的 UI 事件 (平台相关事件如 openChapter/openBookmark 仍走 TocUiActions)。 */
sealed interface TocUiEvent {
    /** 书籍加载完成 (来自 viewModel.bookData observe)。 */
    data class SetBook(val book: Book) : TocUiEvent

    /** 切换搜索模式 (对照 TocUiActions.setSearchMode)。 */
    data class SetSearchMode(val active: Boolean) : TocUiEvent

    /** 设置搜索关键字 (对照 TocUiActions.setQuery)。 */
    data class SetQuery(val query: String) : TocUiEvent

    /** 折叠/展开卷 (对照 TocUiActions.toggleVolume)。 */
    data class ToggleVolume(val volume: BookChapter) : TocUiEvent

    /** 反转章节列表 (已重排 index, 持久化由宿主调用 viewModel.reverseToc)。 */
    data class ReverseChapterList(val list: List<BookChapter>) : TocUiEvent

    /** 切换净化标题开关 (AppConfig 写回由宿主负责)。 */
    object ToggleUseReplace : TocUiEvent

    /** 切换字数显示开关 (AppConfig 写回由宿主负责)。 */
    object ToggleCountWords : TocUiEvent

    /** 增量添加缓存文件名 (来自 SAVE_CONTENT 事件)。 */
    data class AddCacheFile(val name: String) : TocUiEvent

    /** 更新书籍 TOC 规则并刷新章节 (对照 Activity.upBookAndToc)。 */
    data class UpBookTocRule(val book: Book) : TocUiEvent
}
