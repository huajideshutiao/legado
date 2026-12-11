plugins {
    `java-library`
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

dependencies {
    compileOnly(project(":data"))
    compileOnly(libs.gson)
    compileOnly(libs.json)
    compileOnly(libs.nanohttpd.nanohttpd)
    compileOnly("androidx.annotation:annotation:1.9.1")
}

tasks.jar {
    archiveFileName.set("node-runtime.jar")
}
