package io.legado.app.model.fileBook

import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.book.addType
import io.legado.app.help.book.requireNoConflictingShelfBook
import io.legado.app.help.book.archiveName
import io.legado.app.help.book.isArchive
import io.legado.app.help.book.isRemoteVideo
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.utils.readAllAndClose
import io.legado.app.utils.toInputStream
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
                accessor.saveBookFileFromWebDav(webDav, name)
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
                accessor.saveBookFileFromWebDav(webDav, name)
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
                // 名字判定与落盘名走同一份解码结果 (定位仍用原始条目名)
                val displayNames = entries.associateWith { remoteZip.displayNameOrKey(it) }
                val hasBookFile = entries.any {
                    !it.isDirectory && isBookFile(displayNames.getValue(it))
                }
                val hasImageFile = entries.any {
                    !it.isDirectory && AppPattern.imgFileRegex.matches(displayNames.getValue(it))
                }
                if (hasImageFile) {
                    importAsImage()
                } else if (hasBookFile) {
                    try {
                        val entry = remoteZip.entries().asSequence()
                            .first { !it.isDirectory && isBookFile(displayNames.getValue(it)) }
                        val uriStr = accessor.saveBookFile(
                            remoteZip.getInputStream(entry),
                            FileUtilsCommon.getName(displayNames.getValue(entry)),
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

            else -> accessor.importLocalFile(
                accessor.saveBookFileFromWebDav(webDav, name), requestJob
            ).apply {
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
    suspend fun listArchiveBookFiles(book: Book, archiveSize: Long): List<ArchiveBookFile>? {
        val archive = archiveBook(book, archiveSize) ?: return null
        val result = ZipFileWrapperFactoryProviders.get().create(archive) ?: return null
        return try {
            result.wrapper.entries()
                .map { it to result.wrapper.displayNameOrKey(it) }
                .filter { (entry, name) -> !entry.isDirectory && isBookFile(name) }
                .map { (entry, name) -> ArchiveBookFile(entry.name, name) }
        } finally {
            result.wrapper.close()
            runCatching { result.closeable?.close() }
        }
    }

    /**
     * 包内书文件: 容器内定位键 (原始条目名) + 展示/保存名 (按包内代码页解码)。
     *
     * 定位只用 [entryName]; 展示与落盘/查库只用 [displayName] 的路径末段。
     */
    class ArchiveBookFile(
        val entryName: String,
        val displayName: String,
    )

    /** 条目的展示/保存名: 容器库已给出平台解码名时用它, 否则回退原始名字键。 */
    private fun ZipFileWrapper.displayNameOrKey(entry: ZipEntry): String =
        displayName(entry) ?: entry.name

    /**
     * 包内条目的一次物化产物: 容器与句柄已关闭, 只剩条目身份与字节。
     *
     * 保存位置不可用时用户要先去选目录, 等待期间不能占着容器; 重试只重做保存, 不再读包解压。
     */
    class MaterializedEntry(
        /** 条目所在压缩包的来源 (导入后的书籍来源)。 */
        val origin: String,
        /** 解码后的完整条目名 (落盘名取它的末段)。 */
        val displayName: String,
        val bytes: ByteArray,
    )

    /**
     * 取出压缩包里指定条目的字节 (只取该条目, 不下载整包)。
     *
     * 返回前容器与附加句柄一律关闭: 后续保存/重试都不再触碰压缩包。
     * 取不到包或条目时返回 null。
     */
    suspend fun materializeArchiveEntry(
        book: Book,
        entryName: String,
        archiveSize: Long,
    ): MaterializedEntry? {
        val archive = archiveBook(book, archiveSize) ?: return null
        val result = ZipFileWrapperFactoryProviders.get().create(archive) ?: return null
        try {
            val entry = result.wrapper.getEntry(entryName) ?: return null
            val inputStream = result.wrapper.getInputStream(entry) ?: return null
            val bytes = inputStream.readAllAndClose()
            return MaterializedEntry(
                origin = archive.origin,
                displayName = result.wrapper.displayNameOrKey(entry),
                bytes = bytes,
            )
        } finally {
            result.wrapper.close()
            runCatching { result.closeable?.close() }
        }
    }

    /**
     * 把已物化的包内条目落“书籍保存位置”并导入落库。
     *
     * 产物落盘与入库都挂当前请求: 调用方取消即停。落盘目标只取条目名末段
     * (完整条目名是容器内定位键, 不能当本地路径)。
     */
    suspend fun saveArchiveEntry(entry: MaterializedEntry): Book {
        val accessor = FileBookProviders.get()
        val parent = currentCoroutineContext()[Job]
        val uriStr = accessor.saveBookFile(
            entry.bytes.toInputStream(), FileUtilsCommon.getName(entry.displayName), parent,
        )
        return accessor.importLocalFile(uriStr, parent).apply {
            origin = entry.origin
            addType(BookType.archive)
            save()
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
        if (!book.isRemoteVideo) {
            // 上架前的唯一性检查必须在任何写库动作之前 (含合进度/清未入架标记/替换)
            book.requireNoConflictingShelfBook()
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
        book.requireNoConflictingShelfBook()
        var staleCacheBook: Book? = null
        val dbBook = bookDao.getBook(book.bookUrl)
        val saved = if (dbBook == null) {
            book.apply {
                FileBook.upBookInfo(this)
                bookDao.insert(this@apply)
            }
        } else {
            // 先留旧书快照再原地改写: 缓存目录名由书名 + 书址算出, 拿已改名对象去清会清错目录
            staleCacheBook = dbBook.copy()
            dbBook.apply {
                this.name = book.name
                this.author = book.author
                this.originName = book.originName
                this.origin = book.origin
                this.latestChapterTime = 0
                // 远端取到的封面随本次导入带入 (临时书原有封面不被空值覆盖)
                book.coverUrl?.let { this.coverUrl = it }
                FileBook.upBookInfo(this)
                bookDao.update(this@apply)
            }
        }
        // 旧书缓存/封面在写入之后清
        staleCacheBook?.let { accessor.deleteBook(it, false) }
        return saved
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
     * 远端视频封面: 直链 + 当前凭据走平台媒体取图入口 (首帧, 只读所需片段), 不下载整份文件。
     * 平台没有远端取图入口时保持无封面, 不影响导入。
     */
    private fun extractVideoCover(book: Book, webDav: WebDav) {
        val accessor = FileBookProviders.get()
        val url = webDav.httpUrl ?: return
        val headers = mapOf(webDav.authorization.name to webDav.authorization.data)
        val coverUrl = accessor.getCoverPath(book.bookUrl)
        val extracted = runCatching {
            accessor.extractRemoteMediaCover(url, headers, resolveStoredLocalPath(coverUrl))
        }.getOrDefault(false)
        if (extracted) book.coverUrl = coverUrl
    }

    /**
     * 下载 book 对应的远程文件并更新 Book (对应 `FileBook.downloadRemoteBook`)。
     */
    suspend fun downloadRemoteBook(book: Book): Boolean {
        val accessor = FileBookProviders.get()
        // 取书籍记录里的真实 WebDav 引用 (含服务器身份), 不用去掉包装后的裸地址:
        // 裸地址既丢了 serverID, 也让下载绕过按实际 URL 取凭据的动态认证
        val origin = book.origin
        if (!origin.startsWith(BookType.webDavTag)) {
            throw NoStackTraceException("Book file is not webDav File")
        }
        val webDav = AppWebDavShared.webDavForPath(origin.substring(BookType.webDavTag.length))
            ?: throw NoStackTraceException("webDav没有配置")
        val fileName = if (book.isArchive) book.archiveName else book.originName
        val fileUriStr = accessor.saveBookFileFromWebDav(webDav, fileName)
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
