import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.FilterConfiguration
import org.gradle.api.tasks.compile.JavaCompile

plugins {
    id("com.android.application")
}

val preparePinnedQuickJsSources = rootProject.tasks.named("preparePinnedQuickJsSources")

android {
    namespace = "io.legado.compat.quickjs.bundle"
    compileSdk = 36
    ndkVersion = "28.1.13356709"

    defaultConfig {
        applicationId = "io.legado.compat.quickjs.bundle"
        minSdk = 24
        targetSdk = 35
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
                cppFlags += "-std=c++11"
            }
        }
    }

    buildFeatures {
        buildConfig = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    sourceSets {
        getByName("main") {
            java.directories += rootProject.file("src/main/java").absolutePath
            java.directories += rootProject.layout.buildDirectory.dir("upstream/quickjs/common/java")
                .get().asFile.absolutePath
            java.directories += rootProject.layout.buildDirectory.dir("upstream/quickjs/android/src/main/java")
                .get().asFile.absolutePath
            assets.directories += rootProject.layout.buildDirectory.dir("upstream/licenses")
                .get().asFile.absolutePath
            manifest.srcFile("src/main/AndroidManifest.xml")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    compileOnly("androidx.annotation:annotation:1.9.1")
}

tasks.withType<JavaCompile>().configureEach {
    dependsOn(preparePinnedQuickJsSources)
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(preparePinnedQuickJsSources)
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val apkDirectory = variant.artifacts.get(SingleArtifact.APK)
        val builtArtifactsLoader = variant.artifacts.getBuiltArtifactsLoader()
        val packDirectory = rootProject.rootDir.parentFile.parentFile.resolve("compat-pack")

        tasks.register("packageAndroidQuickJs") {
            group = "compatibility runtime"
            description = "Copy ABI-specific QuickJS APKs into compat-pack using AGP output metadata"
            dependsOn("assembleRelease", preparePinnedQuickJsSources)
            inputs.dir(apkDirectory)
            outputs.files(
                packDirectory.resolve("compat-quickjs-android-arm64-v8a.apk"),
                packDirectory.resolve("compat-quickjs-android-armeabi-v7a.apk"),
            )
            doLast {
                val builtArtifacts = builtArtifactsLoader.load(apkDirectory.get())
                    ?: error("AGP did not publish release APK metadata")
                packDirectory.mkdirs()
                val outputNames = mutableSetOf<String>()
                for (artifact in builtArtifacts.elements) {
                    val abi = artifact.filters.singleOrNull {
                        it.filterType == FilterConfiguration.FilterType.ABI
                    }?.identifier ?: error("Release APK is missing its ABI filter: ${artifact.outputFile}")
                    val outputName = when (abi) {
                        "arm64-v8a" -> "compat-quickjs-android-arm64-v8a.apk"
                        "armeabi-v7a" -> "compat-quickjs-android-armeabi-v7a.apk"
                        else -> error("Unexpected Android QuickJS ABI output: $abi")
                    }
                    artifact.path.toFile().copyTo(packDirectory.resolve(outputName), overwrite = true)
                    outputNames += outputName
                }
                check(outputNames == setOf(
                    "compat-quickjs-android-arm64-v8a.apk",
                    "compat-quickjs-android-armeabi-v7a.apk",
                )) { "Expected exactly arm64-v8a and armeabi-v7a APKs, got $outputNames" }
            }
        }
    }
}
