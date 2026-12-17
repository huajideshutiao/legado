package io.legado.app.model.fileBook

import io.legado.app.constant.BookType
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.utils.InputStream
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 远程目录书的 WebDav 访问 (四端共用)。
 *
 * 列目录与读取侧车继承调用协程; 同步文件输入流入口在方法边界阻塞等待。
 * 子项引用保留父引用的服务器身份, 后续读取按该服务器解析认证。
 */
object RemoteDirAccess {

    fun isRemoteRef(ref: String): Boolean = ref.startsWith(BookType.webDavTag)

    /** 列目录一级子项 (失败原样抛出, 由目录书的既有失败处理接管)。 */
    suspend fun listChildren(dirRef: String): List<DirEntry> {
        val path = remotePath(dirRef)
        val serverId = serverIdOf(path)
        return clientFor(path).listFiles().map { file ->
            DirEntry(
                name = file.displayName,
                isDir = file.isDir,
                ref = refOf(file.path, serverId),
                size = file.size,
                lastModified = file.lastModify,
            )
        }
    }

    /** 打开远程目录书里的文件引用 (漫画页/歌词)。 */
    fun openFile(ref: String): InputStream = runBlockingInScope(EmptyCoroutineContext) {
        clientFor(remotePath(ref)).downloadInputStream()
    }

    /** 读取远程目录书里的文件全部字节 (侧车元数据/封面)。 */
    suspend fun readBytes(ref: String): ByteArray = clientFor(remotePath(ref)).download()

    /** 目录显示名 (目录书书名兜底)。 */
    fun displayName(ref: String): String {
        val url = CustomUrl(remotePath(ref)).getUrl().trimEnd('/')
        return url.substringAfterLast('/').ifBlank { url }
    }

    private fun remotePath(ref: String): String = ref.substring(BookType.webDavTag.length)

    private fun serverIdOf(path: String): Long? =
        (CustomUrl(path).getAttr()["serverID"] as? Number)?.toLong()

    private fun refOf(path: String, serverId: Long?): String =
        BookType.webDavTag + CustomUrl(path).putAttribute("serverID", serverId).toString()

    private suspend fun clientFor(path: String): WebDav =
        AppWebDavShared.webDavForPathAwait(path)
            ?: throw NoStackTraceException("webDav没有配置")
}
