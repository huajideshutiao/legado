package io.legado.desktop.help.book

import io.legado.app.model.fileBook.FileBook
import io.legado.app.model.fileBook.ZipEntry
import io.legado.app.model.fileBook.ZipFileWrapper
import io.legado.app.utils.InputStream
import io.legado.desktop.help.archive.DesktopArchiveCodec
import java.io.ByteArrayInputStream
import java.io.File

/**
 * 本地非 zip 压缩包 (rar/7z/cbr 等) 的 [ZipFileWrapper] 实现。
 *
 * 与 app 端 `LocalArchiveWrapper` 同语义 (同一份过滤器口径与同一条解码能力), 解码能力复用
 * [DesktopArchiveCodec] (commons-compress / junrar), 不另写压缩包解析。
 */
internal class DesktopLocalArchiveWrapper(private val file: File) : ZipFileWrapper {

    private var entriesMap: Map<String, ZipEntry>? = null

    private fun getEntriesMap(): Map<String, ZipEntry> =
        entriesMap ?: DesktopArchiveCodec.getFilesName(file) { FileBook.isBookFile(it) }
            .associateWith { ZipEntry(it, false) }
            .also { entriesMap = it }

    override fun getEntry(name: String): ZipEntry? = getEntriesMap()[name]

    override fun getInputStream(entry: ZipEntry): InputStream? =
        DesktopArchiveCodec.getByteArrayContent(file, entry.name)
            ?.let { ByteArrayInputStream(it) }

    override fun entries(): List<ZipEntry> = getEntriesMap().values.toList()

    override fun close() {}
}
