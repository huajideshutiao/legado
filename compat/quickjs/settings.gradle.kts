pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.application") version "9.4.1"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "legado-quickjs-compat"
// 纯 JVM 目标 (桌面 JNI) 不需要 Android SDK: -PskipAndroid=true 时不注册 :android,
// 否则配置阶段就会因为找不到 SDK 而失败
if (providers.gradleProperty("skipAndroid").orNull != "true") {
    include(":android")
}
include(":jvm")
