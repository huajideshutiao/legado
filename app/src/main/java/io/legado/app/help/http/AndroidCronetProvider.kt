package io.legado.app.help.http

import io.legado.app.lib.cronet.CronetCancelEventListener
import okhttp3.EventListener
import okhttp3.Interceptor

/**
 * Android 端 [CronetProvider] 实现: 桥接 app 端 [Cronet] object。
 *
 * HttpHelper 主体下沉 shared 后, shared 不能直接引用 [Cronet] (依赖 cronet 二进制),
 * 通过 [CronetProviders] 注入本实现。
 *
 * - [eventListener] 始终返回 [CronetCancelEventListener]
 *   (无 Cronet 请求绑定时为 no-op)。
 * - [interceptor] 委托 `Cronet.interceptor` (lazy 内部已封装 cookieJar);
 *   开关与引擎可用性由拦截器入口按请求判定。
 */
object AndroidCronetProvider : CronetProvider {

    override val eventListener: EventListener?
        get() = CronetCancelEventListener

    override val interceptor: Interceptor?
        get() = Cronet.interceptor
}

/**
 * 注册 Android 端 Cronet provider。
 *
 * 时机: App.onCreate 早期 (任何 OkHttpClient 创建之前), 使首次创建客户端时
 * 经 [CronetProviders.get] 取得本实现。
 */
fun registerAndroidCronetProvider() {
    CronetProviders.register(AndroidCronetProvider)
}
