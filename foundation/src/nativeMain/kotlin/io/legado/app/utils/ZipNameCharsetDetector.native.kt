package io.legado.app.utils

/**
 * ZIP 条目名旧编码探测 (iOS / 鸿蒙)。
 *
 * 判定依据全部来自 ICU 的识别器数据 (本仓库 jvmAndAndroidMain `lib/icu4j/CharsetRecog_mbcs.kt`
 * 的同名实现, 即 ICU4J 原样移植): 各编码的合法序列判定 ([nextSjisChar] 等) 与常用字表
 * (频率统计数据)。命中 ICU 常用字更多的编码即该名字的语言。
 *
 * 不使用 ICU 的置信度打分公式: 它按 ICU 源码注释的前提是样本足够长 ("Not many multi-byte
 * chars ... We don't have enough data to have any confidence"), 双字节字符不足 11 个时一律
 * 给 10 分, 而 ZIP 条目名通常只有几到十几个字节 —— 三方同分后只能靠排序取舍, 会把
 * `C4E3 BAC3 CAC0 BDE7`(GBK「你好世界」) 判成日文。故条目名长度上用命中数比较:
 * 唯一最多者胜, 无命中或并列时沿用既有 GBK/Big5 判定 ([detectCharsetName]), 中文名的
 * 既有结果不受影响。
 *
 * 只服务未置 UTF-8 标记的 ZIP 条目名; 其它文本编码检测仍走 [detectCharsetName], 行为不变。
 * 返回名取解码层已支持的写法: 日文 `windows-31j` (CP932), 中文 `GBK` / `Big5`; 无结论 `UTF-8`。
 */
internal actual fun detectZipNameCharset(bytes: ByteArray): String {
    if (bytes.isEmpty()) return "UTF-8"
    val sjisHits = commonCharHits(bytes, SJIS_COMMON_CHARS, ::nextSjisChar)
    val gbHits = commonCharHits(bytes, GB18030_COMMON_CHARS, ::nextGb18030Char)
    val big5Hits = commonCharHits(bytes, BIG5_COMMON_CHARS, ::nextBig5Char)
    return when {
        sjisHits > gbHits && sjisHits > big5Hits -> "windows-31j"
        gbHits > sjisHits && gbHits > big5Hits -> "GBK"
        big5Hits > sjisHits && big5Hits > gbHits -> "Big5"
        // 无常用字证据或并列: 沿用既有 GBK/Big5 判定 (中文名的既有结果保持不变)
        else -> detectCharsetName(bytes) ?: "UTF-8"
    }
}

/** 单字符游标 (对应 ICU `iteratedChar`): 记录原始字节拼成的码值与是否非法。 */
private class CharCursor(private val data: ByteArray) {
    var index = 0
    var charValue = 0
    var error = false

    /** 读下一个字节; 到达结尾返回 -1 (对应 ICU `nextByte`)。 */
    fun nextByte(): Int =
        if (index >= data.size) -1 else data[index++].toInt() and 0xFF
}

/**
 * 按 [nextChar] 逐字符扫描, 统计双字节字符命中 ICU 常用字表 [commonChars] 的次数。
 *
 * 非法序列过多 (与 ICU 相同的放弃条件: 非法数 >= 2 且非法数 * 5 >= 双字节数) 时直接判 0,
 * 表示这些字节不符合该编码的序列规则。
 */
private fun commonCharHits(
    bytes: ByteArray,
    commonChars: List<Int>,
    nextChar: (CharCursor) -> Boolean,
): Int {
    var doubleByteCharCount = 0
    var badCharCount = 0
    var hits = 0
    val cursor = CharCursor(bytes)
    while (nextChar(cursor)) {
        if (cursor.error) {
            badCharCount++
        } else if (cursor.charValue > 0xFF) {
            doubleByteCharCount++
            // ICU: 常用字表不含 4 字节字符, 故按码值二分查找即可
            if (commonChars.binarySearch(cursor.charValue) >= 0) hits++
        }
        if (badCharCount >= 2 && badCharCount * 5 >= doubleByteCharCount) return 0
    }
    return hits
}

/** Shift_JIS 单字符判定 (ICU `CharsetRecog_sjis.nextChar`)。 */
private fun nextSjisChar(cursor: CharCursor): Boolean {
    cursor.error = false
    val firstByte = cursor.nextByte().also { cursor.charValue = it }
    if (firstByte < 0) return false
    // 单字节: ASCII 与半角片假名
    if (firstByte <= 0x7F || (firstByte > 0xA0 && firstByte <= 0xDF)) return true
    val secondByte = cursor.nextByte()
    if (secondByte < 0) return false
    cursor.charValue = (firstByte shl 8) or secondByte
    if (!((secondByte >= 0x40 && secondByte <= 0x7F) || (secondByte >= 0x80 && secondByte <= 0xFF))) {
        cursor.error = true
    }
    return true
}

/** GB18030 单字符判定 (ICU `CharsetRecog_gb_18030.nextChar`)。 */
private fun nextGb18030Char(cursor: CharCursor): Boolean {
    cursor.error = false
    val firstByte = cursor.nextByte().also { cursor.charValue = it }
    if (firstByte < 0) return false
    if (firstByte <= 0x80) return true
    val secondByte = cursor.nextByte()
    cursor.charValue = (cursor.charValue shl 8) or secondByte
    if (firstByte > 0xFE) return true
    if ((secondByte >= 0x40 && secondByte <= 0x7E) || (secondByte >= 0x80 && secondByte <= 0xFE)) {
        return true
    }
    // 4 字节序列: 首字节 + 0x30-0x39 + 0x81-0xFE + 0x30-0x39
    if (secondByte >= 0x30 && secondByte <= 0x39) {
        val thirdByte = cursor.nextByte()
        if (thirdByte >= 0x81 && thirdByte <= 0xFE) {
            val fourthByte = cursor.nextByte()
            if (fourthByte >= 0x30 && fourthByte <= 0x39) {
                cursor.charValue = (cursor.charValue shl 16) or (thirdByte shl 8) or fourthByte
                return true
            }
        }
    }
    cursor.error = true
    return true
}

/** Big5 单字符判定 (ICU `CharsetRecog_big5.nextChar`)。 */
private fun nextBig5Char(cursor: CharCursor): Boolean {
    cursor.error = false
    val firstByte = cursor.nextByte().also { cursor.charValue = it }
    if (firstByte < 0) return false
    if (firstByte <= 0x7F || firstByte == 0xFF) return true
    val secondByte = cursor.nextByte()
    if (secondByte < 0) return false
    cursor.charValue = (cursor.charValue shl 8) or secondByte
    if (secondByte < 0x40 || secondByte == 0x7F || secondByte == 0xFF) {
        cursor.error = true
    }
    return true
}

/** Shift_JIS 常用字表 (ICU `CharsetRecog_sjis.commonChars`, 升序)。 */
private val SJIS_COMMON_CHARS = listOf(
        0x8140, 0x8141, 0x8142, 0x8145, 0x815b, 0x8169, 0x816a, 0x8175, 0x8176, 0x82a0,
        0x82a2, 0x82a4, 0x82a9, 0x82aa, 0x82ab, 0x82ad, 0x82af, 0x82b1, 0x82b3, 0x82b5,
        0x82b7, 0x82bd, 0x82be, 0x82c1, 0x82c4, 0x82c5, 0x82c6, 0x82c8, 0x82c9, 0x82cc,
        0x82cd, 0x82dc, 0x82e0, 0x82e7, 0x82e8, 0x82e9, 0x82ea, 0x82f0, 0x82f1, 0x8341,
        0x8343, 0x834e, 0x834f, 0x8358, 0x835e, 0x8362, 0x8367, 0x8375, 0x8376, 0x8389,
        0x838a, 0x838b, 0x838d, 0x8393, 0x8e96, 0x93fa, 0x95aa
)

/** GB18030 常用字表 (ICU `CharsetRecog_gb_18030.commonChars`, 升序)。 */
private val GB18030_COMMON_CHARS = listOf(
        0xa1a1, 0xa1a2, 0xa1a3, 0xa1a4, 0xa1b0, 0xa1b1, 0xa1f1, 0xa1f3, 0xa3a1, 0xa3ac,
        0xa3ba, 0xb1a8, 0xb1b8, 0xb1be, 0xb2bb, 0xb3c9, 0xb3f6, 0xb4f3, 0xb5bd, 0xb5c4,
        0xb5e3, 0xb6af, 0xb6d4, 0xb6e0, 0xb7a2, 0xb7a8, 0xb7bd, 0xb7d6, 0xb7dd, 0xb8b4,
        0xb8df, 0xb8f6, 0xb9ab, 0xb9c9, 0xb9d8, 0xb9fa, 0xb9fd, 0xbacd, 0xbba7, 0xbbd6,
        0xbbe1, 0xbbfa, 0xbcbc, 0xbcdb, 0xbcfe, 0xbdcc, 0xbecd, 0xbedd, 0xbfb4, 0xbfc6,
        0xbfc9, 0xc0b4, 0xc0ed, 0xc1cb, 0xc2db, 0xc3c7, 0xc4dc, 0xc4ea, 0xc5cc, 0xc6f7,
        0xc7f8, 0xc8ab, 0xc8cb, 0xc8d5, 0xc8e7, 0xc9cf, 0xc9fa, 0xcab1, 0xcab5, 0xcac7,
        0xcad0, 0xcad6, 0xcaf5, 0xcafd, 0xccec, 0xcdf8, 0xceaa, 0xcec4, 0xced2, 0xcee5,
        0xcfb5, 0xcfc2, 0xcfd6, 0xd0c2, 0xd0c5, 0xd0d0, 0xd0d4, 0xd1a7, 0xd2aa, 0xd2b2,
        0xd2b5, 0xd2bb, 0xd2d4, 0xd3c3, 0xd3d0, 0xd3fd, 0xd4c2, 0xd4da, 0xd5e2, 0xd6d0
)

/** Big5 常用字表 (ICU `CharsetRecog_big5.commonChars`, 升序)。 */
private val BIG5_COMMON_CHARS = listOf(
        0xa140, 0xa141, 0xa142, 0xa143, 0xa147, 0xa149, 0xa175, 0xa176, 0xa440, 0xa446,
        0xa447, 0xa448, 0xa451, 0xa454, 0xa457, 0xa464, 0xa46a, 0xa46c, 0xa477, 0xa4a3,
        0xa4a4, 0xa4a7, 0xa4c1, 0xa4ce, 0xa4d1, 0xa4df, 0xa4e8, 0xa4fd, 0xa540, 0xa548,
        0xa558, 0xa569, 0xa5cd, 0xa5e7, 0xa657, 0xa661, 0xa662, 0xa668, 0xa670, 0xa6a8,
        0xa6b3, 0xa6b9, 0xa6d3, 0xa6db, 0xa6e6, 0xa6f2, 0xa740, 0xa751, 0xa759, 0xa7da,
        0xa8a3, 0xa8a5, 0xa8ad, 0xa8d1, 0xa8d3, 0xa8e4, 0xa8fc, 0xa9c0, 0xa9d2, 0xa9f3,
        0xaa6b, 0xaaba, 0xaabe, 0xaacc, 0xaafc, 0xac47, 0xac4f, 0xacb0, 0xacd2, 0xad59,
        0xaec9, 0xafe0, 0xb0ea, 0xb16f, 0xb2b3, 0xb2c4, 0xb36f, 0xb44c, 0xb44e, 0xb54c,
        0xb5a5, 0xb5bd, 0xb5d0, 0xb5d8, 0xb671, 0xb7ed, 0xb867, 0xb944, 0xbad8, 0xbb44,
        0xbba1, 0xbdd1, 0xc2c4, 0xc3b9, 0xc440, 0xc45f
)
