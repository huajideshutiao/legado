package io.legado.app.model.fileBook

import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.addType
import io.legado.app.help.book.archiveName
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.book.isArchive
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.model.fileBook.FileBook.isBookFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
/**
 * 远程书籍导入编排 (四端共用的唯一一份):
 * [importRemoteBook] / [importBook] / [mergeBook] / [downloadRemoteBook]。
 *
 * 按文件名判型: `.cbz` → 图片书 / `.epub` → 文本书 / `.zip` → 解包探查 (含图 → 图片书,
 * 含书 → 取书文件按本地导入), 其余直接下载导入。30MB 阈值内的远端文件先下载落盘再导入,
 * 超出或明确不下载时用 webDav 引用动态加载。
 *
 * 平台差异仅剩文件读写原语 (保存目录 / 引用形式), 经 [FileBookProviders.get] 注入;
 * 数据库访问统一走 [AppDbProviders]。写盘一律经 accessor, 故 iOS/鸿蒙的授权装饰器仍在
 * 每个落盘入口拿到自己的授权时机, 无需各自再包一层导入编排。
 */
object FileBookRemoteImportShared {

    /**
     * 远程条目的书籍来源串 (`webDav::` + 路径 + serverID 属性)。
     *
     * 导入与"未入架临时书"共用同一份拼装: 两边拼得不一样就会变成两条记录
     * (未上架点播与正式入架的书对不上)。
     */
    fun remoteOrigin(path: String, serverID: Long?): String =
        BookType.webDavTag + CustomUrl(path).putAttribute("serverID", serverID).toString()

    /**
     * 导入远程书籍 (对应 `FileBook.importRemoteBook`)。
     */
    suspend fun importRemoteBook(
        webDav: WebDav,
        serverID: Long?,
        name: String,
        path: String,
        size: Long,
        lastModify: Long,
        downloadFile: Boolean
    ): Book {
        val accessor = FileBookProviders.get()
        val bookDao = AppDbProviders.get().bookDao
        // 本请求: 解包/落库/导入都挂在发起这次远程导入的协程上 (取消原样终结)
        val requestJob = currentCoroutineContext()[Job]
        val origin = remoteOrigin(path, serverID)

        // 视频: 不下载 (动辄上百 MB 以上), 文件留在远端, 播放时现场取直链与凭据;
        // 一集就是文件本身, 章节不落库
        if (name.matches(AppPattern.videoFileRegex)) {
            return importBook(
                Book(
                    bookUrl = origin,
                    name = name.substringBeforeLast("."),
                    author = "",
                    originName = name,
                    latestChapterTime = lastModify,
                    order = bookDao.minOrder() - 1,
                    origin = origin,
                    type = BookType.video or BookType.local,
                )
            )
        }

        suspend fun importAsImage(): Book {
            val bookUrl = if (downloadFile && size <= 30 * 1024 * 1024) {
                accessor.saveBookFile(origin, name)
            } else origin
            return importBook(
                Book(
                    bookUrl = bookUrl,
                    name = name.substringBeforeLast("."),
                    author = "",
                    originName = name,
                    latestChapterTime = lastModify,
                    order = bookDao.minOrder() - 1,
                    origin = origin,
                    type = BookType.image or BookType.local
                ).apply {
                    variable = "cbz:${0L},${0L},${size}"
                })
        }

        // 远程EPUB处理：大于30MB不下载，使用动态加载
        suspend fun importAsEpub(): Book {
            val bookUrl = if (downloadFile && size <= 30 * 1024 * 1024) {
                accessor.saveBookFile(origin, name)
            } else origin
            return importBook(
                Book(
                    bookUrl = bookUrl,
                    name = name.substringBeforeLast("."),
                    author = "",
                    originName = name,
                    latestChapterTime = lastModify,
                    order = bookDao.minOrder() - 1,
                    origin = origin,
                    type = BookType.text or BookType.local
                ).apply {
                    variable = "epub:${0L},${0L},${size},0"
                })
        }

        return when {
            name.endsWith(".cbz", true) -> importAsImage()
            name.endsWith(".epub", true) -> importAsEpub()
            name.endsWith(".zip", true) -> {
                val remoteZip = RemoteZipWrapper(
                    RangedSource { offset, length, fileSize, onBytes ->
                        webDav.readRange(offset, length, fileSize, onBytes)
                    },
                    name, size
                )
                val entries = remoteZip.entries().toList()
                val hasBookFile = entries.any { !it.isDirectory && isBookFile(it.name) }
                val hasImageFile =
                    entries.any { !it.isDirectory && AppPattern.imgFileRegex.matches(it.name) }
                if (hasImageFile) {
                    importAsImage()
                } else if (hasBookFile) {
                    try {
                        val entry = remoteZip.entries().asSequence()
                            .first { !it.isDirectory && isBookFile(it.name) }
                        val uriStr = accessor.saveBookFile(
                            remoteZip.getInputStream(entry), entry.name,
                            requestJob,
                        )
                        accessor.importLocalFile(uriStr, requestJob).apply {
                            this.origin = origin
                            addType(BookType.archive)
                            save()
                        }
                    } finally {
                        remoteZip.close()
                    }
                } else throw NoStackTraceException("不支持的压缩包格式")
            }

            else -> accessor.importLocalFile(accessor.saveBookFile(origin, name), requestJob).apply {
                this.origin = origin
                save()
            }
        }
    }

    /**
     * 列出压缩包里的书文件 (只读中央目录, 不下载整包)。
     *
     * @param archiveSize 包字节数 (目录列表已带, 不再单独问服务器)
     * @return null = 包打不开 (定位不到/容器不支持/读取失败), 空列表 = 包能开但没有书文件
     */
    suspend fun listArchiveBookFiles(book: Book, archiveSize: Long): List<String>? {
        val archive = archiveBook(book, archiveSize) ?: return null
        val result = ZipFileWrapperFactoryProviders.get().create(archive) ?: return null
        return try {
            result.wrapper.entries()
                .filter { !it.isDirectory && isBookFile(it.name) }
                .map { it.name }
        } finally {
            result.wrapper.close()
            runCatching { result.closeable?.close() }
        }
    }

    /**
     * 导入压缩包里的指定条目 (只取该条目字节, 不下载整包)。
     *
     * 产物落“书籍保存位置”并挂当前请求: 调用方取消即停。
     */
    suspend fun importArchiveEntry(book: Book, entryName: String, archiveSize: Long): Book? {
        val archive = archiveBook(book, archiveSize) ?: return null
        val result = ZipFileWrapperFactoryProviders.get().create(archive) ?: return null
        val accessor = FileBookProviders.get()
        try {
            val entry = result.wrapper.getEntry(entryName) ?: return null
            val inputStream = result.wrapper.getInputStream(entry) ?: return null
            val parent = currentCoroutineContext()[Job]
            val uriStr = accessor.saveBookFile(inputStream, entry.name, parent)
            return accessor.importLocalFile(uriStr, parent).apply {
                origin = archive.origin
                addType(BookType.archive)
                save()
            }
        } finally {
            result.wrapper.close()
            runCatching { result.closeable?.close() }
        }
    }

    /**
     * 把书架书换成“指向压缩包本身”的引用: 包位置优先用本地副本, 取不到再用来源地址。
     *
     * 本地副本由各端定位能力按包名找回 (与解包回退同一套目录与授权), 命中时选读不联网;
     * 未命中时用 origin (远程导入的包地址) 走区间读, 不要求整包已下载。
     * wordCount 清空: 它是图片书页数, 套到包上会误命中目录缓存。
     */
    private fun archiveBook(book: Book, archiveSize: Long): Book? {
        // 只有“从压缩包解压来的书”才有原包可找
        val localRef = if (book.isArchive) {
            runCatching { LocalBookLocators.get().getReadableArchiveRef(book) }.getOrNull()
        } else null
        if (localRef != null) {
            // 本地包大小由文件系统自己给, 传 0 让包工厂按本地文件解析
            return book.copy(bookUrl = localRef, variable = null, wordCount = null)
        }
        val origin = book.origin
        if (!origin.startsWith(BookType.webDavTag)) return null
        if (archiveSize <= 0) return null
        // 包大小沿用图片书那套 cbz 变量表达 (只带总量), 包工厂据此定位文件尾
        return book.copy(bookUrl = origin, variable = "cbz:0,0,$archiveSize", wordCount = null)
    }

    /**
     * 统一核心导入逻辑 (对应 `FileBook.importBook` private 方法)。
     *
     * 同名书已存在时删旧缓存重建: 复制基本字段并把最新章节时间归零以触发重新解析,
     * 图片书直接使用文件时间 (归零仅影响文本解析触发)。
     */
    suspend fun importBook(book: Book): Book {
        val accessor = FileBookProviders.get()
        val bookDao = AppDbProviders.get().bookDao
        val dbBook = bookDao.getBook(book.bookUrl)
        return if (dbBook == null) {
            book.apply {
                FileBook.upBookInfo(this)
                bookDao.insert(this@apply)
            }
        } else {
            accessor.deleteBook(dbBook, false)
            dbBook.apply {
                this.name = book.name
                this.author = book.author
                this.originName = book.originName
                this.origin = book.origin
                // 文本书籍更新重置时间以触发重新解析，图片书直接使用文件时间
                this.latestChapterTime = 0
                FileBook.upBookInfo(this)
                bookDao.update(this@apply)
            }
        }
    }

    /**
     * 文件类书源合并在线书籍信息 (对应 `FileBook.mergeBook`), 在线信息优先。
     */
    suspend fun mergeBook(localBook: Book, onLineBook: Book?): Book {
        onLineBook ?: return localBook
        localBook.name = onLineBook.name.ifBlank { localBook.name }
        localBook.author = onLineBook.author.ifBlank { localBook.author }
        localBook.coverUrl = onLineBook.coverUrl
        if (!onLineBook.intro.isNullOrBlank()) {
            localBook.intro = onLineBook.intro
        }
        localBook.save()
        return localBook
    }

    /**
     * 下载 book 对应的远程文件并更新 Book (对应 `FileBook.downloadRemoteBook`)。
     */
    suspend fun downloadRemoteBook(book: Book): Boolean {
        val accessor = FileBookProviders.get()
        val webDavUrl = book.getRemoteUrl()
        if (webDavUrl.isNullOrBlank()) throw NoStackTraceException("Book file is not webDav File")
        val fileName = if (book.isArchive) book.archiveName else book.originName
        val fileUriStr = accessor.saveBookFile(webDavUrl, fileName)
        if (book.isArchive) {
            // 解包导入挂本请求: 取消即停 (原不带父, 与调用方的取消无关)
            val newBook = accessor.importFromArchive(
                archiveFileUri = fileUriStr,
                saveFileName = book.originName,
                parent = currentCoroutineContext()[Job],
                filter = { name -> name.contains(book.originName) },
            ).firstOrNull() ?: throw NoStackTraceException("Archive contains no matching book file")
            book.origin = newBook.origin
            book.bookUrl = newBook.bookUrl
        } else {
            book.bookUrl = accessor.normalizeBookRef(fileUriStr)
        }
        book.save()
        return true
    }
}
