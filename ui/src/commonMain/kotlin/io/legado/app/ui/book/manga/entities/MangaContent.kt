package io.legado.app.ui.book.manga.entities

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource

data class MangaContent(
    /** 批次归属书籍, 来自产出 [items] 的章节快照 (非发布时另读); 空串 = 无章节的空批次 */
    val bookUrl: String,
    /** 发布时的装载代际, 与 [bookUrl] 同一快照; 定位请求只消费不早于自身代际的批次 */
    val generation: Int,
    val pos: Int,
    val items: List<Any>,
    val curFinish: Boolean,
    val nextFinish: Boolean,
    /** 与 [bookUrl] 同一快照的取图书籍 (产出 [items] 的章节快照); 空批为 null */
    val book: Book? = null,
    /** 与 [book] 同批固定的书源; 空批为 null */
    val source: BookSource? = null,
)
