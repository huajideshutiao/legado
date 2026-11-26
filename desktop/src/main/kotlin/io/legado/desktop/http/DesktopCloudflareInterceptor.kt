package io.legado.desktop.http

import eu.kanade.tachiyomi.network.interceptor.COOKIE_CLEARANCE
import eu.kanade.tachiyomi.network.interceptor.ChallengeInterceptorBase
import eu.kanade.tachiyomi.network.interceptor.CloudflareBypassException
import eu.kanade.tachiyomi.network.interceptor.clearanceValue
import eu.kanade.tachiyomi.network.interceptor.stripStaleClearance
import io.legado.app.constant.AppLog
import io.legado.app.help.http.CookieStoreProviders
import okhttp3.Request
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/**
 * 书源栈 (shared okHttpClient) 的 Cloudflare 挑战拦截器。
 *
 * 触发判定 / 同 host 去重排队 / 挑战窗口复用 / 重发都在共享基类
 * [ChallengeInterceptorBase] (Android 端 WebView 版同一份), 本类只提供桌面求解通道:
 * 挑战求解经 [DesktopChallengeEngines] (:desktop 注册, 离屏加载 + 原生 cookie 轮询),
 * 引擎库旧值基线/定向清理/收尾由引擎负责, 业务层 cf_clearance 解前由 [clearClearance]
 * 清掉; 解出的 cookie 回写 CookieStore, 重发重新过 shared
 * HttpHelper 的 cookie bridge 拦截器, loadRequest 从 CookieStore 合入新 cf_clearance。
 *
 * 与 Android 版差异: 无 interactive 提前中止与 WebView 过旧检测 (引擎无对应桥),
 * 需人工交互的挑战靠求解窗超时放弃, 语义等效 (求解通道差异见共享基类 KDoc)。
 *
 * 覆盖范围: Android、桌面 (本类) 与 iOS / 鸿蒙 (native 共享栈 NativeChallenge) 挂 CF 自动解挑战。
 */
open class DesktopCloudflareInterceptor : ChallengeInterceptorBase() {

    override fun isEngineAvailable(): Boolean =
        DesktopChallengeEngines.get()?.isAvailable() == true

    override fun onEngineUnavailable() {
        AppLog.put("无可用内嵌浏览器引擎, Cloudflare 挑战不可解")
    }

    override fun clearClearance(request: Request) {
        CookieStoreProviders.get()!!.removeCookie(request.url.toString(), COOKIE_CLEARANCE)
    }

    override suspend fun solve(request: Request, oldClearance: String?, timeoutMs: Long) {
        val engine = DesktopChallengeEngines.get() ?: throw CloudflareBypassException()
        // 引擎只能加载 GET 页面: 非 GET 请求改在站点根页取 clearance (与 Android 版同一处理)
        val challengeUrl = if (request.method == "GET") {
            request.url.toString()
        } else {
            request.url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
        }
        // 统一判定基线 = 引擎库真实旧值, 由引擎读出/清理/收尾; 业务层旧值已由基类清掉;
        // 请求头是发出时快照, 挑战页加载前剔除旧 cf_clearance, 其余 cookie 原样保留;
        // isSolved 只做命中复核 (cf_clearance 存在), 基线判定在引擎内闭合
        val cookies = engine.awaitChallengeCookies(
            url = challengeUrl,
            headerMap = stripStaleClearance(request.headers.toMap()),
            timeoutMs = timeoutMs,
            cookieUrl = request.url.toString(),
        ) { cookieStr -> !clearanceValue(cookieStr).isNullOrBlank() }
        currentCoroutineContext().ensureActive()
        val store = CookieStoreProviders.get()!!
        store.replaceCookie(request.url.toString(), cookies)
        currentCoroutineContext().ensureActive()
        if (clearanceValue(store.getCookie(request.url.toString())) != clearanceValue(cookies)) {
            throw IOException("挑战凭证回写读回不一致")
        }
    }
}
