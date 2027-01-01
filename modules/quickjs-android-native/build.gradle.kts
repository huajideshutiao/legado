plugins {
    alias(libs.plugins.android.library)
}

// AGP 在配置期就为 externalNativeBuild 定位 NDK; 无 Android SDK 的宿主 (iDroid 客体出 iOS) 传 -PenableAndroidNative=false 跳过
val enableAndroidNative = providers.gradleProperty("enableAndroidNative").orNull?.toBoolean() ?: true

android {
    namespace = "com.script.quickjs.nativebridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        if (enableAndroidNative) {
            ndk {
                // 与 app splits 对齐: 只编 arm64-v8a + armeabi-v7a, x86 系不再编译
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
            externalNativeBuild {
                cmake {
                    arguments += "-DANDROID_STL=c++_static"
                    cppFlags += listOf("-std=c++17", "-fvisibility=hidden")
                    cFlags += "-fvisibility=hidden"
                }
            }
        }
    }

    if (enableAndroidNative) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    lint {
        checkDependencies = true
        // x86_64 ABI 是刻意决策: 与 :app splits 对齐, 只编 arm64-v8a + armeabi-v7a
        disable += "ChromeOsAbiSupport"
    }
}
