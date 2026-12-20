package io.legado.app.model.fileBook

import io.legado.app.data.entities.Book
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.utils.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import okio.FileNotFoundException
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 本地书输入流统一打开入口 (四端共用回退链)。
 *
 * 1. 先按本端方式打开本地文件 (回调 [openLocal]); 取消原样重抛, 有流即返回;
 *    首次未命中即清掉本地路径缓存, 避免后续沿用失效的解析结果;
 * 2. 若 [findArchiveRef] 找回原压缩包, 重新导入后对该新书再尝试一次 [openLocal]
 *    (单次, 不递归);
 * 3. 书的 origin 为 WebDav 引用 ([getRemoteUrl] 非空) 时阻塞下载后对本书再尝试一次
 *    [openLocal] (单次, 绝不无限递归);
 * 4. 仍失败时重抛最后一次打开异常; 未曾抛错则抛文件不存在。
 *
 * 阻塞仅发生在该同步叶子自身 (调用方要 InputStream): 下载归 [parent] 约束,
 * 纯解析入口没有可归属的请求时传 null, 由本叶自当根。
 */
fun FileBookAccessor.openBookInputStreamWithFallbacks(
    book: Book,
    parent: Job?,
    openLocal: (Book) -> InputStream?,
    findArchiveRef: (Book) -> String? = { LocalBookLocators.get().getReadableArchiveRef(it) },
): InputStream {
    var lastFailure: Throwable? = null

    fun tryOpenLocal(target: Book): InputStream? = try {
        openLocal(target)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        lastFailure = t
        null
    }

    tryOpenLocal(book)?.let { return it }
    LocalBookLocators.get().removeLocalPathCache(book)

    val archiveRef = findArchiveRef(book)
    if (archiveRef != null) {
        val importedBook = importFromArchive(archiveRef, book.originName, parent) {
            it.contains(book.originName)
        }.firstOrNull()
        if (importedBook != null) {
            tryOpenLocal(importedBook)?.let { return it }
        }
    }

    if (book.getRemoteUrl() != null) {
        val downloaded = runBlockingInScope(parent ?: EmptyCoroutineContext) {
            FileBook.downloadRemoteBook(book)
        }
        if (downloaded) {
            tryOpenLocal(book)?.let { return it }
        }
    }

    throw lastFailure ?: FileNotFoundException("${book.bookUrl} 文件不存在")
}
