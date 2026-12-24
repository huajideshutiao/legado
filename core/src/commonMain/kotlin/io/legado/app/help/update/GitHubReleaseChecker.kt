package io.legado.app.help.update

import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.OkHttpClientProviders
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.text
import io.legado.app.utils.KS_JSON
import kotlinx.serialization.decodeFromString

private const val NATIVE_RELEASE_TAG = "multiplatform-test"
private val IOS_ASSET_NAME = Regex("""^legado-(3\.\d{2}\.(?:\d{6}|\d{8}))-ios-unsigned\.ipa$""")
private val OHOS_ASSET_NAME = Regex("""^legado-(3\.\d{2}\.(?:\d{6}|\d{8}))-unsigned\.hap$""")

/**
 * 查项目自己的 GitHub Release。
 *
 * Android/桌面按设置取正式发布或 beta 滚动 tag, 按 [AppVersions] 比版本号后按平台后缀 + 架构挑资产;
 * 同一 release 内普通包与共存包并存, 先按已安装包是否共存筛掉另一形态的资产。
 * iOS/鸿蒙固定查 `multiplatform-test` 预发布, 只从本端安装包文件名提取版本 (该 release 的 tag/name
 * 固定为 `multiplatform-test`, 不能当版本比较), 缺本端可识别安装包时按检测失败返回; 两端不支持
 * 应用内下载, 只返回该 tag 的发布页。
 *
 * @param repo GitHub `owner/repo`, 便于 fork 或自建镜像替换
 */
class GitHubReleaseChecker(
    private val repo: String = DEFAULT_REPO,
) : UpdateChecker {

    override suspend fun check(request: UpdateCheckRequest): UpdateCheckResult = runCatching {
        val release = fetchRelease(request)
        val native = !request.platform.supportsDownload
        val latestVersion = if (native) release.nativeVersion(request.platform) else release.releaseVersion
        if (!AppVersions.isNewer(latestVersion, request.currentVersionName)) {
            return UpdateCheckResult.UpToDate
        }
        val asset = if (native) {
            null
        } else {
            release.gitReleaseToAppReleaseInfo(request.platform)
                .filter { it.isCoexist == request.isCoexistPackage }
                .minByOrNull { assetRank(it.name, request.platform, request.supportedAbis) }
        }
        UpdateCheckResult.NewVersion(
            UpdateCheckInfo(
                versionName = latestVersion,
                releaseNote = release.body,
                downloadUrl = asset?.downloadUrl.orEmpty(),
                fileName = asset?.name.orEmpty(),
                landingUrl = release.htmlUrl ?: if (native) {
                    "https://github.com/$repo/releases/tag/$NATIVE_RELEASE_TAG"
                } else {
                    "https://github.com/$repo/releases"
                },
            )
        )
    }.getOrElse { UpdateCheckResult.Failed(it) }

    private fun GithubRelease.nativeVersion(platform: UpdatePlatform): String {
        val assetList = assets ?: throw NoStackTraceException("获取新版本出错")
        val pattern = if (platform == UpdatePlatform.IOS) IOS_ASSET_NAME else OHOS_ASSET_NAME
        return assetList
            .filter { it.isValidFor(platform) }
            .mapNotNull { pattern.matchEntire(it.name)?.groupValues?.get(1) }
            .reduceOrNull { best, candidate ->
                if (AppVersions.isNewer(candidate, best)) candidate else best
            }
            ?: throw NoStackTraceException("获取新版本出错")
    }

    private suspend fun fetchRelease(request: UpdateCheckRequest): GithubRelease {
        val url = when {
            !request.platform.supportsDownload ->
                "https://api.github.com/repos/$repo/releases/tags/$NATIVE_RELEASE_TAG"
            request.isBeta -> "https://api.github.com/repos/$repo/releases/tags/beta"
            else -> "https://api.github.com/repos/$repo/releases/latest"
        }
        val res = OkHttpClientProviders.get().okHttpClient.newCallResponse { url(url) }
        // KmpResponse 实现 Closeable, 必须关闭 (原版 AppUpdate.kt 用 `.use {}`); commonMain 无
        // Closeable.use 扩展, 用 try/finally close() 等价实现, 非 2xx 抛异常分支也确保关闭
        try {
            if (!res.isSuccessful) throw NoStackTraceException("获取新版本出错(${res.code})")
            val body = res.body.text()
            if (body.isBlank()) throw NoStackTraceException("获取新版本出错")
            return KS_JSON.decodeFromString<GithubRelease>(body)
        } finally {
            res.close()
        }
    }

    companion object {
        const val DEFAULT_REPO = "huajideshutiao/legado"

        /**
         * 资产排序权重: 先按平台后缀优先级 (msi 优于 zip), 再按架构匹配度
         * (本机架构 0 < 通用包 1 < 其它架构 2)。与旧 Android abi 匹配语义一致。
         */
        fun assetRank(
            assetName: String,
            platform: UpdatePlatform,
            supportedAbis: List<String>
        ): Int {
            val lower = assetName.lowercase()
            val suffixIdx = platform.assetSuffixes.indexOfFirst { lower.endsWith(it) }
                .let { if (it < 0) platform.assetSuffixes.size else it }
            val archRank = when {
                AbiTokens.normalize(supportedAbis).any { lower.contains(it) } -> 0
                AbiTokens.universalTokens.any { lower.contains(it) } -> 1
                else -> 2
            }
            return suffixIdx * 10 + archRank
        }
    }
}
