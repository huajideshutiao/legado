import org.gradle.api.tasks.Sync

// :modules:uri-reference-ohos —— RFC 3986 URI 解析/规范化库的鸿蒙重编模块。
//
// 上游 io.github.kotlingeekdev:uri-reference-kmp 只发布 jvm/android/iOS/macOS/linux/mingw,
// 无 ohosArm64 变体 (klib 只能由源码在本项目工具链下编译产出), 故按 :modules:ksoup-ohos /
// :modules:reorderable-ohos 同一模式: 构建期拉 sources@jar 解包挂源码根, 仓库不存源码副本。
//
// 上游源码使用 Fleeksoft charset/io。复用 :modules:ksoup-ohos 已重编的源码，避免重复打包。
plugins {
    id("legado.kmp.native.library")
}

val enableOhosTarget = providers.gradleProperty("enableOhosTarget").orNull?.toBoolean() ?: false
check(enableOhosTarget) { "uri-reference-ohos is only available with -PenableOhosTarget=true" }

val sourceArchives = configurations.create("uriReferenceSourceArchives")

dependencies {
    // 版本一律取 catalog (与 build-logic 同款模式), 禁止硬编码
    sourceArchives("io.github.kotlingeekdev:uri-reference-kmp:${libs.versions.uri.reference.get()}:sources@jar")
    // URIReference 的公开签名含 Fleeksoft Charset。
    commonMainApi(project(":modules:ksoup-ohos"))
}

val generatedSourceRoot = layout.buildDirectory.dir("generated/uriReferenceSources")

val unpackSourceArchives = tasks.register<Sync>("unpackUriReferenceSourceArchives") {
    into(generatedSourceRoot)
    from({ sourceArchives.files.map(::zipTree) }) {
        include("commonMain/**")
        into("uri-reference")
    }
    doLast {
        // 产物校验: 上游 sources jar 改名/变结构时显式失败, 而非静默缺类。
        // 路径写成字面量: 引用脚本级 val 会捕获脚本对象, 配置缓存无法序列化
        check(
            File(
                destinationDir,
                "uri-reference/commonMain/io/kotlingeekdev/urireference/URIReference.kt"
            ).isFile
        ) {
            "unpackUriReferenceSourceArchives: 上游源文件缺失 (URIReference.kt), sources jar 结构可能已变化"
        }
    }
}

kotlin {
    this::class.java.getMethod("ohosArm64").invoke(this)
    sourceSets {
        val commonMain = getByName("commonMain")
        commonMain.kotlin.srcDir(generatedSourceRoot.map { it.dir("uri-reference/commonMain") })
    }
}

tasks.configureEach {
    if (name.startsWith("compile") && name.contains("Kotlin")) {
        dependsOn(unpackSourceArchives)
    }
}
