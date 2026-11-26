package io.legado.app.ui.book.video

import io.legado.app.data.entities.VideoSource
import io.legado.app.model.video.VideoMediaParser

/**
 * 视频源内容解析 (KMP 共享) 的 UI 侧入口。
 *
 * 实现在 data 层 [VideoMediaParser], 播放页与缓存下载队列共用一份; 本文件保留原函数名,
 * 现有 UI/测试调用方零改动。
 */

/** 解析视频源内容为 [VideoSource] (JSON / `::` 分隔格式); 不匹配或解析失败返回 null。 */
fun parseVideoSource(content: String): VideoSource? = VideoMediaParser.parseSource(content)

/** 从内容中提取视频 URL 与 Referer (fakeUrl)。 */
fun extractVideoUrlAndReferer(content: String): Pair<String, String> =
    VideoMediaParser.extractUrlAndReferer(content)
