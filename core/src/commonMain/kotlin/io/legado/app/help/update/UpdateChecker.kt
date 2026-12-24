package io.legado.app.help.update

/**
 * 更新检测层接口。
 *
 * 实现可换而不动核心:
 * - [GitHubReleaseChecker] 查项目自己的 GitHub Release (当前全平台共用)
 * - [AppStoreChecker] iTunes Lookup API (预留: iOS 上架后启用)
 * - [AppGalleryChecker] 华为应用市场 (预留: 鸿蒙上架后启用)
 *
 * 组合方式见 [UpdateCheckers]。
 */
interface UpdateChecker {
    suspend fun check(request: UpdateCheckRequest): UpdateCheckResult
}

/**
 * 检测请求 (渠道无关)。
 *
 * @param platform          当前平台, 决定资产后缀匹配
 * @param currentVersionName 已安装版本号
 * @param isCoexistPackage   已安装包是否共存变体 (包名 `.releaseA`), 决定挑普通资产还是共存资产
 * @param updateToVariant    更新渠道偏好 (PreferKey.updateToVariant): 仅 Android/桌面消费,
 *   测试版取 beta 滚动 tag, 其余值取正式发布; iOS/鸿蒙固定查 multiplatform-test
 * @param supportedAbis      设备 ABI/arch (Android Build.SUPPORTED_ABIS / JVM os.arch / arm64)
 */
data class UpdateCheckRequest(
    val platform: UpdatePlatform,
    val currentVersionName: String,
    val isCoexistPackage: Boolean = false,
    val updateToVariant: String = "official_version",
    val supportedAbis: List<String> = emptyList(),
) {
    /**
     * 是否查滚动测试发布: Android/桌面只有用户显式选了测试版才查 beta tag,
     * 正式版与历史渠道值 (含 default_version / beta_releaseA_version) 一律查正式发布。
     * iOS/鸿蒙固定查 multiplatform-test, 不使用本字段。
     */
    val isBeta: Boolean get() = updateToVariant == "beta_release_version"
}

/**
 * 检测到的新版本 (形态足够容纳"直链下载"与"跳商店"两类渠道)。
 *
 * @param versionName  新版本号
 * @param releaseNote  更新说明 (markdown)
 * @param downloadUrl  本平台安装包直链; 商店渠道与不支持应用内下载的端 (iOS/鸿蒙) 为空串
 * @param fileName     安装包文件名; 商店渠道为空串
 * @param landingUrl   跳转目标: release 页 / App Store 页 / 商店 scheme (如 `market://`、`store://`)
 */
data class UpdateCheckInfo(
    val versionName: String,
    val releaseNote: String,
    val downloadUrl: String = "",
    val fileName: String = "",
    val landingUrl: String = "",
) {
    val hasAsset: Boolean get() = downloadUrl.isNotBlank()
}

sealed interface UpdateCheckResult {
    data object UpToDate : UpdateCheckResult
    data class NewVersion(val info: UpdateCheckInfo) : UpdateCheckResult
    data class Failed(val error: Throwable) : UpdateCheckResult
}
