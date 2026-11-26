package io.legado.app.utils

import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * JVM 桌面端同目录/同卷原子替换: Files.move(ATOMIC_MOVE + REPLACE_EXISTING),
 * 跨卷等平台真实异常 (AtomicMoveNotSupportedException 等 IOException 子类) 原样抛出。
 */
internal fun moveReplacing(src: File, dst: File) {
    Files.move(
        src.toPath(),
        dst.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE,
    )
}
