package io.legado.app.data.entities

import io.legado.app.utils.cnCompare

/**
 * 书架公共排序: 置顶书在前, 两段内部按分组有效排序值排序。
 *
 * 排序值保持历史编号, 已删除的手动排序 3 与默认 0 同义。
 */
fun List<Book>.sortedByBookSort(sort: Int): List<Book> {
    val withinSection = when (sort) {
        1 -> compareByDescending<Book> { it.latestChapterTime }
        2 -> Comparator<Book> { o1, o2 -> o1.name.cnCompare(o2.name) }
        4 -> compareByDescending<Book> { maxOf(it.latestChapterTime, it.durChapterTime) }
        5 -> Comparator<Book> { o1, o2 -> o1.author.cnCompare(o2.author) }
        else -> compareByDescending<Book> { it.durChapterTime }
    }
    return sortedWith { o1, o2 ->
        when {
            o1.pinned != o2.pinned -> if (o1.pinned) -1 else 1
            else -> withinSection.compare(o1, o2)
        }
    }
}
