package io.legado.app.model.video

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.VideoResolution
import io.legado.app.data.entities.VideoSource
import io.legado.app.model.analyzeRule.AnalyzeUrlCore
import io.legado.app.model.analyzeRule.AnalyzeUrlFactories
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.hasPlayableScheme
import io.legado.app.utils.isJsonObject

/**
 * 视频章节正文 → 可播放媒体 (KMP 共享): 播放页与缓存下载队列共用同一套解析。
 *
 * 正文形态 (优先级与两份原实现一致):
 * 1. JSON 对象: [VideoSource] (含 resolutions 列表), 取 defaultIndex 档
 * 2. `name::url` 多行: 每行一档, 取首档
 * 3. 可播直链 (http/https/file/content): 包成 [AnalyzeUrlCore] (带书源 header / cookie)
 * 4. 内存 m3u8 文本: `#BASE:` 前缀行给 Referer, 余下是清单正文
 *
 * 解析产物同时给播放侧 ([ParsedVideoMedia.url], 保留清晰度列表与错误态) 与下载侧
 * ([ParsedVideoMedia.mediaRequest], 归一化后的裸 url + 真实请求头)。伪头剔除走
 * [AnalyzeUrlCore.resolveMedia], 不另写一套。
 */
object VideoMediaParser {

    /**
     * 一次解析的产物 (不碰界面状态)。[error] 非 null = 解析出了坏配置, 调用方不换 url。
     */
    data class ParsedVideoMedia(
        val videoSource: VideoSource? = null,
        val resolutions: List<VideoResolution> = emptyList(),
        val resolutionIndex: Int = 0,
        val url: AnalyzeUrlCore? = null,
        val error: String? = null,
    ) {
        /**
         * 下载端可用的真实地址与请求头 (剔除 cookieJar 等仅本应用识别的伪头);
         * 无有效档 / 坏配置返回 null, 由下载者按失败处理。
         */
        fun mediaRequest(): Pair<String, Map<String, String>>? = url?.resolveMedia()
    }

    /**
     * 解析视频源内容为 [VideoSource]。
     *
     * 支持两种格式:
     * 1. JSON 对象: `GSON.fromJsonObject<VideoSource>` 反序列化, 要求至少一个 resolution 的 url 非空;
     *    解析异常时记录日志并返回 null
     * 2. `::` 分隔的多行文本: 每行 `name::url` 拆分为 [VideoResolution], 过滤空 url
     *
     * 非 JSON 且不含 `::`+换行 的内容返回 null (交由直链 / 内存 m3u8 分支)。
     */
    fun parseSource(content: String): VideoSource? {
        val source = if (content.isJsonObject()) {
            try {
                GSON.fromJsonObject<VideoSource>(content).getOrNull()
                    ?.takeIf { it.resolutions.any { r -> r.url.isNotEmpty() } }
            } catch (e: Exception) {
                AppLog.put("解析视频源JSON出错\n$e", e)
                null
            }
        } else if (content.contains("::") && content.contains("\n")) {
            val resolutions = content.lines().filter { it.contains("::") }.mapNotNull { line ->
                val parts = line.split("::", limit = 2)
                if (parts.size == 2) {
                    VideoResolution(name = parts[0].trim(), url = parts[1].trim())
                } else null
            }.filter { it.url.isNotEmpty() }

            if (resolutions.isNotEmpty()) VideoSource(resolutions = resolutions) else null
        } else null
        return source
    }

    /**
     * 从内容中提取视频 URL 与 Referer (fakeUrl)。
     *
     * `#BASE:` 前缀格式: 首行 `#BASE:xxx` 的 xxx 作为 Referer, 其余部分作为视频 URL。
     * 非该格式时视频 URL 为完整 content, Referer 默认 `https://example.com/memory.m3u8`。
     */
    fun extractUrlAndReferer(content: String): Pair<String, String> {
        var videoUrl = content
        val fakeUrl = if (content.startsWith("#BASE:")) {
            val index = content.indexOf("\n") + 1
            videoUrl = content.substring(index)
            content.substring(6, index - 1)
        } else "https://example.com/memory.m3u8"
        return videoUrl to fakeUrl
    }

    /**
     * 把章节正文解析为一次播放/下载目标。
     *
     * @param content 章节正文 (JSON / `name::url\n` 多行 / URL / m3u8 内容)
     * @param source 书源 (AnalyzeUrlCore 构造用)
     * @param extraHeaders 调用方已确认的必需凭据 (如 WebDav 视频); 非空时直链档以它为唯一来源,
     *   不再叠加书源头, 保持播放侧既有优先级
     */
    fun parse(
        content: String,
        source: BookSource?,
        extraHeaders: Map<String, String> = emptyMap(),
    ): ParsedVideoMedia {
        val videoSource = parseSource(content)
        if (videoSource != null && videoSource.resolutions.isNotEmpty()) {
            val resolution = videoSource.resolutions.getOrNull(videoSource.defaultIndex)
            if (resolution == null) {
                // defaultIndex 越界等坏配置: 不得静默回 Idle (那是“纯黑且连重试入口都没有”)
                return ParsedVideoMedia(
                    videoSource = videoSource,
                    resolutions = videoSource.resolutions,
                    resolutionIndex = videoSource.defaultIndex,
                    error = "视频源分辨率配置错误 (defaultIndex=${videoSource.defaultIndex})",
                )
            }
            return ParsedVideoMedia(
                videoSource = videoSource,
                resolutions = videoSource.resolutions,
                resolutionIndex = videoSource.defaultIndex,
                url = AnalyzeUrlFactories.create(
                    rawUrl = resolution.url,
                    source = source,
                    headerMapF = resolution.headers.ifEmpty { videoSource.headers },
                ),
            )
        }
        // 直接 URL / 内存 m3u8
        val url = if (content.hasPlayableScheme()) {
            // 可播直链: 用 AnalyzeUrlCore 包装 (带书源 header / cookie / charset);
            // extraHeaders 是播放器必需的凭据 (WebDav 视频书), 不得被书源头覆盖
            AnalyzeUrlFactories.create(
                rawUrl = content,
                source = source,
                headerMapF = extraHeaders.ifEmpty { null },
            )
        } else {
            // 内存 m3u8: 保留 fakeUrl + Referer 语义
            val (videoUrl, fakeUrl) = extractUrlAndReferer(content)
            AnalyzeUrlFactories.create("").apply {
                url = videoUrl
                headerMap["Referer"] = fakeUrl
            }
        }
        return ParsedVideoMedia(
            videoSource = null,
            resolutions = emptyList(),
            resolutionIndex = 0,
            url = url,
        )
    }
}
