package io.legado.app.help

import io.legado.app.data.entities.BaseBook
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.ui.root.BookContentKey
import io.legado.app.utils.systemNanoTime
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * IntentData 跨 Activity 临时大数据传递容器 (核心部分下沉 commonMain 供多端复用).
 *
 * 依赖范围:
 * - [BaseBook] / [BookChapter] 均在 shared commonMain, 可直接下沉.
 * - 依赖 app 端 `SearchResult` (UI 类) 的 `searchResultList` 属性留 app 端原文件,
 *   作为 [IntentData] 扩展属性保留, 调用方式不变.
 *
 * 原 app 端 `System.nanoTime()` 经 [systemNanoTime] expect 桥接 (actual 在 jvmAndAndroidMain
 * 委托 System.nanoTime()), 行为不变.
 */
object IntentData {
    var book: BaseBook?
        get() = get("nowBook")
        set(value) {
            put("nowBook", value)
        }

    var source: Any?
        get() = get("nowSource")
        set(value) {
            put("nowSource", value)
        }

    @Suppress("UNCHECKED_CAST")
    var chapterList: List<BookChapter>?
        get() = get("nowChapterList")
        set(value) {
            put("nowChapterList", value)
        }

    var chapter: BookChapter?
        get() = get("nowChapter")
        set(value) {
            put("nowChapter", value)
        }

    private val bigData: MutableMap<String, Any> = mutableMapOf()
    private val lock = SynchronizedObject()

    fun put(key: String, data: Any?): String = synchronized(lock) {
        data?.let {
            bigData[key] = data
        }
        key
    }

    fun put(data: Any?): String = synchronized(lock) {
        val key = systemNanoTime().toString()
        data?.let {
            bigData[key] = data
        }
        key
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> get(key: String?): T? = synchronized(lock) {
        if (key == null) return@synchronized null
        val data = bigData[key]
        bigData.remove(key)
        data as? T
    }
}

/**
 * 消费详情页目录选章的一次性 Book 交接 (对照 archive 各内容页 initData 读 IntentData.book):
 * 固定槽 [IntentData.book] 读取即删, 不进路由持久化; 取到的 Book 与 [key] 同内容键才交出
 * 其选中章位, 异书/槽空返回 null (不得把别的书应用到当前页)。
 */
fun consumeTocHandoffBook(key: BookContentKey): Pair<Int, Int>? {
    val book = IntentData.book as? Book ?: return null
    if (BookContentKey(book.bookUrl, book.origin) != key) return null
    return book.durChapterIndex to book.durChapterPos
}

/**
 * 目录选章交接的每实例代次门禁: 同代次重触发 (recreation) 不再读固定槽;
 * 新代次先登记再消费, 槽空/异书同样计入已处理。各内容页模型各持一份,
 * 不同目标页互不吞请求。
 */
class TocHandoffConsumer {
    private var lastHandled = 0L

    /** 新代次才读固定槽 (读取即删), 同内容键才交出选中章位。 */
    fun take(handoff: Long, key: BookContentKey): Pair<Int, Int>? {
        if (handoff == lastHandled) return null
        lastHandled = handoff
        return consumeTocHandoffBook(key)
    }
}
