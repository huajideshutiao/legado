package io.legado.app.model.remote

import io.legado.app.constant.AppPattern.archiveFileRegex
import io.legado.app.constant.AppPattern.bookFileRegex
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDavShared
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavAuthProvider
import io.legado.app.lib.webdav.WebDavFile
import io.legado.app.model.fileBook.FileBookProviders
import io.legado.app.utils.isNetworkAvailable
import kotlinx.coroutines.runBlocking

/**
 * WebDav 远程书籍管理 (下沉自 app 端 `model/remote/RemoteBookWebDav.kt`)。
 *
 * Android 专属依赖已换成 KMP 抽象, 行为不变:
 * `FileBook.saveBookFile` → [FileBookProviders]，上传后由 [AppWebDavShared] 提交来源。
 * `bookUrl.toUri()` + content scheme 分支 → [uploadLocalBook] expect/actual。
 *
 * # 已上移出本类的部分
 * [getRemoteBook] / [downloadRemoteBook] 的实现现置于共享层 [AppWebDavShared] (四端共用),
 * 本类仅保留 [RemoteBookManager] 的实现位并转发。
 * [upload] 使用本实例的根路径和凭据，通过 [uploadLocalBook] 读取 Android 的 content 引用。
 */
class RemoteBookWebDav(
    val rootBookUrl: String,
    val authorization: Authorization,
    val serverID: Long? = null,
    /**
     * 配置绑定客户端的动态认证 (默认配置实例传入); 为 null 表示固定认证 (自定义服务器)。
     *
     * 本类实例可能整个进程存活, 只有带 provider 才能在用户改密码后仍用新凭据。
     */
    private val authProvider: WebDavAuthProvider? = null,
) : RemoteBookManager() {

    /** 统一构造口径: 有 provider 则每次真实发送按当前配置快照取凭据, 否则固定认证。 */
    private fun webDav(path: String): WebDav =
        if (authProvider != null) WebDav(path, authorization, authProvider)
        else WebDav(path, authorization)

    init {
        runBlocking {
            webDav(rootBookUrl).makeAsDir()
        }
    }


    private suspend fun <T> withNetworkCheck(block: suspend () -> T): T {
        if (!isNetworkAvailable()) throw NoStackTraceException("网络不可用")
        return block()
    }

    @Throws(Exception::class)
    override suspend fun getRemoteBookList(path: String): MutableList<RemoteBook> =
        withNetworkCheck {
            val remoteBooks = mutableListOf<RemoteBook>()
            //读取文件列表
            val remoteWebDavFileList: List<WebDavFile> = webDav(path).listFiles()
            //转化远程文件信息到本地对象
            remoteWebDavFileList.forEach { webDavFile ->
                if (webDavFile.isDir
                    || bookFileRegex.matches(webDavFile.displayName)
                    || archiveFileRegex.matches(webDavFile.displayName)
                ) {
                    //扩展名符合阅读的格式则认为是书籍
                    remoteBooks.add(RemoteBook.create(webDavFile))
                }
            }
            remoteBooks
        }

    override suspend fun getRemoteBook(path: String): RemoteBook? =
        AppWebDavShared.getRemoteBook(path, authorization, authProvider)

    /**
     * 下载远端书籍到本地保存位置。
     *
     * 实现已上移到共享层 [AppWebDavShared.downloadRemoteBook] (四端同一份: 保存位置前置检查
     * + 网络检查 + 经 [FileBookProviders] 落盘), 本类只保留 [RemoteBookManager] 的实现位
     * 并把本实例的凭据传过去 (自定义服务器不能用共享层默认配置)。
     */
    override suspend fun downloadRemoteBook(remoteBook: RemoteBook): String =
        AppWebDavShared.downloadRemoteBook(remoteBook, authorization, authProvider)

    override suspend fun upload(book: Book) = withNetworkCheck {
        val putUrl = "$rootBookUrl${book.originName}"
        webDav(putUrl).uploadLocalBook(book.bookUrl)
        AppWebDavShared.commitUploadedBook(book, putUrl, serverID)
    }

    override suspend fun delete(remoteBookUrl: String) = withNetworkCheck {
        webDav(remoteBookUrl).delete()
        Unit
    }

    fun getWebDav(path: String): WebDav = webDav(path)

}
