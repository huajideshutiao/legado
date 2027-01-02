// Top-level build file where you can add configuration options common to all sub-projects/modules.

import java.io.File
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.parcelize) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
}

val isHarmonyMode = providers.gradleProperty("enableOhosTarget").getOrNull() == "true"
// 统一版本源: 全部从 libs.versions.toml 读取 (settings 在 enableOhosTarget 时已将 catalog 的
// kotlin/composeMultiplatform 键切换为 ohos 版本; 配套库经 VersionCatalogsExtension 的
// findVersion 读取 (与 build-logic 同款模式, 避免生成访问器的点分歧义)。禁止硬编码 CPF 版本
// (2026-08 曾硬编码 0.4.0 导致 compose 库解析旧版触发 CAdapter NPE)
private val ohosCatalog =
    extensions.getByType<VersionCatalogsExtension>().named("libs")

private fun ohosVersion(key: String): String =
    ohosCatalog.findVersion(key).get().requiredVersion
val ohosDependencyVersions = mapOf(
    "org.jetbrains.kotlinx:kotlinx-coroutines-core" to ohosVersion("coroutines-ohos"),
    "org.jetbrains.kotlinx:atomicfu" to ohosVersion("atomicfu-ohos"),
    "com.squareup.okio:okio" to ohosVersion("okio-ohos"),
    "org.jetbrains.kotlinx:kotlinx-serialization-core" to ohosVersion("serialization-ohos"),
    "org.jetbrains.kotlinx:kotlinx-serialization-json" to ohosVersion("serialization-ohos"),
    "androidx.room3:room3-common" to ohosVersion("room-ohos"),
    "androidx.room3:room3-runtime" to ohosVersion("room-ohos"),
    // sqlite 与 room3 一起由 CPF fork 发布 (官方 2.7.0 无 ohosArm64 变体);
    // Gradle consistent resolution 会把 androidx.sqlite 原子组内版本对齐,
    // 若不加此映射, 组内其余请求方的官方 2.7.0 会把 fork 版拉回去。
    "androidx.sqlite:sqlite" to ohosVersion("sqlite-ohos"),
    "androidx.sqlite:sqlite-bundled" to ohosVersion("sqlite-ohos"),
    "androidx.sqlite:sqlite-framework" to ohosVersion("sqlite-ohos"),
    "androidx.sqlite:sqlite-async" to ohosVersion("sqlite-ohos"),
)

subprojects {
    configurations.all {
        val isOhosConfiguration = name.contains("ohos", ignoreCase = true)
        // 彻底移除 Material Icons 依赖，满足“只允许用共享 XML”的要求
        // 两组坐标都要排: androidx.compose.material (Android 变体) 与
        // org.jetbrains.compose.material (CMP 元数据/桌面变体, 含 -desktop 后缀; mediamp 0.3.0
        // 的 POM 硬声明 material-icons-extended 传递依赖即走此组, 2026-08-18 实测 37MB 进 jpackage)。
        exclude(group = "androidx.compose.material", module = "material-icons-core")
        exclude(group = "androidx.compose.material", module = "material-icons-extended")
        exclude(group = "org.jetbrains.compose.material", module = "material-icons-core")
        exclude(group = "org.jetbrains.compose.material", module = "material-icons-core-desktop")
        exclude(group = "org.jetbrains.compose.material", module = "material-icons-extended")
        exclude(
            group = "org.jetbrains.compose.material",
            module = "material-icons-extended-desktop"
        )

        resolutionStrategy.eachDependency {
            val isIndependentComposeArtifact =
                requested.group == "org.jetbrains.compose.annotation-internal" ||
                    requested.group == "org.jetbrains.compose.collection-internal" ||
                    (requested.group == "org.jetbrains.compose.runtime" &&
                        requested.name.startsWith("runtime-annotation"))
            if (isHarmonyMode && requested.group == "org.jetbrains.kotlin") {
                useVersion(ohosVersion("kotlin-ohos"))
            }
            if (isHarmonyMode && !isOhosConfiguration &&
                requested.group.startsWith("org.jetbrains.compose") &&
                !isIndependentComposeArtifact
            ) {
                useVersion(ohosVersion("composeMultiplatform-jvm"))
            }
            if (isHarmonyMode && isOhosConfiguration && !name.startsWith(
                    "ksp",
                    ignoreCase = true
                )
            ) {
                val coordinate = "${requested.group}:${requested.name}"
                ohosDependencyVersions[coordinate]?.let { useVersion(it) }
                if (requested.group == "io.ktor") {
                    useVersion(ohosVersion("ktor-ohos"))
                }
                if (requested.group.startsWith("org.jetbrains.compose") &&
                    !isIndependentComposeArtifact
                ) {
                    useVersion(ohosVersion("composeMultiplatform-ohos"))
                }
                if (requested.group == "org.jetbrains.androidx") {
                    useVersion(ohosVersion("androidx-ohos"))
                }
            }
        }
    }
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

val ohosLibsDir = layout.projectDirectory.dir("ohosApp/entry/libs/arm64-v8a")
val ohosIncludeDir = layout.projectDirectory.dir("ohosApp/entry/src/main/cpp/include/arm64-v8a")
// 对标安卓 release 打包: 默认 stage release .so (LLVM 优化 + strip + gc-sections,
// 约 50-70MB); 需要带符号的调试库时用 -PohosBuildType=debug。
val ohosBuildType =
    providers.gradleProperty("ohosBuildType").orNull?.lowercase() ?: "release"
require(ohosBuildType == "release" || ohosBuildType == "debug") {
    "ohosBuildType must be 'release' or 'debug', but was '$ohosBuildType'."
}
// 指定要 stage 的 ABI (逗号分隔)。只打 arm64-v8a: CPF fork 生态库 ktor/room3/sqlite-framework
// 只有 ohosArm64 变体, 2026-08-16 实测 ohosX64 链接解析失败, 故不再声明 ohosX64 target,
// x86_64 也不进 hap 产物。若未来 CPF 发布 ohosX64 变体, 需先恢复 shared 的 ohosX64 target。
val ohosAbis = providers.gradleProperty("ohosAbis").orNull
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.toSet()
    ?: setOf("arm64-v8a")
require(ohosAbis.isNotEmpty() && ohosAbis.all { it == "arm64-v8a" }) {
    "ohosAbis must be 'arm64-v8a' (x86_64 target 已移除), but was: $ohosAbis"
}
val ohosBuildTypeCapitalized = ohosBuildType.replaceFirstChar { it.titlecase() }
// :shared 已拆分为 foundation/data/core/ui, liblegado_shared.so 由出口模块 :ui 产出
val ohosSharedOutputDir =
    layout.projectDirectory.dir("ui/build/bin/ohosArm64/${ohosBuildType}Shared").asFile
val ohosSharedLibrary = ohosSharedOutputDir.resolve("liblegado_shared.so")
val ohosAppDir = layout.projectDirectory.dir("ohosApp").asFile
// 任务动作只允许引用可序列化的局部量 (File/String/Set), 不得引用脚本级 val 或 Project
val stageAbis = ohosAbis
val stageBuildType = ohosBuildType
val stageLinkTask = ":ui:link${ohosBuildTypeCapitalized}SharedOhosArm64"
val stagedLibDir = ohosLibsDir.asFile
val stagedIncludeDir = ohosIncludeDir.asFile

val stageOhosComposeResources = tasks.register<Sync>("stageOhosComposeResources") {
    group = "ohos"
    description = "Stage aggregated OHOS Compose resources into rawfile."
    dependsOn(":ui:ohosArm64AggregateResources")
    from(layout.projectDirectory.dir("ui/build/kotlin-multiplatform-resources/aggregated-resources/ohosArm64/composeResources"))
    into(layout.projectDirectory.dir("ohosApp/entry/src/main/resources/rawfile/composeResources"))
}

val stageOhosNativeLibraries = tasks.register<Copy>("stageOhosNativeLibraries") {
    group = "ohos"
    description = "Build and stage CPF-KMP-CMP OHOS shared library and generated API header."
    dependsOn(stageOhosComposeResources)
    val abis = stageAbis
    val sharedLib = ohosSharedLibrary
    val sharedOutputDir = ohosSharedOutputDir
    val buildType = stageBuildType
    if ("arm64-v8a" in abis) {
        dependsOn(stageLinkTask)
    }
    into(ohosAppDir)
    if ("arm64-v8a" in abis) {
        from(sharedLib) {
            into("entry/libs/arm64-v8a")
        }
        from(sharedOutputDir) {
            include("*.h")
            into("entry/src/main/cpp/include/arm64-v8a")
        }
    }
    doFirst {
        val missing = buildList {
            if ("arm64-v8a" in abis) {
                if (!sharedLib.isFile) add(sharedLib)
                if (sharedOutputDir.listFiles { f -> f.extension == "h" }.orEmpty().isEmpty()) {
                    add(File(sharedOutputDir, "<generated-api-header>.h"))
                }
            }
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Missing CPF OHOS outputs: ${missing.joinToString()}. " +
                    "Run with -PenableOhosTarget=true, rendererBackend=fusion-renderer " +
                    "and ohosBuildType=$buildType."
            )
        }
    }
}

val verifyOhosNativeLibraries = tasks.register("verifyOhosNativeLibraries") {
    group = "verification"
    description = "Verify that the CPF OHOS fusion-renderer artifacts have been staged."
    dependsOn(stageOhosNativeLibraries)
    val abis = stageAbis
    val libDir = stagedLibDir
    val includeDir = stagedIncludeDir
    doLast {
        val missing = buildList {
            if ("arm64-v8a" in abis) {
                if (!File(libDir, "liblegado_shared.so").isFile) add(libDir)
                if (includeDir.listFiles { f -> f.extension == "h" }.orEmpty().isEmpty()) {
                    add(includeDir)
                }
            }
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Missing HarmonyOS native artifacts in ${missing.joinToString()}."
            )
        }
    }
}

/**
 * 纯 Gradle/JVM 任务: 编译补丁生成器与 agent, 校验目标类摘要后打包 agent JAR。
 * 独立任务类避免 doLast 闭包在配置缓存下捕获脚本/Task 实例。
 */
abstract class PrepareOhosNativeAnnotationAgentTask : DefaultTask() {
    @get:InputFile
    abstract val generatorSource: RegularFileProperty

    @get:InputFile
    abstract val agentSource: RegularFileProperty

    @get:InputFile
    @get:Optional
    abstract val nativeCompilerJar: RegularFileProperty

    @get:Input
    abstract val compilerVersion: Property<String>

    @get:Input
    abstract val pinnedClassSha256: Property<String>

    @get:Input
    abstract val javaRelease: Property<String>

    @get:Input
    @get:Optional
    abstract val nativeHomePath: Property<String>

    @get:Input
    abstract val konanDataDirPath: Property<String>

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @TaskAction
    fun prepare() {
        val version = compilerVersion.get()
        val pinnedSha = pinnedClassSha256.get()
        val release = javaRelease.get()
        val outputJarFile = outputJar.get().asFile
        val nativeJar = resolveCompilerJar(version)

        val workDir = outputJarFile.parentFile
        workDir.deleteRecursively()
        val generatorClassesDir = File(workDir, "generator-classes")
        val agentClassesDir = File(workDir, "agent-classes")
        val patchDir = File(workDir, "patch")
        generatorClassesDir.mkdirs()
        agentClassesDir.mkdirs()
        patchDir.mkdirs()

        val javaCompiler = ToolProvider.getSystemJavaCompiler()
            ?: throw GradleException("当前 Gradle JVM 不含 javac (请使用 JDK 运行构建)")
        fun compileJava(source: File, classpath: String?, outDir: File) {
            val args = mutableListOf("--release", release, "-encoding", "UTF-8")
            if (classpath != null) {
                args += listOf("-cp", classpath)
            }
            args += listOf("-d", outDir.absolutePath, source.absolutePath)
            val exitCode = javaCompiler.run(null, null, null, *args.toTypedArray())
            if (exitCode != 0) {
                throw GradleException("javac 编译失败 (exit=$exitCode): ${source.absolutePath}")
            }
        }
        compileJava(generatorSource.get().asFile, nativeJar.absolutePath, generatorClassesDir)
        compileJava(agentSource.get().asFile, null, agentClassesDir)

        val javaExecutable = File(
            File(System.getProperty("java.home"), "bin"),
            if (File.separatorChar == '\\') "java.exe" else "java"
        )
        if (!javaExecutable.isFile) {
            throw GradleException("未找到运行补丁器的 java: ${javaExecutable.absolutePath}")
        }
        val generatorClasspath =
            generatorClassesDir.absolutePath + File.pathSeparator + nativeJar.absolutePath
        val generatorProcess = ProcessBuilder(
            javaExecutable.absolutePath,
            "-cp",
            generatorClasspath,
            "PatchNativeAnnotationConstants",
            "patch",
            nativeJar.absolutePath,
            patchDir.absolutePath
        ).inheritIO().start()
        val generatorExitCode = generatorProcess.waitFor()
        if (generatorExitCode != 0) {
            throw GradleException(
                "PatchNativeAnnotationConstants 生成补丁失败 (exit=$generatorExitCode)"
            )
        }

        val patchedClassFile = File(
            patchDir,
            "org/jetbrains/kotlin/ir/descriptors/IrBasedDescriptorsKt.class"
        )
        val digestFile = File(patchDir, "IrBasedDescriptorsKt.class.sha256")
        if (!patchedClassFile.isFile) {
            throw GradleException("补丁器未生成 ${patchedClassFile.absolutePath}")
        }
        if (!digestFile.isFile) {
            throw GradleException("补丁器未生成摘要文件 ${digestFile.absolutePath}")
        }
        val actualClassSha256 = digestFile.readText().trim()
        if (!actualClassSha256.equals(pinnedSha, ignoreCase = true)) {
            throw GradleException(
                "Kotlin/Native 编译器目标类与补丁不匹配, 拒绝生成 agent: " +
                    "期望 $pinnedSha, 实际 $actualClassSha256, 编译器 jar=${nativeJar.absolutePath}"
            )
        }
        val agentClassFile = File(agentClassesDir, "NativeAnnotationAgent.class")
        if (!agentClassFile.isFile) {
            throw GradleException("未生成 ${agentClassFile.absolutePath}")
        }

        val manifest = Manifest().apply {
            mainAttributes.putValue("Manifest-Version", "1.0")
            mainAttributes.putValue("Premain-Class", "NativeAnnotationAgent")
        }
        outputJarFile.parentFile.mkdirs()
        JarOutputStream(outputJarFile.outputStream().buffered(), manifest).use { jar ->
            fun addJarEntry(name: String, bytes: ByteArray) {
                jar.putNextEntry(JarEntry(name).apply { time = 0L })
                jar.write(bytes)
                jar.closeEntry()
            }
            addJarEntry("NativeAnnotationAgent.class", agentClassFile.readBytes())
            addJarEntry("patches/IrBasedDescriptorsKt.class.bin", patchedClassFile.readBytes())
            addJarEntry("patches/IrBasedDescriptorsKt.class.sha256", digestFile.readBytes())
        }
        logger.lifecycle(
            "[native-agent] 已生成 ${outputJarFile.absolutePath} " +
                "(IrBasedDescriptorsKt.class sha256=$actualClassSha256)"
        )
    }

    private fun resolveCompilerJar(version: String): File {
        val configuredJar = nativeCompilerJar.orNull?.asFile
        if (configuredJar != null) {
            if (!configuredJar.isFile) {
                throw GradleException(
                    "Kotlin/Native 编译器 jar 不存在: ${configuredJar.absolutePath}"
                )
            }
            return configuredJar
        }
        val home = nativeHomePath.orNull?.takeIf { it.isNotBlank() }
        if (home != null) {
            val jar = File(File(home), "konan/lib/kotlin-native-compiler-embeddable.jar")
            if (!jar.isFile) {
                throw GradleException(
                    "kotlin.native.home 下缺少 Kotlin/Native 编译器 jar: ${jar.absolutePath}; " +
                        "请检查 kotlin.native.home / org.jetbrains.kotlin.native.home 配置"
                )
            }
            return jar
        }
        val dataDir = File(konanDataDirPath.get())
        val matches = mutableListOf<File>()
        for (dir in dataDir.listFiles().orEmpty()) {
            if (!dir.isDirectory) continue
            if (!dir.name.startsWith("kotlin-native-prebuilt-")) continue
            if (!dir.name.endsWith("-$version")) continue
            val jar = File(dir, "konan/lib/kotlin-native-compiler-embeddable.jar")
            if (jar.isFile) matches.add(jar)
        }
        return when (matches.size) {
            0 -> throw GradleException(
                "未找到 Kotlin/Native $version 编译器 jar: " +
                    "${dataDir.absolutePath}/kotlin-native-prebuilt-*-" +
                    "$version/konan/lib/kotlin-native-compiler-embeddable.jar; " +
                    "请确认工具链已下载, 或配置 kotlin.native.home / konan.data.dir / KONAN_DATA_DIR"
            )
            1 -> matches.single()
            else -> throw GradleException(
                "在 ${dataDir.absolutePath} 下匹配到多个 Kotlin/Native $version 编译器 jar: " +
                    matches.joinToString { it.absolutePath } +
                    "; 请清理重复工具链或显式设置 kotlin.native.home"
            )
        }
    }
}

// 鸿蒙 Native agent 由仓库 Gradle 配置自动准备并注入, 不要求调用方改写 gradlew 命令。
// 上游缺陷 KT-90051 (Kotlin 2.5.0 已修): 2.4.x 的 K/N 编译器 IrBasedDescriptorsKt 只把
// IrAnnotation 当注解常量, 漏掉注解类构造调用 (如 @Entity 中嵌套的 Index(...)), 导致
// :ui:linkReleaseSharedOhosArm64 失败; CPF 鸿蒙工具链升至 2.5.0+ 时整块删除。
if (isHarmonyMode) {
    val nativeAgentJar = layout.buildDirectory.file(
        "ohos-native-agent/legado-native-annotation-agent.jar"
    ).get().asFile
    if (nativeAgentJar.absolutePath.contains(' ')) {
        throw GradleException(
            "Native 注解补丁 agent 路径含空格, kotlin.native.jvmArgs 无法传递 -javaagent 参数: " +
                nativeAgentJar.absolutePath
        )
    }
    val nativeCompilerVersion = ohosVersion("kotlin-ohos")
    val nativeAgentGeneratorSource = rootProject.file("scripts/PatchNativeAnnotationConstants.java")
    val nativeAgentSource = rootProject.file("scripts/NativeAnnotationAgent.java")
    val userHomeDir = File(providers.systemProperty("user.home").get())
    // KGP 在 Kotlin Multiplatform 插件应用时读取并缓存此属性；根项目先于子项目配置，
    // 因此可以在原有子项目配置钩子中自动提供 agent 和子 JVM 堆参数。
    val localPropertiesText = providers.fileContents(
        rootProject.layout.projectDirectory.file("local.properties")
    ).asText.getOrElse("")
    val local = Properties().apply { load(localPropertiesText.reader()) }
    val configuredNativeHome = sequenceOf(
        providers.gradleProperty("kotlin.native.home").orNull,
        providers.gradleProperty("org.jetbrains.kotlin.native.home").orNull,
        providers.environmentVariable("KOTLIN_NATIVE_HOME").orNull,
        providers.environmentVariable("ORG_JETBRAINS_KOTLIN_NATIVE_HOME").orNull,
        local.getProperty("kotlin.native.home"),
        local.getProperty("org.jetbrains.kotlin.native.home"),
    ).firstOrNull { !it.isNullOrBlank() }
    val configuredKonanDataDir = sequenceOf(
        providers.gradleProperty("konan.data.dir").orNull,
        providers.environmentVariable("KONAN_DATA_DIR").orNull,
        local.getProperty("konan.data.dir"),
    ).firstOrNull { !it.isNullOrBlank() }
    val konanDataDir = if (configuredKonanDataDir != null) {
        File(configuredKonanDataDir)
    } else {
        File(userHomeDir, ".konan")
    }
    // 跨 OS 通用: 只钉死编译器 jar 内 IrBasedDescriptorsKt.class 的 SHA-256,
    // 不钉整包 (各 OS 的 prebuilt jar 不同)。
    val pinnedNativeClassSha256 =
        "1e021a50e75a89ea19a692d1ede553d856411ade00bb925fa0ee0772cc20e0a5"
    // 只按一级子目录精确定位编译器 jar；干净环境配置期找不到时留空, 由执行期在工具链下载后解析并报错。
    val configuredNativeCompilerJar: File? = if (configuredNativeHome != null) {
        File(File(configuredNativeHome), "konan/lib/kotlin-native-compiler-embeddable.jar")
            .takeIf { it.isFile }
    } else {
        konanDataDir.listFiles().orEmpty()
            .filter {
                it.isDirectory &&
                    it.name.startsWith("kotlin-native-prebuilt-") &&
                    it.name.endsWith("-$nativeCompilerVersion")
            }
            .map { File(it, "konan/lib/kotlin-native-compiler-embeddable.jar") }
            .filter { it.isFile }
            .singleOrNull()
    }
    val prepareNativeAgent = tasks.register<PrepareOhosNativeAnnotationAgentTask>(
        "prepareOhosNativeAnnotationAgent"
    ) {
        group = "ohos"
        description = "Prepare the Kotlin/Native annotation agent before OHOS compilation."
        generatorSource.set(nativeAgentGeneratorSource)
        agentSource.set(nativeAgentSource)
        compilerVersion.set(nativeCompilerVersion)
        pinnedClassSha256.set(pinnedNativeClassSha256)
        javaRelease.set("17")
        konanDataDirPath.set(konanDataDir.absolutePath)
        if (configuredNativeHome != null) {
            nativeHomePath.set(configuredNativeHome)
        }
        if (configuredNativeCompilerJar != null) {
            nativeCompilerJar.set(configuredNativeCompilerJar)
        }
        outputJar.set(nativeAgentJar)
    }
    tasks.matching { it.name == "clean" }.configureEach {
        val cleanTask = this
        prepareNativeAgent.configure { mustRunAfter(cleanTask) }
    }
    // 干净环境先由 KGP 的 downloadKotlinNativeDistribution 下载工具链, 再定位编译器 jar;
    // 按名称安全匹配, 避免引用当前 KGP 版本不存在的任务名导致配置报错。
    tasks.matching {
        it.name.contains("KotlinNative", ignoreCase = true) &&
            it.name.contains("Download", ignoreCase = true)
    }.configureEach {
        val downloadTask = this
        prepareNativeAgent.configure { dependsOn(downloadTask) }
    }

    val existingJvmArgs = providers.gradleProperty("kotlin.native.jvmArgs").orNull
        ?: local.getProperty("kotlin.native.jvmArgs")
        ?: providers.gradleProperty("org.jetbrains.kotlin.native.jvmArgs").orNull
        ?: local.getProperty("org.jetbrains.kotlin.native.jvmArgs")
    val nativeJvmArgList = existingJvmArgs.orEmpty()
        .split(Regex("\\s+"))
        .filter { it.isNotBlank() }
    val agentJvmArg = "-javaagent:${nativeAgentJar.absolutePath}"
    val hasAgentJvmArg = nativeJvmArgList.any {
        it.startsWith("-javaagent:") && it.contains("legado-native-annotation-agent.jar")
    }
    val mergedJvmArgs = buildList {
        addAll(nativeJvmArgList)
        // OHOS KGP 使用独立 JVM; org.gradle.jvmargs 不会传给它。尊重显式 -Xmx,
        // 否则给去虚拟化分析恢复历史上可用的 9g 堆上限。
        if (nativeJvmArgList.none { it.startsWith("-Xmx") }) add("-Xmx9g")
        if (!hasAgentJvmArg) add(agentJvmArg)
    }.joinToString(" ")

    subprojects {
        extensions.extraProperties.set("kotlin.native.jvmArgs", mergedJvmArgs)
        tasks.matching {
            it.name.contains("KotlinNative", ignoreCase = true) &&
                it.name.contains("Download", ignoreCase = true)
        }.configureEach {
            val downloadTask = this
            prepareNativeAgent.configure { dependsOn(downloadTask) }
        }
        // kotlin.native.jvmArgs 实际由 KGP 消费于 link*OhosArm64 与 cinterop*OhosArm64 子进程;
        // 所有 *OhosArm64 任务纳入对 agent 的依赖, 保证带 -javaagent 的 JVM 启动前 agent 已存在。
        tasks.matching {
            it.name.endsWith("OhosArm64") && !it.name.contains("Download", ignoreCase = true)
        }.configureEach {
            dependsOn(prepareNativeAgent)
            inputs.file(nativeAgentJar).withPropertyName("legadoOhosNativeAgent")
        }
    }
}

/**
 * 构建时间戳 ValueSource: 纳入配置缓存指纹, 避免 Instant.now() 在命中缓存时被跳过而导致版本名过期。
 * 按小时 (yy.MMddHH) 离散化, 同一小时内复用配置缓存, 跨小时自然失效重算。
 */
abstract class BuildTimestampValueSource : ValueSource<String, ValueSourceParameters.None> {
    override fun obtain(): String {
        return java.time.format.DateTimeFormatter
            .ofPattern("yy.MMddHH")
            .withZone(java.time.ZoneId.of("GMT+8"))
            .format(java.time.Instant.now())
    }
}

// iOS 版本号与安卓端对齐 (app/build.gradle.kts):
// versionCode = 10000 + git 提交数, versionName = "3." + 构建时刻 yy.MMddHH (GMT+8)。
// 同步目标: iosApp/project.yml 的 info.properties (xcodegen generate 会用它重写 Info.plist)
// 与 iosApp/Info.plist 两处, 保证双写一致。
// 已挂进 iosApp Xcode 构建的 preBuildScripts, 每次构建自动执行; 也可手动 ./gradlew syncIosVersion。
val syncIosVersion = tasks.register("syncIosVersion") {
    group = "ios"
    description =
        "Sync iOS CFBundleShortVersionString/CFBundleVersion with Android versionName/versionCode."
    // versionCode/versionName 经 providers.exec 与 BuildTimestampValueSource 纳入配置缓存输入指纹
    // shallow clone 下 git rev-list --count 恒为 1 (versionCode 会静默算成 10001),
    // 实际拦截在 doLast 里做: 只有本任务失败, 不影响 shallow 环境跑其他任务
    val isShallowRepo = providers.exec {
        commandLine("git", "rev-parse", "--is-shallow-repository")
    }.standardOutput.asText.get().trim() == "true"
    val commits = providers.exec {
        commandLine("git", "rev-list", "HEAD", "--count")
    }.standardOutput.asText.get().trim().toInt()
    val versionCode = 10000 + commits
    val buildTime = providers.of(BuildTimestampValueSource::class) {}.get()
    val appVersion = providers.gradleProperty("appVersion").orNull
    val versionName = appVersion ?: "3.$buildTime"
    val projectYml = rootProject.file("iosApp/project.yml")
    val infoPlist = rootProject.file("iosApp/Info.plist")
    doLast {
        // 取不到真实提交数就停: 静默产出假 versionCode 比构建失败更贵 (产物看不出新旧)
        check(!isShallowRepo) {
            "syncIosVersion 需要完整 git 历史 (git rev-list HEAD --count), 当前是 shallow clone; " +
                "调用方 checkout 必须带 fetch-depth: 0"
        }
        fun rewrite(path: File, transform: (String) -> String) {
            val updated = transform(path.readText())
            if (updated != path.readText()) path.writeText(updated)
        }
        rewrite(projectYml) {
            it.replace(
                Regex("CFBundleShortVersionString:\\s*\"[^\"]*\""),
                "CFBundleShortVersionString: \"$versionName\"",
            ).replace(
                Regex("CFBundleVersion:\\s*\"[^\"]*\""),
                "CFBundleVersion: \"$versionCode\"",
            )
        }
        rewrite(infoPlist) {
            it.replace(
                Regex("(<key>CFBundleShortVersionString</key>\\s*<string>)[^<]*(</string>)"),
                "$1$versionName$2",
            ).replace(
                Regex("(<key>CFBundleVersion</key>\\s*<string>)[^<]*(</string>)"),
                "$1$versionCode$2",
            )
        }
        // 写回后立即回读校验: 写入被沙箱/权限静默拦下时不能继续用旧值出包
        fun readBack(path: File, pattern: String): String? =
            Regex(pattern).find(path.readText())?.groupValues?.get(1)
        val ymlShort = readBack(projectYml, "CFBundleShortVersionString:\\s*\"([^\"]*)\"")
        val ymlCode = readBack(projectYml, "CFBundleVersion:\\s*\"([^\"]*)\"")
        val plistShort = readBack(infoPlist, "<key>CFBundleShortVersionString</key>\\s*<string>([^<]*)</string>")
        val plistCode = readBack(infoPlist, "<key>CFBundleVersion</key>\\s*<string>([^<]*)</string>")
        check(
            ymlShort == versionName && ymlCode == "$versionCode" &&
                plistShort == versionName && plistCode == "$versionCode"
        ) {
            "iOS 版本号写入未生效: project.yml=$ymlShort/$ymlCode, Info.plist=$plistShort/$plistCode, " +
                "期望=$versionName/$versionCode"
        }
        logger.lifecycle("iOS version synced: versionName=$versionName, versionCode=$versionCode")
    }
}
