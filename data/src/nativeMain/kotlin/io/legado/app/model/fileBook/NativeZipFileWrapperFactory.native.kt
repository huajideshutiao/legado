package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.REMOTE_ARCHIVE_META_VARIABLE
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import io.legado.app.utils.toInputStream
import io.legado.app.help.coroutine.runBlockingInScope
import okio.Buffer
import okio.FileHandle
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * 本地 cbz 的 [ZipFileWrapper] 实现 (iOS/鸿蒙共用)。
 *
 * 与 JVM 侧 `LocalZipWrapper` (java.util.zip.ZipFile) 等价, 但用 commonMain 的
 * [RemoteZipCore] 做纯 Kotlin zip 解析 —— native 端无 java.util.zip, 这是唯一的
 * 本地 zip 读取途径 (与 [io.legado.app.help.storage.NativeZipCodec] /
 * [io.legado.app.help.archive.NativeArchiveProvider] 同一套底层能力)。
 *
 * 每次 [getInputStream] 按需读该条目的压缩区间并解压 (RemoteZipCore.readDecompressed 语义);
 * cbz 漫画页的调用方 (ReaderImageResolver 经 `cbz://` URL) 自带内存 LRU, 不在此层加缓存。
 *
 * @param filePath 本地 cbz 绝对路径 (file:// 已剥离)
 */
internal class NativeZipFileWrapper(private val filePath: String) : ZipFileWrapper {

    private val lock = SynchronizedObject()

    private val file: File by lazy { File(filePath) }

    /** 随机读句柄 (按需建立): 区间读只取需要的段, 不再每次整读文件。 */
    private var handle: FileHandle? = null

    /** 句柄自有锁: meta() 持 [lock] 时也会走到区间读, 不能用同一把不可重入的锁。 */
    private val handleLock = SynchronizedObject()

    private fun openHandle(): FileHandle = synchronized(handleLock) {
        handle ?: runBlockingInScope(EmptyCoroutineContext) {
            FileSystem.SYSTEM.openReadOnly(filePath.toPath())
        }.also { handle = it }
    }

    private val core: RemoteZipCore by lazy {
        RemoteZipCore(
            RangedSource { offset, length, _, _ -> readRange(offset, length) },
            file.name,
            file.length(),
        )
    }

    override fun getEntry(name: String): ZipEntry? = meta()[name]?.entry

    override fun displayName(entry: ZipEntry): String? = meta()[entry.name]?.entry?.displayName

    override fun getInputStream(entry: ZipEntry): InputStream? = runCatching {
        val m = meta()[entry.name] ?: return null
        core.readDecompressed(m).toInputStream()
    }.onFailure {
        AppLog.put("读取cbz条目失败: ${entry.name}\n${it.message}", it)
    }.getOrNull()

    override fun entries(): List<ZipEntry> = meta().values.map { it.entry }

    override fun close() {
        synchronized(lock) {
            runCatching { core.close() }
            handle?.let { h ->
                handle = null
                runCatching { runBlockingInScope(EmptyCoroutineContext) { h.close() } }
            }
        }
    }

    private fun meta() = synchronized(lock) { core.ensureMeta() }

    /**
     * 按需读取文件区间: 经 okio 随机读句柄只取该段字节 (RemoteZipCore 只请求
     * EOCD/中央目录/单条目压缩数据三小段), 内存占用与包体积无关。
     */
    private fun readRange(offset: Long, length: Int): ByteArray =
        openHandle().readRangeAt(offset, length)
}

/**
 * 从 [offset] 起至多读 [length] 字节 (okio 随机读句柄区间读), 内存只有这一块 Buffer。
 *
 * okio 的 `FileHandle.read` 返回实际读取数量, 内部至多请求该区间; 越过 EOF 返回 -1,
 * 截到 EOF 时仍返回已读到的有效字节 (调用方据此判断读到结尾)。
 *
 * 句柄寿命由调用方持有 (native 是连接期复用句柄, iOS 是协调块内临时句柄),
 * 阻塞边界同样留在调用方所在的 [runBlockingInScope]。
 */
internal fun FileHandle.readRangeAt(offset: Long, length: Int): ByteArray {
    if (length <= 0) return ByteArray(0)
    return runBlockingInScope(EmptyCoroutineContext) {
        val buffer = Buffer()
        val read = read(offset, buffer, length.toLong())
        if (read <= 0) ByteArray(0) else buffer.readByteArray(read)
    }
}

/**
 * iOS/鸿蒙的 [ZipFileWrapperFactory] 实现 (nativeMain 共用)。
 *
 * # 分支语义与 app 端 `ZipFileWrappers.create` 对齐
 * - WebDAV / HTTP: [RemoteZipWrapper] + WebDav 范围读取 (与 desktop / app 同语义)
 * - 本地 .cbz/.zip: [NativeZipFileWrapper] (路径取 [LocalBookLocators] 解析后的可用引用:
 *   引用失效时按文件名在书籍保存位置/导入目录找回, 只定位不回写 bookUrl)
 * - 其他本地压缩包: native 端无 libarchive 解码库, 返回 null (调用方按失败处理,
 *   与 `NativeArchiveProvider` 对 rar/7z 抛明确异常的口径一致)
 *
 * 在 iOS `IosProviderRegistry` / 鸿蒙 `OhosProviderRegistry` 启动早期注册一次
 * (任何 cbz 解析之前)。
 */
class NativeZipFileWrapperFactory : ZipFileWrapperFactory {

    override fun create(book: Book): ZipFileWrapperFactory.CreateResult? = runCatching {
        // 有本次协调旁路地址时一定是本地文件, 不按 bookUrl 误判远程
        if (FileBookOperationPath.current() != null) {
            return@runCatching createLocal(book)
        }
        val url = book.bookUrl
        when {
            url.startsWith(BookType.webDavTag) || url.startsWith("http") -> createRemote(book)
            else -> createLocal(book)
        }
    }.onFailure {
        AppLog.put("读取Cbz文件失败\n${it.message}", it)
    }.getOrNull()

    private fun createRemote(book: Book): ZipFileWrapperFactory.CreateResult {
        val url = book.getRemoteUrl() ?: book.bookUrl
        // 带 serverID 的路径按该服务器解析 (失败原样抛出); 只有无 serverID 才回落默认配置
        val webDav = AppWebDavShared.webDavForPath(url)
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
        val source = RangedSource { offset, length, fileSize, onBytes ->
            webDav.readRange(offset, length, fileSize, onBytes)
        }
        val wrapper = if (eocd > 0 && central > 0 && count > 0) {
            RemoteZipWrapper(source, book.originName, size, eocd, central, count)
        } else {
            RemoteZipWrapper(source, book.originName, size)
        }
        return ZipFileWrapperFactory.CreateResult(wrapper)
    }

    private fun createLocal(book: Book): ZipFileWrapperFactory.CreateResult? {
        // 本地路径取解析后的可用引用 (引用失效时按文件名在书籍保存位置/导入目录找回, 只定位不回写)
        val path = FileBookOperationPath.current()
            ?: LocalBookLocators.get().getReadableFileRef(book) ?: return null
        val lower = path.lowercase()
        if (!lower.endsWith(".cbz") && !lower.endsWith(".zip")) return null
        val file = File(path)
        if (!file.exists() || !file.isFile) return null
        return ZipFileWrapperFactory.CreateResult(NativeZipFileWrapper(path))
    }
}
