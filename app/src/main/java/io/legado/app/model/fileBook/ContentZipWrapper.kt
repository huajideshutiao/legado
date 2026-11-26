package io.legado.app.model.fileBook

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.legado.app.constant.AppLog
import io.legado.app.utils.InputStream
import java.io.EOFException
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

class ContentZipWrapper(private val pfd: ParcelFileDescriptor) : ZipFileWrapper {
    private var entriesMap: HashMap<String, ZipEntry>? = null
    private val entryOffsets = HashMap<String, Int>()

    /** 原始名字键 → 解码后的展示名 (条目身份仍是原始键)。 */
    private val displayNames = HashMap<String, String>()

    private fun seek(pos: Long) = Os.lseek(pfd.fileDescriptor, pos, OsConstants.SEEK_SET)

    private fun currentPosition() = Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_CUR)

    private fun length() = Os.fstat(pfd.fileDescriptor).st_size

    private fun readFully(b: ByteArray, off: Int = 0, len: Int = b.size) {
        var n = 0
        while (n < len) {
            val count = Os.read(pfd.fileDescriptor, b, off + n, len - n)
            if (count < 0) throw EOFException()
            n += count
        }
    }

    @Synchronized
    private fun readEntries(): HashMap<String, ZipEntry> {
        entriesMap?.let { return it }

        val fileLen = length()
        val sSize = minOf(fileLen, 65536L + ZipConstants.ENDHDR).toInt()
        val data = ByteArray(sSize)
        val sPos = fileLen - sSize
        seek(sPos)
        readFully(data)
        val pos = ZipEntryReader.findEocd(data)
        if (pos < 0) throw ZipException("central directory not found")

        val dir = ZipEntryReader.parseEocd(data, pos, sPos)
        val count = dir.entryCount
        val centralOffset = dir.centralOffset

        val entries = HashMap<String, ZipEntry>(count + count / 2)
        // 名字解码所需: 原始名字字节 + 标记位 + extra (Unicode Path), 按中央目录顺序收集
        val nameInfos = ArrayList<ZipCentralName>(count)
        seek(centralOffset)
        val ebs = ByteArray(ZipConstants.CENHDR)

        repeat(count) {
            readFully(ebs)
            if (ZipConstants.readLeInt(ebs, 0) != ZipConstants.CENSIG.toInt())
                throw ZipException("Wrong Central Directory signature")

            val flags = ZipConstants.readLeShort(ebs, ZipConstants.CENFLG)
            val method = ZipConstants.readLeShort(ebs, ZipConstants.CENHOW)
            val dostime = ZipConstants.readLeInt(ebs, ZipConstants.CENTIM)
            val csize = ZipConstants.readLeInt(ebs, ZipConstants.CENSIZ)
            val size = ZipConstants.readLeInt(ebs, ZipConstants.CENLEN)
            val nameLen = ZipConstants.readLeShort(ebs, ZipConstants.CENNAM)
            val extraLen = ZipConstants.readLeShort(ebs, ZipConstants.CENEXT)
            val commentLen = ZipConstants.readLeShort(ebs, ZipConstants.CENCOM)
            val offset = ZipConstants.readLeInt(ebs, ZipConstants.CENOFF)

            val nameBytes = ByteArray(nameLen)
            readFully(nameBytes)
            val name = String(nameBytes, Charsets.ISO_8859_1)

            val extraBytes = if (extraLen > 0) ByteArray(extraLen).also { readFully(it) } else null
            if (commentLen > 0) seek(currentPosition() + commentLen)
            nameInfos.add(ZipCentralName(flags, nameBytes, extraBytes))

            entries[name] = ZipEntry(
                name = name,
                isDirectory = false,
                size = size.toLong() and 0xffffffffL,
                compressedSize = csize.toLong() and 0xffffffffL,
                method = method,
                time = dostime.toLong()
            ).also {
                entryOffsets[name] = offset
            }
        }

        // 整包只探测一次代码页, 再逐条目解码展示名 (与远端包同一套公共解码)
        // 置 EFS 位的名字本就是 UTF-8, 不投入旧编码探测 (与共享核心的采样口径一致)
        val legacyCharset = detectLegacyNameCharset(
            nameInfos.mapNotNull { info ->
                info.rawName.takeIf { info.flags and ZipConstants.CENFLG_EFS == 0 }
            }
        )
        nameInfos.forEach { info ->
            // 键用原始名字字节的 ISO-8859-1 映射, 与本类条目名 (同编码) 逐字节一致
            displayNames[info.rawName.decodeLatin1()] =
                decodeZipEntryName(info.rawName, info.flags, info.extra, legacyCharset)
        }

        entriesMap = entries
        return entries
    }

    override fun displayName(entry: ZipEntry): String? {
        readEntries()
        return displayNames[entry.name]
    }

    override fun getEntry(name: String) = readEntries()[name]

    override fun getInputStream(entry: ZipEntry): InputStream? {
        return try {
            val offset = entryOffsets[entry.name] ?: return null
            synchronized(pfd) {
                val entryOffset = offset.toLong() and 0xffffffffL
                seek(entryOffset)
                val locBuf = ByteArray(ZipConstants.LOCHDR)
                readFully(locBuf)

                if (ZipConstants.readLeInt(locBuf, 0) != ZipConstants.LOCSIG.toInt())
                    throw ZipException("Wrong Local header signature")

                val nameLen = ZipConstants.readLeShort(locBuf, ZipConstants.LOCNAM)
                val extraLen = ZipConstants.readLeShort(locBuf, ZipConstants.LOCEXT)
                val dataOffset = entryOffset + ZipConstants.LOCHDR + nameLen + extraLen

                val inputStream =
                    PartialInputStream(pfd, dataOffset, dataOffset + entry.compressedSize)
                when (entry.method) {
                    0 -> inputStream
                    8 -> InflaterInputStream(inputStream, Inflater(true))
                    else -> throw ZipException("Unknown compression method ${entry.method}")
                }
            }
        } catch (e: Exception) {
            AppLog.put("ContentZipWrapper getInputStream Error: ${e.localizedMessage}", e)
            null
        }
    }

    override fun entries(): List<ZipEntry> = readEntries().values.toList()

    override fun close() {}

    private class PartialInputStream(
        private val pfd: ParcelFileDescriptor, private var filepos: Long, private val end: Long
    ) : InputStream() {
        override fun available(): Int = minOf((end - filepos).toInt(), Int.MAX_VALUE)

        override fun read(): Int {
            if (filepos >= end) return -1
            return synchronized(pfd) {
                Os.lseek(pfd.fileDescriptor, filepos++, OsConstants.SEEK_SET)
                val b = ByteArray(1)
                val count = Os.read(pfd.fileDescriptor, b, 0, 1)
                if (count < 0) -1 else b[0].toInt() and 0xff
            }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (filepos >= end) return -1
            var length = len
            if (length > end - filepos) {
                length = (end - filepos).toInt()
            }
            return synchronized(pfd) {
                Os.lseek(pfd.fileDescriptor, filepos, OsConstants.SEEK_SET)
                val count = Os.read(pfd.fileDescriptor, b, off, length)
                if (count > 0) filepos += count
                count
            }
        }

        override fun skip(n: Long): Long {
            var amount = n
            if (amount > end - filepos) amount = end - filepos
            filepos += amount
            return amount
        }
    }
}
