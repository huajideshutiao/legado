package io.legado.app.model.fileBook

import okio.BufferedSource

/**
 * 按 Range 读取字节；fileSize<=0 表示未知大小。
 *
 * [onBytes] 非空时随响应体读取逐段回调 (本次已读字节, 本次响应总字节, 已读字节的窥视源), 供书内图片
 * 显示下载进度; 传 null 表示不需要进度, 读取行为与不传时一致。窥视源只读不消费, 供调用方在首读响应里
 * 解析自身头部 (如 zip 的 LOC 头) 并扣掉非数据区字节; 原响应读完/关闭后它即失效, 只能当次使用。
 */
fun interface RangedSource {
    fun readRange(
        offset: Long,
        length: Int,
        fileSize: Long,
        onBytes: ((Long, Long, BufferedSource) -> Unit)?,
    ): ByteArray
}
