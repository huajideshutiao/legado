package io.legado.app.model.fileBook

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.legado.app.utils.InputStream
import io.legado.app.utils.compress.LibArchiveUtils
import java.io.ByteArrayInputStream

class LocalArchiveWrapper(private val pfd: ParcelFileDescriptor) : ZipFileWrapper {
    private var entriesMap: Map<String, ZipEntry>? = null

    private fun getEntriesMap(): Map<String, ZipEntry> {
        // 过滤器必须非空: LibArchiveUtils 的空过滤器语义是"一条都不收"
        return entriesMap ?: LibArchiveUtils.getFilesName(pfd) { FileBook.isBookFile(it) }
            .associateWith { ZipEntry(it, false) }
            .also { entriesMap = it }
    }

    override fun getEntry(name: String): ZipEntry? = getEntriesMap()[name]

    override fun getInputStream(entry: ZipEntry): InputStream? {
        val dupPfd = pfd.dup()
        Os.lseek(dupPfd.fileDescriptor, 0, OsConstants.SEEK_SET)
        val data = ParcelFileDescriptor.AutoCloseInputStream(dupPfd).use {
            LibArchiveUtils.getByteArrayContent(it, entry.name)
        }
        return data?.let { ByteArrayInputStream(it) }
    }

    override fun entries(): List<ZipEntry> = getEntriesMap().values.toList()

    override fun close() {}
}
