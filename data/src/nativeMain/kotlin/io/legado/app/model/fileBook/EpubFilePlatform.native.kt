package io.legado.app.model.fileBook

/**
 * [resolveStoredLocalPath] 的 native (iOS/鸿蒙) actual 实现。
 *
 * native 平台落库引用恒为绝对路径/远程地址, 无相对引用格式, 原样返回。
 */
actual fun resolveStoredLocalPath(path: String): String = path
