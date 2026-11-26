package io.legado.app.ui.book.manga.entities

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource

data class MangaChapter(
    val chapter: BookChapter,
    val pages: List<BaseMangaPage>,
    val imageCount: Int,
    /**
     * 本批图片的取图所属书籍: 生成时按当时有效代次固定 (与换源/换书写入串行)。
     *
     * 之后取图/写缓存/保存都用它, 不再读当前书籍这类活字段 —— 换源改写的是新 book 对象,
     * 旧批次章节仍属旧书, 晚读活字段会把旧图片交给新书源去取图。
     */
    val book: Book? = null,
    /** 与 [book] 同批固定的书源 (同上; 无书源信息时为 null)。 */
    val source: BookSource? = null,
)
