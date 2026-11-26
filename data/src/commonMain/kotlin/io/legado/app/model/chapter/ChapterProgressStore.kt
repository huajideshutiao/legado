package io.legado.app.model.chapter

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
import io.legado.app.utils.postEvent
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.atomic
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
 * @param stillCurrent 可选写库前校验: 在实际事务内确认当前内容未被目录删除等置为失效
 * @param writeTicket 普通保存的 owner 门禁票据; 交接快照使用 bypassSelection 票据
 */
data class ChapterProgressSnapshot(
    val book: Book,
    val durChapterIndex: Int,
    val durChapterPos: Int,
    val chapter: BookChapter?,
    val chapterUrl: String,
    val stillCurrent: (() -> Boolean)? = null,
    val writeTicket: ChapterProgressSnapshotTicket,
)

/**
 * 单个活动内容所有者的进度写入门禁。
 *
 * 选择/内容状态变更、普通快照采样与真实 writer 事务共用同一把窄互斥，按 owner 独立。
 * 状态变更在 gate 内完成；普通票据只绑定 gate 内采样的 stateToken，保存持 gate 到事务结束。
 * 不跨书/跨模式共用，不做目录、播放或 UI 动作。
 */
class ChapterProgressWriteGate {
    private val mutex = Mutex()
    private val stateToken = atomic(0L)

    /** 在 gate 内完成一次真实选择/内容状态变更。 */
    suspend fun <T> withState(block: suspend () -> T): T =
        mutex.withLock {
            stateToken.incrementAndGet()
            block()
        }

    fun <T> withStateBlocking(block: () -> T): T =
        lockBlocking {
            stateToken.incrementAndGet()
            block()
        }

    /** 目录事务等需要在 gate 内读取/发布状态时不自动换代。 */
    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }

    fun <T> withLockBlocking(block: () -> T): T = lockBlocking(block)

    /** 已持 gate 的目录事务在提交后使旧普通票据失效。 */
    fun markStateChangedLocked() {
        stateToken.incrementAndGet()
    }

    /** 在 gate 内读取普通状态并生成同一时刻的票据; 交接票据 bypass selection。 */
    fun <T> snapshotBlocking(
        bypassSelection: Boolean = false,
        block: (ChapterProgressSnapshotTicket) -> T,
    ): T = lockBlocking {
        block(ChapterProgressSnapshotTicket(this, stateToken.value, bypassSelection))
    }

    /** 普通写入持 gate 跨越事务; 票据版本不再是当前 stateToken 时拒绝。 */
    suspend fun <T> withWrite(
        ticket: ChapterProgressSnapshotTicket,
        block: suspend () -> T,
    ): Boolean = mutex.withLock {
        if (!ticket.bypassSelection && stateToken.value != ticket.version) {
            false
        } else {
            block()
            true
        }
    }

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

/** 快照绑定的窄门禁票据。 */
data class ChapterProgressSnapshotTicket(
    val gate: ChapterProgressWriteGate,
    val version: Long,
    val bypassSelection: Boolean,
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
            snapshot.durChapterPos,
            snapshot.chapterUrl,
            snapshot.stillCurrent,
            snapshot.writeTicket,
        )

    /**
     * owner 外入口 (RSS 等) 的进度写; 四模式普通保存必须走 [save] 的票据。
     *
     * @param durChapterPos 章内位置; 末页/末图停留时由调用方取负编码
     * @param chapter 当前章对象 (只用于取其 URL 定位; 章名/索引以 DB 当前行为准)
     */
    suspend fun saveWithoutOwnerGate(
        book: Book,
        durChapterPos: Int,
        chapter: BookChapter?,
    ) {
        val chapterUrl = chapter?.url?.takeIf { it.isNotEmpty() } ?: return
        saveProgress(book, durChapterPos, chapterUrl)
    }

    private suspend fun saveProgress(
        book: Book,
        durChapterPos: Int,
        chapterUrl: String,
        stillCurrent: (() -> Boolean)? = null,
        writeTicket: ChapterProgressSnapshotTicket? = null,
    ) {
        if (chapterUrl.isEmpty()) return
        val appDb = AppDbProviders.get()
        var committedIndex: Int? = null
        var committedTitle: String? = null
        var committedTime: Long? = null
        var committedPos: Int? = null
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
                        }
                    }
                },
                block = block@{
                    if (stillCurrent?.invoke() == false) {
                        return@block
                    }
                    // 条件写与有效索引读取同处一个 writer 事务: 读到当前 URL 行后才允许更新,
                    // 避免 UPDATE 成功、取不到行号时仍把旧快照回写到内存。
                    val currentChapter = appDb.bookChapterDao.getChapterByUrl(book.bookUrl, chapterUrl)
                        ?: return@block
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
        if (writeTicket != null) {
            writeTicket.gate.withWrite(writeTicket) { write() }
        } else {
            write()
        }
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
                bookDao.upSyncTime(fresh.bookUrl, fresh.syncTime)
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
