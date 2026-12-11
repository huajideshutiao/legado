package io.legado.app.help.archive

import io.legado.app.constant.AppLog
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.storage.NativeZipCodec
import io.legado.app.model.fileBook.RangedSource
import io.legado.app.model.fileBook.RemoteZipCore
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.File

/** iOS/鸿蒙 ZIP provider，落盘解压使用 NativeZipCodec，条目读取使用 RemoteZipCore。 */
object NativeArchiveProvider : ArchiveProvider {

    override val tempFolderName: String = "ArchiveTemp"

    override fun deCompress(archivePath: String): ArchiveExtraction {
        val name = archivePath.substringAfterLast('/').substringAfterLast('\\')
        val destDir = FileUtilsCommon.getPath(
            FileUtilsCommon.getCachePath(), tempFolderName, MD5Utils.md5Encode16(name)
        )
        return ArchiveExtraction(destDir, deCompressTo(archivePath, destDir))
    }

    override fun deCompressIsolated(archivePath: String, workKey: String): List<String> {
        val destDir = FileUtilsCommon.getPath(
            FileUtilsCommon.getCachePath(), tempFolderName, "import-$workKey"
        )
        return deCompressTo(archivePath, destDir)
    }

    private fun deCompressTo(archivePath: String, destDir: String): List<String> {
        val name = archivePath.substringAfterLast('/').substringAfterLast('\\')
        if (!name.endsWith(".zip", true) && !name.endsWith(".cbz", true)) {
            throw NoStackTraceException("iOS/鸿蒙端仅支持 zip/cbz 解压, 不支持 $name")
        }
        File(destDir).mkdirs()
        NativeZipCodec.unZipToPath(archivePath, destDir)
        val result = mutableListOf<String>()
        collectFiles(File(destDir), result)
        return result
    }

    override fun getByteArrayContent(bytes: ByteArray, path: String): ByteArray? {
        return runCatching {
            val zip = RemoteZipCore(bytesRangedSource(bytes), "bytes", bytes.size.toLong())
            try {
                zip.ensureMeta()[path]?.let { zip.readDecompressed(it) }
            } finally {
                zip.close()
            }
        }.getOrNull()
    }

    /** 仅列举 ZIP/CBZ 非目录条目；null 过滤器返回空列表，读取失败记录日志。 */
    override fun getFilesName(archivePath: String, filter: ((String) -> Boolean)?): List<String> {
        if (filter == null) return emptyList()
        val file = File(archivePath)
        val name = file.name
        if (!name.endsWith(".zip", true) && !name.endsWith(".cbz", true)) {
            AppLog.put("iOS/鸿蒙端仅支持 zip/cbz 列出条目, 不支持 $name")
            return emptyList()
        }
        return runCatching {
            val bytes = file.readBytes()
            val zip = RemoteZipCore(bytesRangedSource(bytes), name, bytes.size.toLong())
            try {
                zip.ensureMeta().values
                    .map { it.entry.name }
                    .filter { !it.endsWith("/") && filter(it) }
            } finally {
                zip.close()
            }
        }.getOrElse {
            AppLog.put("列举压缩包条目失败: $archivePath\n${it.message}", it)
            emptyList()
        }
    }

    private fun collectFiles(dir: File, out: MutableList<String>) {
        dir.listFiles()?.forEach { f ->
            if (f.isDirectory) collectFiles(f, out) else out.add(f.absolutePath)
        }
    }

    private fun bytesRangedSource(bytes: ByteArray) = RangedSource { offset, length, _, _ ->
        val start = offset.toInt().coerceAtLeast(0)
        val end = (start + length).coerceAtMost(bytes.size)
        if (start >= end) ByteArray(0) else bytes.copyOfRange(start, end)
    }
}

/** iOS/鸿蒙宿主在 AppFilesDirs 初始化后注册。 */
fun registerNativeArchiveProvider() {
    ArchiveProviders.register(NativeArchiveProvider)
}
