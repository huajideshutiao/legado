package io.legado.app.model.audio

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.ui.root.BookContentKey

/**
 * 一次真实起播请求的冻结身份 (媒体 attempt)。
 *
 * 平台 Host 只许用这里的书/源/章/直链/位置构造 AnalyzeUrl 与装源; READY 回传必须据此
 * attemptId 核验, 不能用回调时的全局 [io.legado.app.model.AudioPlayShared] 字段反认领。
 */
data class AudioPlayRequest(
    val id: Long,
    val book: Book?,
    val bookSource: BookSource?,
    val chapter: BookChapter?,
    /** 冻结的书身份; 回调只按它认领, 不从可变 book 反推。 */
    val bookKey: BookContentKey?,
    /** 冻结的章节地址; 目录重排后 READY 仍按 URL 回当前目标定位。 */
    val chapterUrl: String?,
    val url: String,
    val positionMs: Int,
)
