package io.legado.app.help.archive

import kotlin.concurrent.Volatile

/** 解压结果；[directory] 为实际目标目录绝对路径，[files] 保留各端的文件列表口径。 */
data class ArchiveExtraction(val directory: String, val files: List<String>)

/**
 * ZIP 解压跨平台接口，供脚本及文件关联导入使用。
 * Android/Desktop 共用 ZipArchiveCodec；iOS/鸿蒙使用 NativeZipCodec 和 RemoteZipCore。
 */
interface ArchiveProvider {

    /** 临时解压目录名，相对于应用缓存目录。 */
    val tempFolderName: String

    /** 解压 [archivePath]，返回实际目标目录及解出的文件。失败沿各端既有异常通道传播。 */
    fun deCompress(archivePath: String): ArchiveExtraction

    /**
     * 解压到请求独占目录；[workKey] 由调用方保证唯一，调用方在读取结束后清理该目录。
     * 未提供独占目录实现的端使用 [deCompress] 的文件列表。
     */
    fun deCompressIsolated(archivePath: String, workKey: String): List<String> =
        deCompress(archivePath).files

    /**
     * 列举非目录条目名；[filter] 为 null 时返回空列表。
     *
     * Android 在打开文件前校验后缀；后缀不支持或文件打开失败抛异常，
     * 只有打开成功后的 ZIP 解码、遍历异常返回空列表。
     * Desktop/iOS/鸿蒙保留各端的读取失败日志及空列表行为。
     */
    fun getFilesName(archivePath: String, filter: ((String) -> Boolean)?): List<String>

    /**
     * 从 ZIP [bytes] 读取匹配 [path] 的非目录条目。
     * 未找到返回 null；Android 解码失败抛异常，Desktop/iOS/鸿蒙读取失败返回 null。
     */
    fun getByteArrayContent(bytes: ByteArray, path: String): ByteArray?
}

/** ZIP provider 容器，宿主启动早期注册一次。 */
object ArchiveProviders {
    @Volatile
    private var impl: ArchiveProvider? = null

    fun register(impl: ArchiveProvider) {
        this.impl = impl
    }

    fun get(): ArchiveProvider = impl ?: error("ArchiveProviders not registered")
}
