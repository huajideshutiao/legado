package io.legado.app.api.controller

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.isSuccess
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookHelpProviders
import io.legado.app.help.book.BookImageStorageProviders
import io.legado.app.model.ActiveReadBookStateProvider
import kotlinx.coroutines.runBlocking
import io.legado.app.utils.File
import io.legado.app.utils.canonicalizeUri

/**
 * nativeMain: [ImageControllerProvider] 的 iOS/鸿蒙最小真实实现。
 *
 * 无平台位图缩放/默认封面绘制，直接返回图片字节，失败由共享接口报告。
 */
object NativeImageControllerProvider : ImageControllerProvider {

    override fun getCover(coverPath: String?): ByteArray? = runCatching {
        if (coverPath.isNullOrBlank()) return@runCatching null
        if (coverPath.startsWith("http://", true) || coverPath.startsWith("https://", true)) {
            return@runCatching runBlocking { downloadBytes(coverPath) }
        }
        val file = File(coverPath.removePrefix("file://"))
        if (file.exists()) file.readBytes() else null
    }.getOrNull()

    /**
     * width 参数忽略 (native 端无位图缩放); 缓存未命中时经 [BookHelpProviders] 的图片下载编排
     * 补一次缓存 (与其它三端同一链路: 带书源防盗链头 / 解密脚本 / 同图去重) 再读本地文件。
     */
    override suspend fun getImg(book: Book, bookSource: BookSource?, src: String, width: Int): ByteArray? {
        val storage = BookImageStorageProviders.get()
        // BookImageStorage 路径仅由 book+url 派生, chapter 只参与签名, 占位即可
        val chapter = BookChapter(url = src, bookUrl = book.bookUrl)
        var path = storage.getImagePath(book, chapter, src)
        if (path == null) {
            BookHelpProviders.get().saveImage(bookSource, book, src, chapter)
            path = storage.getImagePath(book, chapter, src)
        }
        return path?.let { File(it).takeIf(File::exists)?.readBytes() }
    }

    private suspend fun downloadBytes(url: String): ByteArray? {
        val client = HttpClient()
        return try {
            val response = client.get(url.canonicalizeUri())
            if (response.status.isSuccess()) response.bodyAsBytes() else null
        } finally {
            client.close()
        }
    }
}

/**
 * 注册 [ImageControllerProviders] + [ReadBookStateProviders] (iOS/鸿蒙共用, Web 服务
 * /cover /image /deleteBook /saveBookProgress 依赖)。未注册时前两者抛 IllegalStateException。
 *
 * ReadBookState 桥接用 commonMain [ActiveReadBookStateProvider] (读 ActiveReadBookRegistry,
 * shared 阅读页全平台挂接); 替代原 NativeReadBookStateProvider —— 其 attach/detach 无任何
 * 调用点, 恒返回 null, Web 服务同步静默失效。
 */
fun registerNativeBookControllerProviders() {
    ImageControllerProviders.register(NativeImageControllerProvider)
    ReadBookStateProviders.register(ActiveReadBookStateProvider)
}
