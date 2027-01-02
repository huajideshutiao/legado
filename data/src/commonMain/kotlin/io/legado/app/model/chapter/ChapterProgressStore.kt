package io.legado.app.model.chapter

import io.legado.app.api.controller.ReadBookStateProviders
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.root.BookContentKey
import io.legado.app.utils.postEvent
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 交接时固定的进度快照 (调用方拍下当时生效的书/章/位置, 后续保存/上传只操作快照)。
 *
 * @param book 交接发生时的书籍实体引用
 * @param chapterUrl 已接纳当前章地址; 保存按该地址定位, 不得回退到数字序号
 * @param durChapterPos 章内位置, 末页/末图停留时由调用方取负编码 (同 [ChapterProgressStore.enqueueSave])
 * @param stillCurrent 普通保存的写库/回写前校验: 返回 false 本次不写库/不回写内存
 * @param resolveCurrentChapter 无章节行时按 [chapterUrl] 解析当前目录里的真实章 (返回 null =
 *   该章已不在当前目录, 本次不写内存进度); 必填。序号与章名都取自这个对象, 不受目录重排影响
 * @param forHandoff 交接/退出等待的固定快照: true 时跳过活动状态复核
 */
data class ChapterProgressSnapshot(
    val book: Book,
    val durChapterPos: Int,
    val chapter: BookChapter?,
    val chapterUrl: String,
    val stillCurrent: (() -> Boolean)? = null,
    val resolveCurrentChapter: () -> BookChapter?,
    val forHandoff: Boolean = false,
)

/** Web 端一次进度提交实际接纳的结果，响应与后续上传都以此为准。 */
data class AcceptedProgress(
    val book: Book,
    val progress: BookProgress,
    val chapterUrl: String,
    val fresh: Boolean,
)

/**
 * 阅读进度落库与云端同步 (四模式共用): 快照保存、PATCH 进度并回写固定 book、
 * 章名过标题替换规则、已落库进度的上传与云端三路比对。
 */
object ChapterProgressStore {

    private sealed class PersistEntry {
        class Save(
            var snapshot: ChapterProgressSnapshot,
            val callbacks: MutableList<() -> Unit>,
            val waiters: MutableList<CompletableDeferred<Unit>>,
        ) : PersistEntry()

        class Barrier(
            val action: suspend () -> Unit,
            val done: CompletableDeferred<Unit>,
        ) : PersistEntry()

        class Flush(val done: CompletableDeferred<Unit>) : PersistEntry()
    }

    private class BookPersistQueue {
        val entries = ArrayDeque<PersistEntry>()
        var running = false
    }

    private data class SavedProgress(
        val index: Int,
        val pos: Int,
        val title: String,
        val time: Long,
    )

    private val queueLock = SynchronizedObject()
    private val queues = HashMap<String, BookPersistQueue>()
    private val persistScope = CoroutineScope(SupervisorJob() + IoDispatcher)

    fun enqueueSave(snapshot: ChapterProgressSnapshot, onCommitted: (() -> Unit)? = null) {
        val callbacks: MutableList<() -> Unit> =
            if (onCommitted == null) mutableListOf() else mutableListOf(onCommitted)
        enqueue(snapshot.book.bookUrl, PersistEntry.Save(snapshot, callbacks, mutableListOf()))
    }

    suspend fun saveAwait(snapshot: ChapterProgressSnapshot) {
        val done = CompletableDeferred<Unit>()
        enqueue(
            snapshot.book.bookUrl,
            PersistEntry.Save(snapshot, mutableListOf(), mutableListOf(done)),
        )
        done.await()
    }

    suspend fun flush(bookUrl: String) {
        val done = CompletableDeferred<Unit>()
        enqueue(bookUrl, PersistEntry.Flush(done))
        done.await()
    }

    suspend fun <T> runSerialized(bookUrl: String, block: suspend () -> T): T {
        var result: Result<T>? = null
        val done = CompletableDeferred<Unit>()
        enqueue(
            bookUrl,
            PersistEntry.Barrier(
                action = {
                    try {
                        result = Result.success(block())
                    } catch (e: Throwable) {
                        result = Result.failure<T>(e)
                        throw e
                    }
                },
                done = done,
            ),
        )
        done.await()
        return checkNotNull(result).getOrThrow()
    }

    suspend fun writeSelection(book: Book, chapterUrl: String, pos: Int) {
        require(chapterUrl.isNotEmpty()) { "章节地址为空" }
        runSerialized(book.bookUrl) {
            BookSessionStore.withCatalogWrite(book.bookUrl) {
                if (book.isNotShelf) {
                    BookSessionStore.publishProgress(book, chapterUrl, pos)
                    return@withCatalogWrite
                }
                val appDb = AppDbProviders.get()
                appDb.runInTransactionSuspending {
                    val latest = checkNotNull(appDb.bookDao.getBook(book.bookUrl)) {
                        "书籍记录不存在"
                    }
                    check(latest.origin == book.origin) { "书籍来源已变化" }
                    check(!latest.isNotShelf) { "书籍已不在书架" }
                    val chapter = checkNotNull(
                        appDb.bookChapterDao.getChapterByUrl(book.bookUrl, chapterUrl)
                    ) { "章节不在当前目录" }
                    appDb.bookDao.upDurChapter(book.bookUrl, chapter.index, pos)
                }
            }
        }
    }

    suspend fun persistResourceUrl(
        book: Book,
        chapter: BookChapter,
        content: String,
        inBookshelf: Boolean = !book.isNotShelf,
        stillCurrent: (() -> Boolean)? = null,
    ) {
        runSerialized(book.bookUrl) {
            BookSessionStore.withCatalogWrite(book.bookUrl) {
                if (stillCurrent == null || withContext(mainDispatcher) { stillCurrent() }) {
                    chapter.updateResourceUrl(content, book, inBookshelf)
                }
            }
        }
    }

    /**
     * Web 端进度提交与同书址目录写共用互斥：事务内完成正式书读取/比较/PATCH，或无正式行时
     * 在提交后对试读会话做一次原子进度接纳；校验、按章址定位和时间比较均在原子变更内完成。
     * 仅新接纳结果在释放锁前写给活动阅读状态，正式书上传由调用方在锁外处理。
     */
    suspend fun saveWebProgress(
        key: BookContentKey,
        chapterUrl: String,
        progress: BookProgress,
        preview: BookSession?,
    ): AcceptedProgress? = runSerialized(key.bookUrl) { BookSessionStore.withCatalogWrite(key.bookUrl) {
        val appDb = AppDbProviders.get()
        var trial = false
        var outcome: AcceptedProgress? = null
        appDb.runInTransactionSuspending(
            onCommitted = {
                if (trial) {
                    outcome = null
                    preview?.target?.update { current ->
                        outcome = null
                        if (current.key != key || !current.ready || current.inBookshelf) {
                            return@update current
                        }
                        val chapter = current.chapters.firstOrNull { it.url == chapterUrl }
                            ?: return@update current
                        val stale = progress.durChapterTime < current.book.durChapterTime
                        val book = if (stale) current.book else current.book.sessionCopy().apply {
                            durChapterIndex = chapter.index
                            durChapterTitle = chapter.title
                            durChapterPos = progress.durChapterPos
                            durChapterTime = progress.durChapterTime
                        }
                        val actualChapter = current.chapters.getOrNull(book.durChapterIndex)
                            ?: return@update current
                        outcome = AcceptedProgress(
                            book,
                            BookProgress(book),
                            actualChapter.url,
                            !stale,
                        )
                        if (stale) current else current.copy(book = book)
                    }
                }
            },
            block = block@{
                val book = appDb.bookDao.getBook(key.bookUrl)
                if (book == null || book.isNotShelf) {
                    trial = true
                    return@block
                }
                if (book.origin != key.origin) return@block
                val chapter = appDb.bookChapterDao.getChapterByUrl(key.bookUrl, chapterUrl)
                    ?: return@block
                if (progress.durChapterTime < book.durChapterTime) {
                    val currentChapter = appDb.bookChapterDao.getChapter(
                        key.bookUrl,
                        book.durChapterIndex,
                    ) ?: return@block
                    outcome = AcceptedProgress(book, BookProgress(book), currentChapter.url, false)
                    return@block
                }
                appDb.bookDao.patchSyncedProgress(
                    bookUrl = key.bookUrl,
                    origin = key.origin,
                    index = chapter.index,
                    pos = progress.durChapterPos,
                    title = chapter.title,
                    time = progress.durChapterTime,
                    syncTime = book.syncTime,
                )
                outcome = AcceptedProgress(
                    book,
                    progress.copy(
                        name = book.name,
                        author = book.author,
                        durChapterIndex = chapter.index,
                        durChapterTitle = chapter.title,
                    ),
                    chapter.url,
                    true,
                )
            },
        )
        withContext(mainDispatcher) {
            outcome?.takeIf { it.fresh }?.let {
                ReadBookStateProviders.getOrNull()?.setWebBookProgress(it.book, it.progress)
            }
        }
        outcome
    } }

    private fun enqueue(bookUrl: String, entry: PersistEntry) {
        var start = false
        synchronized(queueLock) {
            val queue = queues.getOrPut(bookUrl) { BookPersistQueue() }
            val tail = queue.entries.lastOrNull()
            if (entry is PersistEntry.Save && !entry.snapshot.forHandoff &&
                tail is PersistEntry.Save && !tail.snapshot.forHandoff
            ) {
                tail.snapshot = entry.snapshot
                if (entry.callbacks.isNotEmpty()) tail.callbacks.addAll(entry.callbacks)
                if (entry.waiters.isNotEmpty()) tail.waiters.addAll(entry.waiters)
            } else {
                queue.entries.addLast(entry)
            }
            if (!queue.running) {
                queue.running = true
                start = true
            }
        }
        if (start) launchQueue(bookUrl)
    }

    private fun launchQueue(bookUrl: String) {
        persistScope.launch {
            while (true) {
                val entry = synchronized(queueLock) {
                    val queue = queues[bookUrl]
                    if (queue == null || queue.entries.isEmpty()) {
                        if (queue != null) {
                            queue.running = false
                            queues.remove(bookUrl)
                        }
                        null
                    } else {
                        queue.entries.removeFirst()
                    }
                } ?: break
                processEntry(entry)
            }
        }
    }

    private suspend fun processEntry(entry: PersistEntry) {
        when (entry) {
            is PersistEntry.Save -> processSave(entry)
            is PersistEntry.Barrier -> {
                try {
                    entry.action()
                    entry.done.complete(Unit)
                } catch (e: Throwable) {
                    entry.done.completeExceptionally(e)
                }
            }

            is PersistEntry.Flush -> entry.done.complete(Unit)
        }
    }

    private suspend fun processSave(entry: PersistEntry.Save) {
        var error: Throwable? = null
        val committed = try {
            executeSave(entry.snapshot)
        } catch (e: Throwable) {
            error = e
            false
        }
        val failure = error
        if (failure != null) {
            if (entry.waiters.isNotEmpty()) {
                entry.waiters.forEach { it.completeExceptionally(failure) }
            }
            if ((entry.waiters.isEmpty() || entry.callbacks.isNotEmpty()) &&
                failure !is CancellationException
            ) {
                AppLog.put("保存阅读进度失败\n${failure.message}", failure)
            }
            return
        }
        if (committed && entry.callbacks.isNotEmpty()) {
            try {
                withContext(mainDispatcher) {
                    entry.callbacks.forEach { callback ->
                        try {
                            callback()
                        } catch (e: Throwable) {
                            if (e !is CancellationException) {
                                AppLog.put("保存阅读进度回调失败\n${e.message}", e)
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                if (e !is CancellationException) {
                    AppLog.put("保存阅读进度回调失败\n${e.message}", e)
                }
            }
        }
        entry.waiters.forEach { it.complete(Unit) }
    }

    private suspend fun executeSave(snapshot: ChapterProgressSnapshot): Boolean {
        if (snapshot.chapterUrl.isEmpty()) return false
        val book = snapshot.book
        val chapterUrl = snapshot.chapterUrl
        val committed = BookSessionStore.withCatalogWrite(book.bookUrl) {
            if (!snapshot.forHandoff) {
                val check = snapshot.stillCurrent
                if (check != null && !withContext(mainDispatcher) { check() }) {
                    return@withCatalogWrite false
                }
            }
            if (book.isNotShelf) {
                val handoffChapter = snapshot.chapter
                val resolved = if (snapshot.forHandoff && handoffChapter != null) {
                    handoffChapter
                } else {
                    val loaded = withContext(mainDispatcher) {
                        if (!snapshot.forHandoff) {
                            val check = snapshot.stillCurrent
                            if (check != null && !check()) return@withContext null
                        }
                        snapshot.resolveCurrentChapter()
                    }
                    loaded ?: return@withCatalogWrite false
                }
                val progress = SavedProgress(
                    index = resolved.index,
                    pos = snapshot.durChapterPos,
                    title = resolved.getDisplayTitle(
                        ContentProcessorProviders.get().getTitleReplaceRules(book),
                        book.getUseReplaceRule(),
                    ),
                    time = systemCurrentTimeMillis(),
                )
                applyCommitted(snapshot, progress, publishProgress = true)
                true
            } else {
                val appDb = AppDbProviders.get()
                var saved: SavedProgress? = null
                appDb.runInTransactionSuspending {
                    val row = appDb.bookDao.getBook(book.bookUrl) ?: return@runInTransactionSuspending
                    if (row.isNotShelf || row.origin != book.origin) return@runInTransactionSuspending
                    val currentChapter = appDb.bookChapterDao.getChapterByUrl(book.bookUrl, chapterUrl)
                        ?: return@runInTransactionSuspending
                    val title = currentChapter.getDisplayTitle(
                        ContentProcessorProviders.get().getTitleReplaceRules(book),
                        book.getUseReplaceRule(),
                    )
                    val time = systemCurrentTimeMillis()
                    val updated = appDb.bookDao.updateProgressByChapterUrl(
                        bookUrl = book.bookUrl,
                        chapterUrl = chapterUrl,
                        durChapterPos = snapshot.durChapterPos,
                        durChapterTime = time,
                        durChapterTitle = title,
                    )
                    if (updated == 0) return@runInTransactionSuspending
                    saved = SavedProgress(currentChapter.index, snapshot.durChapterPos, title, time)
                }
                val progress = saved ?: return@withCatalogWrite false
                applyCommitted(snapshot, progress, publishProgress = false)
                true
            }
        }
        if (committed) ReadTimeRecorder.flushAll()
        return committed
    }

    private suspend fun applyCommitted(
        snapshot: ChapterProgressSnapshot,
        progress: SavedProgress,
        publishProgress: Boolean,
    ) {
        val check = snapshot.stillCurrent
        withContext(mainDispatcher) {
            if (snapshot.forHandoff || check == null || check()) {
                val book = snapshot.book
                book.durChapterIndex = progress.index
                book.durChapterPos = progress.pos
                book.durChapterTitle = progress.title
                book.durChapterTime = progress.time
                book.lastCheckCount = 0
                if (publishProgress) {
                    BookSessionStore.publishProgress(book, snapshot.chapterUrl)
                }
            }
        }
    }

    /**
     * 上传已落库的进度行: 通知书架重查后读 DB 最新行上传, 不再重写进度列。
     * 供交接保存完成后的云端收尾使用 (失败只记日志)。
     */
    suspend fun uploadSaved(bookUrl: String) {
        postEvent(EventBus.UP_BOOKSHELF, bookUrl)
        uploadAwait(bookUrl)
    }

    /** 交接落库后在传入的独立 scope 上传在架书进度。 */
    fun uploadSaved(scope: CoroutineScope, book: Book) {
        if (book.isNotShelf) return
        scope.launch { uploadSaved(book.bookUrl) }
    }

    /** 普通路径复用 [uploadSaved] 通知并上传; 增强路径发一次书架事件后三路比对。 */
    suspend fun uploadCloud(book: Book, syncBookProgressPlus: Boolean) {
        if (!syncBookProgressPlus) return uploadSaved(book.bookUrl)
        postEvent(EventBus.UP_BOOKSHELF, book.bookUrl)
        AppWebDavShared.syncProgress(book = book, manual = false)
    }

    /**
     * 上传进度: 读 DB 最新行上传, 成功后只落同步时间。
     *
     * 跨网络期间新进度/目录可能已写库, 回写只 PATCH syncTime 单列, 不用上传前读到的
     * 整行覆盖。失败只记日志: 上传是尽力而为, 不该把宿主协程 (音频侧 = Service 生命周期) 拖死。
     */
    suspend fun uploadAwait(bookUrl: String) {
        runCatching {
            val fresh = AppDbProviders.get().bookDao.getBook(bookUrl) ?: return
            AppWebDavShared.uploadBookProgress(fresh)
            currentCoroutineContext().ensureActive()
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("上传阅读进度失败\n${it.message}", it)
        }
        AppWebDavShared.syncHighFrequencyAuto()
    }

    /**
     * 三路云端进度比对 (原版 `BaseReadViewModel.syncProgress`)。
     *
     * @param onNewProgress 云端较新时回调 (通常弹确认框); 不给则不弹, 仅「本地较新→上传」生效
     */
    fun pullCloud(
        scope: CoroutineScope,
        book: Book,
        enabled: Boolean,
        onNewProgress: ((BookProgress) -> Unit)? = null,
    ) {
        if (!enabled) return
        if (book.isNotShelf) return
        scope.launch(IoDispatcher) {
            AppWebDavShared.syncProgress(
                book = book,
                manual = false,
                onNewProgress = onNewProgress,
            )
        }
    }
}
