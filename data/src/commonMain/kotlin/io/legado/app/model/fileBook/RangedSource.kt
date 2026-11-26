package io.legado.app.model.fileBook

/**
 * 按 Range 读取字节；fileSize<=0 表示未知大小。
 *
 * [onBytes] 非空时随响应体读取逐段回调 (本次已读字节, 本次响应总字节), 供书内图片显示下载进度;
 * 传 null 表示不需要进度, 读取行为与不传时一致。
 */
fun interface RangedSource {
    fun readRange(offset: Long, length: Int, fileSize: Long, onBytes: ((Long, Long) -> Unit)?): ByteArray
}
