// iOS/鸿蒙 native HTTP 栈的 Cloudflare 挑战处理, 语义对齐 ChallengeInterceptorBase
// (Android/桌面同一份状态机): 官方头判定 / 同 host 去重求解 / 挑战窗口复用 / 重发。
// 两端差异只在求解通道 (NativeChallengeSolver: iOS WKWebView / 鸿蒙 ArkTS Web 组件桥),
// 由宿主启动注册; 未注册时跳过求解, 挑战响应交回调用方 (对齐桌面引擎未注册分支)。
package eu.kanade.tachiyomi.network.interceptor

import io.legado.app.constant.AppLog
import io.legado.app.help.http.CookieStoreProviders
import io.legado.app.help.http.KmpResponse
import io.ktor.http.protocolWithAuthority
import io.ktor.http.Url
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okio.IOException
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/** 挑战求解元数据: 实际发生挑战请求的 URL/方法/有效请求头快照 (由各端 actual 从 response.request 提供)。 */
class NativeChallengeRequest(val url: String, val method: String, val headers: Map<String, String>)

/** native 端挑战求解通道 (iOS: WKWebView / 鸿蒙: ArkTS Web 组件桥), 形态对齐桌面 DesktopChallengeEngine。 */
interface NativeChallengeSolver {

    /** 内嵌浏览器引擎是否可用 (系统 WebView / 宿主桥未就绪时挑战不可解)。 */
    fun isAvailable(): Boolean

    /**
     * 离屏加载 url 并轮询引擎 cookie 库 (加载前注入业务层 cookie, UA/请求头按 [headerMap] 对齐):
     * 实现负责 ①解前读引擎库 [cleanupUrl] (缺省 [url]) 范围的旧 cf_clearance 作统一判定
     * 基线并定向清理; ②命中 = 该范围出现与基线不同的 cf_clearance, 返回命中时完整
     * cookie 串; ③失败/取消收尾清本轮引擎侧凭证。超过 [timeoutMs] 抛超时, 取消原样上抛;
     * 挑战页自动重导航属正常流程, 不得中断轮询。
     */
    suspend fun awaitChallengeCookies(
        url: String,
        headerMap: Map<String, String>?,
        cleanupUrl: String? = null,
        delayTimeMs: Long = 1000L,
        timeoutMs: Long,
    ): String
}

/** native 求解通道注册点 (宿主启动早期注册一次, 任何书源请求之前)。 */
object NativeChallengeEngines {

    @Volatile
    private var impl: NativeChallengeSolver? = null

    fun register(impl: NativeChallengeSolver) {
        this.impl = impl
    }

    fun get(): NativeChallengeSolver? = impl
}

object NativeChallenge {

    private class HostChallengeState {

        // native 请求在协程内, 排队即挂起等待本锁 (不占线程)
        val lock = Mutex()

        /** 最近一次完成的求解结果 (true=成功且凭证已回写); 单引用原子发布, 取消不发布。 */
        @Volatile
        var lastResult: SolveResult? = null
    }

    /** 求解结果 + 完成时刻 (排队者以它判定是否属于本次挑战窗口); 不可变值, 单引用发布。 */
    private class SolveResult(val ok: Boolean, val publishedAt: TimeSource.Monotonic.ValueTimeMark)

    // host 状态表只在锁内读写, 保证每 host 状态单实例
    private val hostStates = HashMap<String, HostChallengeState>()
    private val hostStatesLock = SynchronizedObject()

    /**
     * 挑战处理管线 (两端 KmpCall execute 层调用): 挑战判定 → 代理/引擎/cookie 前置判定 →
     * 同 host 去重求解 → 重发一次 (cookie 桥从 CookieStore 合入新解 cf_clearance)。
     * 明确求解失败抛 IOException(CLOUDFLARE_BYPASS_FAILURE_MESSAGE) 走正常错误通道;
     * 求解窗/总截止先到抛 TimeoutCancellationException, 取消与真实错误原样上抛 (取消不发布结果)。
     *
     * [send] 入参为首次响应: null = 发原始请求; 非 null = 按实际最终请求重发
     * (actual 从 response.request 取最终 method/headers/body, 补回 CookieJar 标记后走
     * 同一 prepareForSend 合入新凭证, 标记不出网; GET 重定向场景不重复原始 POST 副作用)。
     *
     * @param proxied 请求是否走代理 (挑战页加载不经代理, 解出的凭证对本链无效, 跳过求解)
     * @param enableCookieJar 请求是否启用 cookie 桥 (未启用则解出的凭证带不上, 跳过求解)
     */
    suspend fun handle(
        enableCookieJar: Boolean,
        proxied: Boolean,
        deadline: TimeSource.Monotonic.ValueTimeMark,
        challengeRequest: (KmpResponse) -> NativeChallengeRequest,
        send: suspend (KmpResponse?) -> KmpResponse,
    ): KmpResponse {
        val response = send(null)
        if (!isChallenge(response)) {
            return response
        }
        if (proxied) {
            return response
        }
        val engine = NativeChallengeEngines.get()?.takeIf { it.isAvailable() } ?: return response
        // 解出的 cookie 带不上就没必要开引擎等一整个挑战窗 (对齐 ChallengeInterceptorBase)
        if (!enableCookieJar) {
            AppLog.put("请求未启用 CookieJar, 解出的挑战 cookie 带不上, 跳过求解")
            return response
        }

        val request = challengeRequest(response)
        val state = synchronized(hostStatesLock) {
            hostStates.getOrPut(urlHost(request.url)) { HostChallengeState() }
        }
        // 本请求遭遇挑战的时刻, 用于区分排队可复用的解与更早轮次的旧解
        val challengeStart = TimeSource.Monotonic.markNow()

        try {
            state.lock.withLock {
                val result = state.lastResult
                if (result != null && result.publishedAt >= challengeStart) {
                    // 本次挑战窗口内已有请求完成解挑战, 直接复用其结果:
                    // 成功 → 重发时 cookie 桥合入新解 cf_clearance; 失败 → 同样抛异常
                    if (!result.ok) {
                        throw CloudflareBypassException()
                    }
                } else {
                    // 业务层 cf_clearance 解前清掉 (失败只清挑战凭证, 不动登录 cookie);
                    // 引擎库旧值基线/定向清理/收尾由求解通道负责
                    CookieStoreProviders.get()!!.removeCookie(request.url, COOKIE_CLEARANCE)
                    try {
                        val remaining = minOf(
                            CHALLENGE_TIMEOUT_MS,
                            (deadline - TimeSource.Monotonic.markNow()).inWholeMilliseconds,
                        )
                        withTimeout(remaining) { solve(engine, request, remaining) }
                        currentCoroutineContext().ensureActive()
                        state.lastResult = SolveResult(true, TimeSource.Monotonic.markNow())
                    } catch (e: TimeoutCancellationException) {
                        // 求解窗到期: 不发布结果, 排队者按自身截止走超时
                        throw e
                    } catch (e: CancellationException) {
                        // 取消: 不发布结果 (不伪装成功/失败), 排队者自行求解
                        throw e
                    } catch (e: CloudflareBypassException) {
                        // 明确求解失败: 发布本轮失败, 排队者复用同样抛 CF 失败, 不再重复开引擎
                        state.lastResult = SolveResult(false, TimeSource.Monotonic.markNow())
                        throw e
                    }
                }
            }
            return send(response)
        } catch (e: CloudflareBypassException) {
            throw IOException(CLOUDFLARE_BYPASS_FAILURE_MESSAGE, e)
        }
    }

    private fun isChallenge(response: KmpResponse): Boolean =
        isChallengeHeaders(
            buildMap {
                put("cf-mitigated", response.headers("cf-mitigated"))
                put("Server", response.headers("Server"))
            }
        )

    /** 求解并把解出的 cookie 回写 CookieStore; 未解出抛 [CloudflareBypassException]。 */
    private suspend fun solve(
        engine: NativeChallengeSolver,
        request: NativeChallengeRequest,
        timeoutMs: Long,
    ) {
        // 引擎只能加载 GET 页面: 非 GET 请求改在站点根页取 clearance (凭证覆盖整站, 对齐两端);
        // cookie 范围 (旧值清理/轮询读取) 始终按实际原请求 URL, 不丢查询/路径后只清根
        val challengeUrl = if (request.method == "GET") {
            request.url
        } else {
            siteRootUrl(request.url)
        }
        val cookies = engine.awaitChallengeCookies(
            url = challengeUrl,
            headerMap = stripStaleClearance(request.headers),
            cleanupUrl = request.url,
            timeoutMs = timeoutMs,
        )
        currentCoroutineContext().ensureActive()
        CookieStoreProviders.get()!!.replaceCookie(request.url, cookies)
        currentCoroutineContext().ensureActive()
        // 回写完成才算成功: 读同 url 实际 clearance 校验与刚解出值一致 (库内 catch 日志不算失败)
        val written = clearanceValue(CookieStoreProviders.get()!!.getCookie(request.url))
        if (written == null || written != clearanceValue(cookies)) {
            throw IOException("挑战凭证回写读回不一致")
        }
    }
}

/** URL host 提取 (per-host 去重 key; Ktor Url.host 不含端口, IPv6 保留方括号)。 */
internal fun urlHost(url: String): String = Url(url).host

/** 非 GET 求解的站点根页 (scheme://[userinfo@]host[:port]/; 非默认端口才携带)。 */
internal fun siteRootUrl(url: String): String = Url(url).protocolWithAuthority + "/"
