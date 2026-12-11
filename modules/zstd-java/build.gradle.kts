import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.Sync
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
    `java-library`
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

val codec = configurations.create("codec") {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    api(libs.okio)
    compileOnly(libs.zstd.java) { isTransitive = false }
    codec(libs.zstd.java)
}

val codecClasses = layout.buildDirectory.dir("classes/codec/main")
val unpackCodec = tasks.register<Sync>("unpackCodec") {
    from({ codec.files.map(::zipTree) })
    include("org/replikativ/zstd/**/*.class")
    exclude("org/replikativ/zstd/Memory.class")
    into(codecClasses)
}

// 目录变体与 jar 共用算法输出；Memory 由本模块编译。
(sourceSets.main.get().output.classesDirs as ConfigurableFileCollection)
    .from(files(codecClasses).builtBy(unpackCodec))

tasks.named<ProcessResources>("processResources") {
    from({ codec.files.map(::zipTree) }) {
        include("META-INF/LICENSE", "META-INF/NOTICE", "META-INF/NOTICE-aircompressor.md")
        eachFile { path = "META-INF/zstd-java/$name" }
        includeEmptyDirs = false
    }
}
