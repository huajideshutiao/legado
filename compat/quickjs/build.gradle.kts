import java.net.URI
import java.security.MessageDigest
import org.gradle.api.file.RelativePath
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.compile.JavaCompile

plugins {
    base
}
val upstreamProperties = java.util.Properties().apply {
    rootProject.file("upstream.properties").inputStream().use { load(it) }
}
val upstreamArchiveUrl = upstreamProperties.getProperty("archive")
val upstreamArchiveSha256 = upstreamProperties.getProperty("sha256")
val upstreamArchive = layout.buildDirectory.file("downloads/quickjs-java-547f5b1597.zip")
val upstreamRoot = layout.buildDirectory.dir("upstream")
val quickJsMitLicense = rootProject.file("LICENSE.quickjs.txt")
val helperLicense = rootProject.rootDir.parentFile.parentFile.resolve("LICENSE")

fun sha256(file: java.io.File): String = MessageDigest.getInstance("SHA-256")
    .digest(file.readBytes())
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }

tasks.register("downloadPinnedQuickJsSources") {
    group = "compatibility runtime"
    description = "Fetch and verify the pinned quickjs-java source archive"
    inputs.property("upstreamRevision", upstreamProperties.getProperty("revision"))
    inputs.property("upstreamArchiveSha256", upstreamArchiveSha256)
    outputs.file(upstreamArchive)
    outputs.upToDateWhen {
        upstreamArchive.get().asFile.let { it.isFile && sha256(it) == upstreamArchiveSha256 }
    }
    doLast {
        val destination = upstreamArchive.get().asFile
        if (destination.isFile && sha256(destination) == upstreamArchiveSha256) return@doLast
        destination.parentFile.mkdirs()
        val temporary = destination.resolveSibling("${destination.name}.part")
        temporary.delete()
        URI(upstreamArchiveUrl).toURL().openConnection().apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }.getInputStream().use { input -> temporary.outputStream().use(input::copyTo) }
        check(sha256(temporary) == upstreamArchiveSha256) {
            "Pinned quickjs-java archive SHA-256 mismatch: ${sha256(temporary)}"
        }
        java.nio.file.Files.move(
            temporary.toPath(),
            destination.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
    }
}

val preparePinnedQuickJsSources = tasks.register<Sync>("preparePinnedQuickJsSources") {
    group = "compatibility runtime"
    description = "Extract only the upstream Java/JNI/QuickJS sources and license"
    dependsOn("downloadPinnedQuickJsSources")
    from(provider { zipTree(upstreamArchive.get().asFile) }) {
        include(
            "*/quickjs/common/java/**/*.java",
            "*/quickjs/common/native/**/*.c",
            "*/quickjs/common/native/**/*.cpp",
            "*/quickjs/common/native/**/*.h",
            "*/quickjs/common/native/quickjs/VERSION",
            "*/quickjs/android/src/main/java/app/cash/quickjs/QuickJsNativeLoader.java",
        )
        eachFile {
            // VERSION 改名为 VERSION.txt: Windows 大小写不敏感, 它与 C++ 标准头 <version> 同名,
            // 会把 libc++ 内部的 #include <version> 引到纯文本文件上而编译失败
            relativePath = if (name == "VERSION") {
                RelativePath(true, *relativePath.segments.drop(1).dropLast(1).toTypedArray(), "VERSION.txt")
            } else {
                RelativePath(true, *relativePath.segments.drop(1).toTypedArray())
            }
        }
        includeEmptyDirs = false
    }
    from(provider { zipTree(upstreamArchive.get().asFile) }) {
        include("*/LICENSE")
        eachFile { relativePath = RelativePath(true, "licenses", "Apache-2.0.txt") }
        includeEmptyDirs = false
    }
    from(quickJsMitLicense) {
        into("licenses")
        rename { "QuickJS-MIT.txt" }
    }
    from(helperLicense) {
        into("licenses")
        rename { "GPL-3.0.txt" }
    }
    into(upstreamRoot)
    inputs.file(quickJsMitLicense)
    inputs.file(helperLicense)
    doLast {
        val extracted = upstreamRoot.get().asFile
        listOf(
            "quickjs/common/java/app/cash/quickjs/QuickJs.java",
            "quickjs/common/java/app/cash/quickjs/QuickJsException.java",
            "quickjs/common/native/Context.cpp",
            "quickjs/common/native/quickjs/quickjs.c",
            "quickjs/common/native/quickjs/VERSION.txt",
            "quickjs/android/src/main/java/app/cash/quickjs/QuickJsNativeLoader.java",
            "licenses/Apache-2.0.txt",
            "licenses/QuickJS-MIT.txt",
        ).forEach { relative -> check(extracted.resolve(relative).isFile) { "Pinned source is missing: $relative" } }
    }
}

// Android/JVM subprojects consume this same verified source tree.
subprojects {
    tasks.withType<JavaCompile>().configureEach {
        dependsOn(preparePinnedQuickJsSources)
    }
    tasks.configureEach {
        if (name.contains("CMake", ignoreCase = true) ||
            name.contains("externalNativeBuild", ignoreCase = true) ||
            name.startsWith("merge") && name.endsWith("Assets")) {
            dependsOn(preparePinnedQuickJsSources)
        }
    }
}
