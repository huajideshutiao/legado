package io.legado.app.help.ui

import io.legado.app.ui.root.VideoPlayTarget
import kotlin.concurrent.Volatile

/**
 * 打开视频播放器能力 provider (跨平台抽象), 由各端宿主经 [OpenVideoPlayerProviders.register]
 * 在 LegadoApp 根绑定一次, 主线程与生命周期归 UI 侧。
 */
fun interface OpenVideoPlayerProvider {
    /**
     * 打开视频播放器 (直链目标, 无书/书源/章节/进度语义)。
     *
     * @param target 已解析的可播直链 (实际地址 + 最终请求头)
     * @param isFloat 小窗意图: Android/iOS/鸿蒙进现有系统小窗, desktop 忽略, 普通现有窗口播放
     */
    fun openVideoPlayer(target: VideoPlayTarget.Direct, isFloat: Boolean)
}

/**
 * [OpenVideoPlayerProvider] 容器。宿主在 LegadoApp 根绑定一次 (四端共用)。
 */
object OpenVideoPlayerProviders {
    @Volatile
    private var impl: OpenVideoPlayerProvider? = null

    /** 宿主根绑定注册 (任何 JsExtensionsCommon.openVideoPlayer 调用之前)。 */
    fun register(impl: OpenVideoPlayerProvider) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册返回 null。 */
    fun getOrNull(): OpenVideoPlayerProvider? = impl

    /** 按实例注销: 仅当前注册实例与传入实例同一时清空。 */
    fun unregister(impl: OpenVideoPlayerProvider) {
        if (this.impl === impl) this.impl = null
    }
}
