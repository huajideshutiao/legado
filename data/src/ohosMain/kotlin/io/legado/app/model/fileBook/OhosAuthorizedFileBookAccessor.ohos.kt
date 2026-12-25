package io.legado.app.model.fileBook

import io.legado.app.constant.BookType
import io.legado.app.constant.DirUsage
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.effectiveBookSaveDir
import io.legado.app.help.book.requireBookSaveDir
import io.legado.app.help.file.OhosDirAuthorizations
import io.legado.app.lib.webdav.WebDav
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.utils.KS_JSON
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import io.legado.app.utils.ensureParentDirectory
import io.legado.app.utils.inputStream
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.Job
import kotlinx.atomicfu.locks.synchronized

/**
 * 系统投递文件的一次性读许可登记 (仅进程内, 不写持久授权表)。
 *
 * 文件关联投递进来的文件带的是系统给的**临时读许可**: 未持久化, 无法 activatePermission,
 * 退到后台后失效。本表只记录"这些路径在本次进程内可直接读", 供 [OhosAuthorizedFileBookAccessor]
 * 跳过目录授权激活; 它不参与 [OhosDirAuthorizations] 的用途匹配, 也不序列化到配置。
 */
object OhosTransientFileAccess {

    private val lock = SynchronizedObject()

    /** 归一后的文件路径集合 (进程内有效)。 */
    private val paths = mutableSetOf<String>()

    /** 登记 [path] 在本次进程内可读 (系统临时许可)。 */
    fun remember(path: String) {
        synchronized(lock) { paths += normalize(path) }
    }

    /** [path] 是否已登记为本次进程内可读。 */
    fun covers(path: String): Boolean = synchronized(lock) { normalize(path) in paths }

    /** 本次临时读取结束后注销: 临时许可不再作为长期引用依据。 */
    fun forget(path: String) {
        synchronized(lock) { paths -= normalize(path) }
    }

    /** 归一为真实路径 (与 [OhosDirAuthorizations] 登记/匹配同一口径: 解析符号链接与 `..`)。 */
    private fun normalize(path: String): String = File(path).absolutePath
}

/**
 * 鸿蒙 [FileBookAccessor] 授权装饰器: 本地书的文件访问入口先经目录授权激活
 * ([OhosDirAuthorizations.ensureActivatedFor]), 其余行为逐字委托 [NativeFileBookAccessor]
 * —— IO 实现只有一份, 本类不读写字节。
 *
 * 授权是持久态 (activatePermission 后进程内一直有效), 各入口激活一次即可,
 * 解析器/输入流的后续读取无需再包 (与 iOS 的按调用配对租约不同)。
 * 激活按**用途**匹配 ([DirUsage.BookTree]): 只有用户在书籍类入口选定的目录才放行书籍文件访问。
 * 沙盒内文件 ({filesDir}/books 导入副本) 不在授权集合内, 直接放行。
 *
 * 读子书时文件已不在 (压缩包被移走/改名) 则按压缩包名找回原压缩包重新解压后打开
 * (见 [openBookInputStreamWithFallbacks])。
 *
 * 远程书导入 / 合并在线信息 / 远端下载的编排在 [FileBookRemoteImportShared] (四端共用),
 * 它每次都经 [FileBookProviders.get] 取实现落盘, 故写盘点全部回到本装饰器。
 */
class OhosAuthorizedFileBookAccessor(
    private val delegate: NativeFileBookAccessor = NativeFileBookAccessor(),
) : FileBookAccessor by delegate {

    /**
     * 四端共用回退链 (本地授权读取 → 按压缩包名重新解包 → WebDav 下载后重开)。
     * 每步授权都挂在本次真正会读写的路径上。
     */
    override fun getBookInputStream(book: Book, parent: Job?): InputStream =
        openBookInputStreamWithFallbacks(
            book = book,
            parent = parent,
            openLocal = { b -> withActivation(b) { delegate.getBookInputStream(b, parent) } },
        )

    override fun getLastModified(book: Book): Result<Long> = runCatching {
        withActivation(book) { delegate.getLastModified(book).getOrThrow() }
    }

    override fun getHandler(book: Book): BaseFileBook =
        withActivation(book) { delegate.getHandler(book) }

    /** 目录列举与目录书读取: 目录在应用容器外时先激活同用途持久授权。 */
    override fun listDirChildren(dirRef: String): List<DirEntry>? {
        val path = resolveLocalFile(dirRef).path
        return withActivation(path) { delegate.listDirChildren(dirRef) }
    }

    override fun openLocalFileRef(ref: String): InputStream? {
        val path = resolveLocalFile(ref).path
        return withActivation(path) { delegate.openLocalFileRef(ref) }
    }

    /**
     * 媒体封面: 经 ArkTS 媒体能力取内嵌专辑封面 (音频) / 视频首帧, 结果由 media 事件回送。
     * 超时或取不到图返回 false, 界面回落默认封面。
     */
    override fun extractMediaCover(fileRef: String, destPath: String): Boolean {
        val path = resolveLocalFile(fileRef).path
        // ArkTS 侧直接按目标路径建文件, 父目录缺失即写失败: 输出前先建好封面缓存父目录
        File(destPath).ensureParentDirectory()
        return withActivation(path) { OhosMediaCover.fetch(path, destPath) }
    }

    override fun findSidecarRef(mediaRef: String, suffix: String): String? {
        val path = resolveLocalFile(mediaRef).path
        return withActivation(path) { delegate.findSidecarRef(mediaRef, suffix) }
    }

    override fun importLocalFile(uriStr: String): Book =
        // 源文件 (可能在别的授权目录, 含导入页浏览到的文件) 与解出书籍的落地目录 ("书籍保存位置")
        // 都要激活授权 (同属书籍文件用途); 落地目录只有压缩包分支会写 (由 delegate 内部调
        // saveBookFile), 未设置保存位置时本条不写盘, 故只在其已设置时激活 (写入方报未设置)
        withActivation(resolveLocalFile(uriStr).path) {
            withSaveDirActivation { delegate.importLocalFile(uriStr) }
        }

    override fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        filter: ((String) -> Boolean)?
    ): List<Book> =
        // 源压缩包 (可能在别的授权目录) 与解出书籍的落地目录 ("书籍保存位置") 都要激活授权
        withActivation(resolveLocalFile(archiveFileUri).path) {
            withSaveDirActivation {
                delegate.importFromArchive(archiveFileUri, saveFileName, filter)
            }
        }

    override fun importLocalFile(uriStr: String, parent: kotlinx.coroutines.Job?): Book =
        withActivation(resolveLocalFile(uriStr).path) {
            withSaveDirActivation { delegate.importLocalFile(uriStr, parent) }
        }

    override suspend fun openTemporaryLocalFile(uriStr: String, parent: kotlinx.coroutines.Job?): Book {
        ensureActivated(resolveLocalFile(uriStr).path)
        return delegate.openTemporaryLocalFile(uriStr, parent)
    }

    override suspend fun persistTransientBookIfNeeded(book: Book, parent: kotlinx.coroutines.Job?): Book {
        if (!book.bookUrl.startsWith("file:")) return book
        val src = resolveLocalFile(book.bookUrl)
        if (!TempBookPersistence.isStagedTemporary(book.bookUrl) &&
            !OhosTransientFileAccess.covers(src.path)
        ) {
            return book
        }
        val fileName = book.originName.ifBlank { src.name }
        val durable = TempBookPersistence.persist(src.path, fileName, parent)
        val newRef = "file://" + File(durable).absolutePath
        return book.copy(bookUrl = newRef, origin = newRef)
    }

    override fun releaseTransientBook(book: Book) {
        delegate.releaseTransientBook(book)
        if (book.bookUrl.startsWith("file:")) {
            OhosTransientFileAccess.forget(resolveLocalFile(book.bookUrl).path)
        }
    }

    override fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        parent: kotlinx.coroutines.Job?,
        filter: ((String) -> Boolean)?,
    ): List<Book> = withActivation(resolveLocalFile(archiveFileUri).path) {
        withSaveDirActivation {
            delegate.importFromArchive(archiveFileUri, saveFileName, parent, filter)
        }
    }

    override fun importFromArchive(
        archiveFileUri: String,
        saveFileName: String?,
        parent: kotlinx.coroutines.Job?,
        filter: ((String) -> Boolean)?,
        hook: FileBookAccessor.ArchiveSaveHook?,
    ): List<Book> = withActivation(resolveLocalFile(archiveFileUri).path) {
        withSaveDirActivation {
            delegate.importFromArchive(archiveFileUri, saveFileName, parent, filter, hook)
        }
    }

    override fun deleteBook(book: Book, deleteOriginal: Boolean) {
        // 只有删原文件需要授权 (封面/章节缓存都在沙盒内)
        if (!deleteOriginal || !book.bookUrl.startsWith("file:")) {
            delegate.deleteBook(book, deleteOriginal)
            return
        }
        withActivation(resolveLocalFile(book.bookUrl).path) {
            delegate.deleteBook(book, deleteOriginal)
        }
    }

    /**
     * 保存新书到"有效书籍保存位置" (用户在"书籍保存位置"选定):
     * 写入前确保目录授权已激活 ([OhosDirAuthorizations.ensureActivatedFor]; 授权是持久态, 激活一次即可)。
     *
     * 覆写所有能直接或间接触发写入的入口 ([importLocalFile] / [importFromArchive] /
     * `saveBookFile` 两个重载 / [saveBookFileFromWebDav] / [saveBookFileFromPath])
     * 的原因: `by delegate` 只转发未被覆写的方法, delegate 内部再调 `saveBookFile` 不会回到本类,
     * 故每个能触达落盘的入口都要单独包一层。
     */
    override fun saveBookFile(
        inputStream: InputStream,
        fileName: String,
        parent: Job?,
    ): String {
        OhosDirAuthorizations.ensureActivatedFor(requireBookSaveDir(), DirUsage.BookTree)
        // 父门继续往下传: 进入正式提交前由实际写盘方核资格
        return delegate.saveBookFile(inputStream, fileName, parent)
    }

    override suspend fun saveBookFile(
        str: String,
        fileName: String,
        source: BaseSource?
    ): String {
        OhosDirAuthorizations.ensureActivatedFor(requireBookSaveDir(), DirUsage.BookTree)
        return delegate.saveBookFile(str, fileName, source)
    }

    override suspend fun saveBookFileFromWebDav(webDav: WebDav, fileName: String): String {
        OhosDirAuthorizations.ensureActivatedFor(requireBookSaveDir(), DirUsage.BookTree)
        return delegate.saveBookFileFromWebDav(webDav, fileName)
    }

    /**
     * 保存 web 上传的临时文件为书籍 (用户在"书籍保存位置"选定)。
     *
     * 写入前先激活落地目录已记住的授权 (重启后授权需重新 activate); 未设置保存位置时
     * [requireBookSaveDir] 报"没有设置书籍保存位置", 授权失效时报明确异常 —— 两者都由调用方
     * 写进网页响应体。不弹任何界面: 上传请求来自浏览器 (可能不在同一台设备上), 拿不到目录选择器。
     */
    override fun saveBookFileFromPath(filePath: String, fileName: String): String {
        OhosDirAuthorizations.ensureActivatedFor(requireBookSaveDir(), DirUsage.BookTree)
        return delegate.saveBookFile(File(filePath).inputStream(), fileName)
    }

    private fun ensureActivated(path: String) {
        if (!OhosTransientFileAccess.covers(path)) {
            OhosDirAuthorizations.ensureActivatedFor(path, DirUsage.BookTree)
        }
    }

    private fun <T> withActivation(path: String, block: () -> T): T {
        ensureActivated(path)
        return block()
    }

    /** 保存位置已设置时先激活其授权 (未设置 = 本条不写盘, 无需授权)。 */
    private fun <T> withSaveDirActivation(block: () -> T): T =
        effectiveBookSaveDir()?.let { withActivation(it, block) } ?: block()

    private fun <T> withActivation(book: Book, block: () -> T): T {
        val path = localPath(book) ?: return block()
        return withActivation(path, block)
    }

    /**
     * 本地书文件路径 (非本地书返回 null, 走无授权路径)。
     *
     * 路径解析复用 delegate 的 [NativeFileBookAccessor.localFilePathOf]: 引用失效时按文件名在
     * 书籍保存位置/导入目录找回, 授权挂在本次读取真正会打开的那个路径上 (与打开方同一口径)。
     */
    private fun localPath(book: Book): String? {
        if (!book.bookUrl.startsWith("file:")) return null
        return delegate.localFilePathOf(book)
    }
}

/**
 * 鸿蒙 [ZipFileWrapperFactory]: 远程分支复用 nativeMain [NativeZipFileWrapperFactory];
 * 本地路径分支先激活授权再委托 —— 授权是持久态, wrapper 后续区间读无需再挂点,
 * wrapper 本体不重复实现。
 */
class OhosZipFileWrapperFactory : ZipFileWrapperFactory {

    private val remote = NativeZipFileWrapperFactory()

    override fun create(book: Book): ZipFileWrapperFactory.CreateResult? {
        val url = book.bookUrl
        if (!url.startsWith("http") && !url.startsWith(BookType.webDavTag)) {
            val path = LocalBookLocators.get().getReadableFileRef(book)
                ?: url.removePrefix("file://")
            if (!OhosTransientFileAccess.covers(path)) {
                OhosDirAuthorizations.ensureActivatedFor(path, DirUsage.BookTree)
            }
        }
        return remote.create(book)
    }
}

/**
 * 鸿蒙宿主注册本地书访问器: [NativeFileBookAccessor] 外裹目录授权装饰器, cbz 容器工厂
 * 在本地路径分支激活授权后复用 nativeMain 实现。须在 BookStorage/LocalBookLocator/
 * BitmapProviders 之后, 任何 FileBook 调用之前。
 */
fun registerOhosFileBookAccessor() {
    FileBookProviders.register(OhosAuthorizedFileBookAccessor())
    ZipFileWrapperFactoryProviders.register(OhosZipFileWrapperFactory())
}

/**
 * 鸿蒙媒体封面取图桥: 发一条 media 命令, 等 ArkTS 回送 coverDone。
 *
 * 命令与回执走既有 media 桥 (playerId = mediaCover 独立通道), 不新建第二条通道。
 */
private object OhosMediaCover {

    private const val PLAYER_ID = "mediaCover"
    private const val TIMEOUT_MS = 5_000L

    fun fetch(srcPath: String, destPath: String): Boolean = runBlocking {
        val result = CompletableDeferred<Boolean>()
        OhosNativeBridge.setMediaEventListener(PLAYER_ID) { json ->
            if (json.contains("coverDone") && !result.isCompleted) {
                result.complete(json.contains("ok"))
            }
        }
        try {
            OhosNativeBridge.sendMediaCommand(
                KS_JSON.encodeToString(
                    MediaCoverCommand(
                        playerId = PLAYER_ID,
                        action = "fetchMediaCover",
                        path = srcPath,
                        coverPath = destPath,
                    )
                )
            )
            withTimeoutOrNull(TIMEOUT_MS) { result.await() } ?: false
        } finally {
            OhosNativeBridge.setMediaEventListener(PLAYER_ID, null)
        }
    }
}

@Serializable
private data class MediaCoverCommand(
    val playerId: String,
    val action: String,
    val path: String,
    val coverPath: String,
)
