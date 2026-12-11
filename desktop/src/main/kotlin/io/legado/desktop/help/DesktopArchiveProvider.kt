package io.legado.desktop.help

import io.legado.app.constant.AppLog
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.archive.ArchiveExtraction
import io.legado.app.help.archive.ArchiveProvider
import io.legado.app.help.archive.ArchiveProviders
import io.legado.app.help.archive.ZipArchiveCodec
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.utils.MD5Utils
import java.io.File

/** Desktop ZIP provider，使用共享 [ZipArchiveCodec]，解压目录按源文件名隔离。 */
object DesktopArchiveProvider : ArchiveProvider {

    override val tempFolderName: String = "ArchiveTemp"

    override fun deCompress(archivePath: String): ArchiveExtraction {
        val name = archivePath.substringAfterLast('/').substringAfterLast('\\')
        val cachePath = AppFilesDirs.get().cacheDir
        val workDir = File(cachePath, tempFolderName).resolve(MD5Utils.md5Encode16(name))
        workDir.mkdirs()
        val files = ZipArchiveCodec.unArchive(File(archivePath), workDir)
        return ArchiveExtraction(workDir.absolutePath, files.map { it.absolutePath })
    }

    override fun deCompressIsolated(archivePath: String, workKey: String): List<String> {
        val workDir = File(
            FileUtilsCommon.getPath(FileUtilsCommon.getCachePath(), tempFolderName),
            "import-$workKey",
        )
        workDir.mkdirs()
        return ZipArchiveCodec.unArchive(File(archivePath), workDir)
            .map { it.absolutePath }
    }

    override fun getByteArrayContent(bytes: ByteArray, path: String): ByteArray? {
        return runCatching { ZipArchiveCodec.getByteArrayContent(bytes, path) }.getOrNull()
    }

    /** null 过滤器不列举条目；读取失败沿既有日志通道返回空列表。 */
    override fun getFilesName(archivePath: String, filter: ((String) -> Boolean)?): List<String> {
        if (filter == null) return emptyList()
        return runCatching {
            ZipArchiveCodec.getFilesName(File(archivePath), filter)
        }.getOrElse {
            AppLog.put("列举压缩包条目失败: $archivePath\n${it.message}", it)
            emptyList()
        }
    }
}

/** 桌面端 main 入口注册 [ArchiveProvider], 须在任何 JsExtensions 压缩方法调用之前。 */
fun registerDesktopArchiveProvider() {
    ArchiveProviders.register(DesktopArchiveProvider)
}
