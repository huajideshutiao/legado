package io.legado.app.model.fileBook

import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.help.copyToFileAtomically
import io.legado.app.exception.SecurityException
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.addType
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isPdf
import io.legado.app.help.book.requireBookSaveDir
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.analyzeRule.AnalyzeUrlCore
import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.atomicWriteTempPath
import io.legado.app.utils.ignoreError
import io.legado.app.utils.inputStream
import io.legado.app.utils.toInputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath

/**
 * native 端 (iOS/鸿蒙) [FileBookAccessor] 实现, 对照 desktop DesktopFileBookAccessor。
 *
 * # 与 desktop 端差异
 * - EPUB 走 commonMain [EpubFile] (纯 Kotlin EpubParser，经 ZipFileWrapperFactory 打开本地容器); TXT 走 nativeMain [TextFile]
 *   (commonMain TextFileCore); PDF 走 commonMain 共享骨架 [PdfFileShared]
 *   (渲染后端 IosPdfRenderPort / OhosPdfRenderPort 经 PdfRenderProviders 注册);
 * - zip 解析用 commonMain [RemoteZipCore] + [ZipEntryReader] (无 java.util.zip)
 * - bookUrl 用 `file://` + 绝对路径 (与 NativeLocalBookLocator.parseLocalPath 对齐)
 * - saveBookFile(str) 的 webDav 分支与 "下载到本地" / "刷新远端更新" 链路共用同一流式入口
 *   [saveBookFileFromWebDav] (内部走既有 WebDav.downloadTo 直接写盘, 不经 InputStream 整份读入内存);
 *   网络路径用 AnalyzeUrlCore.getByteArrayAwait
 *   (native 响应体本就整块进内存, 走 getInputStreamAwait 无额外收益)
 * - 本类持有全部高层编排 (定位/导入/解包/删除), 只传递和返回稳定引用 (路径 / `file://` 引用);
 *   真正触达文件系统的动作集中在下方的叶子原语 ([withReadableFile] / [openReadableStream] /
 *   [withReadableDir] / [writeBookAtomically] / [deleteLocalFile]), 由各端子类按需包裹授权与协调。
 */
open class NativeFileBookAccessor : FileBookAccessor {

    /** 封面缓存目录: `{filesDir}/covers` (对齐 app 端 `externalFiles/covers`)。 */
    private val coversDir: String get() = AppFilesDirs.get().filesDir + "/covers"

    /**
     * 有效书籍保存目录 (用户在"其它设置 → 书籍保存位置"选定)。
     * 未设置时 [requireBookSaveDir] 抛原版同款异常, 由调用链既有的"去设置目录"出口
     * 拉起目录选择器。
     */
    private fun bookSaveDir(): String = requireBookSaveDir()

    /**
     * 以稳定路径 [stablePath] 读取文件内容/属性, 块内给出本次可读路径。默认直接按稳定路径执行。
     * 子类可在此获取安全作用域授权与 NSFileCoordinator 协调 (协调块内给出的替代路径只用于本次读取)。
     */
    protected open fun <T> withReadableFile(
        stablePath: String,
        parent: Job? = null,
        block: (readablePath: String) -> T,
    ): T = block(stablePath)

    /** 按稳定路径打开输入流; 返回值由调用方关闭, 子类可把授权租约绑定到流的关闭上。 */
    protected open fun openReadableStream(stablePath: String, parent: Job? = null): InputStream =
        openLocalFile(stablePath)

    /** 以稳定目录路径 [stableDirPath] 列举/探测目录, 块内给出本次可读目录路径。 */
    protected open fun <T> withReadableDir(
        stableDirPath: String,
        block: (readableDirPath: String) -> T,
    ): T = block(stableDirPath)

    /** 删除稳定路径对应的本地文件; 默认删不掉时按原异常类型抛出, 文件本就不在则不抛。 */
    protected open fun deleteLocalFile(stablePath: String) {
        val file = File(stablePath)
        if (file.delete()) return
        if (file.exists()) throw IOException("未能删除源文件: ${file.absolutePath}")
    }

    /**
     * 把 [inputStream] 原子地写入有效保存位置下的 [fileName], 返回稳定书籍引用。
     * 默认直接写有效保存目录 (未设置保存位置时抛原异常); 子类可在此按目录授权与写协调落盘,
     * 但返回的始终是稳定引用, 不把协调过程中的临时路径交回调用方。
     */
    protected open fun writeBookAtomically(
        fileName: String,
        inputStream: InputStream,
        parent: Job? = null,
    ): String {
        val dir = bookSaveDir()
        val file = File("$dir/$fileName")
        try {
            File(dir).mkdirs()
        } catch (e: Exception) {
            // 只有目录不可建/不可写才是权限问题
            throw SecurityException("请重新设置书籍保存位置\nPermission Denial\n$e").apply {
                addSuppressed(e)
            }
        }
        // 进入物化前核父资格; 之后每块写前由共享整份写入契约继续核, 撤销不必等整份写完
        parent?.ensureActive()
        // 分块写同目录临时件再原子改名: 失败按原异常类型抛出, 不伪装成别的失败类型
        copyToFileAtomically(file.path, inputStream, parent)
        return "file://" + file.absolutePath
    }

    override fun getCoverPath(bookUrl: String): String {
        // 与 app 端 FileBookAccessorImpl.getCoverPath 一致: md516(bookUrl).jpg
        return "$coversDir/${MD5Utils.md5Encode16(bookUrl)}.jpg"
    }

    /** 保存文件名 → 确定性落点引用 (写前判重; 保存目录未设置时返回 null)。 */
    override fun bookFileRef(fileName: String): String? = runCatching {
        "file://" + File(bookSaveDir() + "/" + fileName).absolutePath
    }.getOrNull()

    override fun getHandler(book: Book): BaseFileBook {
        // 逐字对齐 app 端 FileBookAccessorImpl.getHandler (即 archive 原版 Book.getHandler):
        // isPdf -> PdfFileShared (共享骨架, 渲染后端经 PdfRenderProviders 注册) / isEpub -> EpubFile /
        // isLocal && (originName 以 .cbz 结尾 || (originName 以 .zip 结尾 && isImage)) -> CbzFile /
        // else -> TextFile。
        // 注意 .cbz 分支不要求 isImage —— 导入时已由 importLocalFile 按后缀置为 image 类型,
        // 但已入库的旧书 type 可能缺失, 按原版以后缀为准才不会误落 TextFile。
        val originName = book.originName.lowercase()
        return when {
            book.isPdf -> PdfFileShared
            book.isEpub -> EpubFile
            book.isLocal && (originName.endsWith(".cbz") || originName.endsWith(".zip") && book.isImage) -> CbzFile
            else -> TextFile
        }
    }

    /**
     * 目录书章节遍历: 列本地目录一级子项。
     *
     * 目录引用可能是裸路径或 `file://` 引用 (子目录引用由本方法给出), 统一经 [resolveLocalFile]
     * 解析; 子项引用统一为 `file://` + 绝对路径 (与章节地址同形态, 播放器可直接使用)。
     */
    override fun listDirChildren(dirRef: String): List<DirEntry>? {
        val dir = resolveLocalFile(dirRef)
        return withReadableDir(dir.path) { readableDir ->
            val listed = File(readableDir)
            if (!listed.isDirectory) return@withReadableDir null
            listed.listFiles()?.map { child ->
                DirEntry(
                    name = child.name,
                    isDir = child.isDirectory,
                    ref = "file://" + File(dir.absolutePath, child.name).absolutePath,
                    size = if (child.isDirectory) 0L else child.length(),
                    lastModified = child.lastModified(),
                )
            }
        }
    }

    override fun openLocalFileRef(ref: String): InputStream? =
        runCatching { openReadableStream(resolveLocalFile(ref).path) }.getOrNull()

    override fun findSidecarRef(mediaRef: String, suffix: String): String? {
        val media = resolveLocalFile(mediaRef)
        val parent = media.parentFile ?: return null
        val baseName = media.name.substringBeforeLast('.')
        return withReadableDir(parent.path) { readableDir ->
            if (File(readableDir, "$baseName.$suffix").isFile) {
                "file://" + File(parent.absolutePath, "$baseName.$suffix").absolutePath
            } else {
                null
            }
        }
    }

    // 基类只做本地文件打开; 压缩包重新解包与 WebDav 下载回退在授权装饰器的统一入口里。
    override fun getBookInputStream(book: Book, parent: Job?): InputStream {
        // 流式打开 (不整书读入内存); 调用方负责 close。
        // 打开失败抛 okio IOException 族 (ENOENT 为 FileNotFoundException, 其余含权限不足为普通 IOException)。
        val path = localFilePathOf(book)
        // file: 引用经叶子读取原语 (子类在此取授权/协调); 其他引用直接按路径打开, 不进入本地授权层
        return if (book.bookUrl.startsWith("file:")) openReadableStream(path, parent) else openLocalFile(path)
    }

    /**
     * 本地书文件当前的读取路径: 引用取当前可用的那个 (引用失效时按文件名在书籍保存位置/导入目录找回,
     * 与桌面端 openLocalFile 同口径), 解析不到时按 bookUrl 原样给出, 由打开方按异常处理。
     *
     * 跨模块的读取路径入口: 授权装饰器与 [io.legado.app.model.fileBook.PdfRenderPort] 各端实现
     * 共用这一套路径解析, 不各自复制。
     */
    fun localFilePathOf(book: Book): String =
        LocalBookLocators.get().getReadableFileRef(book)
            ?: resolveLocalFile(book.bookUrl).path

    /**
     * 在本次叶子读取授权/协调内把书文件读成字节等结果 (如 EPUB 整份字节读取)。
     * 解析器不直接碰原始路径, 经此入口走本端授权的 [withReadableFile]。
     */
    fun <T> withBookFileAccess(book: Book, block: (readablePath: String) -> T): T =
        withReadableFile(localFilePathOf(book)) { block(it) }

    /** 按路径打开本地书文件流 (只做打开, 不另做定位)。 */
    internal fun openLocalFile(path: String): InputStream = File(path).inputStream()

    override fun getLastModified(book: Book): Result<Long> = runCatching {
        withReadableFile(localFilePathOf(book)) { File(it).lastModified() }
    }

    override fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        filter: ((String) -> Boolean)?,
    ): List<Book> = importFromArchive(archiveFileUri, saveFileName, null, filter)

    override fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        parent: kotlinx.coroutines.Job?,
        filter: ((String) -> Boolean)?,
    ): List<Book> {
        // native 端无 libarchive, 仅支持 zip/cbz (RemoteZipCore); rar/7z 抛异常
        val archiveFile = resolveLocalFile(archiveFileUri)
        if (!archiveFile.name.endsWith(".zip", true) && !archiveFile.name.endsWith(".cbz", true)) {
            throw NoStackTraceException("iOS/鸿蒙端仅支持 zip/cbz 压缩包导入, 不支持 ${archiveFile.name}")
        }
        // 仅读取压缩包字节期间持叶子读取协调, 读完立即退出: 后续解析、落盘与新书导入各自走独立叶子协调,
        // 避免源压缩包读协调与保存目录写协调/新书读协调嵌套
        val bytes = withReadableFile(archiveFile.path, parent) { File(it).readBytes() }
        val books = mutableListOf<Book>()
        val zip = RemoteZipCore(bytesRangedSource(bytes), archiveFile.name, bytes.size.toLong())
        try {
            for (meta in zip.ensureMeta().values) {
                val entry = meta.entry
                if (entry.name.endsWith("/")) continue
                if (filter != null && !filter(entry.name)) continue
                val entryName = saveFileName ?: entry.name.substringAfterLast('/')
                if (!FileBook.isBookFile(entryName) && !AppPattern.archiveFileRegex.matches(entryName)) continue
                parent?.ensureActive()
                val savedUri = saveBookFile(
                    zip.readDecompressed(meta).toInputStream(), entryName, parent,
                )
                val imported = importLocalFile(savedUri, parent).apply {
                    origin = "${BookType.localTag}::${archiveFile.name}"
                    addType(BookType.archive)
                    runBlocking(parent ?: kotlin.coroutines.EmptyCoroutineContext) {
                        AppDbProviders.get().bookDao.update(this@apply)
                    }
                }
                books.add(imported)
            }
        } finally {
            zip.close()
        }
        if (books.isEmpty()) {
            throw NoStackTraceException("压缩包内未找到支持的书籍文件")
        }
        return books
    }

    /**
     * 导入本地文件 (原 `FileBook.importLocalFile(FileDoc)`)。
     *
     * 判型 / 构造 Book / 落库在 [FileBookLocalImportShared] (四端唯一一份), 此处只取平台文件信息
     * 与压缩包能力 ([archiveHasBookFile])。
     */
    override fun importLocalFile(uriStr: String): Book = importLocalFile(uriStr, null)

    override suspend fun openTemporaryLocalFile(uriStr: String, parent: kotlinx.coroutines.Job?): Book {
        val file = resolveLocalFile(uriStr)
        val (size, lastModified) = withReadableFile(file.path, parent) { readablePath ->
            val source = File(readablePath)
            source.length() to source.lastModified()
        }
        return FileBookLocalImportShared.openTemporaryLocalFile(
            accessor = this,
            fileName = file.name,
            size = size,
            lastModified = lastModified,
            storedRef = "file://" + file.absolutePath,
        )
    }

    override suspend fun persistTransientBookIfNeeded(
        book: Book,
        parent: kotlinx.coroutines.Job?,
    ): Book {
        if (!TempBookPersistence.isStagedTemporary(book.bookUrl)) return book
        val src = resolveLocalFile(book.bookUrl)
        val fileName = book.originName.ifBlank { src.name }
        val durable = TempBookPersistence.persist(src.path, fileName, parent)
        val newRef = "file://" + File(durable).absolutePath
        return book.copy(bookUrl = newRef, origin = newRef)
    }

    override fun importLocalFile(uriStr: String, parent: kotlinx.coroutines.Job?): Book =
        runBlocking(parent ?: kotlin.coroutines.EmptyCoroutineContext) {
        val file = resolveLocalFile(uriStr)
        // 元数据读取走叶子读取原语; 书名/来源/落库引用始终取稳定 uriStr 与稳定 storedRef
        val (size, lastModified) = withReadableFile(file.path, parent) { readablePath ->
            val source = File(readablePath)
            source.length() to source.lastModified()
        }
        FileBookLocalImportShared.importLocalFile(
            accessor = this@NativeFileBookAccessor,
            ref = uriStr,
            fileName = file.name,
            size = size,
            lastModified = lastModified,
            storedRef = "file://" + file.absolutePath,
            archiveHasBookFile = { archiveHasBookFile(it, parent) },
            parent = parent,
        )
    }

    /**
     * 压缩包内是否含书籍文件: native 端无 libarchive, 只有 zip 解包器, 其余压缩包格式在此报明确异常
     * (不静默当作文本书导入)。cbz 已在判型里归为图片书, 不到此处。
     */
    private fun archiveHasBookFile(archiveRef: String, parent: Job? = null): Boolean {
        val archiveFile = resolveLocalFile(archiveRef)
        if (!archiveFile.name.endsWith(".zip", true)) {
            throw NoStackTraceException("iOS/鸿蒙端仅支持 zip/cbz 压缩包, 不支持 ${archiveFile.name}")
        }
        val bytes = withReadableFile(archiveFile.path, parent) { File(it).readBytes() }
        val zip = RemoteZipCore(bytesRangedSource(bytes), archiveFile.name, bytes.size.toLong())
        return try {
            zip.ensureMeta().values.any {
                !it.entry.name.endsWith("/") && FileBook.isBookFile(it.entry.name)
            }
        } finally {
            zip.close()
        }
    }

    override fun deleteBook(book: Book, deleteOriginal: Boolean) {
        // 与 app/desktop 同一口径: 章节缓存与封面在应用私有区, 删不掉不影响用户的源文件,
        // 尽力而为即可; 源文件删不掉则抛出原因, 由上层如实提示 (见 [deleteLocalFile])。
        ignoreError {
            BookStorageProviders.get().clearCache(book)
            book.coverUrl?.takeIf { it.isNotBlank() }?.let { File(it).delete() }
        }
        if (!deleteOriginal) return
        val ref = book.bookUrl
        if (ref.isBlank()) throw IOException("未能删除源文件: 书籍文件引用为空")
        // 只有 file: 本地引用才走源文件删除: 远端/WebDav URL 不进入删除原语或平台授权层
        if (!ref.startsWith("file:")) return
        // 与读取同一路径解析: 按 LocalBookLocators 找回可用源文件 (含容器路径变化后的定位)
        deleteLocalFile(localFilePathOf(book))
    }

    override suspend fun saveBookFile(
        str: String,
        fileName: String,
        source: BaseSource?
    ): String {
        // 网络 URL 走 AnalyzeUrlCore 取字节
        // (native 响应体本就整块进内存, getByteArrayAwait 与流式等价)
        if (str.startsWith(BookType.webDavTag)) {
            // webDav 整书下载与 "下载到本地" / "刷新远端更新" 链路共用同一流式入口
            // (见 [saveBookFileFromWebDav]; 旧实现直接内联 downloadTo, 两份等价实现归一)
            return saveBookFileFromWebDav(
                WebDav.fromPath(str.substring(BookType.webDavTag.length)), fileName
            )
        }
        val bytes = AnalyzeUrlCore(
            str, source = source, callTimeout = 0,
            coroutineContext = currentCoroutineContext()
        ).getByteArrayAwait()
        return saveBookFile(bytes.toInputStream(), fileName, currentCoroutineContext()[Job])
    }

    /**
     * 流式保存 WebDav 远端书籍文件 ("下载到本地" / "刷新远端更新" 链路)。
     *
     * native 端无 SAF: 交给既有的 [WebDav.downloadTo] (savedPath, replaceExisting)
     * 边下边写有效书籍保存目录下的 `{fileName}` (用户在"书籍保存位置"选定),
     * 不经中间字节数组中转 —— 峰值内存与文件大小无关。
     *
     * replaceExisting=true: 保持 [saveBookFile] (inputStream 重载) 的覆盖写语义
     * (downloadTo 在 replaceExisting=false 且文件已存在时直接返回, 不覆盖)。
     *
     * 传输中途失败 (含取消) 时目标名上不会留下半截书: downloadTo 边下边写的是目标同目录的
     * 临时件 (共享整份写入契约), 整份写完才改名就位 —— 目标要么是原有的完整内容, 要么是
     * 完整的新内容 (或不存在)。
     *
     * 异常口径与 app 端一致: 保存位置未设置时抛 [io.legado.app.exception.InvalidBooksDirException];
     * 已设置但写不进去 (目录被删/无写权限) 按 app 端文件路径分支的口径
     * 报 `SecurityException("请重新设置书籍保存位置\nPermission Denial\n$e")` (喂给
     * `Throwable.isSecurityException()` 的"去设置目录"出口), 其余异常 (含网络/传输) 照旧透传。
     *
     * 返回引用形式 (`file://` + 绝对路径) 与 [saveBookFile] (inputStream 重载) 一致。
     */
    override suspend fun saveBookFileFromWebDav(webDav: WebDav, fileName: String): String {
        val dir = bookSaveDir()
        val file = File("$dir/$fileName")
        // 分辨"保存位置不可用"与网络/传输异常: 前者按 app 端 FileBook.saveBookFile 文件路径分支的
        // 口径给出权限类提示, 后者原样透传 (与 desktop 端同一口径)。落盘要在目标目录里建临时件
        // 再改名, 所以探的是"能否在目标目录里建出临时件" (名字用共享契约生成, 探完即删);
        // 探目标文件本身会在下载失败时留下 0 字节的同名文件。
        val probe = File(atomicWriteTempPath(file.path))
        try {
            File(dir).mkdirs()
            FileSystem.SYSTEM.write(probe.path.toPath()) { }
        } catch (e: Exception) {
            throw SecurityException("请重新设置书籍保存位置\nPermission Denial\n$e").apply {
                addSuppressed(e)
            }
        } finally {
            probe.delete()
        }
        val tempPath = atomicWriteTempPath(file.path)
        val temp = File(tempPath)
        // 本请求 Job 是父门: 下载后的正式落位 (复制 + 最终替换) 核同一真实父, 已撤销不得动正式件
        val parent = currentCoroutineContext()[Job]
        try {
            // 先下到同目录临时件 (下载内部逐块核父), 完整后再原子替换正式名
            webDav.downloadTo(tempPath, true)
            parent?.ensureActive()
            BackupFileOps.copyFile(tempPath, file.path, parent)
        } finally {
            ignoreError { temp.delete() }
        }
        return "file://" + file.absolutePath
    }

    override fun saveBookFile(
        inputStream: InputStream,
        fileName: String,
        parent: Job?,
    ): String {
        // native 端无 SAF, 写入有效书籍保存目录 (用户在"书籍保存位置"选定;
        // app 端走 defaultBookTreeUri + DocumentFile; 未设置时 requireBookSaveDir 抛异常,
        // 由调用链既有的"去设置目录"出口拉起目录选择器)
        //
        // 异常口径与 app 端 FileBook.saveBookFile 文件路径分支逐字一致: 写不进去 (目录被删/
        // 无写权限/磁盘满) 转 `SecurityException("请重新设置书籍保存位置\nPermission Denial\n$e")`,
        // 让 `Throwable.isSecurityException()` 的调用方拉起"去设置目录"出口。
        // 具体写入与安全作用域/协调由叶子原语 [writeBookAtomically] 完成并返回稳定引用;
        // 每条退出路径都先按保存入口契约关闭输入 (真实流 close 后再 read 会抛 Stream closed)
        return try {
            writeBookAtomically(fileName, inputStream, parent)
        } finally {
            inputStream.close()
        }
    }

    override fun analyzeNameAuthor(fileName: String): Pair<String, String> {
        // 与 desktop 一致: 委托下沉的 BookNameAuthorAnalyzer, importFileNameJs 读同一 PreferKey
        val importFileNameJs = runCatching {
            PreferenceProviders.get().getString(PreferKey.bookImportFileName)
        }.getOrNull()
        return BookNameAuthorAnalyzer.analyzeNameAuthor(fileName, importFileNameJs)
    }

    override fun getUrlSuffix(name: String): String = io.legado.app.utils.getUrlSuffix(name, null)

    /** 把 [ByteArray] 包装为 [RangedSource] (供 RemoteZipCore 就地解析内存 zip)。 */
    private fun bytesRangedSource(bytes: ByteArray) = RangedSource { offset, length, _, _ ->
        val start = offset.toInt().coerceAtLeast(0)
        val end = (start + length).coerceAtMost(bytes.size)
        if (start >= end) ByteArray(0) else bytes.copyOfRange(start, end)
    }

}

/** 解析 bookUrl 为 [File] (与 NativeLocalBookLocator.parseLocalPath 剥离规则一致)。 */
internal fun resolveLocalFile(bookUrl: String): File {
    val path = when {
        bookUrl.startsWith("file:") -> {
            val afterScheme = bookUrl.substringAfter("file://")
            val slashIdx = afterScheme.indexOf('/')
            if (slashIdx > 0) afterScheme.substring(slashIdx) else afterScheme
        }
        else -> bookUrl
    }
    return File(path)
}


/**
 * iOS/鸿蒙宿主启动早期注册 [FileBookProviders] (两端共用)。
 *
 * 须在 BookStorage/LocalBookLocator/BitmapProviders 之后 (EpubFile 解析/封面依赖),
 * 任何 FileBook/EpubFile 调用之前。
 */
fun registerNativeFileBookAccessor() {
    FileBookProviders.register(NativeFileBookAccessor())
    // CbzFile 读 cbz 容器走工厂 (与 app/桌面同模式); native 实现用 commonMain RemoteZipCore
    // 做纯 Kotlin zip 解析。必须与 FileBookProviders 同时就绪: 否则打开 cbz 书时
    // ZipFileWrapperFactoryProviders.get() 抛未注册异常
    ZipFileWrapperFactoryProviders.register(NativeZipFileWrapperFactory())
}
