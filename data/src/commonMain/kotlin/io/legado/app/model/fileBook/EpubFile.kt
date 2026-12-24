package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.REMOTE_ARCHIVE_META_VARIABLE
import io.legado.app.format.epub.EpubBook
import io.legado.app.format.epub.EpubContentReader
import io.legado.app.format.epub.EpubParser
import io.legado.app.format.epub.chapterList
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import io.legado.app.utils.ignoreError
import io.legado.app.utils.isXml
import io.legado.app.utils.toInputStream
import com.fleeksoft.ksoup.Ksoup
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * EpubFile epub 解析 (commonMain, 四端共用)。
 *
 * 本地 .epub 经 [ZipFileWrapperFactoryProviders] 创建 [ZipFileWrapper], 远程 (webDav/http)
 * 走 [RemoteZipWrapper] 按 Range 懒读, 解析交给 commonMain [EpubParser]。
 * 封面解码走 [BitmapProviders], 封面路径统一走 [FileBook.getCoverPath]。
 */
class EpubFile(var book: Book, extractCover: Boolean = true) {

    companion object : BaseFileBook {
        private val lock = SynchronizedObject()
        private var eFile: EpubFile? = null

        private fun getEFile(book: Book, extractCover: Boolean = true): EpubFile = synchronized(lock) {
            val current = eFile
            if (current == null || current.book.bookUrl != book.bookUrl) {
                current?.close()
                eFile = null
                val created = EpubFile(book, extractCover)
                eFile = created
                return@synchronized created
            }
            current.book = book
            current
        }

        override fun getChapterList(book: Book): ArrayList<BookChapter> {
            return getEFile(book).getChapterList()
        }

        override fun getContent(book: Book, chapter: BookChapter): String? {
            return getEFile(book).getContent(chapter)
        }

        override fun getImage(book: Book, href: String): InputStream? {
            return getEFile(book).getImage(href)
        }

        override fun upBookInfo(book: Book) = synchronized(lock) {
            getEFile(book, extractCover = false).upBookInfo()
        }

        override fun clear() = synchronized(lock) {
            eFile?.close()
            eFile = null
        }
    }

    private val instanceLock = SynchronizedObject()

    @Volatile
    private var zip: ZipFileWrapper? = null

    @Volatile
    private var remoteZip: RemoteZipWrapper? = null

    @Volatile
    private var closeable: AutoCloseable? = null

    @Volatile
    private var closed = false

    @Volatile
    private var cachedEpubBook: EpubBook? = null

    private val epubBook: EpubBook?
        get() {
            if (closed) return null
            cachedEpubBook?.let { return it }
            return synchronized(instanceLock) {
                if (closed) return@synchronized null
                cachedEpubBook ?: readEpub().also { cachedEpubBook = it }
            }
        }

    init {
        if (extractCover) upBookCover(true)
    }

    private fun readEpub(): EpubBook {
        val remote = book.bookUrl.startsWith(BookType.webDavTag) || book.bookUrl.startsWith("http")
        val wrapper: ZipFileWrapper = if (remote) {
            readEpubRemote().also { remoteZip = it }
        } else {
            val result = ZipFileWrapperFactoryProviders.get().create(book)
                ?: throw IllegalStateException("Epub: 无法打开本地文件: ${book.bookUrl}")
            closeable = result.closeable
            result.wrapper.also { zip = it }
        }
        return try {
            EpubParser.parse(wrapper, lock = instanceLock, isClosed = { closed })
        } catch (t: Throwable) {
            if (remote) remoteZip = null else zip = null
            ignoreError { wrapper.close() }
            ignoreError { closeable?.close() }
            closeable = null
            throw t
        }
    }

    private fun readEpubRemote(): RemoteZipWrapper {
        val url = book.getRemoteUrl() ?: book.bookUrl
        // 带 serverID 的路径按该服务器解析 (失败原样抛出); 只有无 serverID 才回落默认配置
        val webDav = runBlockingInScope(EmptyCoroutineContext) {
            AppWebDavShared.webDavForPathAwait(url)
        } ?: throw IllegalStateException("Epub: WebDav 未配置, 无法加载远程 epub. url: $url")

        var size = 0L
        var eocd = 0L
        var central = 0L
        var entryCount = 0
        book.getVariable(REMOTE_ARCHIVE_META_VARIABLE)
            .takeIf { it.startsWith("epub:") }?.substring(5)?.split(",")
            ?.let { p ->
                eocd = p.getOrNull(0)?.toLongOrNull() ?: 0L
                central = p.getOrNull(1)?.toLongOrNull() ?: 0L
                size = p.getOrNull(2)?.toLongOrNull() ?: 0L
                entryCount = p.getOrNull(3)?.toIntOrNull() ?: 0
            }
        return RemoteZipWrapper(
            RangedSource { offset, length, fileSize, onBytes ->
                webDav.readRange(offset, length, fileSize, onBytes)
            },
            book.originName, size, eocd, central, entryCount
        )
    }

    private fun getContent(chapter: BookChapter): String? {
        val epub = epubBook ?: return null
        return EpubContentReader.read(epub.readingOrder, chapter, book.config.delTag)
    }

    private fun getImage(href: String): InputStream? =
        epubBook?.imageBytes(href)?.toInputStream()

    private fun upBookCover(fastCheck: Boolean = false) {
        val epub = epubBook ?: return
        try {
            if (book.coverUrl.isNullOrEmpty()) {
                book.coverUrl = FileBook.getCoverPath(book.bookUrl)
            }
            val coverPath = resolveStoredLocalPath(book.coverUrl!!)
            if (fastCheck && File(coverPath).exists()) {
                return
            }
            if (!epub.hasCoverDeclarations) {
                AppLog.putDebug("Epub: 封面获取为空. path: ${book.bookUrl}")
                return
            }
            val outFile = File(coverPath)
            val bitmapProvider = BitmapProviders.get()
            for (candidate in epub.coverImageCandidates) {
                val bytes = candidate.data
                if (bytes.isEmpty()) continue
                if (bitmapProvider.decodeBytesAndCompressToJpeg(bytes, outFile, 90)) {
                    return
                }
            }
            AppLog.putDebug("Epub: 无法解码封面候选. path: ${book.bookUrl}")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLog.put("加载书籍封面失败\n${e.message}", e)
        }
    }

    private fun upBookInfo() {
        val ebook = epubBook
            ?: throw IllegalStateException("读取Epub文件失败: ${book.bookUrl}")
        upBookCover()
        remoteZip?.apply {
            book.putVariable(
                REMOTE_ARCHIVE_META_VARIABLE,
                "epub:$eocdOffset,$centralOffset,$fileSize,$entryCount"
            )
        }
        val metadata = ebook.metadata
        book.name = metadata.firstTitle
        if (book.name.isEmpty()) {
            book.name = book.originName.replace(".epub", "")
        }

        if (metadata.authors.isNotEmpty()) {
            val author = metadata.authors[0].replace("^, |, $".toRegex(), "")
            book.author = author
        }
        if (metadata.descriptions.isNotEmpty()) {
            val desc = metadata.descriptions[0]
            book.intro = if (desc.isXml()) {
                Ksoup.parse(desc).text()
            } else {
                desc
            }
        }
    }

    private fun getChapterList(): ArrayList<BookChapter> =
        epubBook?.chapterList(book.bookUrl) ?: arrayListOf()

    fun close() = synchronized(instanceLock) {
        closed = true
        ignoreError { zip?.close() }
        ignoreError { remoteZip?.close() }
        ignoreError { closeable?.close() }
        zip = null
        remoteZip = null
        closeable = null
        cachedEpubBook = null
    }
}
