pluginManagement {
    includeBuild("build-logic")
    repositories {
        maven { url = uri("https://jitpack.io") }
        google()
        mavenCentral()
        gradlePluginPortal()
        maven("https://maven.eazytec-cloud.com/nexus/repository/maven-public/")
        mavenLocal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

val enableOhosTarget = providers.gradleProperty("enableOhosTarget").orNull?.toBoolean() ?: false

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // XMLUtil 与 URI 库使用 Maven Central 发布的完整多平台构件。
        exclusiveContent {
            forRepository { mavenCentral() }
            filter {
                includeGroup("io.github.pdvrieze.xmlutil")
                includeGroup("io.github.kotlingeekdev")
                includeGroup("com.fleeksoft.io")
            }
        }
        exclusiveContent {
            forRepository { maven("https://repo.clojars.org") }
            filter { includeModule("org.replikativ", "zstd-java") }
        }
        maven { url = uri("https://jitpack.io") }
        google()
        mavenCentral()
        maven("https://maven.eazytec-cloud.com/nexus/repository/maven-public/")
        mavenLocal()
    }
    // 鸿蒙开关打开时整体切到 CPF 分支工具链: 只有它带 ohosArm64。
    // 必须改版本目录而不是 pluginManagement.resolutionStrategy —— 后者的改写发生在
    // "插件已在 classpath" 校验之后, 会让 :app 的 alias() 请求与根项目版本对不上而失败。
    if (enableOhosTarget) {
        versionCatalogs.create("libs") {
            // 版本从 gradle/libs.versions.toml 读取 (单数据源, 无硬编码)
            val tomlText = file("gradle/libs.versions.toml").readText()
            version("kotlin", tomlVersionOf(tomlText, "kotlin-ohos"))
            // 键名必须与 toml 当前别名一致: 38b4c7fdf5 把 composeMultiplatform 重命名为 cmp,
            // 若仍写旧键名, 覆盖失效, plugins 块 alias 会解析回官方 1.11.1 compose 插件
            // (无 ohosArm64/融合渲染支持, 不注入 skiko-ohosarm64-fusionrenderer,
            // 资源生成器也会生成 1.11 才有的 ResourceContentHash 注解导致 ohos 编译失败)
            version("cmp", tomlVersionOf(tomlText, "composeMultiplatform-ohos"))
            // CPF fork 的 CMP 配套 fork lifecycle: 官方 2.10.0 无 ohosArm64 变体,
            // 必须用 fork 版 (androidx-ohos, eazytec nexus 上 klib 齐全)
            version("lifecycleMultiplatform", tomlVersionOf(tomlText, "androidx-ohos"))
        }
    }
}

/** 从 libs.versions.toml 读取版本键值 (settings 阶段无 catalog 访问, 直接解析文本)。 */
private fun tomlVersionOf(toml: String, key: String): String {
    val match = Regex("""^\s*$key\s*=\s*"([^"]+)"""", RegexOption.MULTILINE)
        .find(toml)
        ?: error("gradle/libs.versions.toml 缺少版本键: $key")
    return match.groupValues[1]
}
rootProject.name = "legado"

include(":app")
// Android Baseline Profile 生成模块 (com.android.test + androidx.baselineprofile, 仅 Android)
include(":benchmark")
include(":modules:js-api")
include(":modules:quickjs")
include(":modules:quickjs-test")
include(":modules:quickjs-android-native")
include(":modules:quickjs-processor")
include(":modules:zstd-java")
// 内嵌第三方库 (vendored) 的独立承载模块, 不混进本项目源码树
include(":modules:rjpath")
include(":modules:treeview")
// :shared 按职能切分后的共享子模块 (依赖单向: foundation <- data <- core <- ui)
include(":foundation")
include(":data")
include(":core")
include(":ui")
include(":desktop")
include(":compat:desktop-node")
project(":compat:desktop-node").projectDir = file("compat/desktop/node")
if (enableOhosTarget) {
    include(":modules:ksoup-ohos")
    include(":modules:epub4kmp-ohos")
    include(":modules:reorderable-ohos")
    include(":modules:uri-reference-ohos")
}

// native 端字符集编解码承载模块: iOS/鸿蒙任一目标启用即参与构建 (foundation 仅 nativeMain 依赖)
val enableIosTarget = providers.gradleProperty("enableIosTarget").orNull?.toBoolean()
    ?: System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
if (enableIosTarget || enableOhosTarget) {
    include(":modules:charset-native")
}
