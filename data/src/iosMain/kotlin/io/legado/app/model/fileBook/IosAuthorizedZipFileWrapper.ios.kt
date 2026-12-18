package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.DirUsage
import io.legado.app.data.entities.Book
import io.legado.app.help.book.LocalBookLocators
import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import io.legado.app.utils.IosSecurityScopedStorage
import io.legado.app.utils.toInputStream
import io.legado.app.utils.ignoreError
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.use

/**
 * iOS 本地 cbz 的 [ZipFileWrapper]: 与 nativeMain [NativeZipFileWrapper] 同一套
 * [RemoteZipCore] 纯 Kotlin zip 解析, 但每次按需读区间都在 security-scoped 授权内进行。
 *
 * # 为什么需要
 * 用户授权的 cbz 在应用容器之外, [RemoteZipCore] 会按需读 EOCD / 中央目录 / 条目数据三段区间,
 * 这些读取必须持有 security scope 才成功。授权由 [IosSecurityScopedStorage.withAccess] 逐段起停,
 * 不与 wrapper 生命周期绑定 (漫画页可能间隔很久才翻下一页, 长期持 scope 等于把授权挂到进程上)。
 * [path] 保存书籍的稳定引用; 每次长度读取与区间读都按稳定引用申请授权与协调。
 *
 * 沙盒内 cbz 由授权层自动放行, 行为与 nativeMain 实现一致。
 */
internal class IosAuthorizedZipFileWrapper(private val path: String) : ZipFileWrapper {

    private val lock = SynchronizedObject()

    private val file: File get() = File(path)

    private val core: RemoteZipCore by lazy {
        // 文件长度是文件系统调用: 在本次授权协调内取
        val size = withZipFileAccess(path) { File(it).length() }
        RemoteZipCore(
            RangedSource { offset, length, _, _ -> readRange(offset, length) },
            file.name,
            size,
        )
    }

    override fun getEntry(name: String): ZipEntry? = meta()[name]?.entry

    override fun getInputStream(entry: ZipEntry): InputStream? = runCatching {
        val m = meta()[entry.name] ?: return null
        core.readDecompressed(m).toInputStream()
    }.onFailure {
        AppLog.put("读取cbz条目失败: ${entry.name}\n${it.message}", it)
    }.getOrNull()

    override fun entries(): List<ZipEntry> = meta().values.map { it.entry }

    /** 展示/保存名取共享核心已解码的结果; 条目身份仍是 [entry] 的原始名字键。 */
    override fun displayName(entry: ZipEntry): String? = meta()[entry.name]?.entry?.displayName

    override fun close() {
        synchronized(lock) { ignoreError { core.close() } }
    }

    private fun meta() = synchronized(lock) { core.ensureMeta() }

    /**
     * 单次区间读: 在本次授权协调给出的 [target] 上打开只读句柄, 只读该段字节。
     *
     * [target] 可能是协调器给的替代路径 (文件被移动后的新位置), 必须用它而不是原始 [path]。
     * 句柄用 `use` 在协调/授权有效期内关闭。
     */
    private fun readRange(offset: Long, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        return withZipFileAccess(path) { target ->
            FileSystem.SYSTEM.openReadOnly(target.toPath()).use { handle ->
                handle.readRangeAt(offset, length)
            }
        }
    }
}

/**
 * ZIP 文件系统操作的实际读取地址: 按稳定引用 [path] 申请本次授权/协调,
 * 块内收到协调器给出的实际地址 (可能为文件移动后的新位置)。
 */
private fun <T> withZipFileAccess(path: String, block: (String) -> T): T =
    IosSecurityScopedStorage.withAccess(path, DirUsage.BookTree, block = block)

/**
 * iOS [ZipFileWrapperFactory]: 远程分支复用 nativeMain [NativeZipFileWrapperFactory] (WebDav 范围读
 * 与沙盒内 cbz 都不涉及 security scope), 仅本地路径分支换成授权内读区间的
 * [IosAuthorizedZipFileWrapper]。
 */
class IosZipFileWrapperFactory : ZipFileWrapperFactory {

    private val remote = NativeZipFileWrapperFactory()

    override fun create(book: Book): ZipFileWrapperFactory.CreateResult? {
        val url = book.bookUrl
        if (url.startsWith("http") || url.startsWith(BookType.webDavTag)) {
            return remote.create(book)
        }
        // wrapper 只保存稳定引用; 存在性探测在本次授权协调内进行, 不返回协调路径
        val path = LocalBookLocators.get().getReadableFileRef(book)
            ?: resolveLocalFile(url).path
        val lower = path.lowercase()
        if (!lower.endsWith(".cbz") && !lower.endsWith(".zip")) return null
        val exists = runCatching {
            withZipFileAccess(path) { File(it).isFile }
        }.getOrDefault(false)
        if (!exists) return null
        return ZipFileWrapperFactory.CreateResult(IosAuthorizedZipFileWrapper(path))
    }
}
