package io.legado.app.model.fileBook

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.legado.app.App
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.exception.InvalidBooksDirException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.copyToFileAtomically
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.addType
import io.legado.app.help.writeBytesAtomically
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isPdf
import io.legado.app.help.config.AppConfig
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.androidAppString
import io.legado.app.help.i18n.appString
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.fileBook.FileBookAccessorImpl.importLocalFile
import io.legado.app.model.fileBook.FileBookAccessorImpl.saveBookFile
import io.legado.app.utils.ArchiveUtils
import io.legado.app.utils.FileDoc
import io.legado.app.utils.FileUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.UrlUtil
import io.legado.app.utils.atomicWriteTempPath
import io.legado.app.utils.createFileIfNotExist
import io.legado.app.utils.delete
import io.legado.app.utils.externalFiles
import io.legado.app.utils.find
import io.legado.app.utils.getFile
import io.legado.app.utils.ignoreError
import io.legado.app.utils.inputStream
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.list
import io.legado.app.utils.openInputStream
import io.legado.app.utils.openOutputStream
import io.legado.app.utils.parseToUri
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * [FileBookAccessor] 的 Android 实现。
 *
 * 原 app 端 `object FileBook` / `interface BaseFileBook` 的重 Android 依赖逻辑
 * (android.net.Uri / DocumentFile / FileDoc / ArchiveUtils / AnalyzeUrl / WebDav /
 * RemoteBook / appCtx / FileUtils 等)
 * 全部集中在本文件, 由 [FileBookAccessor] 接口暴露给 shared/commonMain 调用。
 *
 * # 与 shared/commonMain 的关系
 * - [FileBook] (shared) 的平台专属方法 (importFromArchive / importLocalFile /
 *   saveBookFile / analyzeNameAuthor 等) 委托
 *   [FileBookProviders.get()], 最终走到本实现。
 * - [BaseFileBook] (shared) 的 getBookInputStream / getLastModified 默认实现
 *   (原 app 端接口默认方法) 在本实现以 override 形式提供, 供 shared 端经
 *   accessor 调用; app 端调用方仍可通过 [BaseFileBookExt] 扩展函数访问
 *   (扩展委托本 accessor, 行为一致)。
 *
 * # Uri ↔ String 转换
 * accessor 接口约定 Uri 以 String (Uri.toString()) 传递, 本实现内部用
 * [Uri.parse] / [toString] 转换, 行为与原 app 端直接传 Uri 完全一致。
 *
 * # RemoteBook 拍平
 * 远程书导入的编排 ([FileBookRemoteImportShared]) 原接收
 * [io.legado.app.model.remote.RemoteBook] (依赖 appDb 构造, 未下沉), 进共享层前
 * 拍平为 name/path/size/lastModify 基本类型参数, 不重建 RemoteBook。
 *
 * 注册时机: App.onCreate 经 [registerAndroidFileBookProviders]。
 * 模式参考 [io.legado.app.model.webBook.WebBookProvidersImpl] /
 * [io.legado.app.model.AudioPlayProvidersImpl]。
 */
object FileBookAccessorImpl : FileBookAccessor {

    /** SAF 保存位置下 WebDav 下载的中转目录名 (`{cacheDir}/webDav`, 临时文件用后即删)。 */
    private const val WEB_DAV_TEMP_DIR = "webDav"

    // ---------- BaseFileBook 默认实现 ----------

    /**
     * 获取书籍输入流 (原 BaseFileBook.getBookInputStream 默认实现)。
     *
     * 走 Uri.inputStream(appCtx), 失败回退 importFromArchive / downloadRemoteBook。
     */
    override fun getBookInputStream(book: Book, parent: Job?): InputStream =
        openBookInputStreamWithFallbacks(
            book = book,
            parent = parent,
            openLocal = { b ->
                val ref = LocalBookLocators.get().getReadableFileRef(b) ?: b.bookUrl
                ref.parseToUri().inputStream(App.instance).getOrThrow()
            },
        )

    /** 获取书籍文件最后修改时间 (原 BaseFileBook.getLastModified 默认实现)。 */
    override fun getLastModified(book: Book): Result<Long> {
        return kotlin.runCatching {
            val uri = book.bookUrl.toUri()
            if (uri.isContentScheme()) {
                return@runCatching androidx.documentfile.provider.DocumentFile
                    .fromSingleUri(App.instance, uri)!!.lastModified()
            }
            val file = File(uri.path!!)
            if (file.exists()) {
                return@runCatching file.lastModified()
            }
            throw FileNotFoundException("${uri.path} 文件不存在")
        }
    }

    // ---------- FileBook 平台专属方法 ----------

    /** 获取书籍对应的文件解析器 (原 `Book.getHandler()`)。 */
    override fun getHandler(book: Book): BaseFileBook {
        val originName = book.originName.lowercase(Locale.getDefault())
        return when {
            book.isPdf -> PdfFileShared
            book.isEpub -> EpubFile
            book.isLocal && (originName.endsWith(".cbz") || originName.endsWith(".zip") && book.isImage) -> CbzFile
            else -> TextFile
        }
    }

    /**
     * 目录书章节遍历: 列 SAF 目录一级子项。
     *
     * 根是用户选的树 URI, 子目录是 `buildDocumentUriUsingTree` 给出的文档 URI; 两者都能用
     * `getDocumentId + buildChildDocumentsUriUsingTree` 继续列举 (见 `FileDocIo.list`)。
     */
    override fun listDirChildren(dirRef: String): List<DirEntry>? {
        val doc = dirDoc(dirRef) ?: return null
        if (!doc.isDir) return null
        return doc.list()?.map { child ->
            DirEntry(
                name = child.name,
                isDir = child.isDir,
                ref = child.uri.toString(),
                size = child.size,
                lastModified = child.lastModified,
            )
        }
    }

    /** 目录显示名取目录自身的 display name (document id 对客户端不透明, 不得拆段作目录名)。 */
    override fun dirDisplayName(dirRef: String): String? =
        dirDoc(dirRef)?.name?.takeIf { it.isNotBlank() }

    override fun openLocalFileRef(ref: String): InputStream? =
        FileDoc.fromUri(ref.toUri(), false).openInputStream().getOrNull()

    /**
     * 同目录侧车 (如 .lrc): SAF 侧按官方文档路径取父目录再列同级; 普通路径直接拼同级文件名。
     *
     * 单文档选出的引用不在任何树内, 官方路径接口给不出父目录, 返回 null (不拆 document id 伪造父 URI)。
     */
    override fun findSidecarRef(mediaRef: String, suffix: String): String? {
        val uri = mediaRef.toUri()
        if (!uri.isContentScheme()) {
            val media = File(uri.path ?: return null)
            val sibling = File(
                media.parentFile ?: return null,
                "${media.nameWithoutExtension}.$suffix",
            )
            return sibling.takeIf { it.isFile }?.let { Uri.fromFile(it).toString() }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val pathIds = try {
            DocumentsContract.findDocumentPath(App.instance.contentResolver, uri)?.path
        } catch (_: FileNotFoundException) {
            return null
        } ?: return null
        if (pathIds.size < 2) return null
        val parentId = pathIds[pathIds.size - 2]
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(uri, parentId)
        // 目标名取 display name (COLUMN_DISPLAY_NAME); document id 只用于构建文档 URI
        val mediaName = FileDoc.fromUri(uri, false).name.takeIf { it.isNotBlank() } ?: return null
        val targetName = "${mediaName.substringBeforeLast('.')}.$suffix"
        val siblings = runCatching {
            dirDoc(parentUri.toString())?.list()
        }.getOrNull() ?: return null
        return siblings.firstOrNull { !it.isDir && it.name.equals(targetName, ignoreCase = true) }
            ?.uri?.toString()
    }

    /**
     * 目录引用 → FileDoc: 树 URI 走 [FileDoc.fromDir] (AndroidX 只认树根);
     * `.../document/<id>` 子目录必须按单文档打开并保留自身 document id 与真实目录标志,
     * 否则会退回树根、列成根目录内容。
     */
    private fun dirDoc(dirRef: String): FileDoc? {
        val uri = dirRef.toUri()
        if (uri.isContentScheme() && uri.pathSegments.any { it == "document" }) {
            return DocumentFile.fromSingleUri(App.instance, uri)?.let { FileDoc.fromDocumentFile(it) }
        }
        return FileDoc.fromDir(uri)
    }

    /** 导入压缩包内的书籍 (原 `FileBook.importFromArchive`)。Uri 传 String 形式。 */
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
    ): List<Book> = importFromArchive(archiveFileUri, saveFileName, parent, filter, null)

    /**
     * 带逐条写盘钩子的归档导入 (仅本地导入传钩子; 重新解包恢复走四参重载, hook=null)。
     *
     * SAF 的 `saveBookFile` 用 `findFile(name) ?: createFile(name)` 决定目标, 目标 doc 在包内第一条
     * 落盘前尚不存在, filter 阶段取不到它的 Content URI。这里在每条保存前把保存 API 同一规则解析到的
     * 目标引用交给钩子, 保存后把实际返回的引用也交给钩子 —— 同一请求内第二条落到同一目标时, 钩子
     * 能在覆盖之前拒绝, 不依赖"前一条是否已落库"的时机。
     */
    override fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        parent: kotlinx.coroutines.Job?,
        filter: ((String) -> Boolean)?,
        hook: FileBookAccessor.ArchiveSaveHook?,
    ): List<Book> {
        val archiveFileDoc = FileDoc.fromUri(archiveFileUri.toUri(), false)
        val workPath = ArchiveUtils.TEMP_PATH + "/filebook-" + java.util.UUID.randomUUID()
        try {
        val files = ArchiveUtils.deCompress(archiveFileDoc, workPath, filter)
        if (files.isEmpty()) {
            throw NoStackTraceException(appString(AppStringKey.unsupport_archivefile_entry))
        }
        return files.map {
            parent?.ensureActive()
            val targetName = saveFileName ?: it.name
            val savedRef = if (hook == null) {
                saveBookFile(FileInputStream(it), targetName, parent)
            } else {
                // 写前: 保存 API 同一树根/同名解析得到的实际目标 (将新建时为 null)
                hook.beforeSave(targetName, bookFileRef(targetName))
                // 写后: 实际返回的存储引用交给钩子做请求内目标跟踪
                saveBookFile(FileInputStream(it), targetName, parent).also { savedUri ->
                    hook.afterSave(targetName, savedUri)
                }
            }
            importLocalFile(savedRef, parent).apply {
                //附加压缩包名称 以便解压文件被删后再解压
                origin = "${BookType.localTag}::${archiveFileDoc.name}"
                addType(BookType.archive)
                save()
            }
        }
        } finally {
            ignoreError { File(workPath).deleteRecursively() }
        }
    }

    /** 导入本地文件 (原 `FileBook.importLocalFile(Uri)`)。Uri 传 String 形式。 */
    override fun importLocalFile(uriStr: String): Book = importLocalFile(uriStr, null)

    override suspend fun openTemporaryLocalFile(uriStr: String, parent: Job?): Book {
        val fileDoc = FileDoc.fromUri(uriStr.toUri(), false)
        return FileBookLocalImportShared.openTemporaryLocalFile(
            accessor = this,
            fileName = fileDoc.name,
            size = fileDoc.size,
            lastModified = fileDoc.lastModified,
            storedRef = fileDoc.uri.toString(),
        )
    }

    override suspend fun persistTransientBookIfNeeded(book: Book, parent: Job?): Book {
        val needsPersist = when {
            TempBookPersistence.isStagedTemporary(book.bookUrl) -> true
            book.bookUrl.isContentScheme() -> {
                val uri = book.bookUrl.toUri()
                val cr = App.instance.contentResolver
                val alreadyPersisted = cr.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission
                }
                if (alreadyPersisted) {
                    false
                } else {
                    try {
                        cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        false
                    } catch (_: SecurityException) {
                        true
                    }
                }
            }
            else -> false
        }
        if (!needsPersist) return book

        val srcDoc = FileDoc.fromUri(book.bookUrl.toUri(), false)
        val fileName = book.originName.ifBlank { srcDoc.name }
        val newRef = if (!AppConfig.defaultBookTreeUri.isNullOrBlank()) {
            try {
                FileBookRemoteImportShared.requireNoDuplicateBeforeSave(fileName)
                srcDoc.openInputStream().getOrThrow().use { input ->
                    saveBookFile(input, fileName, parent)
                }
            } catch (_: InvalidBooksDirException) {
                persistStreamToPrivateDir(srcDoc, fileName, parent)
            } catch (_: SecurityException) {
                persistStreamToPrivateDir(srcDoc, fileName, parent)
            }
        } else {
            persistStreamToPrivateDir(srcDoc, fileName, parent)
        }
        return book.copy(bookUrl = newRef, origin = newRef)
    }

    private fun persistStreamToPrivateDir(srcDoc: FileDoc, fileName: String, parent: Job?): String {
        val target = TempBookPersistence.newPersistentTargetPath(fileName)
        srcDoc.openInputStream().getOrThrow().use { input ->
            copyToFileAtomically(target, input, parent)
        }
        return Uri.fromFile(File(target)).toString()
    }

    override fun importLocalFile(uriStr: String, parent: kotlinx.coroutines.Job?): Book {
        return importLocalFile(FileDoc.fromUri(uriStr.toUri(), false), parent)
    }

    /**
     * 导入本地文件 (原 `FileBook.importLocalFile(FileDoc)`)。
     *
     * 判型 / 构造 Book / 落库在 [FileBookLocalImportShared] (四端唯一一份), 此处只取平台文件信息。
     * 压缩包判据 [ArchiveUtils.getArchiveFilesName] 必须带 filter: 该原语 filter 为 null 时恒返回
     * 空列表 (原版同款语义), 不传 filter 会让"压缩包含书籍文件"这条分支永远走不到。
     */
    private fun importLocalFile(fileDoc: FileDoc, parent: kotlinx.coroutines.Job?): Book =
        runBlocking(parent ?: kotlin.coroutines.EmptyCoroutineContext) {
        FileBookLocalImportShared.importLocalFile(
            accessor = this@FileBookAccessorImpl,
            ref = fileDoc.uri.toString(),
            fileName = fileDoc.name,
            size = fileDoc.size,
            lastModified = fileDoc.lastModified,
            storedRef = fileDoc.uri.toString(),
            archiveHasBookFile = { ref ->
                ArchiveUtils.getArchiveFilesName(ref.toUri()) { isBookFile(it) }.isNotEmpty()
            },
            parent = parent,
        )
    }

    /**
     * 删除书籍 (原 `FileBook.deleteBook`)。
     *
     * 章节缓存与封面在应用私有区, 删不掉不影响用户的源文件, 尽力而为即可;
     * 源文件删不掉则抛出原因 —— 库里记录已删、文件还在磁盘上, 上层据此提示书名与原因。
     * 源文件本就不在时删除意图已达成, 不抛。
     */
    override fun deleteBook(book: Book, deleteOriginal: Boolean) {
        ignoreError {
            BookHelp.clearCache(book)
            if (!book.coverUrl.isNullOrEmpty()) {
                FileUtils.delete(book.coverUrl!!)
            }
        }
        if (!deleteOriginal) return
        if (book.bookUrl.isContentScheme()) {
            deleteSourceDocument(book)
        } else {
            deleteSourceFile(book)
        }
    }

    /**
     * 删除 content scheme (SAF) 源文件。
     *
     * [androidx.documentfile.provider.DocumentFile.delete] 把失败与异常一律折成 false, 故删不掉时
     * 再看目标是否还在: 不在说明删除已达成, 还在则如实报错。
     */
    private fun deleteSourceDocument(book: Book) {
        val uri = book.bookUrl.toUri()
        if (FileDoc.fromUri(uri, false).asDocumentFile()?.delete() == true) return
        if (sourceDocumentGone(uri)) return
        throw IOException("未能删除源文件: $uri")
    }

    /**
     * content scheme 目标是否已不在 (删除意图已达成)。
     *
     * 只有解析器明确答"没有这个文档"才算: 文档不在时返回空结果或报 [FileNotFoundException];
     * 拿不到结果 (返回 null) 与已无访问权限都不算 —— 授权失效时抛 [SecurityException] 让上层如实提示。
     * 判定不用 `DocumentFile.exists()`: 它把查询异常吞成 false, 分不出"文件不在"与"没有访问权限",
     * 会把授权失效当成已删除。
     */
    private fun sourceDocumentGone(uri: Uri): Boolean = try {
        App.instance.contentResolver
            .query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.count == 0 } ?: false
    } catch (_: FileNotFoundException) {
        true
    } catch (e: SecurityException) {
        throw SecurityException("没有访问权限: $uri", e)
    }

    /**
     * 删除文件路径源文件 (bookUrl 可能带 `file://` 前缀, 解析成真实路径再删)。
     *
     * 引用为空或解析结果落在文件系统根目录时拒绝删除: 空引用不指向任何文件 (定位器把它解析成
     * 进程工作目录), 根目录的删除是递归的 —— 两者都不是这本书的源文件。
     */
    private fun deleteSourceFile(book: Book) {
        val locator = LocalBookLocators.get()
        val ref = book.bookUrl
        val path = if (ref.isBlank()) "" else (locator.getLocalPath(book) ?: ref)
        // 已删除的书不留路径记忆 (解析会写回缓存)
        locator.removeLocalPathCache(book)
        if (path.isBlank()) throw IOException("未能删除源文件: 书籍文件引用为空")
        if (isFileSystemRoot(path)) throw IOException("未能删除源文件: $path 是文件系统根目录")
        if (FileUtils.delete(path)) return
        if (File(path).exists()) throw IOException("未能删除源文件: $path")
    }

    /** [path] 是否文件系统根目录 (`/` 这类没有父目录的路径): 对它的删除会波及整盘。 */
    private fun isFileSystemRoot(path: String): Boolean {
        val file = File(path)
        return runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile).parentFile == null
    }

    /**
     * 下载并保存在线文件 (原 `FileBook.saveBookFile(str, fileName, source)`)。
     * 原 Uri 返回值改为 String (uri.toString())。
     */
    @Throws(SecurityException::class)
    override suspend fun saveBookFile(
        str: String,
        fileName: String,
        source: BaseSource?
    ): String {
        AppConfig.defaultBookTreeUri ?: throw InvalidBooksDirException(
            androidAppString("no_books_dir")
        )
        val inputStream = if (!str.startsWith(BookType.webDavTag)) AnalyzeUrl(
            str, source = source, callTimeout = 0, coroutineContext = currentCoroutineContext()
        ).getInputStreamAwait()
        else WebDav.fromPath(str.substring(BookType.webDavTag.length)).downloadInputStream()
        // 物化归本请求: 进入正式提交前核父资格, 取消不再把整份字节搬进正式目标
        return saveBookFile(inputStream, fileName, currentCoroutineContext()[Job])
    }

    /**
     * 保存输入流到文件 (原 `FileBook.saveBookFile(inputStream, fileName)`)。
     * 原 Uri 返回值改为 String (uri.toString())。
     */
    @Throws(SecurityException::class)
    override fun saveBookFile(
        inputStream: InputStream,
        fileName: String,
        parent: Job?
    ): String {
        inputStream.use { input ->
            val treeUri = AppConfig.defaultBookTreeUri?.toUri() ?: throw InvalidBooksDirException(
                androidAppString("no_books_dir")
            )
            // 整份先落到本请求独占的暂存件 (随机唯一名): 网络/读取中途的真实 IO 失败
            // 只伤暂存件, 正式件不动 (原版直写正式件会留半本并损坏同名件 —— 既定根治)
            val staged = File(
                atomicWriteTempPath(File(File(App.instance.cacheDir, "bookSaveStage").apply { mkdirs() }, fileName).absolutePath)
            )
            try {
                // 先真实完整物化输入到暂存件, 再触碰正式目标。
                // 分块拷贝并在每块前核父资格: 请求撤销时不再继续搬字节 (不必等整份拷完)
                parent?.ensureActive()
                FileOutputStream(staged).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        parent?.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
                // 进入正式提交 (创建/覆盖正式目标) 之前最后核一次资格:
                // 已撤销的请求不得再动正式件 (暂存件随后在 finally 里删掉)
                parent?.ensureActive()
                return if (treeUri.isContentScheme()) {
                    val doc = kotlin.runCatching {
                        FileDoc.fromDir(treeUri).createFileIfNotExist(
                            fileName, mimeType = FileUtils.getMimeType(fileName)
                        )
                    }.getOrElse {
                        throw SecurityException("请重新设置书籍保存位置" +"\n" + "Permission Denial")
                    }
                    // SAF 按真实能力处理 (平台未承诺原引用上的原子覆盖, rename 换 documentId 会
                    // 破坏既有书籍/阅读引用, 不做): 输入已整份就绪, 这里只剩本地→provider 的
                    // 短拷贝; 拷贝失败的原始 IO 错误原样抛出, 不包装不伪称原子
                    doc.openOutputStream().getOrThrow().use { oStream ->
                        staged.inputStream().use { it.copyTo(oStream) }
                    }
                    doc.uri.toString()
                } else {
                    val treeFile = File(treeUri.path!!)
                    // 目录可用性先行探测 (建临时件, 探完即删): 失败 = 目录不可用, 按既有权限类
                    // 口径提示; 真实写入走整份临时件 + 原子改名就位, 其余 IO 错误原样透传,
                    // 不一律包装成目录权限失败
                    val probe = File(atomicWriteTempPath(treeFile.getFile(fileName).absolutePath))
                    try {
                        FileOutputStream(probe).close()
                    } catch (e: Exception) {
                        throw SecurityException("请重新设置书籍保存位置" +"\n" + "Permission Denial" +"\n" + e).apply {
                            addSuppressed(e)
                        }
                    } finally {
                        probe.delete()
                    }
                    val file = treeFile.getFile(fileName)
                    // 原语只用不夺取输入流所有权: 本流由调用点 use 收口, 不留活 FD
                    staged.inputStream().use { copyToFileAtomically(file.path, it, parent) }
                    Uri.fromFile(file).toString()
                }
            } finally {
                staged.delete()
            }
        }
    }    /**
     * 保存本地文件路径到书籍文件 (BookController.addLocalBook web API 下沉用)。
     *
     * 对应原 app 端 `FileBook.saveBookFile(File(fileData).inputStream(), fileName)`,
     * fileData 为 web 上传临时文件路径。内部委托 [saveBookFile] (inputStream 重载),
     * 行为与原 app 端 BookController.addLocalBook 完全一致。
     */
    @Throws(SecurityException::class)
    override fun saveBookFileFromPath(filePath: String, fileName: String): String =
        saveBookFile(File(filePath).inputStream(), fileName)

    /**
     * 流式保存 WebDav 远端书籍文件 ("下载到本地" / "刷新远端更新" 链路)。
     *
     * 复用既有的 [WebDav.downloadTo] (savedPath, replaceExisting) 边下边写, 不再经
     * `saveBookFile(inputStream, fileName)` 的 Stream→Stream 拷贝 (该重载本身已是流式,
     * 但无法直写文件路径)。
     *
     * 两种保存位置的处理:
     * - **非 SAF (文件路径)**: downloadTo 落盘到 `{defaultBookTreeDir}/{fileName}` (写入期间是目标
     *   同目录的临时件, 整份写完才就位, 失败时目标名上依旧是原有完整内容, 不会留下半截书);
     * - **SAF (`content://`)**: downloadTo 只能按文件路径写, 故先流式下到 `cacheDir/webDav` 下的
     *   临时文件, 再复用 [saveBookFile] (inputStream 重载) 的既有权通道拷进 SAF 文档
     *   (仍是流式, 内存有界; 临时文件无论成败都删)。
     * 返回引用形式与 [saveBookFile] (inputStream 重载) 完全一致 (content:// 或 file://)。
     *
     * 异常口径: 保存位置不可用 (目录被删/无写权限) 按 `saveBookFile(inputStream)` 文件路径分支的
     * 口径报权限类提示 (`SecurityException("请重新设置书籍保存位置\nPermission Denial\n$e")`),
     * 其余异常照旧透传。
     */
    @Throws(SecurityException::class)
    override suspend fun saveBookFileFromWebDav(webDav: WebDav, fileName: String): String {
        val treeUri = AppConfig.defaultBookTreeUri?.toUri() ?: throw InvalidBooksDirException(
            androidAppString("no_books_dir")
        )
        if (!treeUri.isContentScheme()) {
            val file = File(treeUri.path!!).getFile(fileName)
            // 分辨"保存位置不可用"与网络/传输异常: 前者按 `saveBookFile(inputStream)` 文件路径分支
            // 的口径给出权限类提示, 后者原样透传。落盘要在目标目录里建临时件再改名,
            // 所以探的是"能否在目标目录里建出临时件" (名字用共享契约生成, 探完即删);
            // 探目标文件本身会在下载失败时留下 0 字节的同名文件。
            val probe = File(atomicWriteTempPath(file.absolutePath))
            try {
                FileOutputStream(probe).close()
            } catch (e: Exception) {
                throw SecurityException("请重新设置书籍保存位置\nPermission Denial\n$e").apply {
                    addSuppressed(e)
                }
            } finally {
                probe.delete()
            }
            webDav.downloadTo(file.absolutePath, true)
            return Uri.fromFile(file).toString()
        }
        // SAF: downloadTo 写不了 content:// 文档, 先流式下到缓存临时文件再交给 SAF 通道拷入
        // 中转件按本请求独占 (随机唯一名): 两条同名/同书下载交错时, A 的 finally 只清 A 的份,
        // 不会删掉 B 已下载、尚待拷进 SAF 的那份; 正式文件名/同名覆盖合同仍由
        // saveBookFile(inputStream) 按 fileName 承担
        val tempFile = File(
            File(App.instance.cacheDir, WEB_DAV_TEMP_DIR).apply { mkdirs() },
            atomicWriteTempPath(fileName),
        )
        try {
            webDav.downloadTo(tempFile.absolutePath, true)
            return saveBookFile(tempFile.inputStream(), fileName, currentCoroutineContext()[Job])
        } finally {
            ignoreError { tempFile.delete() }
        }
    }

    /**
     * 保存文件名 → 现有/可预测书籍引用 (写前判重用, 不创建、不截断文件)。
     * 非 SAF 的目标路径可直接拼出; SAF 只有"确定没有同名文档"才返回 null (调用方改用落盘文件名的
     * name+author 键预检)。查找/权限/Provider 异常原样上抛, 不折叠成 null —— 否则写前判重的
     * bookUrl 键会被绕过, 落盘可能先覆盖已上架书籍的目标。
     */
    override fun bookFileRef(fileName: String): String? {
        val treeUri = AppConfig.defaultBookTreeUri?.toUri() ?: return null
        if (!treeUri.isContentScheme()) {
            return Uri.fromFile(File(treeUri.path!!).getFile(fileName)).toString()
        }
        // 只查树根一级, 与 saveBookFile 的 createFileIfNotExist 查找范围一致;
        // 查询异常 (权限/Provider) 由 list 原样上抛, 不在这里吞掉
        return FileDoc.fromDir(treeUri).find(fileName)?.uri?.toString()
    }

    /**
     * SAF: 同一文档的 tree/非 tree content URI 归一到 authority + documentId (其它引用原样)。
     * 保存返回的 URI 形态由 Provider 决定 (`/document/<id>`), 查找构造的是
     * `/tree/<treeId>/document/<id>`, 两者字符串不同但 `getDocumentId` 一致。
     */
    override fun bookRefIdentity(ref: String): String {
        val uri = ref.toUri()
        if (!uri.isContentScheme()) return ref
        return "${uri.authority}#${DocumentsContract.getDocumentId(uri)}"
    }

    /** 获取封面缓存路径 (原 `FileBook.getCoverPath`)。 */
    override fun getCoverPath(bookUrl: String): String =
        FileUtils.getPath(
            App.instance.externalFiles,
            "covers",
            "${MD5Utils.md5Encode16(bookUrl)}.jpg"
        )

    /**
     * 媒体封面: 内嵌封面优先, 无内嵌时视频取首帧 (音频无内嵌则无封面)。
     * 取到图直接压成 JPEG 写入封面缓存, 封面目录不存在时先建。
     */
    override fun extractMediaCover(fileRef: String, destPath: String): Boolean {
        val uri = fileRef.toUri()
        return extractCover(destPath) { retriever ->
            if (uri.isContentScheme()) {
                retriever.setDataSource(App.instance, uri)
            } else {
                retriever.setDataSource(uri.path!!)
            }
        }
    }

    /**
     * 远端媒体封面: 平台读取器直接吃"URL + 请求头", 按需区间拉取 (视频取首帧只需头部与帧数据)。
     * 各平台 SDK 对 URL 入口的支持差异见 [FileBookAccessor.extractRemoteMediaCover]。
     */
    override fun extractRemoteMediaCover(
        url: String,
        headers: Map<String, String>,
        destPath: String,
    ): Boolean = extractCover(destPath) { retriever ->
        retriever.setDataSource(url, headers)
    }

    /**
     * 内嵌封面优先, 无内嵌时视频取首帧 (音频没有视频轨, 首帧为 null); 取到图压成 JPEG 写入封面缓存。
     */
    private fun extractCover(
        destPath: String,
        setup: (MediaMetadataRetriever) -> Unit,
    ): Boolean {
        val retriever = MediaMetadataRetriever()
        var bitmap: Bitmap? = null
        return try {
            setup(retriever)
            // 内嵌封面解码失败 (= 该容器没有可解码封面) 时回落首帧
            bitmap = retriever.embeddedPicture?.let {
                BitmapFactory.decodeByteArray(it, 0, it.size)
            } ?: retriever.frameAtTime
            val decoded = bitmap ?: return false
            val jpeg = ByteArrayOutputStream()
            decoded.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)
            writeBytesAtomically(destPath, jpeg.toByteArray())
        } catch (e: Exception) {
            false
        } finally {
            ignoreError { retriever.release() }
            bitmap?.recycle()
        }
    }

    /** 从文件名分析书名与作者 (原 `FileBook.analyzeNameAuthor`, 纯逻辑已下沉 [BookNameAuthorAnalyzer])。 */
    override fun analyzeNameAuthor(fileName: String): Pair<String, String> =
        BookNameAuthorAnalyzer.analyzeNameAuthor(fileName, AppConfig.bookImportFileName)

    /** 获取合法的文件后缀 (对应 `UrlUtil.getSuffix(name)`)。 */
    override fun getUrlSuffix(name: String): String = UrlUtil.getSuffix(name)

    /** 保存引用 → bookUrl 存储引用 (非 SAF 的 file:// 去前缀, 原版 FileDoc 语义)。 */
    override fun normalizeBookRef(uriStr: String): String =
        FileDoc.fromUri(uriStr.toUri(), false).toString()

    /** 判断是否为支持的书籍文件 (原 `FileBook.isBookFile`)。 */
    private fun isBookFile(fileName: String): Boolean =
        AppPattern.bookFileRegex.matches(fileName)

}

/**
 * 安卓宿主启动早期注册 FileBook 平台 provider。
 *
 * 调用时机: App.onCreate, 在 [registerAndroidWebBookProviders] 之后
 * (FileBookAccessorImpl 依赖 appDb / BookHelp 等, 这些在 WebBookProviders
 * 注册后可用)。注册后 shared/commonMain 的 [FileBook]
 * object 才能经 [FileBookProviders.get] 调到本实现。
 *
 * 模式参考 [registerAndroidWebBookProviders] / [registerAndroidAudioPlayProviders]。
 */
fun registerAndroidFileBookProviders() {
    FileBookProviders.register(FileBookAccessorImpl)
}
