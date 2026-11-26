package io.legado.app.utils

import java.io.File
import java.io.IOException

/**
 * Android 端同目录/同卷原子替换: [File.renameTo] = rename(2), 目标已存在时同卷原子替换,
 * 失败 (目标为目录/跨卷等真实错误) 抛 [IOException]。
 */
internal fun moveReplacing(src: File, dst: File) {
    if (!src.renameTo(dst)) {
        throw IOException("替换落盘失败: ${src.path} → ${dst.path}")
    }
}
