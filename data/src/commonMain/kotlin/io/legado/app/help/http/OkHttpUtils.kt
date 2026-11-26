package io.legado.app.help.http

import io.legado.app.utils.PercentCodec
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okio.IOException
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resumeWithException
import kotlin.time.TimeSource

/**
 * OkHttp 工具扩展 (commonMain)。
 *
 * KP4 OkHttp 跨平台修复: 原直接 `import okhttp3.*`,
 * iOS/鸿蒙 target 无 OkHttp 变体编译失败; 现改用 [KmpHttpClient]/[KmpRequestBuilder]/[KmpResponse]
 * 等跨平台抽象 (jvmAndAndroidMain 经 typealias 等价 okhttp3.*; iOS/鸿蒙由各自原生实现提供)。
 */

suspend fun KmpHttpClient.newCallResponse(
    retry: Int = 0,
    builder: KmpRequestBuilder.() -> Unit
): KmpResponse = newCallConsume(retry, builder) { it }

/**
 * [newCallResponse] 的消费变体: 最终响应读体在回调线程内读取 (见 [awaitConsume]);
 * 每个 call 按同源截止 [SourceRequestDeadline] 剩余应用总超时, 无截止则沿用 client 配置;
 * 已取消/截止过期不创建新 call。未成功且有重试额度的中间响应由 [awaitConsume] 关闭后重发。
 */
internal suspend fun <T> KmpHttpClient.newCallConsume(
    retry: Int,
    builder: KmpRequestBuilder.() -> Unit,
    consume: (KmpResponse) -> T
): T {
    val requestBuilder = KmpRequestBuilder()
    requestBuilder.apply(builder)
    val deadline = coroutineContext[SourceRequestDeadline]?.deadline
    for (i in 0..retry) {
        coroutineContext.ensureActive()
        val remainingMillis = deadline?.let { (it - TimeSource.Monotonic.markNow()).inWholeMilliseconds }
        val attempt: suspend () -> Result<T>? = {
            val call = newCall(requestBuilder.build())
            remainingMillis?.let { call.limitCallTimeout(it) }
            call.awaitConsume { response ->
                if (!response.isSuccessful && i < retry) {
                    response.close()
                    null
                } else Result.success(consume(response))
            }
        }
        val consumed = if (remainingMillis == null) attempt() else withTimeout(remainingMillis) { attempt() }
        if (consumed != null) return consumed.getOrThrow()
    }
    error("unreachable")
}

suspend fun KmpHttpClient.newCallResponseBody(
    retry: Int = 0,
    builder: KmpRequestBuilder.() -> Unit
): KmpResponseBody {
    return newCallResponse(retry, builder).body
}

suspend fun KmpCall.await(): KmpResponse = awaitConsume { it }

/**
 * [await] 的消费变体: headers 到达后在回调线程内执行 [consume], 挂起方等消费完成才恢复;
 * 读体期间取消经 invokeOnCancellation 的 [KmpCall.cancel] 关闭连接。已取消不消费;
 * 已取消/丢弃的响应关闭, 不重复恢复。
 */
internal suspend inline fun <T> KmpCall.awaitConsume(crossinline consume: (KmpResponse) -> T): T =
    suspendCancellableCoroutine { block ->

        block.invokeOnCancellation {
            cancel()
        }

        enqueue(object : KmpCallback {
            override fun onFailure(call: KmpCall, e: IOException) {
                if (block.isActive) block.resumeWithException(e)
            }

            override fun onResponse(call: KmpCall, response: KmpResponse) {
                if (!block.isActive) {
                    response.close()
                    return
                }
                val result = try {
                    consume(response)
                } catch (e: Throwable) {
                    response.close()
                    if (block.isActive) block.resumeWithException(e)
                    return
                }
                block.resume(result) { _, _, _ -> response.close() }
            }
        })

    }

fun KmpRequestBuilder.addHeaders(headers: Map<String, String>) {
    headers.forEach {
        addHeader(it.key, it.value)
    }
}

fun KmpRequestBuilder.get(url: String, queryMap: Map<String, String>, encoded: Boolean = false) {
    val httpBuilder = url.toKmpHttpUrl().newBuilder()
    queryMap.forEach {
        if (encoded) {
            httpBuilder.addEncodedQueryParameter(it.key, it.value)
        } else {
            httpBuilder.addQueryParameter(it.key, it.value)
        }
    }
    url(httpBuilder.build())
}

fun KmpRequestBuilder.get(url: String, encodedQuery: String?) {
    val httpBuilder = url.toKmpHttpUrl().newBuilder()
    httpBuilder.encodedQuery(encodedQuery)
    url(httpBuilder.build())
}

private val formContentType = "application/x-www-form-urlencoded".toKmpMediaType()

/**
 * URL 参数编码器 (RFC3986 unreserved + query 段保留字符)。
 *
 * 从原 AnalyzeUrlCore companion object 的 private val queryEncoder 下沉;
 * 归入 http 层: 消费方为 [encodeUrlParams] 的各端 actual 与 native 请求构建器,
 * 依赖方向 analyzeRule → help.http, 不反向。
 */
internal val urlQueryEncoder: PercentCodec =
    PercentCodec.UNRESERVED.orNew(PercentCodec.of("!$%&()*+,/:;=?@[\\]^`{|}"))

fun KmpRequestBuilder.postForm(encodedForm: String) {
    post(encodedForm.toKmpRequestBody(formContentType))
}

@Suppress("unused")
fun KmpRequestBuilder.postForm(form: Map<String, String>, encoded: Boolean = false) {
    val formBody = KmpFormBodyBuilder()
    form.forEach {
        if (encoded) {
            formBody.addEncoded(it.key, it.value)
        } else {
            formBody.add(it.key, it.value)
        }
    }
    // 协变返回类型限制: FormBody.Builder.build() 返回 FormBody (子类),
    // 与 expect class KmpFormBodyBuilder 声明的 KmpRequestBody (父类) 冲突,
    // 改用扩展函数 buildKmpRequestBody() 绕过 (jvmAndAndroidMain 内部 this.build())
    post(formBody.buildKmpRequestBody())
}

fun KmpRequestBuilder.postJson(json: String?) {
    json?.let {
        val requestBody = json.toKmpRequestBody("application/json; charset=UTF-8".toKmpMediaType())
        post(requestBody)
    }
}
