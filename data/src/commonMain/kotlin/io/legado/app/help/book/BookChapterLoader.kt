package io.legado.app.help.book

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.CacheBookShared
import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.model.session.sessionKey
import io.legado.app.model.session.sessionState
import io.legado.app.model.webBook.PluginSourceDelegates
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.root.toRouteRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class BookLoadResult(
    val book: Book,
    val source: BookSource?,
    val chapterList: List<BookChapter>,
)

/** 解析只修改本次请求的工作实体。所有整表目录替换共用 [commitCatalog] 的提交边界。 */
object BookChapterLoader {
    suspend fun upBook(
        book: Book,
        runPreUpdateJs: Boolean = false,
        isSearchBook: Boolean = false,
        forceReload: Boolean = false,
    ): BookLoadResult {
        val ref = if (isSearchBook) book.toSearchBook().toRouteRef() else book.toRouteRef()
        return BookSessionStore.withBook(ref) { session ->
            if (forceReload) session.refreshBook(runPreUpdateJs = runPreUpdateJs, forceMediaDirReload = true)
            else session.ensureLoaded()
        }
    }

    /** 搜索结果同名时也必须同源。Web 临时行有书址和目录，但没有正式入架身份。 */
    suspend fun resolveShelfBook(book: Book, isSearchBook: Boolean): Book {
        val dao = AppDbProviders.get().bookDao
        val row = dao.getBook(book.bookUrl) ?: if (isSearchBook && !book.isNotShelf) {
            dao.getBook(book.name, book.author)
        } else null
        if (row != null && row.origin == book.origin && !row.isNotShelf) return row
        return book.sessionCopy().apply { addType(BookType.notShelf) }
    }

    suspend fun loadChapterList(book: Book): List<BookChapter> =
        BookSessionStore.withBook(book.toRouteRef()) { it.ensureChapterList() }

    /** 非页面装载入口。调用方指定的来源与解析条件由本次操作持有。 */
    suspend fun fetchFromSource(
        book: Book,
        source: BookSource?,
        runPreUpdateJs: Boolean = false,
    ): List<BookChapter> {
        val old = book.sessionCopy()
        val chapters = fetchCatalog(book, source, runPreUpdateJs)
        return commit(old, book, chapters, source).chapterList
    }

    /** 只解析，不写库，不迁移缓存。分页、插件与预更新规则仍由 WebBook 执行。 */
    suspend fun fetchCatalog(
        book: Book,
        source: BookSource?,
        runPreUpdateJs: Boolean = false,
        charset: String? = null,
    ): List<BookChapter> = withContext(IoDispatcher) {
        try {
            val result = if (book.isLocal) FileBook.getChapterList(book, charset)
            else WebBook.getChapterListAwait(checkNotNull(source) { "书源不存在" }, book, runPreUpdateJs)
                .getOrThrow()
            check(result.isNotEmpty()) { "目录为空" }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            val message = source?.let { PluginSourceDelegates.resolve(it)?.tocFailMessage(it, e) }
            AppLog.put(message ?: "获取目录失败\n${e.message}", e)
            throw e
        }
    }

    /** 后台刷新、补载和导出与活动页面共用提交实现，后台工作本身不持有页面。 */
    suspend fun commitCatalog(
        oldBook: Book,
        book: Book,
        chapters: List<BookChapter>,
        updateInfo: Boolean = false,
        allowTemporary: Boolean = false,
        onlyIfEmpty: Boolean = false,
        source: BookSource? = null,
    ): List<BookChapter> = commit(
        oldBook, book, chapters, source = source, updateInfo = updateInfo, allowTemporary = allowTemporary,
        onlyIfEmpty = onlyIfEmpty,
    ).chapterList

    internal enum class Change { Load, Refresh, Growth, Reverse, Rule, Source }

    /** 锁序为书址、活动引擎、Room。解析在调用前完成，媒体文件迁移不持有引擎或数据库。 */
    internal suspend fun commit(
        oldBook: Book,
        book: Book,
        chapters: List<BookChapter>,
        source: BookSource? = null,
        session: BookSession? = null,
        change: Change = Change.Refresh,
        updateInfo: Boolean = false,
        allowTemporary: Boolean = false,
        onlyIfEmpty: Boolean = false,
    ): BookLoadResult = withContext(IoDispatcher) {
        check(chapters.isNotEmpty()) { "目录为空" }
        val db = AppDbProviders.get()
        val oldKey = oldBook.sessionKey
        val newKey = book.sessionKey
        BookSessionStore.withCatalogChange(oldKey.bookUrl, newKey.bookUrl) {
            val active = session ?: BookSessionStore.find(oldKey)
            val current = active?.state?.value
            val stored = db.bookDao.getBook(oldKey.bookUrl)
            val sameOrigin = stored?.origin == oldKey.origin
            val shelf = sameOrigin && stored != null && !stored.isNotShelf
            if (allowTemporary && stored != null && (!sameOrigin || shelf && oldKey.origin != newKey.origin)) {
                error("书籍来源已改变")
            }
            if (session != null && session.target !== session) throw CancellationException("书籍已切换")
            if (!oldBook.isNotShelf && !shelf) {
                throw CancellationException("书籍已移除或已换源")
            }
            val persist = shelf || allowTemporary
            val previous = if (persist && sameOrigin) checkNotNull(stored) else current?.book ?: oldBook
            val previousList = when {
                persist && sameOrigin -> db.bookChapterDao.getChapterList(oldKey.bookUrl)
                else -> current?.chapters.orEmpty()
            }
            suspend fun checkedSource(): BookSource? {
                val saved = if (book.isLocal) null else db.bookSourceDao.getBookSource(book.origin)
                check(source == null || saved?.equal(source) == true) { "书源已变更，请重新加载" }
                return saved
            }
            val effectiveSource = checkedSource()
            if (onlyIfEmpty && previousList.isNotEmpty() ||
                change == Change.Growth && chapters.size <= previousList.size) {
                return@withCatalogChange BookLoadResult(previous, effectiveSource, previousList)
            }
            val list = if (change == Change.Reverse) {
                previousList.asReversed().mapIndexed { i, c -> c.copy(index = i) }
            } else chapters.map { it.copy(bookUrl = book.bookUrl) }
            check(list.isNotEmpty()) { "目录为空" }
            // 临时书转到已有在架书时，在架书自己的进度和目录优先。只补空目录，不迁入临时进度。
            if (!persist && oldKey != newKey) {
                val result = db.runInTransactionSuspending {
                    val target = db.bookDao.getBook(newKey.bookUrl)
                    if (target == null || target.origin != newKey.origin || target.isNotShelf) {
                        return@runInTransactionSuspending null
                    }
                    val savedSource = checkedSource()
                    val full = db.bookChapterDao.getChapterList(target.bookUrl).ifEmpty {
                        target.totalChapterNum = list.size
                        db.bookDao.update(target)
                        db.bookChapterDao.insert(*list.toTypedArray())
                        list
                    }
                    BookLoadResult(target, savedSource, full)
                }
                if (result != null) {
                    if (active != null) BookSessionStore.move(active, result.book, result.sessionState()).observe()
                    return@withCatalogChange result
                }
            }
            if (persist && oldKey != newKey) checkDestination(previous, book)
            val plan = ChapterTocSync.prepareTocChange(list, previousList)
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                if (change != Change.Source && oldKey.origin == newKey.origin) {
                    if (persist && oldKey.bookUrl != newKey.bookUrl) {
                        BookStorageProviders.get().updateCacheFolder(previous, book)
                    }
                    ChapterTocSync.migrateTocCache(book, previous, plan, list)
                }
                var accepted: BookLoadResult? = null
                suspend fun submit(position: TocActiveProgress?) {
                    fun compose(latest: Book, oldChapter: BookChapter?): Book {
                        val candidate = when (change) {
                            Change.Source -> latest.sessionCopy().apply {
                                if (position != null) {
                                    previousList.firstOrNull { it.url == position.chapterUrl }?.let { activeChapter ->
                                        durChapterIndex = activeChapter.index
                                        durChapterTitle = activeChapter.title
                                        durChapterPos = position.chapterPos
                                    }
                                }
                            }.migrateTo(book.sessionCopy(), list)
                            Change.Reverse -> latest.sessionCopy().apply { config.reverseToc = !config.reverseToc }
                            else -> mergeCatalog(latest, oldBook, book, updateInfo, change)
                        }
                        if (shelf) candidate.removeType(BookType.notShelf) else candidate.addType(BookType.notShelf)
                        if (change == Change.Source) candidate.removeType(BookType.updateError)
                        candidate.totalChapterNum = list.size
                        if (change != Change.Reverse && change != Change.Source) {
                            ChapterTocSync.applyTocProgress(candidate, plan, position, oldChapter)
                        }
                        return candidate
                    }
                    fun publish(result: BookLoadResult) {
                        accepted = result
                        if (oldKey == newKey) active?.accept(result)
                    }
                    if (persist) {
                        var result: BookLoadResult? = null
                        db.runInTransactionSuspending(onCommitted = { publish(checkNotNull(result)) }) {
                            val latest = db.bookDao.getBook(oldKey.bookUrl)
                            check(latest?.origin == stored?.origin && latest?.isNotShelf == stored?.isNotShelf) {
                                "书籍归属已改变"
                            }
                            val savedSource = checkedSource()
                            val base = latest ?: previous
                            val oldChapter = previousList.firstOrNull { it.index == base.durChapterIndex }
                            val candidate = compose(base, oldChapter)
                            if (latest == null || oldKey != newKey) {
                                checkDestination(base, candidate)
                                if (oldKey.bookUrl != newKey.bookUrl) db.bookDao.delete(base)
                            }
                            when {
                                latest == null || oldKey.bookUrl != newKey.bookUrl -> db.bookDao.insert(candidate)
                                else -> db.bookDao.update(candidate)
                            }
                            db.bookChapterDao.delByBook(candidate.bookUrl)
                            db.bookChapterDao.insert(*list.toTypedArray())
                            result = BookLoadResult(candidate, savedSource, list)
                        }
                    } else {
                        val latest = active?.state?.value?.book ?: previous
                        val candidate = compose(latest, previousList.getOrNull(latest.durChapterIndex))
                        publish(BookLoadResult(candidate, effectiveSource, list))
                    }
                }
                if (active != null) active.withReader { submit(it) } else submit(null)
                val result = checkNotNull(accepted)
                if (shelf && oldKey != newKey) CacheBookShared.stopFor(oldKey)
                if (active != null && oldKey != newKey) {
                    val destination = BookSessionStore.move(active, result.book, result.sessionState())
                    destination.observe()
                }
                result
            }
        }
    }

    internal suspend fun checkDestination(previous: Book, candidate: Book) {
        val dao = AppDbProviders.get().bookDao
        val target = dao.getBook(candidate.bookUrl)
        check(target == null || target.bookUrl == previous.bookUrl || target.isNotShelf) {
            "目标书籍已在书架"
        }
        checkShelfName(previous.bookUrl, candidate)
    }

    /** 调用方在写事务内核对，避免 REPLACE 级联删除同名正式书的目录。 */
    suspend fun checkShelfName(previousUrl: String, candidate: Book) {
        val duplicate = AppDbProviders.get().bookDao.getBook(candidate.name, candidate.author)
        check(duplicate == null || duplicate.bookUrl == previousUrl || duplicate.isNotShelf) {
            "存在相同书名作者书籍"
        }
    }

    /** 用事务内的行作底，只合入本次装载负责的列。请求期间的编辑和进度优先。 */
    private fun mergeCatalog(latest: Book, old: Book, incoming: Book, info: Boolean, change: Change): Book {
        val result = latest.sessionCopy()
        result.bookUrl = incoming.bookUrl
        result.origin = incoming.origin
        result.tocUrl = incoming.tocUrl
        result.lastCheckTime = incoming.lastCheckTime
        result.latestChapterTitle = incoming.latestChapterTitle
        result.latestChapterTime = incoming.latestChapterTime
        if (incoming.totalChapterNum > latest.totalChapterNum && !incoming.isLocal) {
            result.lastCheckCount = incoming.totalChapterNum - latest.totalChapterNum
        }
        if (!incoming.isUpError) result.removeType(BookType.updateError)
        if (change == Change.Rule) result.config.splitLongChapter = incoming.config.splitLongChapter
        if (latest.variable == old.variable) result.variable = incoming.variable
        if (incoming.wordCount != old.wordCount) result.wordCount = incoming.wordCount
        if (latest.durChapterTitle == null && latest.durChapterIndex == incoming.durChapterIndex) {
            result.durChapterTitle = incoming.durChapterTitle
        }
        if (latest.charset == old.charset && (info || incoming.isLocal)) result.charset = incoming.charset
        if (info) {
            if (latest.name == old.name) result.name = incoming.name
            if (latest.author == old.author) result.author = incoming.author
            result.kind = incoming.kind
            result.coverUrl = incoming.coverUrl
            result.intro = incoming.intro
            result.originName = incoming.originName
        }
        result.infoHtml = incoming.infoHtml
        result.tocHtml = incoming.tocHtml
        result.downloadUrls = incoming.downloadUrls?.toList()
        return result
    }
}
