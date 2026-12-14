package io.legado.app.ui.book.toc

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionStore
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

    // 自管 scope (app 端无 ScreenModelStore 时由宿主 DisposableEffect 调 onCleared)
    private val scope = screenModelScope("目录")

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
        collapseInitialized = false
        displayTitles.clear()
        val initialBook = ref.asBook()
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
        session = BookSessionStore.bind(this, ref)
        initCacheFileNames(initialBook)
        upBookmarks()
        val current = session ?: return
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
    private suspend fun applySessionState(sessionState: io.legado.app.model.session.BookSessionState) {
        val book = sessionState.book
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

        val shown = displayedChapters(full, book, previous.searchKey)
        var collapsed = previous.collapsedVolumes
        var chapterScroll = previous.chapterScroll
        var displayTitleMap = previous.displayTitleMap
        val chaptersChanged = newBook || full != previous.fullChapters || shown != previous.chapters
        if (full.isNotEmpty() && !collapseInitialized) {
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
            )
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

    /** 净化标题异步计算，从定位处向两侧填充(对照原 upDisplayTitles) */
    private fun upDisplayTitles(startIndex: Int) {
        displayTitleJob?.cancel()
        val book = _state.value.book ?: return
        val items = _state.value.chapters
        if (items.isEmpty()) return
        val useReplace = AppConfigProviders.get().tocUiUseReplace && book.getUseReplaceRule()
        displayTitleJob = scope.launch(Dispatchers.Default) {
            val replaceRules = ContentProcessorProviders.get().getTitleReplaceRules(book)
            val pending = linkedMapOf<String, String>()
            fun flush() {
                if (pending.isEmpty()) return
                val batch = HashMap(pending)
                pending.clear()
                displayTitles.putAll(batch)
                val snapshot = displayTitles.toMap()
                _state.update { it.copy(displayTitleMap = snapshot) }
            }

            val start = startIndex.coerceIn(0, items.size - 1)
            val order = (start until items.size) + (start - 1 downTo 0)
            for (i in order) {
                ensureActive()
                val item = items[i]
                if (displayTitles.containsKey(item.title) || pending.containsKey(item.title)) {
                    continue
                }
                pending[item.title] = item.getDisplayTitle(replaceRules, useReplace)
                if (pending.size >= 50) flush()
            }
            flush()
        }
    }

    private fun initCacheFileNames(book: Book) {
        scope.launch(IoDispatcher) {
            val names = getChapterFiles(book)
            _state.update { it.copy(cacheFileNames = names) }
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
            initCacheFileNames(accepted)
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
        val newValue = !book.config.splitLongChapter
        scope.launch { applyTocRule(book.tocUrl, newValue) }
    }

    private fun upBookTocRule(book: Book) {
        // 兼容旧事件: 只按传入规则发起一次 Session 解析, 不写书实体
        scope.launch { applyTocRule(book.tocUrl, book.config.splitLongChapter) }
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
