package io.legado.app.model.fileBook

import io.legado.app.utils.EncodingDetect
import io.legado.app.utils.crc32
import io.legado.app.utils.textCharsetCodec
import kotlinx.serialization.Serializable

object ZipConstants {
    const val LOCSIG = 0x04034b50L
    const val LOCHDR = 30
    const val LOCNAM = 26
    const val LOCEXT = 28
    const val CENSIG = 0x02014b50L
    const val CENHDR = 46
    const val CENFLG = 8
    const val CENHOW = 10
    const val CENTIM = 12
    const val CENSIZ = 20
    const val CENLEN = 24
    const val CENNAM = 28
    const val CENEXT = 30
    const val CENCOM = 32
    const val CENOFF = 42
    const val ENDSIG = 0x06054b50L
    const val ENDHDR = 22
    const val ENDTOT = 10
    const val ENDOFF = 16

    /** 中央目录条目标记位: general purpose bit 11 = 名字为 UTF-8 (EFS)。 */
    const val CENFLG_EFS = 0x800

    /** extra 字段 id: Unicode Path (Info-ZIP, 内含 UTF-8 名字)。 */
    const val EXTRA_UNICODE_PATH = 0x7075

    fun readLeShort(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xff) or (b[off + 1].toInt() and 0xff shl 8)
    }

    fun readLeInt(b: ByteArray, off: Int): Int {
        return readLeShort(b, off) or (readLeShort(b, off + 2) shl 16)
    }
}

@Serializable
data class ZipEntry(
    val name: String,
    val isDirectory: Boolean = false,
    val size: Long = -1,
    val compressedSize: Long = -1,
    val method: Int = -1,
    val time: Long = -1,
    val entryOffset: Int = 0,
    /**
     * 解码后的展示/保存名 (按包内代码页); null = 未知 (旧缓存无此字段, 需重新解析)。
     *
     * 条目身份始终是 [name] (逐字节无损映射); 本字段只用于展示与落盘/查库名, 随缓存一起
     * 持久化, 使远程 CBZ 重新打开时不必再猜一次字符集。
     */
    val displayName: String? = null,
)

@Serializable
data class ZipImageCache(
    val entries: List<ZipEntry>, val eocdOffset: Long = 0, val centralOffset: Long = 0
)

/**
 * 中央目录条目的原始名称信息。
 *
 * [rawName] 是该条目在包内的原始名字字节, 既是 extra 校验的输入, 也是读取本地头位置的长度依据
 * (不能用解码后 Unicode 名的字符数); [extra] 为原始 extra 字段 (可能含 Unicode Path 名字)。
 */
class ZipCentralName(
    val flags: Int,
    val rawName: ByteArray,
    val extra: ByteArray?,
)

data class ZipCentralDir(
    val eocdOffset: Long,
    val centralOffset: Long,
    val entryCount: Int
)

object ZipEntryReader {
    fun findEocd(data: ByteArray): Int {
        return (data.size - ZipConstants.ENDHDR downTo 0).firstOrNull {
            ZipConstants.readLeInt(data, it) == ZipConstants.ENDSIG.toInt()
        } ?: -1
    }

    fun parseEocd(data: ByteArray, pos: Int, baseOffset: Long = 0): ZipCentralDir {
        val count = ZipConstants.readLeShort(data, pos + ZipConstants.ENDTOT)
        val centralOffset =
            ZipConstants.readLeInt(data, pos + ZipConstants.ENDOFF).toLong() and 0xffffffffL
        return ZipCentralDir(
            eocdOffset = baseOffset + pos,
            centralOffset = centralOffset,
            entryCount = count
        )
    }

    fun readCentralDirectory(
        data: ByteArray,
        entryCount: Int,
        onEntry: (entry: ZipEntry, nameLen: Int, extraLen: Int, commentLen: Int, name: ZipCentralName) -> Unit
    ) {
        var p = 0
        repeat(entryCount) {
            if (ZipConstants.readLeInt(data, p) != ZipConstants.CENSIG.toInt()) {
                throw ZipIOException("Wrong Central Sig")
            }
            val flags = ZipConstants.readLeShort(data, p + ZipConstants.CENFLG)
            val method = ZipConstants.readLeShort(data, p + ZipConstants.CENHOW)
            val dostime = ZipConstants.readLeInt(data, p + ZipConstants.CENTIM)
            val csize = ZipConstants.readLeInt(data, p + ZipConstants.CENSIZ)
            val size = ZipConstants.readLeInt(data, p + ZipConstants.CENLEN)
            val nameLen = ZipConstants.readLeShort(data, p + ZipConstants.CENNAM)
            val extraLen = ZipConstants.readLeShort(data, p + ZipConstants.CENEXT)
            val commentLen = ZipConstants.readLeShort(data, p + ZipConstants.CENCOM)
            val offset = ZipConstants.readLeInt(data, p + ZipConstants.CENOFF)

            val nameStart = p + ZipConstants.CENHDR
            val rawName = data.copyOfRange(nameStart, nameStart + nameLen)
            val extraStart = nameStart + nameLen
            val entry = ZipEntry(
                // 定位键: 逐字节无损映射, 与原始名称字节一一对应
                name = rawName.decodeLatin1(),
                isDirectory = false,
                method = method,
                size = size.toLong() and 0xffffffffL,
                compressedSize = csize.toLong() and 0xffffffffL,
                time = dostime.toLong(),
                entryOffset = offset
            )
            val name = ZipCentralName(
                flags = flags,
                rawName = rawName,
                extra = if (extraLen > 0) data.copyOfRange(extraStart, extraStart + extraLen) else null,
            )
            onEntry(entry, nameLen, extraLen, commentLen, name)
            p += ZipConstants.CENHDR + nameLen + extraLen + commentLen
        }
    }
}

/** 逐字节无损映射 (ISO-8859-1 语义), 与原始名称字节一一对应。 */
fun ByteArray.decodeLatin1(offset: Int = 0, length: Int = size - offset): String {
    return CharArray(length) { (this[offset + it].toInt() and 0xff).toChar() }.concatToString()
}

/** 未置 UTF-8 标记的条目名兜底代码页: 日本用户常见的 Windows 日文代码页。 */
private const val LEGACY_JAPANESE_CHARSET = "windows-31j"

/** 整包名字探测的取样条目数 (避免逐条目重跑检测)。 */
private const val LEGACY_NAME_SAMPLE = 5

/**
 * 整包探测未置 UTF-8 标记的条目名代码页。
 *
 * 只取前几个含非 ASCII 字节的名字拼一次交给条目名检测入口 ([EncodingDetect.getZipNameEncode]:
 * Android/桌面为 icu4j; iOS/鸿蒙按 ICU 常用字表判定日文/中文代码页), 结果供
 * [decodeZipEntryName] 逐条目使用。
 *
 * @return null = 包里没有非 ASCII 名字 (无需探测)
 */
fun detectLegacyNameCharset(names: List<ByteArray>): String? {
    val sample = names.asSequence()
        .filter { raw -> raw.any { (it.toInt() and 0xFF) > 0x7F } }
        .take(LEGACY_NAME_SAMPLE)
        .fold(ByteArray(0)) { acc, raw -> acc + raw }
    if (sample.isEmpty()) return null
    return EncodingDetect.getZipNameEncode(sample)
}

/**
 * zip 条目名解码: 原始名称字节 → 展示/保存名。
 *
 * 条目身份仍是原始字节 ([ZipEntry.name] 为逐字节无损映射), 解码结果只用于展示与落盘/查库名。
 * 判定顺序:
 * 1. general purpose bit 11 (EFS): 规范规定名字为 UTF-8, 且此时不应再写 Unicode Path extra;
 * 2. Unicode Path extra (0x7075): 供未置 EFS 的兼容写法, 版本 1 且其 name CRC 与原始字节
 *    一致才采用 (APPNOTE 6.3.10 §4.6.9/D.2; 同 Commons Compress `!hasUTF8Flag && useUnicodeExtraFields`);
 * 3. 原始字节本身是合法 UTF-8 (不少工具不置标记直接写 UTF-8);
 * 4. [legacyCharset] (整包探测结果, 见 [detectLegacyNameCharset]);
 * 5. 仍解不出可用结果时按 [LEGACY_JAPANESE_CHARSET] 解一次;
 * 6. 都不行则按逐字节无损映射返回, 不丢条目、也不改定位键。
 *
 * @param legacyCharset 整包探测出的代码页名; null = 未探测/无结论
 */
fun decodeZipEntryName(
    rawName: ByteArray,
    flags: Int,
    extra: ByteArray?,
    legacyCharset: String? = null,
): String {
    if (rawName.isEmpty()) return ""
    // 置 EFS 位的名字就是 UTF-8, 优先于 extra: 规范下此时 extra 不应存在, 存在也不该覆盖它
    if (flags and ZipConstants.CENFLG_EFS != 0) return rawName.decodeToString()
    unicodePathName(rawName, extra)?.let { return it }
    decodeUtf8Strict(rawName)?.let { return it }
    for (charset in listOfNotNull(legacyCharset, LEGACY_JAPANESE_CHARSET).distinct()) {
        val text = decodeOrNull(rawName, charset) ?: continue
        if (!text.contains('�')) return text
    }
    return rawName.decodeLatin1()
}

/**
 * Unicode Path extra (0x7075) 内的 UTF-8 名字。
 *
 * 结构: id(2) + data size(2) + version(1) + name CRC32(4) + UTF-8 名字。CRC 覆盖该条目的原始
 * 名字字节, 不一致说明 extra 与本条目不同步 (工具改名未更新), 不得采用。
 */
private fun unicodePathName(rawName: ByteArray, extra: ByteArray?): String? {
    if (extra == null) return null
    var p = 0
    while (p + 4 <= extra.size) {
        val id = ZipConstants.readLeShort(extra, p)
        val size = ZipConstants.readLeShort(extra, p + 2)
        val dataStart = p + 4
        if (dataStart + size > extra.size) return null
        if (id == ZipConstants.EXTRA_UNICODE_PATH) {
            if (size < 5 || extra[dataStart].toInt() != 1) return null
            if (ZipConstants.readLeInt(extra, dataStart + 1) != crc32(rawName)) return null
            val name = decodeUtf8Strict(extra.copyOfRange(dataStart + 5, dataStart + size))
            return name?.takeIf { it.isNotEmpty() }
        }
        p = dataStart + size
    }
    return null
}

/** 严格 UTF-8 解码: 有非法序列返回 null (不产生替换符)。 */
private fun decodeUtf8Strict(bytes: ByteArray): String? =
    runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()

/** 按代码页解码; 该端不支持此代码页时返回 null。 */
private fun decodeOrNull(bytes: ByteArray, charsetName: String): String? =
    runCatching { textCharsetCodec(charsetName).decode(bytes) }.getOrNull()
