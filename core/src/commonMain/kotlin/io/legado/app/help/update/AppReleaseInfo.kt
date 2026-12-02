@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.legado.app.help.update

import io.legado.app.exception.NoStackTraceException
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// @Keep 移除：shared 无 androidx.annotation 依赖；kotlinx.serialization 编解码不依赖反射，
// JS 桥/Gson 反射保活改由 consumer-rules.pro -keep 登记（照 OldRssSource/StrResponse 先例）。
/**
 * 单个 Release 资产。
 *
 * [isCoexist] 表示该资产是共存包 (包名 `.releaseA` 的变体)。一个 Release 内普通包与共存包并存,
 * 各端按自身包名挑对应资产 ([isCoexist] 与 [AppUpdateEnvironment.isCoexistPackage]、
 * 安装包的 `AppInfo.isCoexist` 是同一概念)。
 */
@Serializable
data class AppReleaseInfo(
    val createdAt: Long,
    val note: String,
    val name: String,
    val downloadUrl: String,
    val assetUrl: String,
    val versionName: String,
    val isCoexist: Boolean
)

@Serializable
data class GithubRelease(
    val name: String?,
    @SerialName("tag_name")
    val tagName: String?,
    val assets: List<Asset>?,
    val body: String,
    @SerialName("html_url")
    val htmlUrl: String? = null,
) {
    /** beta 是滚动 tag, 版本号取 release name; 正式版取 tag_name。 */
    val releaseVersion: String
        get() = if (tagName == "beta") name.orEmpty() else tagName.orEmpty()

    /**
     * 取 [platform] 对应的安装包资产。
     *
     * 原实现按 `content_type == apk` 硬筛, 非 Android 产物 (msi/dmg/deb/ipa/hap)
     * 会被整体丢掉; 改为按平台后缀匹配 (GitHub 对非 apk 多返回 application/octet-stream)。
     */
    fun gitReleaseToAppReleaseInfo(
        platform: UpdatePlatform = UpdatePlatform.ANDROID
    ): List<AppReleaseInfo> {
        assets ?: throw NoStackTraceException("获取新版本出错")
        return assets
            .filter { it.isValidFor(platform) }
            .map { it.assetToAppReleaseInfo(body, releaseVersion) }
    }
}

@Serializable
data class Asset(
    @SerialName("browser_download_url")
    val apkUrl: String,
    @SerialName("content_type")
    val contentType: String,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("download_count")
    val downloadCount: Int,
    val id: Int,
    val name: String,
    val state: String,
    val url: String
) {
    val isValid: Boolean
        get() = isValidFor(UpdatePlatform.ANDROID)

    /** 资产已上传且后缀属于 [platform]。 */
    fun isValidFor(platform: UpdatePlatform): Boolean {
        if (state != "uploaded") return false
        val lower = name.lowercase()
        return platform.assetSuffixes.any { lower.endsWith(it) }
    }

    fun assetToAppReleaseInfo(
        note: String,
        releaseVersion: String
    ): AppReleaseInfo {
        // 下沉 commonMain: java.time.Instant (JVM-only) → kotlin.time.Instant (KMP 标准库)
        val instant = Instant.parse(createdAt)
        val timestamp: Long = instant.toEpochMilliseconds()

        return AppReleaseInfo(
            timestamp, note, name, apkUrl, url, releaseVersion,
            name.contains("releaseA", ignoreCase = true)
        )
    }
}
