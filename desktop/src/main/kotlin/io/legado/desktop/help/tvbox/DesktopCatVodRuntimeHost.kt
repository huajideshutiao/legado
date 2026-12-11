package io.legado.desktop.help.tvbox

import android.app.Activity
import android.content.Context
import io.legado.app.help.UserAgentProviders
import io.legado.app.help.compat.CatVodDialogs
import io.legado.app.help.compat.CatVodRuntimeHost
import io.legado.app.help.compat.CompatPackScripts
import io.legado.app.help.http.CookieStoreProviders
import io.legado.app.help.toast.Toasters
import io.legado.app.help.tvbox.TvBoxPlatforms
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.CompletableFuture
import java.util.function.Function
import javax.swing.SwingUtilities

/** 桌面 CatVod 宿主；由 TVBox 平台注册，供 Python/Node 共用。 */
object DesktopCatVodRuntimeHost : CatVodRuntimeHost {
    override val appContext: Context
        get() = TvBoxPlatforms.get().appContext

    override fun activity(): Activity? = null
    override fun isUiThread(): Boolean = SwingUtilities.isEventDispatchThread()

    override fun userAgent(): String = UserAgentProviders.get()

    override fun getCookie(url: String): String {
        val target = requireNotNull(url.toHttpUrlOrNull()) { "Invalid cookie URL" }
        return checkNotNull(CookieStoreProviders.get()) { "Desktop cookie store is not registered" }
            .getCookie(target.toString()).takeUnless { '\r' in it || '\n' in it }.orEmpty()
    }

    override fun setCookie(url: String, value: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        if (value.isEmpty() || '\r' in value || '\n' in value) return false
        val provider = CookieStoreProviders.get() ?: return false
        provider.setCookie(target.toString(), value)
        return true
    }

    override fun toast(message: String) {
        Toasters.get().toast(message)
    }

    override fun dialog(
        optionsJson: String,
        callback: Function<String, CompletableFuture<String>>?,
    ): CompletableFuture<String> = CatVodDialogs.show(optionsJson, callback)

    override fun evaluateJs(source: String, optionsJson: String): CompletableFuture<String> =
        CompatPackScripts.evaluate(source, optionsJson)
}
