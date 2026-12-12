package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.REMOTE_ARCHIVE_META_VARIABLE
import io.legado.app.exception.DuplicateBookException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.book.addType
import io.legado.app.help.book.requireNoConflictingShelfBook
import io.legado.app.help.book.archiveName
import io.legado.app.help.book.isArchive
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isRemoteVideo
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.utils.readAllAndClose
import io.legado.app.utils.File
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.toInputStream
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.model.fileBook.FileBook.isBookFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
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
        downloadFile: Boolean,
    ): Book {
        val accessor = FileBookProviders.get()
        val bookDao = AppDbProviders.get().bookDao
        // 本请求: 解包/落库/导入都挂在发起这次远程导入的协程上 (取消原样终结)
        val requestJob = currentCoroutineContext()[Job]
        val origin = remoteOrigin(path, serverID)

        // 视频: 不下载 (动辄上百 MB 以上), 文件留在远端, 播放时现场取直链与凭据;
        // 一集就是文件本身, 章节不落库
        if (name.matches(AppPattern.videoFileRegex)) {
            val book = Book(
                bookUrl = origin,
                name = name.substringBeforeLast("."),
                author = "",
                originName = name,
                latestChapterTime = lastModify,
                order = bookDao.minOrder() - 1,
                origin = origin,
                type = BookType.video or BookType.local,
            )
            // 封面按来源串落盘: 同名同作者的另一来源视频与已在书架的同书都要在取图前拒绝
            book.requireNoConflictingShelfBook()
            remoteVideoShelfBookOrNull(book)
            extractVideoCover(book, webDav)
            return importBook(book)
        }

        // 音频: 下载落盘后作为本地音频书
        if (name.matches(AppPattern.localAudioFileRegex)) {
            requireNoDuplicateBeforeWrite(
                name, name.substringBeforeLast("."), "", origin, BookType.audio or BookType.local,
            )
            val bookUrl = accessor.saveBookFileFromWebDav(webDav, name)
            val book = Book(
                bookUrl = bookUrl,
                name = name.substringBeforeLast("."),
                author = "",
                originName = name,
                latestChapterTime = lastModify,
                order = bookDao.minOrder() - 1,
                origin = origin,
                type = BookType.audio or BookType.local,
            )
            // 已落盘: 走本地媒体同一套内嵌封面解析 (四端都有)
            // 封面按书籍地址派生到固定缓存路径: 判重先于写封面, 不覆盖书架里那本的封面
            requireNoDuplicateShelfBook(book)
            FileBook.upMediaCover(book)
            return importBook(book)
        }

        suspend fun importAsImage(): Book {
            val bookUrl = if (downloadFile && size <= 30 * 1024 * 1024) {
                requireNoDuplicateBeforeWrite(
                    name, name.substringBeforeLast("."), "", origin, BookType.image or BookType.local,
                )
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
                    putVariable(REMOTE_ARCHIVE_META_VARIABLE, "cbz:${0L},${0L},${size}")
                })
        }

        // 远程EPUB处理：大于30MB不下载，使用动态加载
        suspend fun importAsEpub(): Book {
            val bookUrl = if (downloadFile && size <= 30 * 1024 * 1024) {
                requireNoDuplicateBeforeWrite(
                    name, name.substringBeforeLast("."), "", origin, BookType.text or BookType.local,
                )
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
                    putVariable(REMOTE_ARCHIVE_META_VARIABLE, "epub:${0L},${0L},${size},0")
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
                        val targetName = FileUtilsCommon.getName(displayNames.getValue(entry))
                        val (bookName, bookAuthor) = accessor.analyzeNameAuthor(targetName)
                        requireNoDuplicateBeforeWrite(
                            targetName, bookName, bookAuthor, origin, BookType.local,
                        )
                        val uriStr = accessor.saveBookFile(
                            remoteZip.getInputStream(entry),
                            targetName,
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

            else -> {
                val (bookName, bookAuthor) = accessor.analyzeNameAuthor(name)
                requireNoDuplicateBeforeWrite(name, bookName, bookAuthor, origin, BookType.local)
                accessor.importLocalFile(
                    accessor.saveBookFileFromWebDav(webDav, name), requestJob
                ).apply {
                    this.origin = origin
                    save()
                }
            }
        }
    }

    /**
     * 导入远程目录为目录书 (漫画/视频/音频)。
     *
     * 目录引用本身就是书籍地址, 章节/页在每次目录遍历时现场列举 (与本地目录书同一套模型);
     * 书名/简介/分类/封面按 WebDav 目录侧车补, 没有则回落目录名/空/默认封面。
     */
    suspend fun importRemoteMediaDir(dirRef: String, dirType: LocalMediaDirType): Book {
        val displayName = RemoteDirAccess.displayName(dirRef)
        // 根目录只列举一次, 元数据与首文件封面共用; 列不到或完全空不落库
        val rootChildren = try {
            RemoteDirAccess.listChildren(dirRef)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("读取目录元数据失败: $dirRef\n${e.message}", e)
            null
        }
        if (rootChildren.isNullOrEmpty()) {
            throw NoStackTraceException("该目录没有可导入的内容")
        }
        // 漫画目录没有侧车封面时用排序第一张图当显示封面 (正文里仍是第一页)
        val metadata = rootChildren?.let {
            RemoteDirMetadata.read(
                dirRef,
                firstImageFallback = dirType == LocalMediaDirType.comic,
                rootChildren = it,
            )
        }
        val book = Book(
            bookUrl = dirRef,
            name = metadata?.name?.takeIf { it.isNotBlank() } ?: displayName,
            intro = metadata?.intro,
            kind = metadata?.kind,
            originName = metadata?.name?.takeIf { it.isNotBlank() } ?: displayName,
            origin = dirRef,
            latestChapterTime = systemCurrentTimeMillis(),
            order = AppDbProviders.get().bookDao.minOrder() - 1,
            type = when (dirType) {
                LocalMediaDirType.video -> BookType.video or BookType.local or BookType.mediaDir
                LocalMediaDirType.audio -> BookType.audio or BookType.local or BookType.mediaDir
                LocalMediaDirType.comic -> BookType.image or BookType.local or BookType.mediaDir
            },
        )
        metadata?.coverRef?.let { book.putVariable(MEDIA_DIR_COVER_VARIABLE, it) }
        // 章节数在目录加载时由 MediaDirFileBook.getChapterList 写入
        // 封面按目录引用派生到固定缓存路径: 目录书已在书架时先判重, 不覆盖其封面也不留无引用封面
        requireNoDuplicateShelfBook(book)
        val coverWritten = metadata?.coverBytes?.let { writeMediaDirCoverBytes(book, it) } == true
        if (!coverWritten && dirType != LocalMediaDirType.comic) {
            rootChildren?.let { MediaDirFileBook.firstImportMediaRef(book, it) }
                ?.let { upMediaDirCover(book, it) }
        }
        return importBook(book)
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
            return book.copy(bookUrl = localRef, wordCount = null).apply {
                putVariable(REMOTE_ARCHIVE_META_VARIABLE, null)
            }
        }
        val origin = book.origin
        if (!origin.startsWith(BookType.webDavTag)) return null
        if (archiveSize <= 0) return null
        // 包大小沿用图片书那套 cbz 变量表达 (只带总量), 包工厂据此定位文件尾
        return book.copy(bookUrl = origin, wordCount = null).apply {
            putVariable(REMOTE_ARCHIVE_META_VARIABLE, "cbz:0,0,$archiveSize")
        }
    }

    /**
     * 本地/文件类导入的唯一判重口径 (按书籍地址、再按书名+作者): 重复即拒绝, 旧记录连同
     * 章节/封面/进度一律保留; 书名+作者属于另一本书时同样拒绝 (书籍表对该组合唯一, 写入会顶掉那本)。
     *
     * 落库前仍有落盘动作的导入先调一次: 媒体封面按书籍地址派生到固定缓存路径, 先取图再拒绝
     * 会覆盖书架里那本书当前的封面, 或留下无记录引用的封面文件。落库前仍由 [importBook] 复判, 预判不替代最终检查。
     * 解包/复制等写盘动作另有 [requireNoDuplicateBeforeSave] (按即将落盘的文件名判, 含书压缩包
     * 按真实条目名而非外层压缩包名)。
     */
    suspend fun requireNoDuplicateShelfBook(book: Book) {
        val bookDao = AppDbProviders.get().bookDao
        if (bookDao.getBook(book.bookUrl) != null) {
            throw DuplicateBookException("该书籍已在书架, 请先移除后再导入: ${book.name}")
        }
        requireNoDuplicateShelfBook(book.name, book.author)
    }

    /**
     * 只按书名+作者判重 (键与文案同 [requireNoDuplicateShelfBook])。
     * 拿不到与落库值逐字相同的 bookUrl 时用: 不拿可能对不上的地址做近似拒绝。
     */
    suspend fun requireNoDuplicateShelfBook(name: String, author: String) {
        if (AppDbProviders.get().bookDao.getBook(name, author) != null) {
            throw DuplicateBookException("书架已有同名同作者的另一本书, 请先移除或改名后再导入")
        }
    }

    /**
     * 解包/复制等写盘前判重: [saveFileName] 是马上要落盘的文件名 (各端 `saveBookFile` 实际使用的名字),
     * 书名/作者用同一 [FileBookAccessor.analyzeNameAuthor] 由它分析, 与落库时一致。
     * 目标引用可构造时先按同一地址键 (同名目标已存在, 覆盖前拦), 再按书名+作者; 目标引用不可构造时
     * (如 SAF 确实没有同名文档) 只按书名+作者 (同为精确键), 不做近似地址比较。
     * 目标引用查找本身的异常 (权限/Provider/查询) 由 [FileBookAccessor.bookFileRef] 原样上抛,
     * 中止本次落盘, 不当作"目标未知"继续写。
     *
     * @return 本次使用的目标引用 (构造不出时为 null), 供调用方做本批次内的目标去重。
     */
    internal suspend fun requireNoDuplicateBeforeSave(
        saveFileName: String,
        targetRef: String? = null,
    ): String? {
        val accessor = FileBookProviders.get()
        val (name, author) = accessor.analyzeNameAuthor(saveFileName)
        // 已知目标引用时直接用 (调用方按保存 API 同一规则解析, 如逐条写盘钩子), 否则现场解析
        val resolvedRef = targetRef ?: accessor.bookFileRef(saveFileName)
        if (resolvedRef != null) {
            requireNoDuplicateShelfBook(Book(bookUrl = resolvedRef, name = name, author = author))
        } else {
            requireNoDuplicateShelfBook(name, author)
        }
        return resolvedRef
    }

    /**
     * 同一请求内目标已被前一条写盘占用时的拒绝 (与上架判重同一文案)。
     * 书名按落库同一 [FileBookAccessor.analyzeNameAuthor] 由即将落盘的文件名分析。
     */
    internal fun duplicateShelfBookException(saveFileName: String): DuplicateBookException =
        DuplicateBookException(
            "该书籍已在书架, 请先移除后再导入: ${FileBookProviders.get().analyzeNameAuthor(saveFileName).first}"
        )

    /**
     * 落盘前判重: 用平台给出的目标引用精确比较 `bookUrl`, 避免保存动作先截断/替换了
     * 已上架书籍的同一目标文件。拿不到精确目标引用时不做文件名/作者替代判重; 保存后仍走
     * [requireNoDuplicateShelfBook] 的统一收口。
     */
    private suspend fun requireNoDuplicateBeforeWrite(
        fileName: String,
        name: String,
        author: String,
        origin: String,
        type: Int,
    ) {
        val targetRef = FileBookProviders.get().bookFileRef(fileName) ?: return
        requireNoDuplicateShelfBook(
            Book(bookUrl = targetRef, name = name, author = author, origin = origin, type = type)
        )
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
            // 统一不允许重复导入
            requireNoDuplicateShelfBook(book)
            return book.apply {
                FileBook.upBookInfo(this)
                bookDao.insert(this@apply)
            }
        }
        book.requireNoConflictingShelfBook()
        var staleCacheBook: Book? = null
        // 远程视频: 已上架同样拒绝重复导入; 未上架临时书 (点播留下) 仍按原语义复用更新
        val dbBook = remoteVideoShelfBookOrNull(book)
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
     * 远程视频的库内那条: 未上架临时书 (点播留下) 返回它, 已上架即按重复导入拒绝。
     */
    private suspend fun remoteVideoShelfBookOrNull(book: Book): Book? {
        val dbBook = AppDbProviders.get().bookDao.getBook(book.bookUrl) ?: return null
        if (!dbBook.isNotShelf) {
            throw NoStackTraceException("该书籍已在书架, 请先移除后再导入: ${book.name}")
        }
        return dbBook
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

    /** 侧车封面字节写盘; 实际写成功才指向缓存路径, 失败留给首文件回退。 */
    fun writeMediaDirCoverBytes(book: Book, bytes: ByteArray): Boolean {
        val coverPath = FileBookProviders.get().getCoverPath(book.bookUrl)
        val written = runCatching {
            BitmapProviders.get().decodeStreamAndCompressToJpeg(
                bytes.toInputStream(), File(coverPath), 90,
            )
        }.onFailure { AppLog.put("写入目录书封面失败\n${it.message}", it) }
            .getOrDefault(false)
        if (written) book.coverUrl = coverPath
        return written
    }

    /** 派生封面缓存是否已有文件, 供详情刷新判断是否需要重新取首文件封面。 */
    fun mediaCoverCacheExists(book: Book): Boolean {
        val coverPath = FileBookProviders.get().getCoverPath(book.bookUrl)
        return FileUtilsCommon.exist(resolveStoredLocalPath(coverPath))
    }

    /**
     * 目录书首文件封面: 本地走平台媒体取图, 远程走 URL + 当前凭据入口。
     * 平台没有取图入口或首文件取不到图时保持默认封面, 不影响导入/刷新。
     */
    fun upMediaDirCover(book: Book, fileRef: String): Boolean {
        val coverPath = FileBookProviders.get().getCoverPath(book.bookUrl)
        val destPath = resolveStoredLocalPath(coverPath)
        return try {
            val extracted = if (RemoteDirAccess.isRemoteRef(fileRef)) {
                val webDav = AppWebDavShared.webDavForPath(
                    fileRef.substring(BookType.webDavTag.length)
                ) ?: return false
                val url = webDav.httpUrl ?: return false
                val headers = mapOf(webDav.authorization.name to webDav.authorization.data)
                FileBookProviders.get().extractRemoteMediaCover(url, headers, destPath)
            } else {
                FileBookProviders.get().extractMediaCover(fileRef, destPath)
            }
            if (extracted) book.coverUrl = coverPath
            extracted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            false
        }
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
