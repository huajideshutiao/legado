package io.legado.app.model.fileBook

import io.legado.app.help.file.desktopResolveStoredRef

/**
 * [resolveStoredLocalPath] 的 JVM (desktop) actual 实现。
 *
 * 桌面端落库引用: 数据根下相对引用 (books/, oldCovers/) 对准数据根, 其余 (file: URI/绝对路径) 原样。
 */
actual fun resolveStoredLocalPath(path: String): String {
    return desktopResolveStoredRef(path).absolutePath
}
