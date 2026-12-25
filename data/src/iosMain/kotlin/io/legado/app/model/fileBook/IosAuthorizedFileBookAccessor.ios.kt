@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.DirUsage
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.exception.SecurityException
import io.legado.app.help.book.requireBookSaveDir
import io.legado.app.help.copyToFileAtomically
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.lib.webdav.WebDav
import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import io.legado.app.utils.IosSecurityScopeLease
import io.legado.app.utils.IosSecurityScopedStorage
import io.legado.app.utils.atomicWriteTempPath
import io.legado.app.utils.canonicalizeUri
import kotlinx.coroutines.Job
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import platform.AVFoundation.AVAssetImageGenerator
import platform.AVFoundation.AVMetadataCommonKeyArtwork
import platform.AVFoundation.AVMetadataItem
import platform.AVFoundation.AVMetadataKeySpaceCommon
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.commonMetadata
import platform.AVFoundation.dataValue
import platform.AVFoundation.metadataItemsFromArray
import platform.CoreMedia.CMTimeMake
import platform.Foundation.NSFileCoordinatorWritingForDeleting
import platform.Foundation.NSFileCoordinatorWritingForReplacing
import platform.Foundation.NSURL
import platform.Foundation.writeToFile
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation

/** AVURLAsset options 的 HTTP headers key (非公开常量, 与 [io.legado.app.model.IosAudioPlayCommander] 同一注入方式) */
private const val AV_HTTP_HEADER_FIELDS_KEY = "AVURLAssetHTTPHeaderFieldsKey"

/**
 * iOS [FileBookAccessor]: 复用 [NativeFileBookAccessor] 的全部高层编排 (定位/导入/解包/删除),
 * 只覆写真正触达文件系统的叶子原语, 为每次访问起停 security-scoped 授权租约与
 * [platform.Foundation.NSFileCoordinator] 协调。
 *
 * # 为什么需要
 * 用户经"文件"面板授权的书籍目录在应用容器之外, 直接按 POSIX 路径读会因缺少 security scope
 * 失败。授权层 ([IosSecurityScopedStorage]) 只负责持久书签与租约, 真正的文件 IO 仍由
 * [NativeFileBookAccessor] (即 foundation 的 [io.legado.app.utils.File]/`File.inputStream`) 唯一实现。
 *
 * # 叶子授权边界 (按访问粒度配对起停, 不挂进程生命周期)
 * - [withReadableFile]: 单次读属性/字节, 协调块内用给出的实际地址读取, 读完即释放;
 * - [openReadableStream]: 打开输入流时取租约 + 协调, 租约随返回流的 [InputStream.close] 释放
 *   (TXT 分章按流读, 流活多久授权就多久);
 * - [withReadableDir]: 目录列举/同目录探测单次取租约并协调目录;
 * - [writeBookAtomically]: 保存目录的协调写入 (已存在目标替换走 `forReplacing`, 新建走目录写),
 *   返回稳定引用而非协调临时地址;
 * - [saveBookFileFromWebDav]: 下载持保存目录租约, 落位按目标是否存在协调, 临时件清理同租约;
 * - [deleteLocalFile]: 先确认源文件存在, 再以 `forDeleting` 协调后删除;
 * - [extractMediaCover] / [extractRemoteMediaCover]: 媒体封面提取各自按需授权。
 *
 * 解析器 (TXT/EPUB/CBZ/PDF/目录书) 的高层编排继承自 [NativeFileBookAccessor], 各自经上述叶子原语
 * 或自身端口取授权 (EPUB 整份读取经 [NativeFileBookAccessor.withBookFileAccess], CBZ 区间读经
 * [IosAuthorizedZipFileWrapper], PDF 经各端 PdfRenderPort 的文档租约), 不靠 ThreadLocal 旁路传递
 * 协调路径, 书籍身份与落库引用始终是稳定 `file://` 引用。
 *
 * 沙盒内文件由授权层自动放行, 不产生额外 scope。
 */
class IosAuthorizedFileBookAccessor : NativeFileBookAccessor() {

    /**
     * 四端共用回退链: 先本地授权读取, 失败按压缩包名重新解包, 再 WebDav 下载后重开。
     * 非 `file:` 引用 (含 `webDav::`) 同样走回退链, 允许远端下载后转为本地引用再打开。
     */
    override fun getBookInputStream(book: Book, parent: Job?): InputStream =
        openBookInputStreamWithFallbacks(
            book = book,
            parent = parent,
            openLocal = { b ->
                val path = localFilePathOf(b)
                if (b.bookUrl.startsWith("file:")) openReadableStream(path, parent) else openLocalFile(path)
            },
        )

    override fun <T> withReadableFile(
        stablePath: String,
        parent: Job?,
        block: (readablePath: String) -> T,
    ): T = IosSecurityScopedStorage.withAccessCaller(
        stablePath, DirUsage.BookTree, caller = parent, block = block,
    )

    override fun openReadableStream(stablePath: String, parent: Job?): InputStream {
        val lease = IosSecurityScopedStorage.acquireLease(stablePath, DirUsage.BookTree)
        return try {
            IosSecurityScopedStorage.withAccessCaller(
                stablePath, DirUsage.BookTree, caller = parent,
            ) { scopedPath ->
                LeaseHoldingInputStream(openLocalFile(scopedPath), lease)
            }
        } catch (e: Throwable) {
            lease.close()
            throw e
        }
    }

    override fun <T> withReadableDir(stableDirPath: String, block: (String) -> T): T =
        IosSecurityScopedStorage.withAccess(stableDirPath, DirUsage.BookTree, block = block)

    /**
     * 保存新书到"有效书籍保存位置" (用户在"书籍保存位置"选定):
     * 写入前核父资格, 存在性判定在授权租约内用真实 metadata; 写入按"已存在→协调目标文件
     * forReplacing, 新建→协调父目录一般写入"选择对象与选项。返回稳定引用 (`file://` + 目标路径),
     * 不把协调器给出的替代路径交回调用方。
     */
    override fun writeBookAtomically(
        fileName: String,
        inputStream: InputStream,
        parent: Job?,
    ): String {
        // 进入落盘前核父资格; 协调块内写触点再核一次, 已撤销不得动正式件
        parent?.ensureActive()
        val dir = requireBookSaveDir()
        val targetFile = File(dir, fileName)
        val target = targetFile.path
        // 保存目录可能在容器外: 建目录与可写探测均在租约内完成, 不可建/不可写按保存入口契约报权限提示
        val dirLease = try {
            IosSecurityScopedStorage.acquireLease(dir, DirUsage.BookTree)
        } catch (e: Exception) {
            throw SecurityException("请重新设置书籍保存位置\nPermission Denial\n$e").apply {
                addSuppressed(e)
            }
        }
        try {
            val probe = File(atomicWriteTempPath(target))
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
        } finally {
            dirLease.close()
        }
        if (saveTargetExists(dir, fileName)) {
            IosSecurityScopedStorage.withAccessCaller(
                target, DirUsage.BookTree, write = true,
                writeOptions = NSFileCoordinatorWritingForReplacing,
                caller = parent,
            ) { coordinated ->
                parent?.ensureActive()
                copyToFileAtomically(coordinated, inputStream, parent)
            }
        } else {
            IosSecurityScopedStorage.withAccessCaller(
                dir, DirUsage.BookTree, write = true, caller = parent,
            ) { coordinatedDir ->
                val path = File(coordinatedDir, fileName).path
                parent?.ensureActive()
                copyToFileAtomically(path, inputStream, parent)
            }
        }
        return "file://" + targetFile.absolutePath
    }

    /**
     * 流式保存 WebDav 远端书籍文件 ("下载到本地" / "刷新远端更新" 链路)。
     *
     * 下载持保存目录租约 (不跨协调等网络); 下载完成后按目标是否存在协调落位, 临时件在同一
     * 授权目录内, 清理也持同一租约。返回稳定引用 (`file://` + 目标路径), 不返回协调临时地址。
     */
    override suspend fun saveBookFileFromWebDav(webDav: WebDav, fileName: String): String {
        val dir = requireBookSaveDir()
        val targetFile = File(dir, fileName)
        val target = targetFile.path
        val tempPath = atomicWriteTempPath(target)
        // 本请求 Job 是父门: 下载前与最终协调落位前各核一次, 已撤销不得动正式件
        val parent = currentCoroutineContext()[Job]
        // 下载/最终协调落位/清理都归本次准备件所有权; 下载成功后切 dispatcher 被取消也不能漏清
        return try {
            // 下载持授权租约但不持协调 (不跨协调等网络), 完成后才协调落位
            val lease = IosSecurityScopedStorage.acquireLease(dir, DirUsage.BookTree)
            try {
                webDav.downloadTo(tempPath, true)
            } finally {
                lease.close()
            }
            parent?.ensureActive()
            // 最终协调落位绑定真实父 (caller): 等协调期间本请求被取消, 协调器对尚未起跑的
            // 写块 cancel() 不执行; 真起跑后的写触点再核一次, 已撤销不得继续动正式件
            if (saveTargetExists(dir, fileName)) {
                IosSecurityScopedStorage.withAccessCaller(
                    target, DirUsage.BookTree, write = true,
                    writeOptions = NSFileCoordinatorWritingForReplacing,
                    caller = parent,
                ) { coordinated ->
                    parent?.ensureActive()
                    BackupFileOps.copyFile(tempPath, coordinated, parent)
                }
            } else {
                IosSecurityScopedStorage.withAccessCaller(
                    dir, DirUsage.BookTree, write = true, caller = parent,
                ) { coordinatedDir ->
                    val path = File(coordinatedDir, fileName).path
                    parent?.ensureActive()
                    BackupFileOps.copyFile(tempPath, path, parent)
                }
            }
            "file://" + targetFile.absolutePath
        } finally {
            // 临时件在授权目录内: 清理也持同一目录租约, 且不吞删除失败
            val cleanupLease = IosSecurityScopedStorage.acquireLease(dir, DirUsage.BookTree)
            try {
                if (!File(tempPath).delete()) {
                    AppLog.put("临时件清理失败: $tempPath")
                }
            } finally {
                cleanupLease.close()
            }
        }
    }

    /**
     * 删除源文件: 文件本就不在时按删除已达成处理 (不进删除协调, 也不因不存在报错);
     * 存在时以 `forDeleting` 协调后用给出的实际地址删除, 删不掉抛出原因。
     */
    override fun deleteLocalFile(stablePath: String) {
        if (!sourceFileExists(stablePath)) return
        IosSecurityScopedStorage.withAccess(
            stablePath, DirUsage.BookTree, write = true,
            writeOptions = NSFileCoordinatorWritingForDeleting,
        ) { scopedPath ->
            val file = File(scopedPath)
            if (file.delete()) return@withAccess
            if (file.exists()) throw IOException("未能删除源文件: ${file.absolutePath}")
        }
    }

    /**
     * 媒体封面: 内嵌封面优先 (音频/视频都可能带), 无内嵌时取视频首帧; 取到即写成封面缓存。
     * 取不到图返回 false, 界面回落默认封面。
     */
    override fun extractMediaCover(fileRef: String, destPath: String): Boolean {
        val path = resolveLocalFile(fileRef).path
        return IosSecurityScopedStorage.withAccess(path, DirUsage.BookTree) { scopedPath ->
            extractCover(AVURLAsset(NSURL.fileURLWithPath(scopedPath), null), destPath)
        }
    }

    /**
     * 远端媒体封面: 平台资产带请求头直接读远端地址 (与音频播放同一套头注入), 只拉元数据/首帧所需片段。
     */
    override fun extractRemoteMediaCover(
        url: String,
        headers: Map<String, String>,
        destPath: String,
    ): Boolean {
        val nsUrl = NSURL.URLWithString(url.canonicalizeUri()) ?: return false
        val asset = AVURLAsset(
            nsUrl,
            mapOf<Any?, Any?>(AV_HTTP_HEADER_FIELDS_KEY to headers),
        )
        return extractCover(asset, destPath)
    }

    private fun extractCover(asset: AVURLAsset, destPath: String): Boolean = runCatching {
        // 内嵌封面优先 (音频/视频都可能带)
        val artwork = (AVMetadataItem.metadataItemsFromArray(
            asset.commonMetadata, AVMetadataCommonKeyArtwork, AVMetadataKeySpaceCommon,
        ).firstOrNull() as? AVMetadataItem)?.dataValue
        if (artwork != null) {
            File(destPath).parentFile?.mkdirs()
            if (artwork.writeToFile(destPath, atomically = true)) return@runCatching true
        }
        // 无内嵌封面时取视频首帧 (音频没有视频轨, 取帧失败即无封面)
        val generator = AVAssetImageGenerator(asset = asset)
        generator.appliesPreferredTrackTransform = true
        val frame = generator.copyCGImageAtTime(
            requestedTime = CMTimeMake(value = 0, timescale = 1),
            actualTime = null,
            error = null,
        ) ?: return@runCatching false
        val jpeg = UIImageJPEGRepresentation(UIImage.imageWithCGImage(frame), 0.9)
            ?: return@runCatching false
        File(destPath).parentFile?.mkdirs()
        jpeg.writeToFile(destPath, atomically = true)
    }.getOrDefault(false)

    /**
     * 在 security scope 内判断源文件是否存在 (沙盒内路径同样适用)。
     *
     * 授权之外还要的是"文件在不在", 故直接持租约取值, 不走
     * [IosSecurityScopedStorage.withAccess] 的读协调: 读协调对不存在的目标报错, 拿不到一个干净的
     * "不存在"结论。授权失效时 [IosSecurityScopedStorage.acquireLease] 抛 SecurityException ——
     * 此源文件是否存在无法判定, 按授权失败如实上报。
     */
    private fun sourceFileExists(path: String): Boolean {
        val lease = IosSecurityScopedStorage.acquireLease(path, DirUsage.BookTree)
        return try {
            File(path).exists()
        } finally {
            lease.close()
        }
    }

    /** 在真实授权范围内判定目标是否存在 (容器外不可达不能当不存在)。 */
    private fun saveTargetExists(dir: String, fileName: String): Boolean {
        val target = File(dir, fileName).path
        val lease = IosSecurityScopedStorage.acquireLease(dir, DirUsage.BookTree)
        return try {
            // 真实 metadata: null 才是确定不存在; 现存非普通文件按真实失败上报, 不当缺席
            val metadata = FileSystem.SYSTEM.metadataOrNull(target.toPath())
                ?: return false
            if (!metadata.isRegularFile) {
                throw NoStackTraceException("目标已存在但不是普通文件: $target")
            }
            true
        } finally {
            lease.close()
        }
    }
    private fun isSystemInboxFile(bookUrl: String): Boolean {
        if (!bookUrl.startsWith("file:")) return false
        val path = resolveLocalFile(bookUrl).absolutePath
        val inboxPrefix = AppFilesDirs.get().filesDir.trimEnd('/') + "/Inbox/"
        return path.startsWith(inboxPrefix)
    }

    override suspend fun persistTransientBookIfNeeded(book: Book, parent: Job?): Book {
        if (TempBookPersistence.isStagedTemporary(book.bookUrl) || isSystemInboxFile(book.bookUrl)) {
            val src = resolveLocalFile(book.bookUrl)
            val fileName = book.originName.ifBlank { src.name }
            val durable = TempBookPersistence.persist(src.path, fileName, parent)
            val newRef = "file://" + File(durable).absolutePath
            return book.copy(bookUrl = newRef, origin = newRef)
        }
        return book
    }

    private val retainLock = SynchronizedObject()
    private val retainedInboxPaths = mutableSetOf<String>()

    override fun retainTransientFile(ref: String) {
        val path = resolveLocalFile(ref).absolutePath
        val inboxPrefix = AppFilesDirs.get().filesDir.trimEnd('/') + "/Inbox/"
        if (!path.startsWith(inboxPrefix)) return
        synchronized(retainLock) { retainedInboxPaths += path }
    }

    override suspend fun cleanOrphanedTransientFiles() {
        val inboxDir = File(AppFilesDirs.get().filesDir.trimEnd('/') + "/Inbox")
        val files = inboxDir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) return
        val bookDao = AppDbProviders.get().bookDao
        for (file in files) {
            if (synchronized(retainLock) { file.absolutePath in retainedInboxPaths }) continue
            val referenced = try {
                bookDao.getBook("file://${file.absolutePath}") != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("Inbox 残留清理跳过: 读库失败 ${e.message}", e)
                return
            }
            if (!referenced && file.delete()) {
                AppLog.put("Inbox 残留副本已清理: ${file.name}")
            }
        }
    }

    override fun releaseTransientBook(book: Book) {
        super.releaseTransientBook(book)
        if (isSystemInboxFile(book.bookUrl)) {
            val file = resolveLocalFile(book.bookUrl)
            synchronized(retainLock) { retainedInboxPaths -= file.absolutePath }
            file.delete()
        }
    }
}

/**
 * 持租约的输入流: 所有读写语义逐字转发给 [delegate] (IO 实现只有一份),
 * 只在 [close] 时先关流再释放 security-scoped 授权。
 */
private class LeaseHoldingInputStream(
    private val delegate: InputStream,
    private val lease: IosSecurityScopeLease,
) : InputStream() {

    override fun read(): Int = delegate.read()

    override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

    override fun skip(n: Long): Long = delegate.skip(n)

    override fun available(): Int = delegate.available()

    override fun close() {
        try {
            delegate.close()
        } finally {
            lease.close()
        }
    }
}

/**
 * iOS 宿主注册本地书访问器: [NativeFileBookAccessor] 子类在叶子原语包裹 security-scoped 授权,
 * 并同时注册 cbz 容器工厂 (与 [registerNativeFileBookAccessor] 同样的两件事, 只是换了
 * FileBookAccessor 实现; 鸿蒙仍走 nativeMain 原函数)。
 *
 * 须在 BookStorage/LocalBookLocator/BitmapProviders 之后, 任何 FileBook 调用之前。
 */
fun registerIosFileBookAccessor() {
    FileBookProviders.register(IosAuthorizedFileBookAccessor())
    ZipFileWrapperFactoryProviders.register(IosZipFileWrapperFactory())
}
