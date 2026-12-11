package io.legado.app.model.chapter

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.ChapterTocSync
import io.legado.app.help.book.TocActiveProgress
import io.legado.app.help.book.copyProgressFrom
import io.legado.app.help.book.copyTocProgressFrom
import io.legado.app.help.book.sameCommitState
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 目录自动检查节流窗口 (原版 `ReadBook.upToc` / `ReadMangaViewModel.upToc` 同值 600000ms)。 */
private const val UP_TOC_THROTTLE_MS = 600_000L

/** 剩余未读章节少于此数才检查目录 (原版 `chapterSize - durChapterIndex - 1 >= 3` 反向守卫)。 */
private const val UP_TOC_REMAIN_THRESHOLD = 3

/**
 * 阅读/播放中的目录自动更新 (原版 `ReadBook.upToc` / `ReadMangaViewModel.upToc`)。
 *
 * 原版两份实现同骨架, KMP 化后成三份 (含 `ReadBookShared` 旧引擎), 且行为分化:
 * 文字版无 force 参数、失败静默 (`runCatching{}.onSuccess{}` 没有 onError 分支);
 * 漫画版有 force、失败发错误事件。此处按「漫画口径 + 失败必须可见」收敛。
 *
 * 音频/视频原先没有目录自动更新 (追更书播到最后一章就停), 接入本类后四模式一致。
 *
 * # 锁纪律
 * 节流的「读-改」与单飞标志的「判定-置位」在锁内 (并发调用只放一个过), 协程在锁外启动 ——
 * 任务内部可能回调宿主的装载逻辑 (同样取宿主的锁), 锁内启动即埋自锁死
 * (atomicfu 的锁在 Native 端不可重入)。原版漫画整段在锁内 launch, 是缺陷, 不复刻。
 *
 * @param scope 拉取任务作用域
 * @param onUpdated 目录增长且落库后回调 (刷新内存目录 / 补载下一章)
 * @param onError 拉取或落库失败回调 (调用方决定 toast / 错误页; 不给则只记日志)
 */
class ChapterTocUpdater(
    private val scope: CoroutineScope,
    private val onUpdated: suspend (book: Book, chapters: List<BookChapter>) -> Unit,
    private val onError: ((Throwable) -> Unit)? = null,
) {
    private val lock = SynchronizedObject()

    /** 目录拉取是否在途: 单飞标志, force 也不会并发发多份请求。 */
    private var inFlight = false

    /**
     * 检查目录是否有新章。
     *
     * @param force 跳过 canUpdate / 剩余章数 / 节流三重守卫 (「目录里查不到这一章」时用)
     * @param activeProgress 目录提交边界读取的活动目标/代次; 不读联网前快照
     * @param requestOwner 本次目录请求所属内容会话的不可变归属; 与活动章归属分开。
     *   false 时不得提交旧书目录, 也不得发布结果。
     */
    fun upToc(
        book: Book,
        bookSource: BookSource?,
        chapterSize: Int,
        durChapterIndex: Int,
        force: Boolean = false,
        activeProgress: (() -> TocActiveProgress?)? = null,
        requestOwner: (() -> Boolean)? = null,
        activeGate: (() -> ChapterProgressWriteGate?)? = null,
    ) {
        bookSource ?: return
        // 单飞标志的「判定-置位」与节流的「读-改」同在一把锁内; 协程在锁外启动。
        // force 只跳过三重守卫, 不跳单飞 —— 一轮预下载里连续缺 N 章会调 N 次
        // upToc(true), 无单飞就并发发 N 份目录请求。
        val oldBook = synchronized(lock) {
            if (inFlight) return
            if (!force) {
                if (!book.canUpdate) return
                if (chapterSize - durChapterIndex - 1 >= UP_TOC_REMAIN_THRESHOLD) return
                if (systemCurrentTimeMillis() - book.lastCheckTime < UP_TOC_THROTTLE_MS) return
            }
            book.lastCheckTime = systemCurrentTimeMillis()
            inFlight = true
            book.copy()
        }
        scope.launch {
            try {
                runCatching {
                    currentCoroutineContext().ensureActive()
                    if (requestOwner?.invoke() == false) return@runCatching
                    val chapters = WebBook.getChapterListAwait(bookSource, book).getOrThrow()
                    currentCoroutineContext().ensureActive()
                    if (chapters.size <= chapterSize) return@runCatching
                    if (requestOwner?.invoke() == false) return@runCatching
                    // 迁移开始前保留取消检查; 一旦进入文件迁移, 迁移+目录/进度提交必须在
                    // 同一不可取消段内完成, 避免 prompt cancellation 把两者拆开。
                    val plan = ChapterTocSync.prepareTocChange(oldBook, chapters)
                    currentCoroutineContext().ensureActive()
                    if (requestOwner?.invoke() == false) return@runCatching
                    if (oldBook.isNotShelf) {
                        withContext(NonCancellable + IoDispatcher) {
                            if (requestOwner?.invoke() == false) {
                                throw CancellationException("toc request owner changed")
                            }
                            if (oldBook.bookUrl != book.bookUrl) {
                                BookStorageProviders.get().updateCacheFolder(oldBook, book)
                            }
                            ChapterTocSync.migrateTocCache(book, oldBook, plan, chapters)
                            val gate = activeGate?.invoke()
                            suspend fun publish() {
                                val candidate = book.copy()
                                val active = activeProgress?.invoke()
                                val currentDbChapter = AppDbProviders.get().bookChapterDao
                                    .getChapter(oldBook.bookUrl, candidate.durChapterIndex)
                                val progressChanged = ChapterTocSync.applyTocProgress(
                                    candidate, plan, chapters, active, currentDbChapter
                                )
                                val activeNow = activeProgress?.invoke()
                                if (requestOwner?.invoke() != false &&
                                    active?.sameCommitState(activeNow) == true &&
                                    (active is TocActiveProgress.Active || progressChanged)
                                ) {
                                    val preservePosition = active is TocActiveProgress.Active &&
                                        activeNow is TocActiveProgress.Active &&
                                        activeNow.chapterPos != active.chapterPos
                                    book.copyTocProgressFrom(candidate, preservePosition)
                                }
                                if (requestOwner?.invoke() == false) return
                                gate?.markStateChangedLocked()
                                onUpdated(book, chapters)
                            }
                            if (gate != null) gate.withLock { publish() } else publish()
                        }
                        return@runCatching
                    }
                    val gate = activeGate?.invoke()
                    val appDb = AppDbProviders.get()
                    // 事务局部 candidate: 失败时共享 book 未提前改进度, 不再有 writer 释放后的回滚。
                    // onCommitted 在 END 成功后、writer 仍占用时只发布这一小组进度字段。
                    var publishProgress: Book? = null
                    var publishActive: TocActiveProgress? = null
                    withContext(NonCancellable + IoDispatcher) {
                        if (requestOwner?.invoke() == false) {
                            throw CancellationException("toc request owner changed")
                        }
                        if (oldBook.bookUrl != book.bookUrl) {
                            BookStorageProviders.get().updateCacheFolder(oldBook, book)
                        }
                        ChapterTocSync.migrateTocCache(book, oldBook, plan, chapters)
                        suspend fun commitAndPublish() {
                        appDb.runInTransactionSuspending(
                            onCommitted = onCommitted@{
                                if (requestOwner?.invoke() == false) return@onCommitted
                                gate?.markStateChangedLocked()
                                val activeNow = activeProgress?.invoke()
                                val committedActive = publishActive
                                val committedBook = publishProgress
                                if (committedActive?.sameCommitState(activeNow) == true) {
                                    val preservePosition =
                                        committedActive is TocActiveProgress.Active &&
                                            activeNow is TocActiveProgress.Active &&
                                            activeNow.chapterPos != committedActive.chapterPos
                                    committedBook?.let {
                                        book.copyTocProgressFrom(it, preservePosition)
                                    }
                                }
                            },
                            block = {
                                val latest = if (oldBook.bookUrl == book.bookUrl) {
                                    appDb.bookDao.getBook(book.bookUrl)
                                } else {
                                    null
                                }
                                val planBook = latest ?: oldBook
                                val candidate = book.copy()
                                // 先读活动 URL/位置, 再在 candidate 上合并 DB 最新进度;
                                // 新章计数以事务内最新目录总数为基准; 未增长时保留数据库计数。
                                val active = activeProgress?.invoke()
                                latest?.let {
                                    candidate.copyProgressFrom(it)
                                    if (!book.isLocal && chapters.size > it.totalChapterNum) {
                                        candidate.lastCheckCount = chapters.size - it.totalChapterNum
                                    }
                                }
                                val currentDbChapter = appDb.bookChapterDao
                                    .getChapter(oldBook.bookUrl, candidate.durChapterIndex)
                                val progressChanged = ChapterTocSync.applyTocProgress(
                                    candidate, plan, chapters, active, currentDbChapter
                                )
                                val indexMoved =
                                    candidate.durChapterIndex != planBook.durChapterIndex
                                val positionMoved =
                                    candidate.durChapterPos != planBook.durChapterPos
                                val bookDao = appDb.bookDao
                                if (oldBook.bookUrl == book.bookUrl) {
                                    // 只 PATCH 目录相关列: 整行 update 会把期间阅读/播放界面
                                    // PATCH 进去的进度字段冲回旧值 (旧 ReadBookShared.upToc 同口径)
                                    bookDao.updateTocInfo(
                                        candidate.bookUrl,
                                        candidate.totalChapterNum,
                                        candidate.lastCheckTime,
                                        candidate.lastCheckCount,
                                        candidate.latestChapterTitle,
                                        candidate.latestChapterTime,
                                        candidate.durChapterTitle,
                                    )
                                    // 重置到第一可播放章, 或映射后序号/章内位置变化: 两者一并 PATCH
                                    if (progressChanged || indexMoved || positionMoved) {
                                        bookDao.upDurChapter(
                                            candidate.bookUrl,
                                            candidate.durChapterIndex,
                                            candidate.durChapterPos,
                                        )
                                    }
                                } else {
                                    bookDao.replace(oldBook, candidate)
                                }
                                // 未入架书目录不落库 (对齐原版漫画; 原版文字无此守卫, 会给未入架书写下孤儿章节行)
                                if (!oldBook.isNotShelf) {
                                    val chapterDao = appDb.bookChapterDao
                                    chapterDao.delByBook(oldBook.bookUrl)
                                    chapterDao.insert(*chapters.toTypedArray())
                                }
                                if (active is TocActiveProgress.Active ||
                                    (active is TocActiveProgress.Reset && progressChanged)
                                ) {
                                    publishProgress = candidate
                                    publishActive = active
                                }
                            },
                        )
                        if (requestOwner?.invoke() != false) onUpdated(book, chapters)
                        }
                        if (gate != null) gate.withLock { commitAndPublish() }
                        else commitAndPublish()
                    }
                    currentCoroutineContext().ensureActive()
                    if (requestOwner?.invoke() == false) return@runCatching
                }.onFailure {
                    if (it is CancellationException) throw it
                    currentCoroutineContext().ensureActive()
                    if (requestOwner?.invoke() == false) return@onFailure
                    AppLog.put("目录更新失败\n${it.message}", it)
                    onError?.invoke(it)
                }
            } finally {
                // 取消路径也要清: 不清则本实例此后永不再拉目录
                synchronized(lock) { inFlight = false }
            }
        }
    }
}
