package io.legado.app.model.fileBook

import io.legado.app.utils.InputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/**
 * 本地 .cbz/.zip 文件的 [ZipFileWrapper] 实现 (JVM/Android 共用)。
 *
 * 条目流用 `java.io.InputStream` (JDK `ZipFile.getInputStream` 直出); 契约声明的
 * [io.legado.app.utils.InputStream] 在 jvmAndAndroidMain 是 `typealias` 到 java.io.InputStream,
 * 故此处直接返回 JDK 流即可, 无需包装。
 */
class LocalZipWrapper(private val file: File) : ZipFileWrapper {
    private var zipFile: ZipFile? = null

    /** 条目名键 → 解码后的展示名 (条目身份仍是 [entries] 给出的名字)。 */
    private var displayNames: Map<String, String>? = null

    /** 条目名键 → 枚举得到的 Java 条目对象 (惰性; 只作按名查不到时的兜底, 不用于枚举)。 */
    private var javaEntries: Map<String, java.util.zip.ZipEntry>? = null

    private fun getZipFile(): ZipFile {
        return zipFile ?: ZipFile(file, Charsets.ISO_8859_1).also { zipFile = it }
    }

    /**
     * 按名取 Java 条目对象 ([getEntry] 与 [getInputStream] 共用同一份查找)。
     *
     * 名字能用 ISO-8859-1 表示时才交给库按名查 —— 库原行为(同名重复条目的选择、目录尾 `/`
     * 匹配)优先; 超出该范围的字符 (置 EFS 位的条目名按 UTF-8 解码后含汉字等) 会让库的
     * ZipCoder 直接抛 IllegalArgumentException, 故这类名字与库查不到的名字都改用枚举索引。
     */
    private fun getJavaEntry(name: String): java.util.zip.ZipEntry? {
        if (name.all { it.code <= 0xFF }) {
            getZipFile().getEntry(name)?.let { return it }
        }
        return getJavaEntries()[name]
    }

    override fun getEntry(name: String): ZipEntry? = getJavaEntry(name)?.toZipEntry()

    override fun getInputStream(entry: ZipEntry): InputStream? {
        val javaEntry = getJavaEntry(entry.name) ?: return null
        return getZipFile().getInputStream(javaEntry)
    }

    // 直接迭代库的枚举: 与 ZipFile.entries() 语义一致 (同名条目逐条保留, 不折叠)
    override fun entries(): List<ZipEntry> =
        getZipFile().entries().asSequence().map { it.toZipEntry() }.toList()

    private fun getJavaEntries(): Map<String, java.util.zip.ZipEntry> {
        javaEntries?.let { return it }
        val map = LinkedHashMap<String, java.util.zip.ZipEntry>()
        getZipFile().entries().asSequence().forEach { map[it.name] = it }
        javaEntries = map
        return map
    }

    private fun java.util.zip.ZipEntry.toZipEntry() =
        ZipEntry(name, isDirectory, size, compressedSize, method, time)

    override fun displayName(entry: ZipEntry): String? = getDisplayNames()[entry.name]

    override fun close() {
        zipFile?.close()
        zipFile = null
        displayNames = null
        javaEntries = null
    }

    /**
     * 读中央目录算出条目展示名。
     *
     * 只读文件尾 (定位中央目录) 与中央目录本身这两段元数据, 不解压、不整包读入。
     * 键按标记位与 Java 侧解码规则对齐: 置 EFS 位的名字 Java 按 UTF-8 解码, 其余按打开时的
     * ISO-8859-1 逐字节映射, 因此展示映射与 [entries] 给出的条目名是同一套键。
     */
    private fun getDisplayNames(): Map<String, String> {
        displayNames?.let { return it }
        // 只吞解析/格式/IO 这类普通异常并回退到按包内键显示; 严重 JVM 错误照常抛出,
        // 不能把它们变成"名字解不出"的静默回退
        val names = try {
            readDisplayNames()
        } catch (_: Exception) {
            emptyMap()
        }
        displayNames = names
        return names
    }

    private fun readDisplayNames(): Map<String, String> {
        val infos = ArrayList<Pair<String, ZipCentralName>>()
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            val tailSize = minOf(fileLen, TAIL_READ_SIZE.toLong()).toInt()
            if (tailSize <= ZipConstants.ENDHDR) return emptyMap()
            val tail = ByteArray(tailSize)
            raf.seek(fileLen - tailSize)
            raf.readFully(tail)
            val eocdPos = ZipEntryReader.findEocd(tail)
            if (eocdPos < 0) return emptyMap()
            val dir = ZipEntryReader.parseEocd(tail, eocdPos, fileLen - tailSize)
            val centralLen = (dir.eocdOffset - dir.centralOffset).toInt()
            if (centralLen <= 0) return emptyMap()
            val central = ByteArray(centralLen)
            raf.seek(dir.centralOffset)
            raf.readFully(central)
            ZipEntryReader.readCentralDirectory(central, dir.entryCount) { _, _, _, _, name ->
                infos.add(name.centralKey() to name)
            }
        }
        // 置 EFS 位的名字本就是 UTF-8, 不投入旧编码探测 (与共享核心的采样口径一致)
        val legacyCharset = detectLegacyNameCharset(
            infos.mapNotNull { (_, name) ->
                name.rawName.takeIf { name.flags and ZipConstants.CENFLG_EFS == 0 }
            }
        )
        return infos.associate { (key, info) ->
            key to decodeZipEntryName(info.rawName, info.flags, info.extra, legacyCharset)
        }
    }

    /** 中央目录条目在 Java 侧的条目名: 与 [java.util.zip.ZipFile] 的解码规则一致。 */
    private fun ZipCentralName.centralKey(): String =
        if (flags and ZipConstants.CENFLG_EFS != 0) rawName.decodeToString()
        else rawName.decodeLatin1()

    private companion object {
        /** 定位中央目录末尾记录的最大回读长度 (zip 注释上限 64KB + 固定头)。 */
        const val TAIL_READ_SIZE = 65536 + ZipConstants.ENDHDR
    }
}
