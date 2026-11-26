package io.legado.app.utils

/**
 * CRC-32 (IEEE 802.3), 查表法, 与 java.util.zip.CRC32 / zlib crc32 一致。
 *
 * 供 ZIP 结构解析校验条目名 (Unicode Path extra 的 name CRC) 与备份 zip 编解码共用一份实现。
 */
fun crc32(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
    var crc = 0xFFFFFFFF.toInt()
    for (i in offset until offset + length) {
        crc = CRC_TABLE[(crc xor data[i].toInt()) and 0xFF] xor (crc ushr 8)
    }
    return crc xor 0xFFFFFFFF.toInt()
}

/** CRC-32 查表 (多项式 0xEDB88320, 反射形式)。 */
private val CRC_TABLE = IntArray(256) { i ->
    var c = i
    repeat(8) {
        c = if (c and 1 != 0) 0xEDB88320.toInt() xor (c ushr 1) else c ushr 1
    }
    c
}
