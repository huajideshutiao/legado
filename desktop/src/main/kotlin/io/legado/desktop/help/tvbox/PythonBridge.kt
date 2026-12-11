package io.legado.desktop.help.tvbox

import android.content.Context
import com.github.catvod.crawler.Spider
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/** Py4J Python 回调面；实现对象不继承宿主 Spider。 */
interface PythonBridge {
    fun invoke(method: String, argsJson: String): String
    fun proxy(paramsJson: String): Array<Any?>
    fun startDanmaku(id: String, emitter: PythonCallbackEmitter): String
    fun stopDanmaku(handle: String)
    fun closeHelpers()
    fun release()
    fun destroy()
}

interface PythonProxyStream {
    fun pull(size: Int, scope: PythonStreamScope): ByteArray?
    fun close()
}

interface PythonCallbackEmitter {
    fun emit(valueJson: String)
}

internal interface PythonSession {
    fun <T> call(action: (PythonBridge) -> T): T
    fun closeHelpers()
    fun stop(destroy: Boolean)
}

/** 身份与签名均来自宿主 crawler.Spider，返回值按原版 app.py 转换。 */
internal class DesktopPythonSpider(
    private val session: PythonSession,
    private val onClose: (DesktopPythonSpider) -> Unit,
) : Spider() {
    private val emitters = ConcurrentHashMap.newKeySet<PythonEmitter>()
    override fun init(context: Context?) = init(context, "")

    override fun init(context: Context?, extend: String?) {
        try {
            invoke("init", extend.orEmpty())
        } catch (error: Throwable) {
            try {
                closeDialog()
            } catch (closing: Throwable) {
                if (closing !== error) error.addSuppressed(closing)
            }
            try {
                session.stop(false)
            } catch (closing: Throwable) {
                if (closing !== error) error.addSuppressed(closing)
            } finally {
                onClose(this)
            }
            throw error
        }
    }

    override fun homeContent(filter: Boolean): String = invoke("homeContent", filter)
    override fun homeVideoContent(): String = invoke("homeVideoContent")
    override fun categoryContent(tid: String?, pg: String?, filter: Boolean, extend: HashMap<String, String>?): String =
        invoke("categoryContent", tid, pg, filter, extend)
    override fun detailContent(ids: List<String>?): String = invoke("detailContent", ids)
    override fun searchContent(key: String?, quick: Boolean): String = invoke("searchContent", key, quick)
    override fun searchContent(key: String?, quick: Boolean, pg: String?): String = invoke("searchContent", key, quick, pg)
    override fun playerContent(flag: String?, id: String?, vipFlags: List<String>?): String = invoke("playerContent", flag, id, vipFlags)
    override fun liveContent(url: String?): String = invoke("liveContent", url)
    override fun manualVideoCheck(): Boolean = invoke("manualVideoCheck").toBooleanStrict()
    override fun isVideoFormat(url: String?): Boolean = invoke("isVideoFormat", url).toBooleanStrict()
    override fun action(action: String?): String = invoke("action", action)
    override fun proxy(params: Map<String, String>?): Array<Any?> =
        session.call { it.proxy(params?.let { values -> JSONObject(values).toString() } ?: "null") }

    override fun danmaku(id: String?, emit: Consumer<JSONObject>?): AutoCloseable {
        require(id != null && emit != null) { "Danmaku requires an ID and emitter" }
        val emitter = PythonEmitter(emit)
        emitters.add(emitter)
        val handle = try {
            session.call { it.startDanmaku(id, emitter) }
        } catch (error: Throwable) {
            emitter.close()
            emitters.remove(emitter)
            throw error
        }
        return AutoCloseable {
            if (emitter.close()) {
                emitters.remove(emitter)
                session.call { it.stopDanmaku(handle) }
            }
        }
    }

    override fun proxyUrl(): String = proxyUrl(emptyMap())
    override fun proxyUrl(params: Map<String, String>?): String = proxyUrl(params, true)
    override fun proxyUrl(params: Map<String, String>?, local: Boolean): String {
        val url = android.net.Uri.parse(com.github.catvod.Proxy.getUrl(local)).buildUpon()
            .appendQueryParameter("do", "py")
            .appendQueryParameter("siteKey", siteKey)
        for ((key, value) in params.orEmpty()) {
            require(key != "do" && key != "siteKey") { "Reserved proxy parameter" }
            url.appendQueryParameter(key, value)
        }
        return url.build().toString()
    }

    override fun close() {
        closeEmitters()
        var failure: Throwable? = null
        try {
            closeDialog()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            session.closeHelpers()
        } catch (error: Throwable) {
            if (failure == null) failure = error else if (error !== failure) failure.addSuppressed(error)
        }
        if (failure != null) throw failure
    }

    override fun destroy() {
        closeEmitters()
        var failure: Throwable? = null
        try {
            closeDialog()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            session.stop(true)
        } catch (error: Throwable) {
            if (failure == null) failure = error else if (error !== failure) failure.addSuppressed(error)
        } finally {
            onClose(this)
        }
        if (failure != null) throw failure
    }

    private fun closeEmitters() {
        emitters.forEach { it.close() }
        emitters.clear()
    }

    private fun invoke(method: String, vararg args: Any?): String = session.call {
        val values = org.json.JSONArray().apply {
            args.forEach { value -> put(value ?: JSONObject.NULL) }
        }
        it.invoke(method, values.toString())
    }
}

/** Py4J 的 Java 回调反射需要 public 声明。 */
class PythonEmitter(emit: Consumer<JSONObject>) : PythonCallbackEmitter {
    private val emit = AtomicReference<Consumer<JSONObject>?>(emit)
    override fun emit(valueJson: String) {
        emit.get()?.accept(JSONObject(valueJson))
    }
    fun close(): Boolean = emit.getAndSet(null) != null
}
