// Copyright The Mihon Authors. Apache-2.0.
// 挑战求解通道是平台专属的: Android 用 WebView, 桌面用内嵌浏览器引擎, iOS/鸿蒙用
// NativeChallengeSolver (WKWebView / ArkTS Web 组件桥)。共享的是状态机与
// cookie 契约, 故把状态机收在本类, 两端只实现"怎么解"。
package eu.kanade.tachiyomi.network.interceptor

import io.legado.app.constant.AppLog
import io.legado.app.help.http.cookieJarHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile

/**
 * Cloudflare 挑战拦截器共享骨架 (Android WebView 版与桌面引擎版共用同一份状态机)。
 *
 * # 覆盖范围
 * Android 与桌面 (桌面经本类挂链), iOS / 鸿蒙经 native 共享栈 NativeChallenge 挂同源
 * 状态机 (求解通道各端专属, 见 NativeChallenge.kt)。
 *
 * # 状态机
 * - 触发: `cf-mitigated: challenge` + `Server` 头 (Cloudflare 官方检测方式);
 * - per-host 公平去重排队 (可取消 Mutex): 并发挑战只解一次, 其余请求按挑战窗口复用同一次
 *   求解结果; call 取消 (用户取消/源操作截止/callTimeout) 经 Call.addEventListener 立即中止
 *   本请求的排队与求解, 不发布结果;
 * - 求解通道由子类提供 ([solve]); 解前清旧 `cf_clearance` 由子类实现, 范围是
 *   "该端所有可能留存旧值的存储" (Android: webkit CookieManager + CookieStore;
 *   桌面: CookieStore —— 引擎库旧值基线/定向清理/收尾由桌面求解引擎负责 (见 DesktopWebViewEngine.awaitChallengeCookies)。
 *
 * # 与上游 mihon CloudflareInterceptor 的差异
 * 新增同 host 并发去重排队与解前主动跳过 ([canCarrySolvedCookies])。
 */
abstract class ChallengeInterceptorBase : Interceptor {

    // 同 host 挑战去重: 并发 403 只允许一个请求开引擎解挑战, 其余排队复用结果
    private val hostStates = ConcurrentHashMap<String, HostChallengeState>()

    /** 求解引擎是否可用; 不可用时原样返回挑战响应。 */
    protected abstract fun isEngineAvailable(): Boolean

    /** 引擎不可用时的日志文案 (两端不同, 由子类给)。 */
    protected abstract fun onEngineUnavailable()

    /** 引擎可用时的准备动作 (Android: WebView 预热)。 */
    protected open fun prepareEngine() {}

    /** 解前读取旧 cf_clearance 值 (无则 null), 作为"是否解出新值"的判定基线; 引擎库自持基线的平台 (桌面) 不覆写。 */
    protected open fun oldClearance(request: Request): String? = null

    /** 解前清掉旧 cf_clearance。 */
    protected abstract fun clearClearance(request: Request)

    /**
     * 求解并把解出的 cookie 回写宿主存储; 未解出抛 [CloudflareBypassException]。
     * [timeoutMs] 为本请求共享窗口的求解剩余 (实现不得另开计时)。
     *
     * @param oldClearance [oldClearance] 读到的旧值, 引擎据此判定"解出了新值"
     */
    protected abstract suspend fun solve(request: Request, oldClearance: String?, timeoutMs: Long)

    /**
     * 解出的 cookie 能否随重发请求带上。
     *
     * 宿主 OkHttp 栈的 cookie 桥只在请求带 `CookieJar` 伪头时把 CookieStore 合入请求,
     * 不带伪头的请求解了也带不上 —— 每个这样的请求白等一整个挑战窗, 书源批量并发抓取时
     * 就是"逐请求 30s 隐藏求解"的风暴。默认要求伪头; client 自带 OkHttp CookieJar 的栈
     * (Android 插件栈) 覆写为放行。
     */
    protected open fun canCarrySolvedCookies(request: Request): Boolean =
        request.header(cookieJarHeader) != null

    final override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!isChallenge(response)) {
            return response
        }
        if (!isEngineAvailable()) {
            onEngineUnavailable()
            return response
        }
        // 解出的 cookie 带不上就没必要开引擎等一整个挑战窗 (见 [canCarrySolvedCookies])
        if (!canCarrySolvedCookies(request)) {
            AppLog.put("请求未启用 CookieJar, 解出的挑战 cookie 带不上, 跳过求解")
            return response
        }
        prepareEngine()

        val challengedRequest = response.request
        val state = hostStates.computeIfAbsent(challengedRequest.url.host) { HostChallengeState() }
        // 本请求遭遇挑战的时刻, 用于区分排队可复用的解与更早轮次的旧解 (nanoTime 单调)
        val challengeStart = System.nanoTime()

        // 本 call 求解 Job: call 取消 (用户取消/源操作截止/callTimeout 经 RealCall.cancel)
        // 触发 EventListener.canceled, 立即中止本请求的排队与求解, 不发布结果
        val solveJob = Job()
        // 官方无监听移除 API: 引用只给监听器, 结束 getAndSet(null) 释放 (AtomicReference 保证跨线程可见)
        val listenerRef = AtomicReference(solveJob)
        chain.call().addEventListener(
            object : EventListener() {
                override fun canceled(call: Call) {
                    listenerRef.get()?.cancel()
                }
            }
        )
        if (chain.call().isCanceled()) solveJob.cancel()

        response.close()
        try {
            // 排队+求解共享同一剩余预算: call 已有截止 (源操作截止) 取真实剩余, 否则 15 秒上限
            val budgetMs = deadlineRemainingMs(chain.call())
            val deadlineNs = System.nanoTime() + budgetMs * 1_000_000
            runBlocking(solveJob) {
                withTimeout(budgetMs) {
                    state.mutex.withLock {
                        val remaining = (deadlineNs - System.nanoTime()) / 1_000_000
                        withTimeout(remaining) {
                            resolveOrReuse(challengedRequest, state, challengeStart, remaining)
                        }
                    }
                }
            }

            // 重发实际最终请求 (GET 重定向场景不重复原始 POST 副作用): 业务 cookie 栈补回
            // 内部 CookieJar 标记让 bridge 合入新解凭证 (标记不出网); 插件栈由 OkHttp
            // CookieJar 自动处理, 不加标记
            val resendRequest = if (request.header(cookieJarHeader) != null) {
                challengedRequest.newBuilder().header(cookieJarHeader, "1").build()
            } else {
                challengedRequest
            }
            return chain.proceed(resendRequest)
        }
        // OkHttp 的 enqueue 只处理 IOException, 统一包装避免崩溃整个 app;
        // 协程取消在 HTTP 边界转 OkHttp 既有取消/超时异常并保留 cause (AsyncCall 只放行 IOException,
        // 原样重抛会走线程未捕获处理崩进程)
        catch (e: CloudflareBypassException) {
            throw IOException(CLOUDFLARE_BYPASS_FAILURE_MESSAGE, e)
        } catch (e: TimeoutCancellationException) {
            throw InterruptedIOException("timeout").apply { initCause(e) }
        } catch (e: CancellationException) {
            throw IOException("Canceled", e)
        } catch (e: Exception) {
            throw IOException(e)
        }
        finally {
            // 官方无监听移除 API: 求解结束取消并置空引用, 监听不再持有 Job
            listenerRef.getAndSet(null)?.cancel()
        }
    }

    /**
     * 排队+求解共享剩余预算: call 已有绝对截止 (源操作截止) 取真实剩余, 否则给 15 秒上限
     * (时长型 callTimeout 无墙钟截止, 由 callCancel 通知兜底; 不自研计时器)。
     */
    private fun deadlineRemainingMs(call: Call): Long {
        val timeout = call.timeout()
        val callRemainingMs = if (timeout.hasDeadline()) {
            ((timeout.deadlineNanoTime() - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
        } else {
            Long.MAX_VALUE
        }
        return minOf(CHALLENGE_TIMEOUT_MS, callRemainingMs)
    }

    /**
     * 排队获得锁后的求解/复用: 正常返回=本轮有成功结果 (重发时 cookie 桥合入新解凭证);
     * 明确失败发布给排队者复用并抛 [CloudflareBypassException]; 取消/超时原样上抛不发布。
     * [budgetMs] 为本请求窗口的实际剩余 (min(15 秒上限, call 真实剩余)), 透传给 [solve]。
     */
    private suspend fun resolveOrReuse(
        request: Request,
        state: HostChallengeState,
        challengeStart: Long,
        budgetMs: Long,
    ) {
        val result = state.lastResult
        if (result != null && result.publishedAtNs >= challengeStart) {
            // 本次挑战窗口内已有请求完成解挑战, 直接复用其结果:
            // 成功 → 重发时 cookie 桥合入新解 cf_clearance; 失败 → 同样抛异常
            if (!result.ok) throw CloudflareBypassException()
            return
        }
        // 求解/旧值/清理/请求头全按实际发生挑战的最终请求 (重定向后)
        val old = oldClearance(request)
        clearClearance(request)
        try {
            solve(request, old, budgetMs)
            currentCoroutineContext().ensureActive()
            state.lastResult = SolveResult(true, System.nanoTime())
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudflareBypassException) {
            state.lastResult = SolveResult(false, System.nanoTime())
            throw e
        }
    }

    /** 挑战检测: `cf-mitigated: challenge` + Server 头 (Cloudflare 官方检测方式)。 */
    private fun isChallenge(response: Response): Boolean =
        isChallengeHeaders(response.headers.toMultimap())

    private class HostChallengeState {

        /** 公平 FIFO 排队锁 (挂起可取消, call 取消即中止排队) */
        val mutex = Mutex()

        /** 最近一次完成的求解结果 (true=成功且凭证已回写); 单引用原子发布, 取消不发布。 */
        @Volatile
        var lastResult: SolveResult? = null
    }

    /** 求解结果 + 完成时刻 (排队者以它判定是否属于本次挑战窗口); 不可变值, 单引用发布。 */
    private class SolveResult(val ok: Boolean, val publishedAtNs: Long)
}
