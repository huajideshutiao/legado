package io.legado.app.help.tvbox

import android.content.Context
import com.github.catvod.crawler.Spider
import io.legado.app.help.compat.CompatModule
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.concurrent.Volatile

/**
 * TVBox 宿主平台钩子 (jvmAndAndroidMain 共用契约, 平台差异经它注入):
 *
 * - [appContext]: jar 契约里的 android.content.Context (Android=应用上下文, 桌面=jvmMain
 *   stub 实例), 供 Init.set 与 jar 内 Init.context() / Spider.init(context, ext) 使用;
 * - [newJarClassLoader]: spider jar 类加载器 (Android=DexClassLoader, 桌面=URLClassLoader)。
 *
 * 引导脚本读取不在此钩子内: 已统一走 composeResources 单一数据源, 见 [PackagedResourceBytesProviders]。
 *
 * Android 端由 app 模块 AndroidTvBoxHostPlatform 注册 (App.onCreate), 桌面端由
 * :desktop 的 DesktopTvBoxHostPlatform 注册 (DesktopCore.registerDesktopTvBoxProviders)。
 */
interface TvBoxPlatform {

    /** jar 契约上下文 (Init.set / spider.init 的入参; jar 内经 Init.context() 回取)。 */
    val appContext: Context

    /** 为已就位的 jar 文件新建类加载器 (父加载器与 odex 目录由平台自决)。 */
    fun newJarClassLoader(jarFile: File): ClassLoader

    /** 当前进程是否已装载可选运行时。安装/卸载都需重启，故只返回当前有效代际。 */
    fun isRuntimeActive(module: CompatModule): Boolean = false

    /** 创建 Python/Node Spider；实现必须返回宿主 [Spider] 身份类。 */
    fun newRuntimeSpider(module: CompatModule, site: TvBoxSite, baseUrl: String): Spider =
        error("当前平台未接入 ${module.title} TVBox 运行时")

    /** 通过站点 key 查找运行时 Spider，供 /proxy 分发。 */
    fun runtimeSpiderBySiteKey(siteKey: String): Spider? = null

    /** 仅支持远端 Node bundle source（index.js.md5）。 */
    fun isNodeConfig(source: String): Boolean = false

    /** Node bundle 加载事务；accept 只能在 TVBox JSON 持久化成功后调用。 */
    suspend fun loadNodeConfig(source: String): TvBoxNodeConfig =
        error("当前平台未接入 Node TVBox bundle")
    suspend fun acceptNodeConfig(config: TvBoxNodeConfig) = Unit
    fun failNodeConfig(config: TvBoxNodeConfig) = Unit
    fun clearNodeRuntime() {}

    /** 只销毁站点 Spider；不得关闭待接受的 Node Client、Bridge 或服务进程。 */
    fun clearRuntimeSpiders() {}
}

/** 与上游 NodeRuntime.isConfig 一致的 bundle source 判型，不依赖可选运行时。 */
fun isNodeBundleConfig(source: String): Boolean {
    if (source.startsWith("content://", ignoreCase = true)) return false
    var value = source.split('?', '#', limit = 2)[0]
    try {
        value = URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    } catch (_: IllegalArgumentException) {
        // 上游保留非法百分号编码的原始文件名进行后缀判断。
    }
    return value.lowercase(Locale.ROOT).endsWith("/index.js.md5") || value.equals("index.js.md5", ignoreCase = true)
}

/** NodeRuntime 的暂存 bundle JSON 与 session；只在一次配置导入事务中传递。 */
data class TvBoxNodeConfig(val json: String, val session: Long)

/** [TvBoxPlatform] 容器 (provider 注入模式, 同 TvBoxServiceProviders)。 */
object TvBoxPlatforms {

    @Volatile
    private var impl: TvBoxPlatform? = null

    /** 宿主启动早期注册一次 (任何 TvBoxManager/装载器使用之前)。 */
    fun register(impl: TvBoxPlatform) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): TvBoxPlatform =
        impl ?: error("TvBoxPlatforms not registered; 当前平台未接入 TVBox 宿主钩子")

    /** 获取已注册实现, 未注册返回 null (同步/离线导入场景不支持可选 runtime)。 */
    fun getOrNull(): TvBoxPlatform? = impl

    /** 仅测试场景: 清空注册 (生产代码勿调用)。 */
    fun reset() {
        impl = null
    }
}
