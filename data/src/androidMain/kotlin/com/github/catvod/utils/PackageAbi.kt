package com.github.catvod.utils

import android.os.Build
import android.os.Process

/** 当前 Android 进程 ABI；不得从同时包含两种 ARM ABI 的宿主 APK 猜测。 */
object PackageAbi {
    @JvmStatic
    fun get(): String {
        val abi = if (Process.is64Bit()) "arm64-v8a" else "armeabi-v7a"
        check(Build.SUPPORTED_ABIS.any { it == abi }) {
            "TVBox runtime supports ARM32/ARM64 processes only"
        }
        return abi
    }
}
