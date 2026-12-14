package io.legado.app.api.controller

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import kotlin.concurrent.Volatile

/**
 * ReadBook 单例状态跨平台 provider 契约。
 *
 * 原 app 端 BookController.deleteBook/saveBookProgress 通过 `ReadBook.book` /
 * `ReadBook.webBookProgress` 同步当前阅读状态。ReadBook 单例 (object) 依赖 Compose
 * CompositionLocal 注入 (ReadBookShared 是 class, 无全局访问点), 未下沉 commonMain。
 * 四端使用活动阅读实例接收 Web 删除及进度事件。
 *
 * 模式参考 [io.legado.app.data.AppDbProviders]。
 */
interface ReadBookStateProvider {
    /** 下架成功后只清理同址同源的阅读实例。 */
    fun clearCurrentBook(book: Book)

    /** 设置 web 阅读进度 (对应 `ReadBook.webBookProgress = progress`), saveBookProgress 同步时调用。 */
    fun setWebBookProgress(book: Book, progress: BookProgress)
}

/**
 * [ReadBookStateProvider] provider 容器。宿主启动早期注册一次 (可选)。
 *
 * 无阅读端的宿主可不注册，Web 接口只操作数据库。
 */
object ReadBookStateProviders {
    @Volatile
    private var impl: ReadBookStateProvider? = null

    /** 宿主启动早期注册一次 (可选, desktop/iOS/鸿蒙可不注册)。 */
    fun register(impl: ReadBookStateProvider) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册返回 null (调用方自行降级处理)。 */
    fun getOrNull(): ReadBookStateProvider? = impl
}
