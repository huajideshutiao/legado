// SPDX-License-Identifier: GPL-3.0-only
package io.legado.app.help.tvbox

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import com.github.catvod.crawler.SpiderDebug
import com.github.catvod.net.OkHttp
import com.github.catvod.runtime.NodeRuntimeApi
import com.github.catvod.utils.RuntimeModule
import com.github.catvod.utils.Task
import io.legado.app.help.compat.CompatModule
import io.legado.app.help.compat.CompatPacks
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import java.net.Proxy
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Node sidecar 进程的宿主绑定服务。
 *
 * 来源：FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d 的 api/node/NodeService，GPL-3.0。
 * Manifest 注册上游 FQCN 的薄子类；服务必须运行于非导出的 :node 独立进程。
 */
open class AndroidTvBoxNodeService : Service() {

    private val binder = Binder()
    @Volatile
    private var started = false

    override fun onCreate() {
        super.onCreate()
        AndroidTvBoxRuntime.initialize(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder {
        startNode(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startNode(intent)
        return START_NOT_STICKY
    }

    private fun startNode(intent: Intent?) {
        if (intent == null || intent.action != NodeRuntimeApi.SERVICE_ACTION || started) return
        if (!CompatPacks.isActive(CompatModule.NODEJS)) {
            reportRuntimeFailure(intent, "Node.js compatibility pack is not active; restart the app")
            return
        }
        val actual = try {
            RuntimeModule.NODEJS.requireRevision()
        } catch (error: Throwable) {
            reportRuntimeFailure(intent, error.message ?: error.javaClass.simpleName)
            return
        }
        val expected = intent.getStringExtra(NodeRuntimeApi.EXTRA_RUNTIME_REVISION)
        if (expected.isNullOrEmpty() || expected != actual) {
            reportRuntimeFailure(intent, "Node.js runtime changed; restart the app")
            return
        }
        synchronized(this) {
            if (started) return
            started = true
        }
        try {
            AndroidTvBoxRuntime.startNodeProcess(this, intent)
        } catch (error: Throwable) {
            started = false
            throw error
        }
    }

    private fun reportRuntimeFailure(intent: Intent, message: String) {
        val port = intent.getIntExtra("bridgePort", 0)
        val token = intent.getStringExtra("token") ?: return
        if (port <= 0) return
        Task.execute {
            try {
                val options = JSONObject().put("token", token).put("message", message)
                val body = JSONObject().put("action", "nodeError").put("opt", options).toString()
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder()
                    .url("http://127.0.0.1:$port/msg")
                    .header("X-CatVod-Token", token)
                    .post(body)
                    .build()
                OkHttp.client().newBuilder()
                    .proxy(Proxy.NO_PROXY)
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .writeTimeout(2, TimeUnit.SECONDS)
                    .build()
                    .newCall(request)
                    .execute()
                    .close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                SpiderDebug.log(e)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }
}
