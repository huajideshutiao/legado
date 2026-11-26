package io.legado.app.utils

import io.legado.app.lib.icu4j.CharsetDetector

/**
 * 字符集检测 actual (jvmAndAndroid)。
 *
 * 详见 commonMain/utils/CharsetDetectorPlatform.kt expect 注释。
 * 实现逻辑与原 jvmAndAndroidMain 端 EncodingDetect.getEncode(ByteArray) 一致, 行为不变。
 */
internal actual fun detectCharsetName(bytes: ByteArray): String? =
    CharsetDetector().setText(bytes).detect()?.name

/**
 * icu4j 本身含 Shift_JIS/GB18030/Big5 识别器, 条目名与正文同一套结论 (无匹配按 UTF-8)。
 *
 * 日文结果统一映射成 `windows-31j` (MS932): icu4j 的 Shift_JIS 识别器按 CP932 的字节结构判定,
 * 而 Java 的 `Shift_JIS` 字符集不含 CP932 扩展区, 按它解码会与 iOS/鸿蒙的 MS932 结果不一致。
 * 只作用于条目名入口, 正文检测 ([detectCharsetName]) 与文本解码行为不变。
 */
internal actual fun detectZipNameCharset(bytes: ByteArray): String =
    when (val name = detectCharsetName(bytes)) {
        null -> "UTF-8"
        "Shift_JIS" -> "windows-31j"
        else -> name
    }
