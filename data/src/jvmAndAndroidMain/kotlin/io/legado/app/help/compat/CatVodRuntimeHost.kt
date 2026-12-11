package io.legado.app.help.compat

import android.app.Activity
import android.content.Context
import com.github.catvod.net.Net
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/** CatVod 跨宿主边界只传既有 Android/JDK 类型，包内辅助类不参与接口身份。 */
interface CatVodRuntimeHost {
    val appContext: Context
    fun activity(): Activity?
    fun isUiThread(): Boolean
    fun userAgent(): String
    fun getCookie(url: String): String
    fun setCookie(url: String, value: String): Boolean
    fun toast(message: String)
    fun dialog(optionsJson: String, callback: Function<String, CompletableFuture<String>>?): CompletableFuture<String>
    fun evaluateJs(source: String, optionsJson: String): CompletableFuture<String>
}

object CatVodRuntimeHosts {
    @Volatile
    private var host: CatVodRuntimeHost? = null

    @JvmStatic
    fun register(host: CatVodRuntimeHost) {
        this.host = host
    }

    @JvmStatic
    fun get(): CatVodRuntimeHost = checkNotNull(host) { "CatVod 宿主未注册" }

    @JvmStatic
    fun cookies(): Net.Cookies = cookies(get())

    @JvmStatic
    fun cookies(host: CatVodRuntimeHost): Net.Cookies =
        object : Net.Cookies {
            override fun getCookie(url: String): String = host.getCookie(url)
            override fun setCookie(url: String, cookie: String): Boolean = host.setCookie(url, cookie)
        }
}
