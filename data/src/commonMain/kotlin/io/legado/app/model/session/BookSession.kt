package io.legado.app.model.session

import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDatabaseProviders
import io.legado.app.data.AppDbProviders
import io.legado.app.data.readSnapshot
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookChapterLoader
import io.legado.app.help.book.BookChapterLoader.Change
import io.legado.app.help.book.BookLoadResult
import io.legado.app.help.book.TocActiveProgress
import io.legado.app.help.book.addType
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isMediaDirBook
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isRss
import io.legado.app.help.book.isWebFile
import io.legado.app.help.book.updateTo
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.CacheBookShared
import io.legado.app.model.chapter.ChapterProgressWriteGate
import io.legado.app.model.chapter.ChapterTocUpdater
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.postEvent
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 同一个内容键的装载任务与已接受数据。作用域归实际使用方集合，发起页面退出只取消自己的等待。 */
class BookSession internal constructor(seed: Book, private val search: Boolean) {
    class MissingSource(origin: String) : IllegalStateException("书源不存在: $origin")

    internal val key = seed.sessionKey
    private val scope = screenModelScope("书籍会话", IoDispatcher)
    private val tasks = SynchronizedObject()
    private val updater = ChapterTocUpdater()
    private val operation = Mutex()
    private var running: Deferred<Unit>? = null
    private var observation: Job? = null
    private val mutable = MutableStateFlow(BookSessionState(seed))
    private val published = mutable.asStateFlow()
    val state: StateFlow<BookSessionState> get() = published

    @Volatile
    internal var target: BookSession = this

    private class Reader(val owner: Any, val gate: ChapterProgressWriteGate, val active: () -> TocActiveProgress?)
    @Volatile
    private var reader: Reader? = null

    fun attachReader(owner: Any, gate: ChapterProgressWriteGate, active: () -> TocActiveProgress?) {
        target.reader = Reader(owner, gate, active)
    }

    fun detachReader(owner: Any) = target.removeReader(owner)
    internal fun removeReader(owner: Any) {
        if (reader?.owner === owner) reader = null
    }

    internal fun takeReaderFrom(previous: BookSession) {
        if (reader == null) reader = previous.reader
        previous.reader = null
    }

    internal suspend fun <T> withReader(block: suspend (TocActiveProgress?) -> T): T {
        val engine = reader ?: return block(null)
        return engine.gate.withLock { block(engine.active()) }
    }

    internal fun update(change: (BookSessionState) -> BookSessionState) = mutable.update(change)

    /** 转接后的同步读取直接取目标值，原有订阅仍由 [follow] 转发。 */
    val current: BookSessionState get() = target.published.value

    internal fun accept(result: BookLoadResult) {
        mutable.value = result.sessionState()
    }

    /** 换源交付完整结果，改址只交付已保存的书。两者都必须撤销目标原有装载。 */
    internal fun replaceWith(state: BookSessionState) {
        val (previous, next) = synchronized(tasks) {
            val old = running
            val pending = if (state.ready) null else newTask(Change.Load) { load(refresh = false) }
            running = pending
            mutable.value = state
            old to pending
        }
        next?.clearWhenDone()
        previous?.cancel()
    }

    internal fun close() = scope.cancel()

    /** 连续换源时中间书可能只有转接过来的持有者，不能取消正在返回成功结果的任务。 */
    internal fun retire() {
        val task = synchronized(tasks) { running }
        if (task == null) close() else task.invokeOnCompletion { close() }
    }

    internal fun stopObserving() {
        synchronized(tasks) { observation.also { observation = null } }?.cancel()
    }

    /** 保留旧调用方已订阅的流，新的打开操作直接拿目标实例。 */
    internal fun follow(destination: BookSession) {
        stopObserving()
        mutable.value = destination.state.value
        val job = scope.launch(start = CoroutineStart.LAZY) {
            destination.state.collect { if (target === destination) mutable.value = it }
        }
        synchronized(tasks) { observation = job }
        job.start()
    }

    /**
     * Room 通知是表级的。按当前书址重新读变动的实体，进度更新不重读整本目录。
     * 读取及发布与本书目录提交串行，关联表在同一读事务中取值。
     */
    internal fun observe() {
        if (target !== this) return
        val job = synchronized(tasks) {
            if (observation != null) return
            scope.launch(start = CoroutineStart.LAZY) {
                val room = AppDatabaseProviders.get().appDb
                room.invalidationTracker.createFlow("books", "chapters", "book_sources").collect { tables ->
                    BookSessionStore.withCatalogWrite(key.bookUrl) {
                        currentCoroutineContext().ensureActive()
                        val before = state.value
                        val fresh = AppDbProviders.get().readSnapshot {
                            val row = bookDao.getBook(key.bookUrl)
                            val shelf = row?.takeIf { it.origin == key.origin && !it.isNotShelf }
                            val book = when {
                                shelf != null -> shelf.keepSessionFields(before.book)
                                before.inBookshelf -> before.book.sessionCopy().apply { addType(BookType.notShelf) }
                                else -> before.book
                            }
                            val source = if ("book_sources" in tables && !book.isLocal) {
                                bookSourceDao.getBookSource(key.origin)
                            } else before.source
                            val list = if (shelf != null && ("chapters" in tables || !before.inBookshelf)) {
                                bookChapterDao.getChapterList(key.bookUrl)
                            } else before.chapters
                            before.copy(book = book, source = source, chapters = list)
                        }
                        currentCoroutineContext().ensureActive()
                        update { current ->
                            val acceptedBook = if (!current.inBookshelf && !fresh.inBookshelf) current.book else fresh.book
                            current.copy(
                                book = acceptedBook, source = fresh.source, chapters = fresh.chapters,
                                ready = current.ready && (fresh.chapters.isNotEmpty() || acceptedBook.isWebFile),
                            )
                        }
                    }
                }
            }.also { observation = it }
        }
        job.start()
    }

    /** 先登记再启动。改址时由书址锁外的 startLoading 启动，已有等待者也能直接等待它。 */
    private fun newTask(change: Change, action: suspend () -> Unit) = scope.async(start = CoroutineStart.LAZY) {
        operation.withLock {
            currentCoroutineContext().ensureActive()
            if (target !== this@BookSession) throw CancellationException("书籍已切换")
            if (change == Change.Load && state.value.ready) return@withLock
            update { it.copy(loading = true, error = null) }
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                if (target === this@BookSession) update { it.copy(error = e) }
                throw e
            } finally {
                if (target === this@BookSession) update { it.copy(loading = false) }
            }
        }
    }

    private fun Deferred<Unit>.clearWhenDone() {
        invokeOnCompletion { synchronized(tasks) { if (running === this) running = null } }
    }

    /** 新操作替代旧请求时，取消与等待都在登记锁外，已开始的提交先收尾。 */
    private fun request(
        change: Change,
        admit: () -> Boolean = { true },
        action: suspend () -> Unit,
    ): Deferred<Unit>? {
        val (previous, next) = synchronized(tasks) {
            if (target !== this) throw CancellationException("书籍已切换")
            val old = running?.takeUnless { it.isCompleted }
            when (change) {
                Change.Load -> {
                    if (state.value.ready) return null
                    if (old != null) return old
                }
                Change.Growth -> if (old != null || !admit()) return null
                else -> Unit
            }
            val next = newTask(change, action)
            running = next
            old to next
        }
        // 登记后即取消前驱，操作互斥保证连续替换也会等到已开始的提交收尾。
        previous?.cancel()
        next.clearWhenDone()
        if (change != Change.Load) next.start()
        return next
    }

    internal fun startLoading() = request(Change.Load) { load(refresh = false) }?.also { it.start() }

    suspend fun ensureLoaded(): BookLoadResult = awaitLoaded().workingCopy()

    suspend fun awaitLoaded(): BookSessionState {
        if (target !== this) return target.awaitLoaded()
        var task = startLoading()
        while (task != null) {
            try {
                task.await()
                break
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (target !== this) return target.awaitLoaded()
                val next = synchronized(tasks) { running }
                if (next === task) throw e
                if (next == null && !state.value.ready) throw state.value.error ?: e
                task = next
            }
        }
        if (target !== this) return target.awaitLoaded()
        val snapshot = state.value
        if (!snapshot.ready) throw snapshot.error ?: IllegalStateException("目录未装载")
        return snapshot
    }

    suspend fun ensureChapterList(): List<BookChapter> = awaitLoaded().chapters.map { it.copy() }

    suspend fun refreshBook(
        canReName: Boolean = true,
        runPreUpdateJs: Boolean = true,
        forceMediaDirReload: Boolean = false,
        prepare: suspend (Book) -> Unit = {},
    ): BookLoadResult {
        if (target !== this) return target.refreshBook(canReName, runPreUpdateJs, forceMediaDirReload, prepare)
        request(Change.Refresh) { load(true, canReName, runPreUpdateJs, forceMediaDirReload, prepare) }?.await()
        return target.state.value.workingCopy()
    }

    private suspend fun load(
        refresh: Boolean,
        canReName: Boolean = true,
        runPreUpdateJs: Boolean = false,
        forceMediaDirReload: Boolean = false,
        prepare: suspend (Book) -> Unit = {},
    ) {
        val seed = state.value.book.sessionCopy()
        val initial = AppDbProviders.get().readSnapshot {
            val resolved = BookChapterLoader.resolveShelfBook(seed, search)
            val source = if (resolved.isLocal) null else bookSourceDao.getBookSource(resolved.origin)
            val reuse = resolved.sessionKey == key && !resolved.isNotShelf && !resolved.isWebFile && when {
                resolved.isMediaDirBook -> !forceMediaDirReload
                resolved.isLocal -> !refresh && resolved.totalChapterNum > 0
                source == null -> !refresh
                else -> !refresh && resolved.tocUrl.isNotEmpty() && resolved.totalChapterNum > 0
            }
            BookLoadResult(resolved, source, if (reuse) bookChapterDao.getChapterList(key.bookUrl) else emptyList())
        }
        currentCoroutineContext().ensureActive()
        val resolved = initial.book
        if (resolved.sessionKey != key) {
            BookSessionStore.move(this, resolved).awaitLoaded()
            return
        }
        val book = resolved.sessionCopy()
        val source = initial.source
        if (!book.isLocal && source == null && initial.chapterList.isEmpty()) throw MissingSource(book.origin)
        if (!refresh) update { if (it.ready) it else it.copy(book = resolved, source = source?.copy()) }
        prepare(book)
        if (book.isRss && book.tocUrl.isEmpty()) book.tocUrl = book.bookUrl
        val oldToc = book.tocUrl
        val needInfo = source != null && (refresh || oldToc.isEmpty())
        if (book.isLocal) {
            FileBook.upBookInfo(book)
            if (!resolved.isNotShelf && !resolved.isMediaDirBook && resolved.totalChapterNum > 0) {
                book.name = resolved.name
                book.author = resolved.author
            }
        }
        if (needInfo && source != null) {
            WebBook.getBookInfoAwait(source, book, canReName)
            if (search) {
                val match = BookChapterLoader.resolveShelfBook(book, true)
                if (!match.isNotShelf) {
                    if (match.sessionKey != key) {
                        BookSessionStore.move(this, match).awaitLoaded()
                        return
                    }
                    match.updateTo(book)
                    book.type = match.type
                }
            }
        }
        currentCoroutineContext().ensureActive()
        val cached = initial.chapterList.takeIf {
            book.sessionKey == key && (!book.isLocal || book.isMediaDirBook || oldToc == book.tocUrl)
        }.orEmpty()
        if (book.isWebFile || cached.isNotEmpty()) {
            BookSessionStore.withCatalogWrite(key.bookUrl) {
                currentCoroutineContext().ensureActive()
                if (target !== this) throw CancellationException("书籍已切换")
                if (refresh || !state.value.ready) accept(BookLoadResult(book, source, cached))
            }
        } else {
            if (!refresh && book.sessionKey == key) update { if (it.ready) it else it.copy(book = book.sessionCopy()) }
            val chapters = BookChapterLoader.fetchCatalog(book, source, runPreUpdateJs || !needInfo || !book.isNotShelf)
            BookChapterLoader.commit(
                resolved, book, chapters, source, this,
                if (refresh) Change.Refresh else Change.Load, updateInfo = needInfo || book.isLocal,
            )
        }
        target.observe()
    }

    suspend fun refreshToc(runPreUpdateJs: Boolean = true, charset: String? = null): List<BookChapter> {
        if (target !== this) return target.refreshToc(runPreUpdateJs, charset)
        if (!state.value.ready) return ensureChapterList()
        request(Change.Refresh) { reload(Change.Refresh, runPreUpdateJs, charset) }?.await()
        return target.state.value.chapters.map { it.copy() }
    }

    private suspend fun reload(
        change: Change,
        runPreUpdateJs: Boolean,
        charset: String? = null,
        prepare: (Book) -> Unit = {},
    ) {
        val current = state.value
        val book = current.book.sessionCopy()
        prepare(book)
        val source = current.source?.copy()
        val chapters = BookChapterLoader.fetchCatalog(book, source, runPreUpdateJs, charset)
        BookChapterLoader.commit(current.book, book, chapters, source, this, change)
    }

    fun autoUpdateToc(chapterIndex: Int, force: Boolean = false, onError: (Throwable) -> Unit = {}) {
        if (target !== this) return target.autoUpdateToc(chapterIndex, force, onError)
        val job = request(Change.Growth, admit = {
            val current = state.value
            current.ready && current.source != null &&
                updater.begin(current.book, current.chapters.size, chapterIndex, force)
        }) { reload(Change.Growth, false) } ?: return
        job.invokeOnCompletion { if (it != null && it !is CancellationException) onError(it) }
    }

    suspend fun reverseChapters() {
        if (target !== this) return target.reverseChapters()
        if (state.value.chapters.isEmpty()) return
        request(Change.Reverse) {
            val current = state.value
            BookChapterLoader.commit(current.book, current.book, current.chapters, current.source, this, Change.Reverse)
        }?.await()
    }

    suspend fun applyTocRule(tocUrl: String, splitLongChapter: Boolean): List<BookChapter> {
        if (target !== this) return target.applyTocRule(tocUrl, splitLongChapter)
        request(Change.Rule) {
            reload(Change.Rule, false) {
                it.tocUrl = tocUrl
                it.config.splitLongChapter = splitLongChapter
            }
        }?.await()
        return target.state.value.chapters.map { it.copy() }
    }

    suspend fun changeSource(source: BookSource, book: Book, chapters: List<BookChapter>): BookLoadResult {
        if (target !== this) return target.changeSource(source, book, chapters)
        check(chapters.isNotEmpty()) { "目录为空" }
        var accepted: BookLoadResult? = null
        request(Change.Source) {
            val old = BookChapterLoader.resolveShelfBook(state.value.book, search)
            accepted = BookChapterLoader.commit(old, book.sessionCopy(), chapters, source, this, Change.Source)
            postEvent(EventBus.SOURCE_CHANGED, book.bookUrl)
        }?.await()
        val result = checkNotNull(accepted)
        return BookSessionState(result.book, result.source, result.chapterList).workingCopy()
    }

    /** 只改指定元数据，避免保存页面旧快照时覆盖进度、目录和其他编辑。 */
    suspend fun updateMetadata(expected: BookContentKey, change: (Book) -> Unit): Book {
        val session = target
        return withContext(IoDispatcher) {
            BookSessionStore.withCatalogWrite(expected.bookUrl) {
                check(session.key == expected && session.target === session) { "书籍已切换" }
                val db = AppDbProviders.get()
                val current = session.state.value
                val saved = db.runInTransactionSuspending {
                    val row = db.bookDao.getBook(expected.bookUrl)
                    val shelf = row?.takeIf { it.origin == expected.origin && !it.isNotShelf }
                    if (shelf == null) {
                        check(!current.inBookshelf) { "书籍已移除或已换源" }
                        return@runInTransactionSuspending null
                    }
                    change(shelf)
                    db.bookDao.update(shelf)
                    shelf.keepSessionFields(current.book)
                }
                session.update { latest ->
                    latest.copy(book = saved ?: latest.book.sessionCopy().also(change))
                }
                session.state.value.book.sessionCopy()
            }
        }
    }

    /** 只提交编辑页负责的字段。改址后旧目录不再属于新书，由目标会话从新地址装载。 */
    suspend fun editBook(edited: Book): Book {
        if (target !== this) return target.editBook(edited)
        var committed: Book? = null
        request(Change.Refresh) {
            BookSessionStore.withCatalogChange(key.bookUrl, edited.bookUrl) {
                val db = AppDbProviders.get()
                val saved = db.runInTransactionSuspending {
                    val old = checkNotNull(db.bookDao.getBook(key.bookUrl)) { "书籍已不在书架" }
                    check(old.origin == key.origin && !old.isNotShelf) { "书籍来源或归属已改变" }
                    val result = old.sessionCopy().apply {
                        name = edited.name
                        author = edited.author
                        type = (old.type and BookType.allBookType.inv()) or (edited.type and BookType.allBookType)
                        bookUrl = edited.bookUrl
                        customCoverUrl = edited.customCoverUrl
                        customIntro = edited.customIntro
                    }
                    if (result.bookUrl != key.bookUrl) {
                        BookChapterLoader.checkDestination(old, result)
                        result.totalChapterNum = 0
                        result.tocUrl = ""
                        db.bookDao.replace(old, result)
                    } else db.bookDao.update(result)
                    result
                }
                committed = saved
                if (saved.sessionKey == key) {
                    update { it.copy(book = saved.sessionCopy().keepSessionFields(it.book)) }
                } else {
                    CacheBookShared.stopFor(key)
                    BookSessionStore.move(this, saved, BookSessionState(saved.sessionCopy()))
                }
            }
            val destination = target
            if (destination !== this) destination.startLoading() else observe()
        }?.await()
        return checkNotNull(committed)
    }
}
