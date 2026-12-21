import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuiltArtifactsLoader
import com.android.build.api.variant.FilterConfiguration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

plugins {
    id("legado.android.application")
    // Baseline Profile app target/consumer: 为 :app 创建 nonMinifiedRelease/benchmarkRelease
    // 扩展变体 (复制 release 配置, 关闭混淆), 并消费 app/src/main/baseline-prof.txt
    alias(libs.plugins.androidx.baselineprofile)
    alias(libs.plugins.kotlin.serialization)
    id("legado.compose")
    alias(libs.plugins.ksp)
}

fun releaseTime(): String {
    val fmt = DateTimeFormatter.ofPattern("yy.MMddHH")
        .withZone(ZoneId.of("GMT+8"))
    return fmt.format(Instant.now())
}

abstract class CopyRenamedApks : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @get:Input
    abstract val releaseSuffix: Property<String>

    @TaskAction
    fun copyApks() {
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()

        val builtArtifacts = builtArtifactsLoader.get().load(inputDirectory.get())
            ?: error("Cannot load APK metadata from ${inputDirectory.get().asFile}")
        val abiShortNames = mapOf(
            "arm64-v8a" to "arm64",
            "armeabi-v7a" to "armv7",
        )

        builtArtifacts.elements.forEach { artifact ->
            val abi = artifact.filters.firstOrNull {
                it.filterType == FilterConfiguration.FilterType.ABI
            }?.identifier
            val outputName = "${abiShortNames[abi] ?: "all"}${releaseSuffix.get()}.apk"
            File(artifact.outputFile).copyTo(output.resolve(outputName), overwrite = true)
        }
    }
}

val name = "legado"

// CI 传 -PappVersion 注入统一版本号 (release.yml/test.yml), 本地构建按当前时间生成
val version = providers.gradleProperty("appVersion").orNull ?: "3.${releaseTime()}"

// 共存构建 (CI 传 -PcoexistBuild=true): 包名后缀与 APK 文件名后缀同源,
// 与原包名版本可同时安装, 且 releaseA 字样是应用内更新挑选共存安装包的依据 (AppReleaseInfo.isCoexist)
val coexistBuild = providers.gradleProperty("coexistBuild").orNull == "true"
val gitCommits = providers.exec {
    commandLine("git", "rev-list", "HEAD", "--count")
}.standardOutput.asText.get().trim().toInt()

android {
    namespace = "io.legado.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    signingConfigs {
        // minSdk 24, v2/v3 签名已足够, 关闭 v1 省去 APK 内 JAR 签名清单 (CERT.SF+MANIFEST.MF ~220KB)
        getByName("debug") {
            enableV1Signing = false
        }
        if (project.hasProperty("RELEASE_STORE_FILE")) {
            create("myConfig") {
                storeFile = file(project.property("RELEASE_STORE_FILE") as String)
                storePassword = project.property("RELEASE_STORE_PASSWORD") as String
                keyAlias = project.property("RELEASE_KEY_ALIAS") as String
                keyPassword = project.property("RELEASE_KEY_PASSWORD") as String
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }
    defaultConfig {
        applicationId = "shutiao.reader"
        versionCode = 10000 + gitCommits
        versionName = version
        minSdk = 24
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        base.archivesName.set("${name}_${version}")

        val cronetVersion = libs.versions.cronet.get()
        // cronet-bundled 500.1.0 内置 Chromium 155，升级 cronet 时同步核对内核主版本
        val cronetMainVersion = "155.0.0.0"
        buildConfigField("String", "Cronet_Version", "\"$cronetVersion\"")
        buildConfigField("String", "Cronet_Main_Version", "\"$cronetMainVersion\"")
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    androidResources {
        localeFilters += listOf("en", "zh", "zh-rHK", "zh-rTW")
        // 位图每个资源只留最接近 xxhdpi 的一份密度副本, nodpi 与 mipmap 不受影响
        additionalParameters += listOf("--preferred-density", "xxhdpi")
    }
    buildTypes {
        release {
            signingConfig = if (project.hasProperty("RELEASE_STORE_FILE")) {
                signingConfigs.getByName("myConfig")
            } else {
                signingConfigs.getByName("debug")
            }
            vcsInfo {
                include = false
            }
            applicationIdSuffix = if (coexistBuild) ".releaseA" else ".release"
            manifestPlaceholders["app_name"] = "@string/app_name"

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            if (project.hasProperty("RELEASE_STORE_FILE")) {
                signingConfig = signingConfigs.getByName("myConfig")
            }
            manifestPlaceholders["app_name"] = "@string/app_name"

            applicationIdSuffix = ".debug"
            versionNameSuffix = "debug"
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    flavorDimensions += listOf("mode")
    productFlavors {
        create("app") {
            dimension = "mode"
            manifestPlaceholders["APP_CHANNEL_VALUE"] = "app"
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            // 只保留 arm 系 ABI (arm64-v8a + armeabi-v7a); x86/x86_64 不再出包。
            // universal 仍出, 且只含已编译 ABI
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    // 产物命名: 见 androidComponents 块 CopyRenamedApks (原版 outputFileName 语义的 KMP 化实现,
    // 共存版 _releaseA 后缀 + 分目录输出, 避免两次构建互相覆盖)。

    ksp {
        arg(
            "jsapi.extraClasses",
            "io.legado.app.data.entities.BaseSource,io.legado.app.data.entities.BookSource," +
                "io.legado.app.data.entities.HttpTTS,io.legado.app.help.CacheManager"
        )
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources.excludes.add("META-INF/*")
        resources.excludes.add("META-INF/androidx/**")
        resources.excludes.add("META-INF/jsoup/**")
        resources.excludes.add("META-INF/native-image/**")
        resources.excludes.add("google/protobuf/**")
        resources.excludes.add("kotlin/**")
        resources.excludes.add("META-INF/versions/**")
        // commons-codec 的 Beider-Morse 规则资源: 代码已被 R8 剥离, 运行时无调用方
        resources.excludes.add("org/apache/commons/codec/**")
        // quick-transfer-core 的 tc 词典(1.2MB)运行时不读: 走 RemoteAssetsUtils 缓存/远程下载
        resources.excludes.add("tc/*")
        // 依赖 jar 自带的运行时无用载荷: kotlinx-coroutines 调试探测文件 / Kotlin 工具元数据 /
        // play-services 版本属性 (纯元数据, 运行时无消费方)
        resources.excludes.add("DebugProbesKt.bin")
        resources.excludes.add("kotlin-tooling-metadata.json")
        resources.excludes.add("play-services-*.properties")
        // LICENSE/disclaimer/privacyPolicy.md 在 :ui composeResources files/md
        // (四端共享一份, 经 WebAssetSources 读: Android assets / 桌面 classpath /
        // iOS 鸿蒙 Res.readBytes), 不再走 java resources, 故此处无需保留豁免
        jniLibs.excludes.add("lib/*/libcronet*.so")
    }

    lint {
        disable += listOf(
            "MissingTranslation", "NewerVersionAvailable", "GradleDependency",
            // targetSdk 固定 37 是产品决策，不随 compileSdk 的 minorApiLevel 自动调整
            "OldTargetApi",
            // AGP 9.5.3 是当前锁定版本 (见 gradle/libs.versions.toml)，不跟随 lint 提示自动升级
            "AndroidGradlePluginVersion",
            // media3 私有资源: 依赖版本固定, 资源稳定存在, 保留引用
            "PrivateResource",
        )
    }
}

// APK 语言目录过滤: APK 只打包 values/ (英文默认) + values-zh/ (简中) +
// values-zh-rHK/values-zh-rTW (繁体), 排除 4 个小语种目录 (values-es-rES/values-ja-rJP/
// values-pt-rBR/values-vi)。用户决策小语种暂缓打包; 资源文件本体保留在 :ui 全量
// (desktop/iOS 资源生成不受影响)。androidResources.localeFilters 只作用于 AAPT 合并的
// res/ 资源, 管不到 composeResources (它作为 assets 走 merge{Variant}Assets)。
// 机制: :ui 的 copy*ComposeResourcesToAndroidAssets 只把 composeResources 复制进
// :ui AAR, 全量合并发生在本模块的 merge{Variant}Assets (把 AAR 资产复制进合并输出)。
// :ui 侧删除会被 merge 覆盖, 故挂在此处 doLast: merge 完成后删除合并输出下的 4 个
// 小语种子目录, 删除先于 package{Variant} 打包 (package 任务消费 merge 输出)。
// 输出目录用 outputs.files 取, 不硬编码路径。
// 配置缓存约束: doLast 内不得引用脚本级对象或 Task.project —— 待删列表就地声明,
// 删除用 File.deleteRecursively 而非 project.delete。
tasks.matching {
    it.name == "mergeAppDebugAssets" || it.name == "mergeAppReleaseAssets"
}.configureEach {
    doLast {
        val excludedLocales = listOf(
            "values-es-rES",
            "values-ja-rJP",
            "values-pt-rBR",
            "values-vi",
        )
        outputs.files.forEach { output ->
            // 目录名由 compose 资源插件按模块名生成, 不硬编码; 扫描 composeResources 下所有
            // 插件产物目录逐个清理, 模块切分/改名后无需同步本处
            val composeResourcesRoot = output.resolve("composeResources")
            composeResourcesRoot.listFiles().orEmpty().forEach { resourcesRoot ->
                excludedLocales.forEach { locale ->
                    resourcesRoot.resolve(locale).deleteRecursively()
                }
            }
        }
    }
}

androidComponents {
    onVariants { variant ->
        val taskName = "copyRenamedApksFor${variant.name.replaceFirstChar(Char::uppercaseChar)}"
        // 共存构建时产物名带 _releaseA 后缀 (原版 outputFileName 语义), 且按 suffix 分目录输出,
        // 避免两次构建 (原包名/共存) 产物互相覆盖。
        val suffix = if (coexistBuild) "_releaseA" else ""
        val copyTask = tasks.register<CopyRenamedApks>(taskName) {
            outputDirectory.set(layout.buildDirectory.dir("outputs/renamed-apks/${variant.name}${suffix}"))
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
            releaseSuffix.set(suffix)
        }
        variant.artifacts.use(copyTask)
            .wiredWith(CopyRenamedApks::inputDirectory)
            .toListenTo(SingleArtifact.APK)
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk)
    testImplementation(libs.junit)
    // JVM 单测解析 TvBox json/聚合返回体需要真实 org.json (android.jar 的 org.json 在单测里是 stub)
    testImplementation(libs.json)
    androidTestImplementation(libs.bundles.androidTest)
    // 仪器化测试的 TvBox 端到端用例直接起本地 Web 服务器 (Web 实现在 core/data, 运行时经它们入包)
    androidTestImplementation(libs.nanohttpd.nanohttpd)
    androidTestImplementation(libs.nanohttpd.websocket)
    // 基线 profile 采集: generateBaselineProfile 从 :benchmark 采集并写回 app/src/appRelease/generated/baselineProfiles/
    baselineProfile(project(":benchmark"))

    constraints {
        // 消解 play-services-basement 传递的 androidx.fragment:1.1.0，保持 InvalidFragmentVersionForActivityResult 开启
        implementation(libs.androidx.fragment) {
            because(
                "play-services-basement 18.9.0 传递依赖旧版 androidx.fragment:1.1.0；" +
                    "低于 1.3.0 会触发 InvalidFragmentVersionForActivityResult lint 阻断，" +
                    "提升到本地缓存已有且兼容的 1.5.4，同时保持该规则开启"
            )
        }
    }

    implementation(libs.kotlin.stdlib)
    implementation(libs.bundles.coroutines)
    implementation(libs.kotlinx.atomicfu)

    // Baseline Profile: 安装时由 profileinstaller 读取打包的 baseline-prof.txt 做 ART 预编译
    implementation(libs.androidx.profileinstaller)

    implementation(libs.core.ktx)

    implementation(libs.runtime)
    implementation(libs.foundation)
    implementation(libs.jetbrains.material)
    implementation(libs.ui)
    implementation(libs.compose.activity)
    implementation(libs.compose.lifecycle.runtime)

    implementation(libs.androidx.webkit)
    implementation(libs.androidx.documentfile)

    implementation(libs.lifecycle.service)

    implementation(libs.media.media)
    implementation(libs.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.exoplayer.hls)
    // DASH (.mpd) 解码模块: 缺它则书源给的 .mpd 直链必失败 (MIME 已设 APPLICATION_MPD,
    // 但 DefaultMediaSourceFactory 反射加载 DashMediaSource$Factory 抛 ClassNotFoundException)。
    // 仅 Android 内部受益; 跨端对外声明 AppPattern.videoFileRegex 仍不含 mpd (iOS AVPlayer 不支持 DASH)。
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.media3.datasource.okhttp)

    implementation(libs.room.runtime)
    androidTestImplementation(libs.room.testing)

    implementation(libs.ksoup)
    implementation(libs.kotlinx.serialization.json)
    // 扩展(compileOnly kotlinx-serialization-json-okio)运行时委派宿主, 官方宿主 serialization bundle 同含此工件
    implementation(libs.kotlinx.serialization.json.okio)
    // keiyoushi index.pb (Mihon index_v2) 声明式解析; 与 json 同版本
    implementation(libs.kotlinx.serialization.protobuf)

    // 漫画扩展 (eu.kanade.tachiyomi.*) 兼容层的 Injekt 绑定 (fork 含 uy.kohesive.injekt.api 包面, 见 catalog 注释)
    implementation(libs.injekt.core)
    implementation(project(":ui"))
    implementation(project(":modules:quickjs"))
    ksp(project(":modules:quickjs-processor"))

    implementation(libs.okhttp)
    // TVBox spider jar 的壳面 (com.github.catvod.utils.Json / bean.Header 及 jar 自带 Gson 调用)
    implementation(libs.gson)
    // jar 级 Init 后台任务 (配置中心二维码) 引用 zxing, FongMi 宿主同样内置
    implementation(libs.zxing.core)
    implementation(libs.okio)
    implementation(libs.play.services.cronet)
    implementation(libs.cronet.core)
    implementation(libs.cronet.bundled)

    implementation(libs.coil3.compose)
    implementation(libs.coil3.gif)
    implementation(libs.coil3.network.okhttp)

    implementation(libs.androidsvg)

    implementation(libs.hutool.crypto)
}
