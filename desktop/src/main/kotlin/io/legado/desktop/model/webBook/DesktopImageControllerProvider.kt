package io.legado.desktop.model.webBook

import io.legado.app.api.controller.ImageControllerProvider
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.file.desktopResolveStoredRef
import io.legado.app.help.http.OkHttpClientProviders
import io.legado.app.help.image.MangaImageBytesLoader
import io.legado.app.utils.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res

/**
 * desktop 端 [ImageControllerProvider] 真实实现 (封面/插图字节流)。
 *
 * 漫画插图链路直接复用四端统一的 [MangaImageBytesLoader] (带书源 header/防盗链下载,
 * 并跑 ImageUtils.decode 执行反爬切片重排与落盘缓存, 与 Android 原版 BookHelp 对齐)。
 */
class DesktopImageControllerProvider : ImageControllerProvider {

    override fun getCover(coverPath: String?): ByteArray? = runCatching {
        if (coverPath.isNullOrBlank()) return@runCatching null
        if (coverPath.startsWith("http://", true) || coverPath.startsWith("https://", true)) {
            return@runCatching runBlocking { downloadBytes(coverPath) }
        }
        val file = desktopResolveStoredRef(coverPath)
        if (file.exists() && file.isFile) file.readBytes() else null
    }.getOrNull()

    override suspend fun getImg(book: Book, bookSource: BookSource?, src: String, width: Int): ByteArray? =
        withContext(Dispatchers.IO) {
            MangaImageBytesLoader.load(src, book, bookSource, coroutineContext)
        }

    private suspend fun downloadBytes(url: String): ByteArray? {
        val client = OkHttpClientProviders.get().okHttpClient
        return try {
            val request = okhttp3.Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body.bytes() else null
            }
        } catch (e: Exception) {
            null
        }
    }

    override fun defaultCoverBytes(): ByteArray? = runCatching {
        runBlocking { Res.readBytes("drawable/image_cover_default.jpg") }
    }.getOrNull()
}

/**
 * 图片缓存占位章节: 路径仅由 book+url 派生, chapter 只参与签名, 占位即可。
 * webBook 图片缓存与 PDF 页渲染缓存 (PDF 渲染后端 DesktopPdfRenderPort) 共用。
 */
fun placeholderImageChapter(url: String, bookUrl: String): BookChapter =
    BookChapter(url = url, bookUrl = bookUrl)

