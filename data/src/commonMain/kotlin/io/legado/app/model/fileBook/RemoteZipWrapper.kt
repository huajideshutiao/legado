package io.legado.app.model.fileBook

import io.legado.app.utils.InputStream
import io.legado.app.utils.toInputStream
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * RangedSource 适配；zip 结构解析在 commonMain 的 [RemoteZipCore]。
 * 调用方负责把 WebDav / HTTP 等远程数据源包成 RangedSource 注入。
 *
 * commonMain 下沉版 (原在 jvmAndAndroidMain): [CbzFile] 下沉后需在四端共用本类,
 * 故把 `java.io.ByteArrayInputStream` 换成 [toInputStream] 门面、
 * `@Synchronized` 换成 [SynchronizedObject]。
 */
class RemoteZipWrapper(
    source: RangedSource, name: String, val fileSize: Long
) : ZipFileWrapper {

    private val core = RemoteZipCore(source, name, fileSize)

    private val lock = SynchronizedObject()

    val eocdOffset get() = core.eocdOffset
    val centralOffset get() = core.centralOffset
    val entryCount get() = core.entryCount

    constructor(
        source: RangedSource, name: String, fileSize: Long, eocd: Long, central: Long, count: Int
    ) : this(source, name, fileSize) {
        core.preset(eocd, central, count)
    }

    private fun getMeta() = synchronized(lock) { core.ensureMeta() }

    override fun getEntry(name: String) = getMeta()[name]?.entry

    override fun displayName(entry: ZipEntry) = getMeta()[entry.name]?.entry?.displayName
    fun getEntryOffset(name: String) = getMeta()[name]?.entryOffset
    fun preload() = getMeta()

    /** @return true = 缓存可用; false = 旧缓存缺展示名, 调用方应走冷路径重新解析 */
    fun restore(eocd: Long, central: Long, es: List<ZipEntry>) = core.restore(eocd, central, es)

    override fun entries() = getMeta().values.map { it.entry }

    override fun close() = core.close()

    override fun getInputStream(entry: ZipEntry): InputStream = getInputStream(entry, null)

    /**
     * 读 entry 内容, [onBytes] 非空时按 (该 entry 已读字节, 该 entry 压缩字节总量) 回调进度。
     */
    fun getInputStream(entry: ZipEntry, onBytes: ((Long, Long) -> Unit)?): InputStream {
        val m = getMeta()[entry.name] ?: throw NoSuchElementException(entry.name)
        // 无回调走无进度分支: 传非空 lambda 会白跑首读的窥视/Range 进度计算
        val bytes = if (onBytes == null) {
            core.readDecompressed(m, null)
        } else {
            core.readDecompressed(m) { read, total -> onBytes.invoke(read, total) }
        }
        return bytes.toInputStream()
    }
}
