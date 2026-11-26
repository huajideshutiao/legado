package io.legado.app.ui.book.manage

import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isRemoteRefBook
import io.legado.app.help.book.isRemoteVideo
import io.legado.app.help.book.isType

/**
 * 本书是否允许删本地源文件。
 *
 * 远端视频的源文件在 WebDav 远端; 媒体/漫画目录书的 bookUrl 是整个目录的引用,
 * 其余远端引用书 (webDav:: 引用或 http 地址) 的源文件也不在本机:
 * 移出书架只能删记录和应用缓存/封面, 绝不删除目录、目录内文件或远端条目。
 */
fun Book.canDeleteLocalSourceFile(): Boolean =
    isLocal && !isRemoteVideo && !isRemoteRefBook && !isType(BookType.mediaDir)
