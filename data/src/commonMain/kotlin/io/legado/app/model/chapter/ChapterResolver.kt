package io.legado.app.model.chapter

import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.isNotShelf
import io.legado.app.model.session.BookSessionStore
import io.legado.app.ui.root.BookContentKey

/**
 * 章节序号 → [BookChapter] 的统一解析: 已接纳内存目录快照优先, 仅正式书允许同源在架库兜底。
 *
 * - [chapters] 非 null 即调用方已接纳的完整目录快照，直接按序号取值，越界即无章、不回库。
 * - [chapters] 为 null 时：正式书只查同 `(bookUrl, origin)` 的在架章节；临时试读书只取同
 *   [BookContentKey] 的 [BookSessionStore.find] 目录，不查正式表。
 * - 负数返回 null；数据库读取错误与取消按调用方错误通道传播。
 *
 * @param chapters 已接纳的完整目录快照；null = 调用方未提供快照，走兜底解析
 */
suspend fun resolveChapter(
    book: Book,
    index: Int,
    chapters: List<BookChapter>?,
): BookChapter? {
    if (index < 0) return null
    if (chapters != null) return chapters.getOrNull(index)
    if (book.isNotShelf) {
        val session = BookSessionStore.find(BookContentKey(book.bookUrl, book.origin)) ?: return null
        return session.state.value.chapters.getOrNull(index)
    }
    return AppDbProviders.get().bookChapterDao
        .getShelfChapters(book.bookUrl, book.origin, index, index)
        .firstOrNull()
}

/**
 * 资源直链回写 (音视频): 内容变化时写内存 [BookChapter.resourceUrl], 在架书同步 PATCH 落库。
 *
 * 收敛音频 `AudioPlayManager.loadPlayUrl`、视频 `VideoPlayViewModelShared.loadChapter`、
 * `ResourceUrlPreloader.preload` 三处同体逻辑。
 *
 * 只 PATCH resourceUrl 列而非整行 update: 整行会冲掉并发写入的其他章节字段。
 *
 * @param inBookshelf 在架书才落库 (非在架书目录不落库, 写库无处可留)
 * @return true = 本次发生了变化
 */
suspend fun BookChapter.updateResourceUrl(content: String, book: Book, inBookshelf: Boolean): Boolean {
    if (resourceUrl == content) return false
    if (inBookshelf) {
        AppDbProviders.get().bookChapterDao.upResourceUrl(bookUrl, url, content, book.origin)
    }
    resourceUrl = content
    return true
}
