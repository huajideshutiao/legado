package io.legado.app.model.fileBook

/**
 * [resolveStoredLocalPath] 的 Android actual 实现。
 *
 * Android 恒存绝对路径 (externalFiles/covers), 无相对引用格式, 原样返回。
 */
actual fun resolveStoredLocalPath(path: String): String = path
