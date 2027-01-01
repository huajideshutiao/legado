package io.legado.app.help

import android.net.Uri
import io.legado.app.App
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.AppWebDav.defaultBookWebDav
import io.legado.app.help.AppWebDav.exportWebDav
import io.legado.app.help.AppWebDav.upConfig
import io.legado.app.help.i18n.androidAppString
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.lib.webdav.upload
import io.legado.app.model.remote.RemoteBookWebDav
import io.legado.app.utils.isNetworkAvailable
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

/**
 * app 端 WebDav 单例, 委托给 KMP 共享版 [AppWebDavShared]。
 *
 * 认证/upConfig、阅读进度转发共享实现; Android 专属的 [defaultBookWebDav] 与
 * [exportWebDav] 保留在本文件。云端历史 ZIP 的列表与恢复由 CloudHistory 提供。
 */
object AppWebDav {

    /** 书籍导出 URL (转发自 [AppWebDavShared.exportsWebDavUrl])。 */
    private val exportsWebDavUrl get() = AppWebDavShared.exportsWebDavUrl

    /** 当前认证信息, 转发自 [AppWebDavShared.authorization]。 */
    val authorization: Authorization? get() = AppWebDavShared.authorization

    /**
     * Android 专属: RemoteBookWebDav 实例 (依赖 `RemoteBookWebDav` 类, 未下沉)。
     * 由 [upConfig] 在 [AppWebDavShared.upConfig] 成功后初始化。
     */
    var defaultBookWebDav: RemoteBookWebDav? = null
        private set

    /** 配置是否就绪, 转发自 [AppWebDavShared.isOk]。 */
    val isOk: Boolean get() = AppWebDavShared.isOk

    /** 是否使用坚果云, 转发自 [AppWebDavShared.isJianGuoYun]。 */
    val isJianGuoYun: Boolean get() = AppWebDavShared.isJianGuoYun

    init {
        runBlocking {
            upConfig()
        }
    }

    /**
     * WebDav 根 URL (含子目录, 末尾带 /), 直接委托 [AppWebDavShared.rootWebDavUrl]。
     *
     * 保留在 app 端供 [defaultBookWebDav] 拼接 books 子目录。
     */
    private val rootWebDavUrl: String get() = AppWebDavShared.rootWebDavUrl

    /**
     * 刷新配置: 委托 [AppWebDavShared.upConfig] 完成 WebDav 认证 + 子目录创建,
     * 额外初始化 Android 专属的 [defaultBookWebDav]。
     *
     * 认证失败 shared 抛 [WebDavException], 这里 toast 提示 (与原版 checkAuthorization 内 toast 一致)。
     */
    suspend fun upConfig() {
        defaultBookWebDav = null
        try {
            AppWebDavShared.upConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is WebDavException) {
                App.instance.toastOnUi(androidAppString("webdav_application_authorization_error"))
            }
            AppLog.put("WebDav upConfig 失败\n${e.localizedMessage}", e)
        }
        AppWebDavShared.authorization?.let { auth ->
            val rootBooksUrl = "${rootWebDavUrl}books/"
            defaultBookWebDav = RemoteBookWebDav(rootBooksUrl, auth, authProvider = AppWebDavShared.authProvider)
        }
    }

    suspend fun uploadBookProgress(
        book: Book,
        toast: Boolean = false,
        onSuccess: (() -> Unit)? = null
    ) = AppWebDavShared.uploadBookProgress(book, toast, onSuccess)

    suspend fun uploadBookProgress(bookProgress: BookProgress, onSuccess: (() -> Unit)? = null) =
        AppWebDavShared.uploadBookProgress(bookProgress, onSuccess)

    /**
     * 获取书籍进度
     */
    suspend fun getBookProgress(book: Book): BookProgress? = AppWebDavShared.getBookProgress(book)

    suspend fun downloadAllBookProgress() = AppWebDavShared.downloadAllBookProgress()

    @Suppress("unused")
    suspend fun exportWebDav(byteArray: ByteArray, fileName: String) {
        if (!isNetworkAvailable()) return
        try {
            AppWebDavShared.authorization?.let {
                val putUrl = exportsWebDavUrl + fileName
                WebDav(putUrl, it, AppWebDavShared.authProvider).upload(byteArray, "text/plain")
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav导出失败\n${e.localizedMessage}", e, true)
        }
    }

    suspend fun exportWebDav(uri: Uri, fileName: String) {
        if (!isNetworkAvailable()) return
        try {
            AppWebDavShared.authorization?.let {
                val putUrl = exportsWebDavUrl + fileName
                WebDav(putUrl, it, AppWebDavShared.authProvider).upload(uri, "text/plain")
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav导出失败\n${e.localizedMessage}", e, true)
        }
    }

}
