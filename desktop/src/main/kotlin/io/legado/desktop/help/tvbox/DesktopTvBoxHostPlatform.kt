package io.legado.desktop.help.tvbox

import android.content.Context
import com.github.catvod.Runtime
import com.github.catvod.crawler.Spider
import io.legado.app.help.compat.CatVodRuntimeHosts
import io.legado.app.help.compat.CompatModule
import io.legado.app.help.compat.CompatPacks
import io.legado.app.help.tvbox.TvBoxNodeConfig
import io.legado.app.help.tvbox.TvBoxPlatform
import io.legado.app.help.tvbox.TvBoxSite
import io.legado.desktop.help.dex.DexJarConverter
import java.io.File
import java.net.URLClassLoader

/** Desktop 的 JVM Spider、Node、Python 运行时桥。 */
object DesktopTvBoxHostPlatform : TvBoxPlatform {

    override val appContext: Context = Context()

    override fun newJarClassLoader(jarFile: File): ClassLoader =
        URLClassLoader(arrayOf(DexJarConverter.jvmJarFor(jarFile).toURI().toURL()), CompatPacks.extensionClassLoader)

    override fun isRuntimeActive(module: CompatModule): Boolean = CompatPacks.isActive(module)

    override fun newRuntimeSpider(module: CompatModule, site: TvBoxSite, baseUrl: String): Spider =
        when (module) {
            CompatModule.NODEJS -> DesktopNodeRuntime.newSpider(site)
            CompatModule.PYTHON -> DesktopPythonRuntime.spider(site, baseUrl)
            CompatModule.QUICKJS -> error("QuickJS evaluates scripts; it does not provide a Spider factory")
        }

    override fun runtimeSpiderBySiteKey(siteKey: String): Spider? =
        DesktopNodeRuntime.spiderBySiteKey(siteKey) ?: DesktopPythonRuntime.findBySiteKey(siteKey)

    override fun clearRuntimeSpiders() {
        var failure: Throwable? = null
        try {
            DesktopPythonRuntime.clear()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            DesktopNodeRuntime.clearRuntimeSpiders()
        } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
        }
        failure?.let { throw it }
    }

    override fun isNodeConfig(source: String): Boolean = DesktopNodeRuntime.isNodeConfig(source)

    override suspend fun loadNodeConfig(source: String): TvBoxNodeConfig = DesktopNodeRuntime.loadNodeConfig(source)

    override suspend fun acceptNodeConfig(config: TvBoxNodeConfig) = DesktopNodeRuntime.acceptNodeConfig(config)

    override fun failNodeConfig(config: TvBoxNodeConfig) = DesktopNodeRuntime.failNodeConfig(config)

    override fun clearNodeRuntime() = DesktopNodeRuntime.clearNodeRuntime()

    /** 注册平台前调用，使 Runtime.context/Path.* 与 Spider/Python 共用同一 Context。 */
    fun initializeHost() {
        Runtime.set(appContext)
        CatVodRuntimeHosts.register(DesktopCatVodRuntimeHost)
    }
}
