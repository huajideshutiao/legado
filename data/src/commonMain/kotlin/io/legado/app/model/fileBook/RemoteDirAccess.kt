package io.legado.app.model.fileBook

import io.legado.app.constant.BookType
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.coroutine.runBlockingInScope
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.analyzeRule.AnalyzeUrlCore
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.utils.InputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * 远程目录书的目录访问 (WebDav, 四端共用)。
 *
 * 目录书现有的章节/卷/页模型只经平台目录入口 ([FileBookAccessor.listDirChildren] /
 * [FileBookAccessor.openLocalFileRef]) 访问目录; 这里给"引用来路是远程引用"的那一支提供
 * 同一形状的同步实现, 章节模型本身不改:
 * - 列举 = 对该目录发一次远程列目录 (逐层);
 * - 打开 = 下载该文件后返回输入流 (漫画页/歌词侧车);
 * - 子项引用保留父引用的服务器身份, 后续读取继续按该服务器解析认证。
 *
 * 同步形态与平台入口一致 (章节装载与图片读取本来就在 IO 线程上执行);
 * 阻塞等待沿用项目既有的同步桥接, 不另造线程模型。
 */
object RemoteDirAccess {

    fun isRemoteRef(ref: String): Boolean = ref.startsWith(BookType.webDavTag)

    /** 列目录一级子项 (失败原样抛出, 由目录书的既有失败处理接管)。 */
    fun listChildren(dirRef: String, parent: Job? = null): List<DirEntry> {
        val path = remotePath(dirRef)
        val serverId = serverIdOf(path)
        // 客户端在阻塞块外取: 取客户端自身要读库 (内部已有同步桥), 不与本次网络等待嵌套
        val webDav = clientFor(path, parent)
        return blocking(parent) {
            webDav.listFiles().map { file ->
                DirEntry(
                    name = file.displayName,
                    isDir = file.isDir,
                    ref = refOf(file.path, serverId),
                    size = file.size,
                    lastModified = file.lastModify,
                )
            }
        }
    }

    /** 打开远程目录书里的文件引用 (漫画页/歌词)。 */
    fun openFile(ref: String): InputStream {
        val webDav = clientFor(remotePath(ref), null)
        return runBlockingInScope(EmptyCoroutineContext) { webDav.downloadInputStream() }
    }

    /** 读取远程目录书里的文件全部字节 (侧车元数据/封面)。 */
    fun readBytes(ref: String, parent: Job? = null): ByteArray {
        val webDav = clientFor(remotePath(ref), parent)
        return blocking(parent) { webDav.download() }
    }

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

    private fun clientFor(path: String, parent: Job?): WebDav {
        // 默认服务器的凭据是进程级缓存: 冷启动直接打开远程目录书时补一次认证
        if (AnalyzeUrlCore(path).serverID == null && AppWebDavShared.authorization == null) {
            try {
                blocking(parent) { AppWebDavShared.upConfig() }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                // 认证失败由下方取客户端失败如实报出
            }
        }
        return AppWebDavShared.webDavForPath(path)
            ?: throw NoStackTraceException("webDav没有配置")
    }

    /**
     * 同步桥接: 把本请求 Job 接到阻塞内的网络调用上, 取消时中止真实请求。
     *
     * SupervisorJob 只向上转发取消: 读取失败仍抛回调用方, 不取消整个请求。
     */
    private fun <T> blocking(parent: Job?, block: suspend () -> T): T {
        val supervisor = parent?.let { SupervisorJob(it) }
        return try {
            runBlockingInScope(supervisor ?: EmptyCoroutineContext) { block() }
        } finally {
            supervisor?.complete()
        }
    }
}
