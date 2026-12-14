package io.legado.app.model.chapter

import io.legado.app.data.entities.Book
import io.legado.app.utils.systemCurrentTimeMillis

/** 同书追更共用准入判据。在途登记与其他会改目录的任务统一由 BookSession 管理。 */
internal class ChapterTocUpdater {
    private var lastCheck = 0L

    /** force 只跳过更新开关、剩余章节数和检查间隔，不改变只接纳增长目录的规则。 */
    fun begin(book: Book, size: Int, index: Int, force: Boolean): Boolean {
        val now = systemCurrentTimeMillis()
        if (!force && (!book.canUpdate || size - index - 1 >= 3 ||
                now - maxOf(lastCheck, book.lastCheckTime) < 600_000L)) return false
        lastCheck = now
        return true
    }
}
