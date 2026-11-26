package io.legado.app.utils

/**
 * 字符集检测 expect/actual 门面。
 *
 * 底层 icu4j [io.legado.app.lib.icu4j.CharsetDetector] (JVM 专属, 大量 java.io.InputStream/Reader
 * 与 java.util.Arrays/Collections) 进不了 commonMain; 抽出最小签名到 expect 函数:
 *
 * - commonMain: [detectCharsetName] 接收 ByteArray, 返回 nullable charset 名 (null = 未匹配);
 * - jvmAndAndroidMain actual: 委托 CharsetDetector().setText(bytes).detect()?.name, 行为不变。
 *
 * 仅 [EncodingDetect.getEncode] 内部调用, 不对外暴露。
 */
internal expect fun detectCharsetName(bytes: ByteArray): String?

/**
 * ZIP 条目名旧编码探测 (只服务未置 UTF-8 标记的条目名, 见 [EncodingDetect.getZipNameEncode])。
 *
 * 与 [detectCharsetName] 分开: 条目名是文件名片段而非正文, 判定口径需与正文检测隔离
 * (正文检测行为不因本函数改变)。
 *
 * @return 代码页名; 无结论时为 "UTF-8"
 */
internal expect fun detectZipNameCharset(bytes: ByteArray): String
