// :data —— 数据与领域层 (从 :shared 切分, 依赖 foundation)。
//
// 职责: 领域模型与运行时核心 —— data (Room 实体/DAO/数据库) + model (书源/书籍领域逻辑)
// + api + org/jsoup 移植 + help/http (KMP HTTP 抽象, jsoup 依赖) + 被 data/model/http
// 依赖的 help Provider 接口与 JS 桥核心 (JsExtensionsCommon/StrResponse/model.script)。
// JS 桥架构约束: model/script + JsExtensionsCommon + StrResponse 必须同模块
// (KSP 生成的 NativeGeneratedDispatch 是 internal object, 桥代码在 model/script 内引用)。
import io.legado.buildlogic.generateCNamesAliases
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinDependencyHandler
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.gradle.api.tasks.SourceSetContainer
import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension

plugins {
    id("legado.kmp.library")
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.room)
    alias(libs.plugins.ksp)
}

room3 {
    schemaDirectory("$projectDir/schemas")
}

val isMacHost = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
val enableIosTarget = providers.gradleProperty("enableIosTarget").orNull?.toBoolean() ?: isMacHost
val enableOhosTarget = providers.gradleProperty("enableOhosTarget").orNull?.toBoolean() ?: false

// 带 `@Entity(withoutRowId = ...)` 的实体源码单独放一个 srcDir (Android/JVM/iOS/鸿蒙共用)。
val ROOM_ENTITIES_SRC_DIR = "src/roomEntitiesMain/kotlin"

// nativeMain 里依赖 C 符号的桥文件: 从 nativeMain 排除, stage 进 leaf 源集
// (quickjs = model/script JS 桥, generateCNamesAliases 在 build-logic)。
val nativeInteropSourcePatterns = listOf(
    "io/legado/app/model/script/*.native.kt",
)
val nativeInteropSourceRoot = file("src/nativeMain/kotlin")

val stageNativeInteropForIos = if (enableIosTarget) {
    tasks.register<Sync>("stageNativeInteropForIos") {
        val stagedDir = layout.buildDirectory.dir("generated/nativeInterop/iosLeaf").get().asFile
        from(nativeInteropSourceRoot) {
            include(*nativeInteropSourcePatterns.toTypedArray())
        }
        into(stagedDir)
        doLast {
            generateCNamesAliases(stagedDir)
        }
    }
} else null
fun registerOhosInteropStage(taskName: String, outputDirName: String): TaskProvider<Sync>? =
    if (enableOhosTarget) {
        tasks.register<Sync>(taskName) {
            val stagedDir = layout.buildDirectory.dir(outputDirName).get().asFile
            from(nativeInteropSourceRoot) {
                include(*nativeInteropSourcePatterns.toTypedArray())
            }
            into(stagedDir)
            doLast {
                generateCNamesAliases(stagedDir)
            }
        }
    } else null
val stageNativeInteropForOhos =
    registerOhosInteropStage("stageNativeInteropForOhos", "generated/nativeInterop/ohosArm64Main")

// ohosArm64 只存在于 CPF 分支 KGP, 交给 build-logic 的约定插件声明。
if (enableOhosTarget) {
    pluginManager.apply("legado.kmp.ohos")
    // cinterop (quickjs) 的 def/头文件在本模块 src/cinterop, 故 cinterop 绑定
    // 也随本模块配置 (旧版在 OhosTargetConventionPlugin 里对全部模块注入, 其它模块无 def
    // 文件导致 cinterop 任务失败)。用标准 targets.named API 配置, 不依赖 CPF DSL。
    extensions.configure<KotlinMultiplatformExtension> {
        targets.named<KotlinNativeTarget>("ohosArm64") {
            compilations.getByName("main").cinterops {
                create("quickjs") {
                    defFile(file("src/cinterop/quickjs.def"))
                    // 头文件与 C 源码在 modules/quickjs/src/main/cinterop/quickjs-ng (Android CMake 也引用该目录),
                    // 本模块只编 cinterop 绑定, 链接用预编译 native 库
                    includeDirs(file("${rootProject.projectDir}/modules/quickjs/src/main/cinterop/quickjs-ng"))
                }
            }
        }
    }
}

// JVM+Android 共享依赖 (与 :shared 同款 helper, 切分后随本源集移动)。
private val sharedLibs = extensions.getByType<VersionCatalogsExtension>().named("libs")

fun KotlinDependencyHandler.sharedJvmAndroidDeps() {
    api(sharedLibs.findLibrary("quick-chinese-transfer-core").get())
    implementation(sharedLibs.findLibrary("hutool-crypto").get())
    // TVBox catvod 壳类 (bean/utils) 的 Gson 反序列化; 版本与 app 模块声明一致
    implementation(sharedLibs.findLibrary("gson").get())
    compileOnly("androidx.annotation:annotation:1.9.1")
    api(sharedLibs.findLibrary("guava").get())
    api(project(":modules:quickjs"))
    api(sharedLibs.findLibrary("okhttp").get())
    // 扩展按固定类名调用 OkHttp 编码器及 OkioZstd，Java 桥与宿主一同导出。
    api(project(":modules:zstd-java"))
    api(sharedLibs.findLibrary("okhttp-zstd").get().get().copy()) {
        exclude(group = "com.squareup.zstd")
    }
    api(sharedLibs.findLibrary("okhttp-brotli").get())
    implementation(sharedLibs.findLibrary("commons-compress").get())
    // ZIP method 95 的 XZ 解码使用纯 Java 后端。
    implementation(sharedLibs.findLibrary("xz").get())
    implementation(sharedLibs.findLibrary("coil3-network-okhttp").get())
    // catvod 壳类 (com.github.catvod.net.OkHttp) 的 ArrayMap 契约面; 原先靠 coil3 传递引入,
    // 上游 Coil 变更即编译断裂, 显式声明与 app 同版本
    implementation(sharedLibs.findLibrary("androidx-collection").get())
    implementation(sharedLibs.findLibrary("nanohttpd-nanohttpd").get())
    implementation(sharedLibs.findLibrary("nanohttpd-websocket").get())
    // Mihon index.pb (index_v2) 仓库索引解析 (help.extension.repo.RepoHelper)
    implementation(sharedLibs.findLibrary("kotlinx-serialization-protobuf").get())
    // keiyoushi 扩展兼容层 (eu.kanade.tachiyomi.*) 的 DI; 扩展 dex 运行时按宿主 classpath 解析 Injekt,
    // 桌面端加载器亦需, 故 api (catalog 注释: fork 含 uy.kohesive.injekt.api 包面)
    api(sharedLibs.findLibrary("injekt-core").get())
}

kotlin {
    jvm()

    android {
        namespace = "io.legado.data"
        compileSdk {
            version = release(37) {
                minorApiLevel = 1
            }
        }
        minSdk = 24
        withJava()
        // 真机测试源集 (androidDeviceTest)。jvmAndAndroidTest 只在 JVM 上跑,
        // 而 libcore 的 java.util.regex.Matcher 与 JDK 语义不同 (reset 里 input.toString()),
        // 依赖平台正则语义的用例必须落到设备上跑。
        withDeviceTest {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
        // hutool-crypto 与 hutool-core 都带 META-INF/INDEX.LIST, 设备测试打包时重复
        // (主 APK 侧由 :app 的 packaging 块处理, 库模块的设备测试 APK 需自带)
        packaging {
            resources.excludes.add("META-INF/INDEX.LIST")
        }
    }

    if (enableIosTarget) {
        val configureNativeCinterops: KotlinNativeTarget.() -> Unit = {
            if (isMacHost) {
                val nativeLibDir = file("${projectDir}/build/iosNativeLibs/${konanTarget.name}")
                binaries {
                    all {
                        linkerOpts("-L${nativeLibDir.absolutePath}", "-lquickjs", "-lsqlite3")
                    }
                }
                compilations.getByName("main").cinterops {
                    create("quickjs") {
                        defFile(file("src/cinterop/quickjs.def"))
                        // 头文件与 C 源码在 modules/quickjs/src/main/cinterop/quickjs-ng (Android CMake 也引用该目录),
                        // 本模块只编 cinterop 绑定, 链接用预编译 native 库
                        includeDirs(file("${rootProject.projectDir}/modules/quickjs/src/main/cinterop/quickjs-ng"))
                    }
                    create("nskeyvalueobserving") {
                        defFile(file("src/cinterop/nskeyvalueobserving.def"))
                    }
                }
            }
        }
        iosArm64(configureNativeCinterops)
        iosSimulatorArm64(configureNativeCinterops)
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(ROOM_ENTITIES_SRC_DIR)
            dependencies {
                implementation(libs.kotlin.stdlib)
                api(project(":foundation"))
                api(project(":modules:js-api"))
                implementation(project(":modules:rjpath"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.atomicfu)
                api(libs.okio)
                api(libs.room.common)
                api(libs.room.runtime)
                // 标准 ksoup 无 ohosArm64 klib 而 ksoup-ohos 只有 ohosArm64 target, 两者都
                // 不能进 commonMain; 由 OhosTargetConventionPlugin 在 ohos 配置上把标准 ksoup
                // 替换为 :modules:ksoup-ohos, 其余平台照常解析标准 ksoup。
                implementation(libs.ksoup)
                // WebDav 动态认证的 URL 范围比较: 只做 URI 规范化/分段比较, 不自写 URI 解析。
                // 上游无 ohosArm64 变体, ohos 配置由 OhosTargetConventionPlugin 替换为
                // :modules:uri-reference-ohos (构建期解包同一份 sources 重编)。
                api(libs.uri.reference)
                implementation(libs.kotlinx.serialization.json)
                // 兼容层 AnimeFilterList 的 @Stable 注解: 引官方 CMP runtime (jvm/android 变体齐全,
                // 鸿蒙模式 cmp 被切 fork 后无 jvm 变体会挂全 target 解析); ohos 配置由
                // OhosTargetConventionPlugin 替换为 fork 版构件
                implementation(sharedLibs.findLibrary("runtime-jvm").get())
            }
        }
        // jvm + native 共用的源集 (手工声明: 本仓 applyDefaultHierarchyTemplate=false)。
        // 承载只有 concurrent 级 (jvm/native 都有 actual, js/wasm 没有) 才可见的 API:
        // kotlinx-atomicfu 的 ParkingSupport/ParkingHandle 声明在 atomicfu 的 concurrentMain
        // 片段里, 对 commonMain 不可见 (见 src/concurrentMain/.../ThreadBridge.concurrent.kt)。
        // 位置须在 androidMain/jvmMain/nativeMain 之前 (下面用 dependsOn 引用它)。
        val concurrentMain = maybeCreate("concurrentMain").apply {
            dependsOn(commonMain.get())
            dependencies {
                // ThreadBridge 的线程挂起/唤醒原语 (ParkingSupport / ParkingHandle / @ExperimentalThreadBlockingApi)
                implementation(libs.kotlinx.atomicfu)
            }
        }
        // 实体源码 src/roomEntitiesMain/kotlin 直接挂 commonMain
        // (roomEntitiesMain 只是目录约定, 非独立 KMP 源集)
        androidMain {
            // 共享 JVM+Android 源码根 (与 :shared 同款模式)
            kotlin.srcDir("src/jvmAndAndroidMain/kotlin")
            dependsOn(concurrentMain)
            dependencies {
                sharedJvmAndroidDeps()
                implementation(libs.kotlinx.coroutines.android)
                api(libs.androidx.documentfile)
                implementation(libs.core.ktx)
                // ImageProvider.android 的 SVG 解码 (与 :shared 同款)
                implementation(libs.androidsvg)
            }
        }
        jvmMain {
            kotlin.srcDir("src/jvmAndAndroidMain/kotlin")
            dependsOn(concurrentMain)
            dependencies {
                sharedJvmAndroidDeps()
                implementation(libs.kxml2)
                implementation(libs.androidx.sqlite.bundled)
                // EpubFilePlatform.jvm 的 Skia 图片编码 (与 :desktop 同款 skiko-awt)
                implementation(libs.skiko.awt)
                // TVBox 配置/站点解析用 org.json (Android 走 SDK 内置, JVM 走同名构件)
                implementation(sharedLibs.findLibrary("json").get())
            }
        }
        val nativeMain = if (enableIosTarget || enableOhosTarget) {
            maybeCreate("nativeMain").apply {
                dependsOn(concurrentMain)
                kotlin.exclude(
                    *nativeInteropSourcePatterns.toTypedArray(),
                )
                dependencies {
                    // EpubParser 全链只被 nativeMain 消费: 依赖声明在此, Android/desktop
                    // 不解析; ohos 配置经 OhosTargetConventionPlugin 替换为 :modules:epub4kmp-ohos
                    implementation(libs.epub4kmp.core)
                    // CF 挑战根 URL/host 提取复用 Ktor Url (两端各自已带同库: ios 3.6.2 /
                    // ohos 3.5.1 fork); 禁止手写 substring 解析 (丢端口/IPv6 方括号)
                    implementation(libs.ktor.client.core)
                }
            }
        } else null

        if (enableIosTarget) {
            val iosMain = maybeCreate("iosMain").apply {
                dependsOn(nativeMain!!)
                dependencies {
                    implementation(libs.androidx.sqlite.framework)
                    implementation(libs.ktor.client.darwin)
                }
                // 非 mac: nskeyvalueobserving cinterop (需 Xcode sysroot) 无法生成,
                // KVO 观察器 (依赖其协议类型) 排除, 由 iosWindowsCheckMain 源根的
                // 同签名 stub 类顶替 (与旧 :shared 同款处理)。
                if (!isMacHost) {
                    kotlin.exclude(
                        "io/legado/app/help/media/AvPictureInPicturePossibleObserver.ios.kt",
                        "io/legado/app/help/media/AvPlayerBufferingObserver.ios.kt",
                        "io/legado/app/help/media/AvPlayerItemStatusObserver.ios.kt",
                        "io/legado/app/help/media/IosOutputVolumeObserver.kt",
                    )
                    kotlin.srcDir("src/iosWindowsCheckMain/kotlin")
                }
            }
            // 显式 dependsOn 会让 KGP 回退到 pre-1.9.20 默认边, 中间源集须手工连。
            maybeCreate("iosArm64Main").apply {
                dependsOn(iosMain)
                kotlin.srcDir(layout.buildDirectory.dir("generated/nativeInterop/iosLeaf"))
                if (!isMacHost) {
                    kotlin.exclude(
                        *nativeInteropSourcePatterns.toTypedArray(),
                        "io/legado/app/napi/quickjs/CNamesAliases.kt",
                    )
                }
            }
            maybeCreate("iosSimulatorArm64Main").apply {
                dependsOn(iosMain)
                kotlin.srcDir(layout.buildDirectory.dir("generated/nativeInterop/iosLeaf"))
                if (!isMacHost) {
                    kotlin.exclude(
                        *nativeInteropSourcePatterns.toTypedArray(),
                        "io/legado/app/napi/quickjs/CNamesAliases.kt",
                    )
                }
            }
        }
        if (enableOhosTarget) {
            val ohosMain = maybeCreate("ohosMain").apply {
                dependsOn(nativeMain!!)
                dependencies {
                    implementation(libs.ktor.client.curl)
                }
            }
            maybeCreate("ohosArm64Main").apply {
                dependsOn(ohosMain)
                // sqlite-framework 的 klib 供 KSP 生成的 DAO (prepare/step) 编译使用,
                // 声明在叶源集上确保进 ohosArm64 主编译 classpath (经 ohosMain 的
                // implementation 在 K/N klib 传递中不可靠)。
                dependencies {
                    implementation(libs.androidx.sqlite.framework)
                }
                kotlin.srcDir(layout.buildDirectory.dir("generated/nativeInterop/ohosArm64Main"))
                kotlin.srcDir(layout.buildDirectory.dir("generated/ksp/ohosArm64/ohosArm64Main/kotlin"))
            }
        }

        // 测试 (从 :shared 迁移: 大部分测 data/model 实体与解析)
        val jvmAndAndroidTest = create("jvmAndAndroidTest") {
            dependsOn(commonTest.get())
            dependencies {
                implementation(libs.junit)
                implementation(libs.jetbrains.kotlin.test)
                implementation(libs.kotlin.reflect)
            }
        }
        matching { it.name == "androidHostTest" }.configureEach {
            dependsOn(jvmAndAndroidTest)
        }
        jvmTest {
            dependsOn(jvmAndAndroidTest)
        }
        // 真机测试: 正则语义依赖 libcore (与 JDK 不同), jvmAndAndroidTest 在 JVM 上跑不到,
        // 故设备侧用例单独落 androidDeviceTest (withDeviceTest 已在 android {} 中启用)。
        // 用 maybeCreate: KMP Android 插件不为 deviceTest 生成 Kotlin DSL 类型化访问器。
        maybeCreate("androidDeviceTest").dependencies {
            implementation(libs.junit)
            implementation(libs.bundles.androidTest)
        }
        // native 端测试 (iOS/鸿蒙): EpubParser 已下沉 nativeMain, jvmAndAndroidTest 看不到它
        // (epub4kmp 只在 nativeMain 声明), 故解析器用例放这里。仅 enableIosTarget/Ohos 时存在。
        // 注意: 不能 dependsOn(nativeMain) —— main 树与 test 树不可互接 (KGP 报
        // "Invalid Source Set Dependency Across Trees"), 测试编译经叶子目标关联到主源集,
        // 故此处只接 commonTest。本仓 applyDefaultHierarchyTemplate=false, 叶子测试源集须手工接。
        if (enableIosTarget || enableOhosTarget) {
            val nativeTest = maybeCreate("nativeTest").apply {
                dependsOn(commonTest.get())
                dependencies {
                    implementation(libs.jetbrains.kotlin.test)
                }
            }
            if (enableIosTarget) {
                maybeCreate("iosArm64Test").dependsOn(nativeTest)
                maybeCreate("iosSimulatorArm64Test").dependsOn(nativeTest)
            }
            if (enableOhosTarget) {
                maybeCreate("ohosArm64Test").dependsOn(nativeTest)
            }
        }
    }
}
// CatVod Java API 与 Kotlin 壳类共用两个 JVM-family 编译目标。
extensions.configure<SourceSetContainer> {
    named("jvmMain") { java.srcDir("src/jvmAndAndroidMain/java") }
}
extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
    onVariants { variant ->
        variant.sources.java!!.addStaticSourceDirectory("src/jvmAndAndroidMain/java")
    }
}

dependencies {
    add("kspCommonMainMetadata", libs.room.compiler)
    add("kspAndroid", libs.room.compiler)
    add("kspJvm", libs.room.compiler)
    if (enableIosTarget) {
        add("kspIosArm64", libs.room.compiler)
        add("kspIosSimulatorArm64", libs.room.compiler)
        // native 端 @JsApi 分派表生成器 (与 :shared 同款)
        add("kspIosArm64", project(":modules:quickjs-processor"))
        add("kspIosSimulatorArm64", project(":modules:quickjs-processor"))
    }
    if (enableOhosTarget) {
        add("kspOhosArm64", "androidx.room3:room3-compiler:3.0.2")
        add("kspOhosArm64", project(":modules:quickjs-processor"))
    }
}

// native 目标 KSP 全局 arg (与 :shared 同款; 目标类分布: Connection.Response/JsURL 在
// foundation, BaseSource/QueryTTF 在 :data, StrResponse/JsExtensionsCommon 在 :data)
if (enableIosTarget || enableOhosTarget) {
    ksp {
        arg("jsapi.native", "true")
        arg(
            "jsapi.nativeTargets",
            "org.jsoup.Connection.Response,io.legado.app.help.http.StrResponse,io.legado.app.data.entities.BaseSource," +
                "io.legado.app.model.analyzeRule.QueryTTF,io.legado.app.utils.JsURL"
        )
    }
}

if (enableIosTarget) {
    tasks.matching {
        it.name == "compileKotlinIosArm64" || it.name == "compileKotlinIosSimulatorArm64" ||
            it.name == "kspKotlinIosArm64" || it.name == "kspKotlinIosSimulatorArm64"
    }.configureEach {
        stageNativeInteropForIos?.let { dependsOn(it) }
    }
}

if (enableOhosTarget) {
    tasks.matching {
        it.name == "compileKotlinOhosArm64" || it.name == "kspKotlinOhosArm64"
    }.configureEach {
        stageNativeInteropForOhos?.let { dependsOn(it) }
    }
    // 鸿蒙 KSP 直接产出当前实现, 不再挂派生/校验任务
}
