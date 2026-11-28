package io.legado.app.model.fileBook

import android.os.ParcelFileDescriptor
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.REMOTE_ARCHIVE_META_VARIABLE
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.parseToUri
import java.io.File

/** ZipFileWrapper 工厂；接口在 :modules:book-file，Book/WebDav/PFD 绑定留 app */
object ZipFileWrappers {

    data class CreateResult(
        val wrapper: ZipFileWrapper, val fileDescriptor: ParcelFileDescriptor? = null
    )

    fun create(book: Book): CreateResult? {
        return runCatching {
            if (book.bookUrl.startsWith(BookType.webDavTag) || book.bookUrl.startsWith("http")) {
                val url = book.getRemoteUrl() ?: book.bookUrl
                // 带 serverID 的路径按该服务器解析 (失败原样抛出); 只有无 serverID 才回落默认配置
                val webdav = AppWebDavShared.webDavForPath(url)
                    ?: throw WebDavException("No Auth")
                var eocd = 0L
                var central = 0L
                var size = 0L
                book.getVariable(REMOTE_ARCHIVE_META_VARIABLE)
                    .takeIf { it.startsWith("cbz:") }?.substring(4)?.split(",")
                    ?.let { p ->
                        eocd = p.getOrNull(0)?.toLongOrNull() ?: 0L
                        central = p.getOrNull(1)?.toLongOrNull() ?: 0L
                        size = p.getOrNull(2)?.toLongOrNull() ?: 0L
                    }
                val count = book.wordCount?.replace("页", "")?.toIntOrNull() ?: 0
                val wrapper = if (eocd > 0 && central > 0 && count > 0) {
                    RemoteZipWrapper(
                        RangedSource { offset, length, fileSize, onBytes ->
                            webdav.readRange(offset, length, fileSize, onBytes)
                        },
                        book.originName, size, eocd, central, count
                    )
                } else {
                    RemoteZipWrapper(
                        RangedSource { offset, length, fileSize, onBytes ->
                            webdav.readRange(offset, length, fileSize, onBytes)
                        },
                        book.originName, size
                    )
                }
                CreateResult(wrapper)
            } else if (book.bookUrl.lowercase().endsWith(".cbz") || book.bookUrl.lowercase()
                    .endsWith(".zip")
            ) {
                val ref = LocalBookLocators.get().getReadableFileRef(book) ?: book.bookUrl
                val uri = ref.parseToUri()
                if (uri.isContentScheme()) {
                    val pfd = BookHelp.getBookPFD(book)
                    CreateResult(ContentZipWrapper(pfd!!), pfd)
                } else {
                    CreateResult(LocalZipWrapper(File(uri.path!!)))
                }
            } else {
                val pfd = BookHelp.getBookPFD(book)
                CreateResult(LocalArchiveWrapper(pfd!!), pfd)
            }
        }.onFailure { AppLog.put("读取Cbz文件失败\n${it.localizedMessage}", it) }.getOrNull()
    }
}
