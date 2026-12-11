package com.github.catvod.crawler

import android.app.Activity
import android.content.Context
import android.net.Uri
import com.github.catvod.Proxy
import com.github.catvod.Runtime
import com.github.catvod.net.Net
import com.github.catvod.net.OkHttp
import com.github.catvod.utils.Dialog
import com.github.catvod.utils.Js
import com.github.catvod.utils.Local
import org.json.JSONObject
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.util.Collections
import java.util.function.Consumer

/**
 * TVBox/FongMi 生态 Spider 壳基类: 包名/签名逐字对齐 FongMi/TV catvod 模块。
 * spider jar 以 compileOnly 方式按这些 FQCN 编译, 由宿主提供运行时实现;
 * @Throws 对齐原 throws 子句 (jar 二进制兼容), 参数一律可空 (jar 侧可能传 null)。
 * 新增 API 来源：FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d，GPL-3.0。
 */
abstract class Spider : AutoCloseable {

    @JvmField
    var siteKey: String? = null

    @JvmField
    var net: Net? = null

    @JvmField
    var local: Local? = null

    @JvmField
    val js: Js = Js()

    private val dialog = Dialog()

    @Throws(Exception::class)
    open fun dialog(options: JSONObject?): JSONObject? = dialog(options, null)

    @Throws(Exception::class)
    open fun dialog(options: JSONObject?, callback: Dialog.Callback?): JSONObject? = dialog.show(options, callback)

    fun closeDialog() = dialog.close()

    companion object {

        @JvmStatic
        fun safeDns(): Dns = OkHttp.dns()

        @JvmStatic
        fun client(): OkHttpClient = OkHttp.client()

        @JvmStatic
        fun danmakuUrl(siteKey: String?, id: String?): String {
            if (siteKey.isNullOrEmpty() || id.isNullOrEmpty()) {
                throw IllegalArgumentException("Danmaku requires a site key and ID")
            }
            return Uri.Builder().scheme("spider").authority(siteKey).appendPath(id).build().toString()
        }
    }

    open fun getActivity(): Activity? = Runtime.activity()

    open fun proxyUrl(): String = proxyUrl(Collections.emptyMap())

    open fun danmakuUrl(id: String?): String = danmakuUrl(siteKey, id)

    open fun proxyUrl(params: Map<String, String>?): String = proxyUrl(params, true)

    open fun proxyUrl(params: Map<String, String>?, local: Boolean): String {
        val url = Uri.parse(Proxy.getUrl(local)).buildUpon()
        url.appendQueryParameter("do", "jar")
        url.appendQueryParameter("siteKey", siteKey)
        for ((key, value) in params.orEmpty()) {
            if (key == "do" || key == "siteKey") throw IllegalArgumentException("Reserved proxy parameter")
            url.appendQueryParameter(key, value)
        }
        return url.build().toString()
    }

    @Throws(Exception::class)
    open fun init(context: Context?) {
    }

    @Throws(Exception::class)
    open fun init(context: Context?, extend: String?) {
        init(context)
    }

    @Throws(Exception::class)
    open fun homeContent(filter: Boolean): String = ""

    @Throws(Exception::class)
    open fun homeVideoContent(): String = ""

    @Throws(Exception::class)
    open fun categoryContent(tid: String?, pg: String?, filter: Boolean, extend: HashMap<String, String>?): String = ""

    @Throws(Exception::class)
    open fun detailContent(ids: List<String>?): String = ""

    @Throws(Exception::class)
    open fun searchContent(key: String?, quick: Boolean): String = ""

    @Throws(Exception::class)
    open fun searchContent(key: String?, quick: Boolean, pg: String?): String = ""

    @Throws(Exception::class)
    open fun playerContent(flag: String?, id: String?, vipFlags: List<String>?): String = ""

    @Throws(Exception::class)
    open fun liveContent(url: String?): String = ""

    @Throws(Exception::class)
    open fun manualVideoCheck(): Boolean = false

    @Throws(Exception::class)
    open fun isVideoFormat(url: String?): Boolean = false

    @Throws(Exception::class)
    open fun proxy(params: Map<String, String>?): Array<Any?>? = null

    @Throws(Exception::class)
    open fun action(action: String?): String? = null

    @Throws(Exception::class)
    open fun danmaku(id: String?, emit: Consumer<JSONObject>?): AutoCloseable =
        throw UnsupportedOperationException("Spider does not support live danmaku")

    open fun destroy() {
    }

    override fun close() {
        closeDialog()
        var failure: Throwable? = null
        try {
            js.close()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            net?.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error
            else if (failure !== error) failure.addSuppressed(error)
        }
        when (failure) {
            is RuntimeException -> throw failure
            is Error -> throw failure
        }
    }
}
