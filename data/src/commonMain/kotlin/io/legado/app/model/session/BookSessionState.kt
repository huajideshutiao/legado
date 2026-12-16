package io.legado.app.model.session

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookLoadResult
import io.legado.app.help.book.isNotShelf
import io.legado.app.ui.root.BookContentKey

/** 实体的类体字段不参加 data class.copy，解析和编辑又会改写嵌套的阅读配置。 */
fun Book.sessionCopy(): Book = copy(readConfig = readConfig?.copy()).keepSessionFields(this)

internal fun Book.keepSessionFields(from: Book): Book = apply {
    infoHtml = from.infoHtml
    tocHtml = from.tocHtml
    downloadUrls = from.downloadUrls?.toList()
}

internal fun BookLoadResult.sessionState() = BookSessionState(
    book.sessionCopy(), source?.copy(), chapterList, ready = true,
)

internal val Book.sessionKey: BookContentKey get() = BookContentKey(bookUrl, origin)

/**
 * 一次接纳的书、来源及完整目录。发布后只读。需要向 JS 或引擎交付可写实体时用 [workingCopy]。
 * 刷新期间保留上一次有效目录；错误只描述当前操作，不使已接纳的数据失效。
 */
@ConsistentCopyVisibility
data class BookSessionState internal constructor(
    val book: Book,
    val source: BookSource? = null,
    val chapters: List<BookChapter> = emptyList(),
    val loading: Boolean = false,
    val error: Throwable? = null,
    val ready: Boolean = false,
) {
    val key: BookContentKey = book.sessionKey
    val inBookshelf: Boolean get() = !book.isNotShelf

    /** 引擎只同步书籍字段，实时位置和章名由该引擎维护。 */
    fun mergeInto(current: Book): Book = book.sessionCopy().also {
        it.durChapterIndex = current.durChapterIndex
        it.durChapterPos = current.durChapterPos
        it.durChapterTitle = current.durChapterTitle
        it.durChapterTime = current.durChapterTime
    }

    fun workingCopy() = BookLoadResult(
        book.sessionCopy(), source?.copy(), chapters.map { it.copy() },
    )
}
