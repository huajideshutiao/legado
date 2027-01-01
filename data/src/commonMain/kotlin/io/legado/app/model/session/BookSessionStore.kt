package io.legado.app.model.session

import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.addType
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.removeType
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.constant.BookType
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.contentKey
import io.legado.app.ui.root.sessionBook
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 只登记仍有使用方的书。页面、播放会话、无头朗读各以自己的实例登记。 */
object BookSessionStore {
    private val lock = SynchronizedObject()
    private val books = mutableMapOf<BookContentKey, BookSession>()
    private val bindings = mutableMapOf<Any, BookSession>()

    fun bind(owner: Any, ref: BookRef): BookSession {
        val removed = mutableListOf<BookSession>()
        val session = synchronized(lock) {
            val previous = bindings[owner]
            val current = books.getOrPut(ref.contentKey) {
                val book = ref.sessionBook()
                if (ref is BookRef.Search) {
                    val now = systemCurrentTimeMillis()
                    book.durChapterTime = now
                    book.latestChapterTime = now
                    book.lastCheckTime = now
                }
                BookSession(book, ref is BookRef.Search)
            }
            if (previous?.target === current) return previous
            bindings[owner] = current
            if (previous != null) unbind(previous, owner, removed)
            current
        }
        removed.forEach { it.close() }
        return session
    }

    fun release(owner: Any) {
        val removed = mutableListOf<BookSession>()
        synchronized(lock) {
            bindings.remove(owner)?.let { unbind(it, owner, removed) }
        }
        removed.forEach { it.close() }
    }

    private fun unbind(previous: BookSession, owner: Any, removed: MutableList<BookSession>) {
        val current = previous.target
        current.removeReader(owner)
        if (previous !== current && previous !in bindings.values) removed.add(previous)
        if (bindings.values.none { it.target === current }) {
            books.remove(current.key)
            removed.add(current)
        }
    }

    fun current(owner: Any): BookSession? = synchronized(lock) { bindings[owner] }
    fun find(key: BookContentKey): BookSession? = synchronized(lock) { books[key] }

    suspend fun <T> withBook(ref: BookRef, block: suspend (BookSession) -> T): T {
        val owner = Any()
        val session = bind(owner, ref)
        return try {
            block(session)
        } finally {
            release(owner)
        }
    }

    /**
     * 对账或身份变更时只移动原书的使用关系。已在目标书上的页面不换实例。
     * 已订阅的页面继续观察原引用，直接转发最终目标，避免连续换源形成转发链。
     */
    internal fun move(from: BookSession, book: Book, replacement: BookSessionState? = null): BookSession {
        if (from.key == book.sessionKey) return from
        val previous = mutableListOf<BookSession>()
        val destination = synchronized(lock) {
            if (from.target !== from) return from.target
            if (books[from.key] !== from) return from
            val target = books.getOrPut(book.sessionKey) { BookSession(book.sessionCopy(), false) }
            books.remove(from.key)
            bindings.values.filterTo(previous) { it.target === from && it !in previous }
            target.takeReaderFrom(from)
            from.target = target
            previous.forEach { it.target = target }
            target
        }
        from.stopObserving()
        if (replacement != null) destination.replaceWith(replacement)
        previous.forEach { it.follow(destination) }
        if (from !in previous) from.retire()
        return destination
    }

    /** 本地文件上传后保留同一份目录，只修改最新行的来源。转绑后在书址锁外恢复观察或装载。 */
    internal suspend fun updateLocalOrigin(book: Book, origin: String) {
        val key = book.sessionKey
        val destination = withCatalogWrite(key.bookUrl) {
            val db = AppDbProviders.get()
            val saved = db.runInTransactionSuspending {
                val latest = db.bookDao.getBook(key.bookUrl)
                check(latest != null && latest.origin == key.origin && latest.isNotShelf == book.isNotShelf) {
                    "文件已上传，书籍已移除或归属已改变，未修改书架"
                }
                latest.origin = origin
                latest.lastCheckTime = systemCurrentTimeMillis()
                db.bookDao.update(latest)
                latest
            }
            book.origin = saved.origin
            book.lastCheckTime = saved.lastCheckTime
            val session = find(key) ?: return@withCatalogWrite null
            val current = session.state.value
            val replacement = BookSessionState(
                saved.keepSessionFields(current.book), chapters = current.chapters, ready = current.ready,
            )
            move(session, saved, replacement)
        } ?: return
        if (destination.state.value.ready) destination.observe() else destination.startLoading()
    }

    // 同一书址在数据库只有一行。临时来源不同仍须按这个主键协调目录写。
    private class Writer {
        val mutex = Mutex()
        var users = 0
    }
    private val writers = mutableMapOf<String, Writer>()

    suspend fun <T> withCatalogWrite(bookUrl: String, block: suspend () -> T): T {
        val writer = synchronized(lock) {
            writers.getOrPut(bookUrl) { Writer() }.also { it.users++ }
        }
        return try {
            writer.mutex.withLock { block() }
        } finally {
            synchronized(lock) {
                if (--writer.users == 0) writers.remove(bookUrl)
            }
        }
    }

    internal suspend fun <T> withCatalogChange(oldUrl: String, newUrl: String, block: suspend () -> T): T =
        if (oldUrl == newUrl) withCatalogWrite(oldUrl, block)
        else withCatalogWrite(minOf(oldUrl, newUrl)) { withCatalogWrite(maxOf(oldUrl, newUrl), block) }

    /** 调用方持书址目录锁；按书籍/章节身份发布字数，未入架书也能刷新当前目录。 */
    internal fun publishChapterWordCount(book: Book, chapter: BookChapter, wordCount: String) {
        val session = find(book.sessionKey) ?: return
        session.update { current ->
            if (current.inBookshelf) return@update current
            val index = current.chapters.indexOfFirst {
                it.bookUrl == chapter.bookUrl && it.url == chapter.url
            }
            if (index < 0 || current.chapters[index].wordCount == wordCount) return@update current
            current.copy(
                chapters = current.chapters.mapIndexed { chapterIndex, currentChapter ->
                    if (chapterIndex != index) currentChapter else {
                        currentChapter.copy(wordCount = wordCount).also {
                            it.titleMD5 = currentChapter.titleMD5
                        }
                    }
                },
            )
        }
    }

    /** 调用方持书址目录锁；不能反向等待目录提交。 */
    fun publishProgress(book: Book, chapterUrl: String, selectionPos: Int? = null) {
        val session = find(book.sessionKey)
        if (selectionPos != null) checkNotNull(session) { "书籍会话已结束" }
        session?.update { current ->
            val chapter = current.chapters.firstOrNull { it.url == chapterUrl }
            if (selectionPos != null) {
                check(!current.inBookshelf) { "书籍归属已改变" }
                checkNotNull(chapter) { "章节不在当前目录" }
            }
            if (current.inBookshelf || chapter == null) return@update current
            val updated = current.book.sessionCopy().apply {
                durChapterIndex = chapter.index
                durChapterPos = selectionPos ?: book.durChapterPos
                durChapterTitle = chapter.title
                if (selectionPos == null) {
                    if (book.durChapterIndex == chapter.index) durChapterTitle = book.durChapterTitle ?: chapter.title
                    durChapterTime = book.durChapterTime
                    lastCheckCount = book.lastCheckCount
                }
            }
            current.copy(book = updated)
        }
    }

    /** 显式上下架成功时同步接纳，Room 观察负责其他入口的变更；若书址迁移则同步转移订阅会话。 */
    fun shelfChanged(
        book: Book,
        chapters: List<BookChapter>?,
        inShelf: Boolean,
        previousKey: BookContentKey = book.sessionKey,
    ) {
        val session = find(previousKey) ?: return
        val saved = book.sessionCopy().apply {
            if (inShelf) removeType(BookType.notShelf) else addType(BookType.notShelf)
        }
        val full = chapters?.takeIf { it.isNotEmpty() }?.map { it.copy() }
        if (previousKey != saved.sessionKey) {
            val current = session.state.value
            val migrated = current.copy(
                book = saved,
                chapters = full ?: current.chapters.map { it.copy(bookUrl = saved.bookUrl) },
            )
            val destination = move(session, saved, migrated)
            destination.observe()
        } else {
            session.update { it.copy(book = saved, chapters = full ?: it.chapters) }
        }
    }
}
