package io.legado.app.model.fileBook

import okio.BufferedSource
import okio.use

/**
 * 远程 zip 不整包读结构核心：EOCD 定位 + central directory 解析 + 按需读压缩数据。
 * 无锁，线程安全由调用方保证（app 侧 RemoteZipWrapper 加 @Synchronized）。
 */
class RemoteZipCore(
    private val source: RangedSource,
    private val name: String,
    val fileSize: Long,
) {

    class EntryMetadata(
        /** 中央目录条目; 展示名随条目一起带在 [ZipEntry.displayName] 上, 不另存一份。 */
        val entry: ZipEntry,
        val entryOffset: Int,
        var dataOffset: Long? = null,
    )

    /** 压缩数据切片，语义同 ByteArrayInputStream(bytes, offset, length) */
    class Chunk(val bytes: ByteArray, val offset: Int, val length: Int)

    private var entriesMetadata: HashMap<String, EntryMetadata>? = null
    private var closed = false
    var eocdOffset = 0L; private set
    var centralOffset = 0L; private set
    var entryCount = 0; private set

    /** 预置已缓存的目录定位，跳过 EOCD 探测 */
    fun preset(eocd: Long, central: Long, count: Int) {
        eocdOffset = eocd; centralOffset = central; entryCount = count
    }

    fun ensureMeta(): HashMap<String, EntryMetadata> {
        if (closed) throw IllegalStateException("Closed: $name")
        entriesMetadata?.let { return it }
        if (eocdOffset == 0L) {
            val sSize = if (fileSize > 0) minOf(fileSize, 65600L).toInt() else 65600
            val baseOffset = if (fileSize > 0) fileSize - sSize else 0L
            val data = source.readRange(baseOffset, sSize, fileSize, null)
            val pos = ZipEntryReader.findEocd(data)
            if (pos < 0) throw ZipIOException("No EOCD: $name")
            val dir = ZipEntryReader.parseEocd(data, pos, baseOffset)
            eocdOffset = dir.eocdOffset
            entryCount = dir.entryCount
            centralOffset = dir.centralOffset
        }
        val dir = source.readRange(centralOffset, (eocdOffset - centralOffset).toInt(), fileSize, null)
        // 整包只探测一次代码页, 逐条目解码不重跑检测
        val central = ArrayList<Pair<ZipEntry, ZipCentralName>>(entryCount)
        ZipEntryReader.readCentralDirectory(dir, entryCount) { entry, _, _, _, name ->
            central.add(entry to name)
        }
        val legacyCharset = detectLegacyNameCharset(
            central.mapNotNull { (_, name) ->
                name.rawName.takeIf { name.flags and ZipConstants.CENFLG_EFS == 0 }
            }
        )
        return HashMap<String, EntryMetadata>(entryCount * 2).also { map ->
            central.forEach { (entry, name) ->
                // 展示名写进条目本身: 随图片条目缓存一起持久化, 远程 CBZ 重开不必再猜字符集
                val decoded = entry.copy(
                    displayName = decodeZipEntryName(
                        name.rawName, name.flags, name.extra, legacyCharset
                    )
                )
                map[entry.name] = EntryMetadata(entry = decoded, entryOffset = entry.entryOffset)
            }
            entriesMetadata = map
        }
    }

    /**
     * 用图片条目缓存恢复中央目录。
     *
     * 直接用缓存条目自带的展示名恢复, 不再按原始键重新猜字符集 (旧缓存没有展示名时无从得知
     * 标记位/extra, 猜出来的名字可能与首次解析不一致)。
     *
     * @return true = 缓存可用; false = 旧缓存缺展示名, 已清掉预置, 调用方应走冷路径重新解析
     */
    fun restore(eocd: Long, central: Long, es: List<ZipEntry>): Boolean {
        // 旧缓存 (无 displayName) 是可再生成的, 丢弃它比用猜出来的名字更安全
        if (es.any { it.displayName == null }) {
            // 预置值可能来自 book.wordCount 的图片页数, 不是中央目录条目数: 一并清掉
            preset(0, 0, 0)
            return false
        }
        eocdOffset = eocd; centralOffset = central
        entriesMetadata = HashMap<String, EntryMetadata>(es.size * 2).apply {
            es.forEach { e -> put(e.name, EntryMetadata(entry = e, entryOffset = e.entryOffset)) }
        }
        entryCount = es.size
        return true
    }

    fun close() {
        closed = true; entriesMetadata = null
    }

    /**
     * 首读响应内已到达的数据区字节数。
     *
     * 响应从该条目的 LOC 头开始, 数据区起点 = [ZipConstants.LOCHDR] + LOC 头的名字长度
     * ([ZipConstants.LOCNAM]) + extra 长度 ([ZipConstants.LOCEXT]); 两个长度都从同一次响应的
     * 已读字节里取 (窥视源, 不消费响应), 头尚未读全时按 0 报, 不虚增进度。
     */
    private fun dataRegionBytes(read: Long, head: BufferedSource): Long {
        // LOC 头固定 30 字节: 名字长度在 LOCNAM、extra 长度在 LOCEXT, 两者都从同一次响应的
        // 已读字节里取 (窥视源, 不消费响应)。不能用中央目录的名字长度代替 —— 两者可以不同。
        if (read < ZipConstants.LOCHDR) return 0
        val (nameLen, extraLen) = head.peek().use { src ->
            if (!src.request(ZipConstants.LOCHDR.toLong())) return 0
            src.skip(ZipConstants.LOCNAM.toLong())
            val lens = src.readByteArray(4)
            ZipConstants.readLeShort(lens, 0) to ZipConstants.readLeShort(lens, 2)
        }
        return (read - ZipConstants.LOCHDR - nameLen - extraLen).coerceAtLeast(0)
    }

    /**
     * 读 entry 并出内容：结构读取→解压闭环。
     * method==0（STORED）原样返回，method==8（DEFLATE）走 inflateRaw，其余抛异常。
     *
     * @param onBytes 非空时按 (该 entry 已读数据字节, 该 entry 压缩字节总量) 回调
     */
    fun readDecompressed(m: EntryMetadata, onBytes: ((Long, Long) -> Unit)? = null): ByteArray {
        val chunk = readCompressed(m, onBytes)
        return when (m.entry.method) {
            0 -> if (chunk.offset == 0 && chunk.length == chunk.bytes.size) {
                chunk.bytes
            } else {
                chunk.bytes.copyOfRange(chunk.offset, chunk.offset + chunk.length)
            }

            8 -> {
                val size = m.entry.size.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: -1
                inflateRaw(chunk.bytes, chunk.offset, chunk.length, size)
            }

            else -> throw ZipIOException("Unknown compression method ${m.entry.method}: ${m.entry.name}")
        }
    }

    /** 读 entry 原始压缩数据（不解压），首次读附带解析 LOC 头并缓存数据区偏移 */
    fun readCompressed(m: EntryMetadata, onBytes: ((Long, Long) -> Unit)? = null): Chunk {
        val entry = m.entry
        val cSize = entry.compressedSize.takeIf { it <= Int.MAX_VALUE }?.toInt()
            ?: throw ZipIOException("Too large")
        val cTotal = cSize.toLong()

        // 进度分母统一为该 entry 压缩字节总量: 数据区之后的读取按已读量封顶到 cTotal,
        // 两段读取共用同一分母, 百分比不会回落
        fun progress(base: Long): ((Long, Long, BufferedSource) -> Unit)? = onBytes?.let { cb ->
            { read: Long, _, _ -> cb(minOf(base + read, cTotal), cTotal) }
        }

        m.dataOffset?.let { dOff ->
            val bytes = source.readRange(dOff, cSize, fileSize, progress(0))
            return Chunk(bytes, 0, bytes.size)
        }

        val entryOffset = m.entryOffset.toLong() and 0xffffffffL
        // 本地头位置按原始名字字节数算: 远程条目的键必为逐字节无损映射, 长度即原始字节数
        // (解码后名的字符数不等于字节数, 故不能用 displayName)
        val headerLen = ZipConstants.LOCHDR + m.entry.name.length
        val totalToRead = headerLen + 128 + cSize
        // 首读响应从该条目的 LOC 头开始: 只把数据区字节计入进度 (头部几十字节不算下载量)
        val firstProgress: ((Long, Long, BufferedSource) -> Unit)? = onBytes?.let { cb ->
            { read: Long, _, head: BufferedSource ->
                cb(minOf(dataRegionBytes(read, head), cTotal), cTotal)
            }
        }
        val fullData = source.readRange(entryOffset, totalToRead, fileSize, firstProgress)

        if (fullData.size < ZipConstants.LOCHDR) throw ZipIOException("Read Header Error")

        // 数据区起点按本次响应里 LOC 头自己的名字/extra 长度字段算
        val locNameLen = ZipConstants.readLeShort(fullData, ZipConstants.LOCNAM)
        val locExtraLen = ZipConstants.readLeShort(fullData, ZipConstants.LOCEXT)
        val realDataOff = ZipConstants.LOCHDR + locNameLen + locExtraLen
        m.dataOffset = entryOffset + realDataOff

        val dataInBuffer = fullData.size - realDataOff
        return if (dataInBuffer >= cSize) {
            Chunk(fullData, realDataOff, cSize)
        } else {
            // 补读起点基于真实数据偏移：dataInBuffer<=0 时 buffer 尾尚未到数据区，
            // 不能从 entryOffset+fullData.size 接续（会把 extra 尾部当数据读）
            val available = maxOf(0, dataInBuffer)
            val missing = cSize - available
            val rest = source.readRange(
                entryOffset + realDataOff + available, missing, fileSize, progress(available.toLong())
            )
            val combined = ByteArray(cSize)
            if (available > 0) {
                fullData.copyInto(combined, 0, realDataOff, realDataOff + available)
            }
            rest.copyInto(combined, available, 0, rest.size)
            Chunk(combined, 0, combined.size)
        }
    }
}
