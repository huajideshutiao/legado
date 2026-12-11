import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.Exec
import org.gradle.process.CommandLineArgumentProvider

plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

sourceSets {
    main {
        java.srcDir(rootProject.file("src/main/java"))
        java.srcDir(rootProject.layout.buildDirectory.dir("upstream/quickjs/common/java"))
    }
}

dependencies {
    compileOnly("androidx.annotation:annotation:1.9.1")
}

val preparePinnedQuickJsSources = rootProject.tasks.named("preparePinnedQuickJsSources")
val upstreamNativeSource = rootProject.layout.buildDirectory.dir("upstream/quickjs/common/native")
val upstreamCommonJava = rootProject.layout.buildDirectory.dir("upstream/quickjs/common/java")
val nativeLoaderSource = file("src/main/java/app/cash/quickjs/QuickJsNativeLoader.java")
val nativeCmakeLists = rootProject.file("src/main/cpp/CMakeLists.txt")
val timedScriptsNativeSource = rootProject.file("src/main/cpp/timed_scripts_jni.cpp")
val javaHome = providers.environmentVariable("JAVA_HOME")
    .map { it.takeIf { value -> value.isNotBlank() } ?: System.getProperty("java.home") }
    .orElse(providers.systemProperty("java.home"))
tasks.withType<JavaCompile>().configureEach {
    dependsOn(preparePinnedQuickJsSources)
    inputs.dir(upstreamCommonJava)
    inputs.file(nativeLoaderSource)
}

val quickjsTarget = providers.gradleProperty("quickjsTarget").orElse("unset")
val quickjsTargetName = quickjsTarget.map { target ->
    val match = Regex("(windows|linux|macos)-(x64|arm64)").matchEntire(target)
    require(match != null) { "quickjsTarget must be one of windows|linux|macos with x64|arm64, got: $target" }
    target
}

fun nativeLibraryName(target: String): String = when {
    target.startsWith("windows-") -> "quickjs.dll"
    target.startsWith("macos-") -> "libquickjs.dylib"
    else -> "libquickjs.so"
}

val nativeOutputDirectory = quickjsTargetName.map { target ->
    layout.buildDirectory.dir("native/$target").get().asFile
}
val nativeLibrary = quickjsTargetName.zip(nativeOutputDirectory) { target, directory ->
    directory.resolve(nativeLibraryName(target))
}

val nativeCmakeBuildDirectory = quickjsTargetName.map { target ->
    layout.buildDirectory.dir("cmake/$target").get().asFile
}
val nativeCmakeCache = nativeCmakeBuildDirectory.map { it.resolve("CMakeCache.txt") }
val quickjsToolchainFile = providers.gradleProperty("quickjsToolchainFile")
val quickjsToolchainFileInput = quickjsToolchainFile.map { rootProject.file(it) }
val quickjsCmakeGenerator = providers.gradleProperty("quickjsCmakeGenerator").orElse("Ninja")

/** configureJvmNative 的 cmake 参数: 含平台校验, 只在任务真正执行时求值。 */
fun quickJsCmakeConfigureArgs(): List<String> {
    val target = quickjsTargetName.get()
    val (os, arch) = target.split('-')
    val processor = if (arch == "arm64") "aarch64" else "x86_64"
    val hostOs = System.getProperty("os.name").lowercase()
    val toolchain = quickjsToolchainFile.orNull
    val args = mutableListOf(
        "-S", nativeCmakeLists.parentFile.absolutePath,
        "-B", nativeCmakeBuildDirectory.get().absolutePath,
        "-G", quickjsCmakeGenerator.get(),
        "-DCMAKE_BUILD_TYPE=Release",
        "-DCMAKE_SYSTEM_PROCESSOR=$processor",
        "-DCOMPAT_QUICKJS_LIBRARY_OUTPUT_DIR=${nativeOutputDirectory.get().absolutePath}",
    )
    when (os) {
        "windows" -> {
            require(hostOs.contains("windows")) {
                "Windows JNI targets must be configured on a Windows host for the matching jni_md.h."
            }
            require(!toolchain.isNullOrBlank()) {
                "Windows targets require -PquickjsToolchainFile=<LLVM-MinGW CMake toolchain file>."
            }
            args += listOf("-DCMAKE_SYSTEM_NAME=Windows", "-DCMAKE_TOOLCHAIN_FILE=$toolchain")
        }
        "linux" -> {
            val hostArch = System.getProperty("os.arch").lowercase().let {
                if (it in setOf("arm64", "aarch64")) "arm64" else if (it in setOf("amd64", "x86_64", "x64")) "x64" else it
            }
            args += "-DCMAKE_SYSTEM_NAME=Linux"
            if (!hostOs.contains("linux") || hostArch != arch) {
                require(!toolchain.isNullOrBlank()) {
                    "$target requires -PquickjsToolchainFile=<CMake toolchain file> for cross-compilation."
                }
                args += "-DCMAKE_TOOLCHAIN_FILE=$toolchain"
            }
        }
        "macos" -> {
            require(hostOs.contains("mac")) { "macOS targets must be built on a macOS host with its SDK." }
            args += listOf(
                "-DCMAKE_SYSTEM_PROCESSOR=$processor",
                "-DCMAKE_OSX_ARCHITECTURES=${if (arch == "arm64") "arm64" else "x86_64"}",
            )
        }
    }
    return args
}

val configureJvmNative = tasks.register<Exec>("configureJvmNative") {
    group = "compatibility runtime"
    description = "Configure original QuickJS JNI native sources for -PquickjsTarget=<os>-<arch>"
    dependsOn(preparePinnedQuickJsSources)
    inputs.property("quickjsTarget", quickjsTargetName)
    inputs.property("quickjsVersion", "2021-03-27")
    inputs.property("quickjsCmakeGenerator", quickjsCmakeGenerator)
    inputs.property("javaHome", javaHome)
    inputs.property("quickjsToolchainFile", quickjsToolchainFile.orElse(""))
    inputs.files(quickjsToolchainFileInput)
    inputs.file(nativeCmakeLists)
    inputs.file(timedScriptsNativeSource)
    inputs.dir(upstreamNativeSource)
    outputs.file(nativeCmakeCache)
    // Exec 的 executable/参数在任务执行前就要有值, 而参数含平台校验并依赖 -PquickjsTarget:
    // 放进参数提供器后只在真正执行时求值, 不带该属性的构建 (Android 兼容包) 不会配置期失败
    executable("cmake")
    argumentProviders.add(CommandLineArgumentProvider { quickJsCmakeConfigureArgs() })
    doFirst {
        environment("JAVA_HOME", javaHome.get())
    }
}

val buildJvmNative = tasks.register<Exec>("buildJvmNative") {
    group = "compatibility runtime"
    description = "Compile the configured original QuickJS JNI native library"
    dependsOn(configureJvmNative)
    inputs.property("quickjsTarget", quickjsTargetName)
    inputs.property("quickjsCmakeGenerator", quickjsCmakeGenerator)
    inputs.property("quickjsToolchainFile", quickjsToolchainFile.orElse(""))
    inputs.files(quickjsToolchainFileInput)
    inputs.file(nativeCmakeLists)
    inputs.file(timedScriptsNativeSource)
    inputs.file(nativeCmakeCache)
    inputs.dir(upstreamNativeSource)
    outputs.file(nativeLibrary)
    executable("cmake")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf("--build", nativeCmakeBuildDirectory.get().absolutePath, "--config", "Release")
    })
}

val prepareBundleLicense = tasks.register("prepareBundleLicense") {
    group = "compatibility runtime"
    dependsOn(preparePinnedQuickJsSources)
    val output = layout.buildDirectory.file("quickjs-bundle/LICENSE")
    inputs.dir(rootProject.layout.buildDirectory.dir("upstream/licenses"))
    outputs.file(output)
    doLast {
        val licenses = rootProject.layout.buildDirectory.dir("upstream/licenses").get().asFile
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                "QuickJS compatibility runtime third-party licenses\n\n" +
                    "===== Apache-2.0.txt =====\n" +
                    licenses.resolve("Apache-2.0.txt").readText() +
                    "\n===== QuickJS-MIT.txt =====\n" +
                    licenses.resolve("QuickJS-MIT.txt").readText() +
                    "\n===== TimedScripts helper: GPL-3.0 =====\n" +
                    licenses.resolve("GPL-3.0.txt").readText(),
            )
        }
    }
}

val packageJvmQuickJs = tasks.register<Zip>("packageJvmQuickJs") {
    group = "compatibility runtime"
    description = "Package quickjs.jar, one target JNI library, and combined LICENSE"
    dependsOn(tasks.named<Jar>("jar"), buildJvmNative, prepareBundleLicense)
    from(tasks.named<Jar>("jar").flatMap { it.archiveFile }) {
        rename { "quickjs.jar" }
    }
    from(nativeLibrary)
    from(prepareBundleLicense) {
        rename { "LICENSE" }
    }
    archiveFileName.set(quickjsTargetName.map { "compat-quickjs-$it.zip" })
    destinationDirectory.set(rootProject.rootDir.parentFile.parentFile.resolve("compat-pack"))
}
