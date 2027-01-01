import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.Exec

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
    }
}

dependencies {
    compileOnly("androidx.annotation:annotation:1.9.1")
}

val preparePinnedQuickJsSources = rootProject.tasks.named("preparePinnedQuickJsSources")
tasks.withType<JavaCompile>().configureEach {
    // 只依赖许可证与上游声明的 staging, 不再编原生代码
    dependsOn(preparePinnedQuickJsSources)
}

val quickjsTarget = providers.gradleProperty("quickjsTarget").orElse("unset")
val quickjsTargetName = quickjsTarget.map { it }

val quickjsTargetPattern = Regex("(windows|linux|macos)-(x64|arm64)")

/** 取并校验 -PquickjsTarget: 未指定时说明这次不是打某个目标的包, 由调用方决定是否报错。 */
fun requireQuickJsTarget(): String {
    val target = quickjsTargetName.get()
    require(quickjsTargetPattern.matchEntire(target) != null) {
        "quickjsTarget must be one of windows|linux|macos with x64|arm64, got: $target"
    }
    return target
}

val quickjsToolchainFile = providers.gradleProperty("quickjsToolchainFile")
val quickjsToolchainFileInput = quickjsToolchainFile.map { rootProject.file(it) }
val quickjsCmakeGenerator = providers.gradleProperty("quickjsCmakeGenerator").orElse("Ninja")
val javaHome = providers.environmentVariable("JAVA_HOME")
    .map { it.takeIf { value -> value.isNotBlank() } ?: System.getProperty("java.home") }
    .orElse(providers.systemProperty("java.home"))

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
val nativeCmakeLists = rootProject.file("src/main/cpp/CMakeLists.txt")

/** configureJvmNative 的 cmake 参数；未指定目标时返回空参数（该任务不会执行）。 */
fun quickJsCmakeConfigureArgs(): List<String> {
    val target = quickjsTargetName.get()
    if (quickjsTargetPattern.matchEntire(target) == null) return emptyList()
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
        "-DJDK_INCLUDE_DIR=${javaHome.get()}/include",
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
            val mingwTarget = if (arch == "arm64") "aarch64-w64-mingw32" else "x86_64-w64-mingw32"
            args += listOf(
                "-DCMAKE_SYSTEM_NAME=Windows",
                "-DCOMPAT_MINGW_TARGET=$mingwTarget",
                "-DCMAKE_TOOLCHAIN_FILE=$toolchain",
            )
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
            if (toolchain.isNullOrBlank()) {
                require(hostOs.contains("mac")) { "$target requires -PquickjsToolchainFile for cross-compilation." }
                args += "-DCMAKE_OSX_ARCHITECTURES=${if (arch == "arm64") "arm64" else "x86_64"}"
            } else {
                args += "-DCMAKE_TOOLCHAIN_FILE=$toolchain"
            }
        }
    }
    return args
}

val configureJvmNative = tasks.register<Exec>("configureJvmNative") {
    group = "compatibility runtime"
    description = "Configure the compat QuickJS JNI native sources for -PquickjsTarget=<os>-<arch>"
    inputs.property("quickjsTarget", quickjsTargetName)
    inputs.property("quickjsCmakeGenerator", quickjsCmakeGenerator)
    inputs.property("quickjsToolchainFile", quickjsToolchainFile.orElse(""))
    if (quickjsToolchainFile.isPresent) inputs.files(quickjsToolchainFileInput)
    inputs.file(nativeCmakeLists)
    inputs.dir(rootProject.file("src/main/cpp"))
    outputs.file(nativeCmakeCache)
    commandLine(listOf("cmake") + quickJsCmakeConfigureArgs())
    doFirst {
        requireQuickJsTarget()
        environment("JAVA_HOME", javaHome.get())
    }
}

val buildJvmNative = tasks.register<Exec>("buildJvmNative") {
    group = "compatibility runtime"
    description = "Compile the compat QuickJS JNI native library"
    dependsOn(configureJvmNative)
    inputs.dir(rootProject.file("src/main/cpp"))
    outputs.file(nativeLibrary)
    commandLine(
        "cmake",
        "--build",
        nativeCmakeBuildDirectory.get().absolutePath,
        "--config",
        "Release",
    )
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

tasks.named<Jar>("jar") {
    // 加载器按 /jni/<arch>/<lib> 从类路径取库, 这里把自编的库一并打进 jar
    dependsOn(buildJvmNative)
    from(nativeLibrary) {
        into("jni/" + if (quickjsTargetName.get().endsWith("-arm64")) "aarch64" else "amd64")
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
