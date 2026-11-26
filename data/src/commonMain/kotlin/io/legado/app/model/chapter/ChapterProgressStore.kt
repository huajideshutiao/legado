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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * 交接时固定的进度快照 (调用方拍下当时生效的书/章/位置, 后续保存/上传只操作快照)。
 *
 * @param book 交接发生时的书籍实体引用
 * @param durChapterPos 章内位置, 末页/末图停留时由调用方取负编码 (同 [ChapterProgressStore.save])
 */
data class ChapterProgressSnapshot(
    val book: Book,
    val durChapterIndex: Int,
    val durChapterPos: Int,
    val chapter: BookChapter?,
)

/**
 * 阅读进度落库与云端同步 (四模式共用): 快照保存、PATCH 进度并回写固定 book、
 * 章名过标题替换规则、已落库进度的上传与云端三路比对。
 */
object ChapterProgressStore {

    /** 快照版 [save]: 交接时固定旧书/章/位置, 不读任何"当前书"状态。 */
    suspend fun save(snapshot: ChapterProgressSnapshot) =
        save(snapshot.book, snapshot.durChapterIndex, snapshot.durChapterPos, snapshot.chapter)

    /**
     * 落库当前进度并回写内存 [book] 实体。
     *
     * 内存回写是必需的: 详情页/目录页经 IntentData 交接读的是内存实体, 不回写就停在跳转前那一章。
     * 只 PATCH 进度列而非整行 update: 整行会冲掉后台 updateToc/refreshBookInfo 写入的最新元数据。
     *
     * @param durChapterPos 章内位置; 末页/末图停留时由调用方取负编码 (原版 `durChapterPos * -1`)
     * @param chapter 当前章 (取章名; null 时保留 book 原章名)
     */
    suspend fun save(
        book: Book,
        durChapterIndex: Int,
        durChapterPos: Int,
        chapter: BookChapter?,
    ) {
        val durChapterTitle = chapter?.getDisplayTitle(
            ContentProcessorProviders.get().getTitleReplaceRules(book),
            book.getUseReplaceRule(),
        ) ?: book.durChapterTitle
        val durChapterTime = systemCurrentTimeMillis()
        book.durChapterIndex = durChapterIndex
        book.durChapterPos = durChapterPos
        book.durChapterTitle = durChapterTitle
        book.durChapterTime = durChapterTime
        book.lastCheckCount = 0
        AppDbProviders.get().bookDao.updateProgress(
            bookUrl = book.bookUrl,
            durChapterIndex = durChapterIndex,
            durChapterPos = durChapterPos,
            durChapterTime = durChapterTime,
            durChapterTitle = durChapterTitle,
        )
        ReadTimeRecorder.flushAll()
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
