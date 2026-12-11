package io.legado.app.help.extension.util

import io.legado.app.help.extension.isSharedExtensionClass
import dalvik.system.PathClassLoader
import java.net.URL
import java.util.Collections
import java.util.Enumeration

/**
 * 宿主共享 API 固定由父加载器定义；其余扩展私有类按 boot → 扩展 → 宿主顺序解析。
 * 系统 DelegateLastClassLoader 为 final 且不提供共享身份选择钩子，因此各 Android 版本共用此实现。
 */
@Suppress("FunctionName")
fun DelegateLastClassLoaderCompat(
    dexPath: String,
    librarySearchPath: String?,
    parent: ClassLoader,
): ClassLoader = DelegateLastPathClassLoader(dexPath, librarySearchPath, parent)

/** 扩展私有类保持 delegate-last。 */
private class DelegateLastPathClassLoader(
    dexPath: String,
    librarySearchPath: String?,
    parent: ClassLoader,
) : PathClassLoader(dexPath, librarySearchPath, parent) {

    private val bootClassLoader: ClassLoader? = Any::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
        findLoadedClass(name)?.let { return@synchronized it }
        if (isSharedExtensionClass(name)) return@synchronized parent.loadClass(name)

        if (bootClassLoader != null) {
            try {
                return@synchronized bootClassLoader.loadClass(name)
            } catch (_: ClassNotFoundException) {
            }
        }

        val fromSelf = try {
            return@synchronized findClass(name)
        } catch (e: ClassNotFoundException) {
            e
        }
        try {
            parent.loadClass(name)
        } catch (_: ClassNotFoundException) {
            throw fromSelf
        }
    }

    override fun getResource(name: String?): URL? {
        return bootClassLoader?.getResource(name)
            ?: findResource(name)
            ?: parent?.getResource(name)
    }

    override fun getResources(name: String?): Enumeration<URL> {
        val resources = buildList {
            bootClassLoader?.getResources(name)?.let { addAll(it.toList()) }
            findResources(name)?.let { addAll(it.toList()) }
            parent?.getResources(name)?.let { addAll(it.toList()) }
        }
        return Collections.enumeration(resources)
    }
}
