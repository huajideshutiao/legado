package io.legado.app.help.update

/**
 * iOS / 鸿蒙共用更新环境注册。
 *
 * 两端固定检查 multiplatform-test 预发布，不读取渠道偏好，也不提供应用内下载
 * （见 [UpdatePlatform.supportsDownload]）。
 */
fun registerNativeAppUpdate(
    targetPlatform: UpdatePlatform,
    versionName: () -> String?,
) {
    AppUpdateManager.register(object : AppUpdateEnvironment {
        override val platform: UpdatePlatform get() = targetPlatform
        override val currentVersionName: String get() = versionName().orEmpty()
    })
}
