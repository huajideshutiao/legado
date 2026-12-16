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
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.model.session.BookSession
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.root.BookContentKey
import io.legado.app.utils.postEvent
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 交接时固定的进度快照 (调用方拍下当时生效的书/章/位置, 后续保存/上传只操作快照)。
 *
 * @param book 交接发生时的书籍实体引用
 * @param chapterUrl 已接纳当前章地址; 保存按该地址定位, 不得回退到数字序号
 * @param durChapterPos 章内位置, 末页/末图停留时由调用方取负编码 (同 [ChapterProgressStore.save])
 * @param stillCurrent 可选写库前校验: 在实际事务内确认当前内容未被目录删除等置为失效。
 *   普通保存的该闭包同时负责"这仍是当前章"的判定, 不再另用版本号
 * @param resolveCurrentChapter 无章节行时按 [chapterUrl] 解析当前目录里的真实章 (返回 null =
 *   该章已不在当前目录, 本次不写内存进度); 必填。序号与章名都取自这个对象, 不受目录重排影响
 * @param gate 该模式进度写入门禁; 非空时落库在同一门禁内执行, 与目录事务/选择提交串行。
 *   owner 外入口 (RSS) 为 null
 */
data class ChapterProgressSnapshot(
    val book: Book,
    val durChapterIndex: Int,
    val durChapterPos: Int,
    val chapter: BookChapter?,
    val chapterUrl: String,
    val stillCurrent: (() -> Boolean)? = null,
    val resolveCurrentChapter: () -> BookChapter?,
    val gate: ChapterProgressWriteGate? = null,
)

/**
 * 单个活动内容所有者的进度写入门禁。
 *
 * 选择/内容状态变更、快照采样与保存事务共用同一把窄互斥，按 owner 独立。
 * 正确性靠顺序: 采样与落库都在本门禁内, 或落库时按真实状态复核快照仍是当前章,
 * 不用版本号/票据去反查"快照是否过期"。
 * 不跨书/跨模式共用，不做目录、播放或 UI 动作。
 */
class ChapterProgressWriteGate {
    private val mutex = Mutex()

    /** 取门禁执行一段与保存/提交串行的工作 (目录事务、选择提交等)。 */
    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }

    fun <T> withLockBlocking(block: () -> T): T = lockBlocking(block)

    /** 同 [withLock], 用于本段会改写 owner 选择/内容状态的入口 (语义别名)。 */
    suspend fun <T> withState(block: suspend () -> T): T = withLock(block)

    fun <T> withStateBlocking(block: () -> T): T = withLockBlocking(block)

    /** 在 gate 内读取状态并固定快照 (之后的落库仍持 [withLock])。 */
    fun <T> snapshotBlocking(block: () -> T): T = lockBlocking(block)

    private fun <T> lockBlocking(block: () -> T): T {
        if (mutex.tryLock()) {
            return try {
                block()
            } finally {
                mutex.unlock()
            }
        }
        return runBlocking {
            mutex.withLock { block() }
        }
    }
}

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

    /** 快照版 [save]: 交接时固定旧书/章/位置, 不读任何"当前书"状态。 */
    suspend fun save(snapshot: ChapterProgressSnapshot) =
        saveProgress(
            snapshot.book,
            snapshot.resolveCurrentChapter,
            snapshot.durChapterPos,
            snapshot.chapterUrl,
            snapshot.stillCurrent,
            snapshot.gate,
        )

    /** 选章写入由调用方持有引擎门禁。在架按当前章址和来源事务内定位，临时书只更新会话。 */
    suspend fun writeSelection(book: Book, chapterUrl: String, pos: Int) {
        require(chapterUrl.isNotEmpty()) { "章节地址为空" }
        if (book.isNotShelf) {
            BookSessionStore.publishProgress(book, chapterUrl, pos)
            return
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
    ): AcceptedProgress? = BookSessionStore.withBookUrlLock(key.bookUrl) {
        val appDb = AppDbProviders.get()
        var trial = false
        var outcome: AcceptedProgress? = null
        suspend fun commit() = appDb.runInTransactionSuspending(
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
                outcome?.takeIf { it.fresh }?.let {
                    ReadBookStateProviders.getOrNull()?.setWebBookProgress(it.book, it.progress)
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
        // 与原生选章串行，门禁覆盖事务和提交后的待收进度发布。
        val session = BookSessionStore.find(key)
        if (session == null) commit() else session.withReader { commit() }
        outcome
    }

    /**
     * @param resolveCurrentChapter 当前章解析 (无章节行时在写门禁内求值, 与目录重排提交同一把锁;
     *   null = 该章已不在目录, 不写内存进度)
     */
    private suspend fun saveProgress(
        book: Book,
        resolveCurrentChapter: () -> BookChapter?,
        durChapterPos: Int,
        chapterUrl: String,
        stillCurrent: (() -> Boolean)? = null,
        gate: ChapterProgressWriteGate? = null,
    ) {
        if (chapterUrl.isEmpty()) return
        val appDb = AppDbProviders.get()
        var committedIndex: Int? = null
        var committedTitle: String? = null
        var committedTime: Long? = null
        var committedPos: Int? = null
        var publishUnshelved = false
        suspend fun write() {
            appDb.runInTransactionSuspending(
                onCommitted = {
                    // 事务 END 成功后、仍是同一活动所有者才发布这一小组内存进度;
                    // 不把上传/计时等异步工作塞进提交段。
                    if (stillCurrent?.invoke() != false) {
                        committedIndex?.let { index ->
                            book.durChapterIndex = index
                            book.durChapterPos = committedPos ?: durChapterPos
                            book.durChapterTitle = committedTitle ?: book.durChapterTitle
                            committedTime?.let { book.durChapterTime = it }
                            book.lastCheckCount = 0
                            if (publishUnshelved) {
                                BookSessionStore.publishProgress(book, chapterUrl)
                            }
                        }
                    }
                },
                block = block@{
                    if (stillCurrent?.invoke() == false) {
                        return@block
                    }
                    // 未入架书没有可写的正式进度行: 一律不依赖 DB 章节行, 只用内存目录定位,
                    // 免得以同书址/异源的章节行写回正式记录; 提交成功后只发布内存进度。
                    if (book.isNotShelf) {
                        // 序号与章名取自同一份目录快照, 不再混用快照里的旧章序与旧章名
                        val resolved = resolveCurrentChapter() ?: return@block
                        committedIndex = resolved.index
                        committedPos = durChapterPos
                        committedTime = systemCurrentTimeMillis()
                        // 目录页/详情页按书实体显示"上次读到", 章名也要跟着当前章走
                        committedTitle = resolved.getDisplayTitle(
                            ContentProcessorProviders.get().getTitleReplaceRules(book),
                            book.getUseReplaceRule(),
                        )
                        publishUnshelved = true
                        return@block
                    }
                    // 条件写与有效索引读取同处一个 writer 事务: 读到当前 URL 行后才允许更新,
                    // 避免 UPDATE 成功、取不到行号时仍把旧快照回写到内存。
                    val row = appDb.bookDao.getBook(book.bookUrl) ?: return@block
                    if (row.isNotShelf || row.origin != book.origin) return@block
                    val currentChapter = appDb.bookChapterDao.getChapterByUrl(book.bookUrl, chapterUrl)
                    if (currentChapter == null) {
                        // 已入架书缺行是目录刷新删了该章, 保持原有零写, 重定位交给目录发布链
                        return@block
                    }
                    // 按这一条 URL 的当前章节行取名/序号: 不用快照里可能过期的展示字段
                    val durChapterTitle = currentChapter.getDisplayTitle(
                        ContentProcessorProviders.get().getTitleReplaceRules(book),
                        book.getUseReplaceRule(),
                    )
                    val durChapterTime = systemCurrentTimeMillis()
                    val updated = appDb.bookDao.updateProgressByChapterUrl(
                        bookUrl = book.bookUrl,
                        chapterUrl = chapterUrl,
                        durChapterPos = durChapterPos,
                        durChapterTime = durChapterTime,
                        durChapterTitle = durChapterTitle,
                    )
                    if (updated == 0) return@block
                    committedIndex = currentChapter.index
                    committedPos = durChapterPos
                    committedTitle = durChapterTitle
                    committedTime = durChapterTime
                }
            )
        }
        // 落库与状态变更共用门禁: 快照携带门禁时在同一临界区内写, 顺序即正确性
        if (gate != null) gate.withLock { write() } else write()
        if (committedIndex != null) ReadTimeRecorder.flushAll()
    }

    /**
     * 上传已落库的进度行: 通知书架重查后读 DB 最新行上传, 不再重写进度列。
     * 供交接保存完成后的云端收尾使用 (失败只记日志)。
     */
    suspend fun uploadSaved(bookUrl: String) {
        postEvent(EventBus.UP_BOOKSHELF, bookUrl)
        uploadAwait(bookUrl)
    }

    /**
     * 上传进度: 读 DB 最新行上传, 成功后只落同步时间。
     *
     * 跨网络期间新进度/目录可能已写库, 回写只 PATCH syncTime 单列, 不用上传前读到的
     * 整行覆盖。失败只记日志: 上传是尽力而为, 不该把宿主协程 (音频侧 = Service 生命周期) 拖死。
     */
    suspend fun uploadAwait(bookUrl: String) {
        runCatching {
            val bookDao = AppDbProviders.get().bookDao
            val fresh = bookDao.getBook(bookUrl) ?: return
            val syncTimeBefore = fresh.syncTime
            // 内部已守卫 syncBookProgress / authorization, 成功时写 fresh.syncTime
            AppWebDavShared.uploadBookProgress(fresh)
            currentCoroutineContext().ensureActive()
            if (fresh.syncTime != syncTimeBefore) {
                bookDao.upSyncTime(fresh.bookUrl, fresh.origin, fresh.name, fresh.author, fresh.syncTime)
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("上传阅读进度失败\n${it.message}", it)
        }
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
        scope.launch {
            AppWebDavShared.syncProgress(
                book = book,
                manual = false,
                onNewProgress = onNewProgress,
            )
        }
    }
}
