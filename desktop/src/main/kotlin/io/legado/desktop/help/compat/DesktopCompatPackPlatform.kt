package io.legado.desktop.help.compat

import io.legado.app.help.compat.CompatModule
import io.legado.app.help.compat.CompatPackPlatform
import io.legado.desktop.desktopAppClassLoader
import java.io.File
import java.net.URLClassLoader
import java.util.Locale
import java.util.zip.ZipFile

object DesktopCompatPackPlatform : CompatPackPlatform {
    override val target: String = run {
        val os = System.getProperty("os.name").lowercase(Locale.ROOT)
        val arch = when (System.getProperty("os.arch").lowercase(Locale.ROOT)) {
            "amd64", "x86_64", "x64" -> "x64"
            "aarch64", "arm64" -> "arm64"
            else -> error("兼容包仅支持 x64/ARM64")
        }
        val name = when {
            os.contains("win") -> "windows"
            os.contains("mac") || os.contains("darwin") -> "macos"
            os.contains("linux") -> "linux"
            else -> error("当前操作系统不支持兼容包")
        }
        "$name-$arch"
    }
    override val suffix = "zip"
    override val parentClassLoader: ClassLoader = desktopAppClassLoader

    override fun prepare(module: CompatModule, archive: File, directory: File) {
        val root = directory.toPath().toAbsolutePath().normalize()
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            val names = HashSet<String>()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val path = root.resolve(entry.name).normalize()
                require(path.startsWith(root) && path != root && '\\' !in entry.name && names.add(entry.name)) {
                    "兼容包包含无效路径: ${entry.name}"
                }
                val file = path.toFile()
                if (entry.isDirectory) file.mkdirs() else {
                    file.parentFile.mkdirs()
                    file.outputStream().use { output -> zip.getInputStream(entry).use { it.copyTo(output) } }
                }
            }
        }
        val engineLibrary = File(directory, System.mapLibraryName("quickjs"))
        val engineJar = File(directory, "quickjs.jar")
        check(engineLibrary.isFile) { "兼容包缺少运行时: ${engineLibrary.name}" }
        check(engineJar.isFile) { "兼容包缺少 quickjs.jar" }
        when (module) {
            CompatModule.PYTHON -> {
                check(File(directory, "java/py4j.jar").isFile) { "兼容包缺少 java/py4j.jar" }
                check(File(directory, "python/bridge/entry.py").isFile) { "兼容包缺少 python/bridge/entry.py" }
            }
            CompatModule.NODEJS -> {
                check(File(directory, "java/node-runtime.jar").isFile) { "兼容包缺少 java/node-runtime.jar" }
                check(File(directory, "node/bridge/bootstrap.js").isFile) { "兼容包缺少 node/bridge/bootstrap.js" }
            }
        }
    }

    /** 包内含 js.eval 引擎; Python 自身的类由 py4j 加载器负责, 这里只托管引擎。 */
    override fun newClassLoader(module: CompatModule, archive: File, directory: File): ClassLoader {
        System.setProperty(
            "legado.compat.quickjs.library",
            File(directory, System.mapLibraryName("quickjs")).absolutePath,
        )
        val engine = File(directory, "quickjs.jar")
        val jars = when (module) {
            CompatModule.NODEJS -> arrayOf(File(directory, "java/node-runtime.jar"), engine)
            CompatModule.PYTHON -> arrayOf(engine)
        }
        return URLClassLoader(jars.map { it.toURI().toURL() }.toTypedArray(), parentClassLoader)
    }
}
