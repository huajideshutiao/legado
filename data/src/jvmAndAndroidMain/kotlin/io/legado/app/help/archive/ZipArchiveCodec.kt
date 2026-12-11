package io.legado.app.help.archive

import io.legado.app.constant.AppPattern
import io.legado.app.utils.EncodingDetect
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import org.replikativ.zstd.ZstdJavaInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipException

/** Android/JVM 共用的 ZIP 解压、条目列举及内容读取。传入通道由本对象关闭。 */
object ZipArchiveCodec {

    fun checkArchive(name: String) {
        require(AppPattern.archiveFileRegex.matches(name)) { "Unexpected file suffix" }
    }

    fun unArchive(
        archiveFile: File,
        destDir: File,
        filter: ((String) -> Boolean)? = null
    ): List<File> {
        checkArchive(archiveFile.name)
        return archiveFile.inputStream().use { unArchive(it.channel, destDir, filter) }
    }

    fun unArchive(
        channel: SeekableByteChannel,
        destDir: File,
        filter: ((String) -> Boolean)? = null
    ): List<File> = withZip(channel) { zip ->
        val files = mutableListOf<File>()
        destDir.mkdirs()
        val destPath = destDir.canonicalPath
        val windows = File.separatorChar == '\\'
        val destPrefix = if (destPath.endsWith(File.separator)) destPath else destPath + File.separator
        for (entry in zip.entries) {
            val name = decodeZipName(entry)
            val entryFile = File(destDir, name)
            val entryPath = entryFile.canonicalPath
            val insideDestination = entryPath.equals(destPath, ignoreCase = windows) ||
                entryPath.startsWith(destPrefix, ignoreCase = windows)
            if (!insideDestination) {
                throw SecurityException("压缩文件只能解压到指定路径")
            }
            if (entry.isDirectory) {
                if (!entryFile.exists()) entryFile.mkdirs()
                continue
            }
            entryFile.parentFile?.takeIf { !it.exists() }?.mkdirs()
            if (filter != null && !filter(name)) continue
            entryFile.outputStream().use { copyEntry(zip, entry, it) }
            files.add(entryFile)
        }
        files
    }

    /** 排除目录；底层 null 过滤器列出全部条目，由各入口保留自己的过滤器契约。 */
    fun getFilesName(
        archiveFile: File,
        filter: ((String) -> Boolean)? = null
    ): List<String> {
        checkArchive(archiveFile.name)
        return archiveFile.inputStream().use { getFilesName(it.channel, filter) }
    }

    fun getFilesName(
        channel: SeekableByteChannel,
        filter: ((String) -> Boolean)? = null
    ): List<String> = withZip(channel) { zip ->
        zip.entries.asSequence().filter { !it.isDirectory }.map(::decodeZipName)
            .filter { filter == null || filter(it) }.toList()
    }

    /** 读取首个同名非目录条目；未找到返回 null，解码和完整性错误向外抛出。 */
    fun getByteArrayContent(bytes: ByteArray, path: String): ByteArray? =
        zipBuilder().setByteArray(bytes).get().use { zip ->
            val entry = zip.entries.asSequence()
                .firstOrNull { !it.isDirectory && decodeZipName(it) == path }
                ?: return@use null
            ByteArrayOutputStream().use { out ->
                copyEntry(zip, entry, out)
                out.toByteArray()
            }
        }

    private fun zipBuilder(): ZipFile.Builder = ZipFile.builder()
        .setZstdInputStreamFactory { ZstdJavaInputStream(it) }

    private inline fun <T> withZip(channel: SeekableByteChannel, block: (ZipFile) -> T): T =
        channel.use { zipBuilder().setSeekableByteChannel(it).get().use(block) }

    private fun copyEntry(zip: ZipFile, entry: ZipArchiveEntry, out: OutputStream) {
        CheckedInputStream(zip.getInputStream(entry), CRC32()).use { input ->
            val size = input.copyTo(out)
            if (size != entry.size) throw ZipException("ZIP entry size mismatch: ${entry.name}")
            if (input.checksum.value != entry.crc) {
                throw ZipException("ZIP entry CRC mismatch: ${entry.name}")
            }
        }
    }

    private fun decodeZipName(entry: ZipArchiveEntry): String {
        if (entry.generalPurposeBit.usesUTF8ForNames() ||
            entry.nameSource == ZipArchiveEntry.NameSource.UNICODE_EXTRA_FIELD
        ) return entry.name
        val raw = entry.rawName ?: return entry.name
        val charsetName = runCatching { EncodingDetect.getEncode(raw) }.getOrNull()
        val charset = charsetName?.let { runCatching { Charset.forName(it) }.getOrNull() }
        return String(raw, charset ?: StandardCharsets.UTF_8)
    }
}
