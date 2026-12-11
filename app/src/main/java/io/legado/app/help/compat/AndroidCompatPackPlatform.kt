package io.legado.app.help.compat

import android.content.Context
import android.os.Build
import android.os.Process
import dalvik.system.DexClassLoader
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

class AndroidCompatPackPlatform(private val context: Context) : CompatPackPlatform {
    private val abi = Build.SUPPORTED_ABIS.first { candidate ->
        candidate == if (Process.is64Bit()) "arm64-v8a" else "armeabi-v7a"
    }
    override val target = "android-$abi"
    override val suffix = "apk"
    override val parentClassLoader: ClassLoader = context.classLoader
    override val readOnlyArchive = true

    override fun prepare(module: CompatModule, archive: File, directory: File) {
        ZipFile(archive).use { zip ->
            check(zip.getEntry("classes.dex") != null) { "兼容包缺少 classes.dex" }
            if (module == CompatModule.QUICKJS) {
                val native = zip.getEntry("lib/$abi/libquickjs.so")
                    ?: error("QuickJS 兼容包 ABI 不匹配")
                check(native.method == java.util.zip.ZipEntry.STORED) { "QuickJS 原生库必须不压缩" }
            } else {
                val metadata = zip.getEntry("assets/runtime.json")
                    ?: error("兼容包缺少运行时信息")
                val json = zip.getInputStream(metadata).bufferedReader().use { JSONObject(it.readText()) }
                check(json.getString("module") == module.id && json.getString("abi") == abi) {
                    "兼容包模块或 ABI 不匹配"
                }
                val expected = when (module) {
                    CompatModule.PYTHON -> "catvod-python-plugin-v4"
                    CompatModule.NODEJS -> "catvod-nodejs-plugin-v3"
                }
                check(json.getString("compatibilityId") == expected) { "兼容包接口版本不受支持" }
                val files = json.getJSONArray("files")
                for (i in 0 until files.length()) {
                    val payload = files.getJSONObject(i)
                    val path = payload.getString("path")
                    check(path.startsWith("lib/$abi/") ||
                        module == CompatModule.PYTHON && path.startsWith("assets/chaquopy/") ||
                        module == CompatModule.NODEJS && path.startsWith("assets/nodejs/")) {
                        "兼容包载荷路径无效: $path"
                    }
                    check(path.split('/').none { it == ".." || it == "." || it.isEmpty() } && '\\' !in path) {
                        "兼容包载荷路径无效: $path"
                    }
                    val entry = zip.getEntry(path) ?: error("兼容包载荷缺失: $path")
                    check(entry.size == payload.getLong("size")) { "兼容包载荷长度不符: $path" }
                    if (path.startsWith("lib/")) {
                        check(entry.method == java.util.zip.ZipEntry.STORED) { "兼容包原生库必须不压缩: $path" }
                    } else if (module == CompatModule.PYTHON) {
                        val output = File(directory, path.removePrefix("assets/"))
                        output.parentFile!!.mkdirs()
                        output.outputStream().use { target -> zip.getInputStream(entry).use { it.copyTo(target) } }
                    }
                }
            }
        }
    }

    override fun newClassLoader(module: CompatModule, archive: File, directory: File): ClassLoader {
        val optimized = File(directory, "odex").apply { mkdirs() }
        val nativePath = archive.absolutePath + "!/lib/" + abi
        return object : DexClassLoader(archive.absolutePath, optimized.path, nativePath, parentClassLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                val owned = when (module) {
                    CompatModule.QUICKJS -> name.startsWith("app.cash.quickjs.") ||
                        name.startsWith("io.legado.compat.quickjs.")
                    CompatModule.PYTHON -> name.startsWith("com.fongmi.chaquo.") ||
                        name.startsWith("com.chaquo.python.") || name.startsWith("kotlin.")
                    CompatModule.NODEJS -> name.startsWith("com.fongmi.nodejs.") || name.startsWith("fi.iki.elonen.")
                } || name.startsWith("j$.") || name.startsWith("com.android.tools.r8.")
                if (!owned) return super.loadClass(name, resolve)
                synchronized(this) {
                    val type = findLoadedClass(name) ?: findClass(name)
                    if (resolve) resolveClass(type)
                    return type
                }
            }
        }
    }
}
