package io.legado.app.ui.audio

import io.legado.app.constant.AppPattern
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.video.fileNameOf
import io.legado.app.ui.video.playableUrlOf

/**
 * 外部投递的音频文件/可播地址 → [AppRoute.AudioDirect] 的唯一判据 (四端共用)。
 *
 * # 判据 (两条, 缺一即返回 null 交回调用方继续按书/JSON 处理)
 * 1. 地址带可播 scheme (`http/https/file/content`), 或是一段本地绝对路径;
 * 2. 末段文件名命中 [AppPattern.audioFileRegex], 或调用方给的 MIME 经 [isAudioMime]
 *    判为音频 —— `content://media/.../audio/123` 的末段常是数字 id 而不是 `x.mp3`,
 *    那种只有 MIME 能认。
 *
 * 音频不建书: 返回的载荷只描述"要播什么", 由音频页按直投态装载 (不查书源、不落进度、不写书签)。
 * 与 [io.legado.app.ui.video.VideoDirect] 同构; 地址归一/文件名提取共用其实现, 不另写一份。
 */
object AudioDirect {

    /**
     * 调用方给的 MIME 是否算音频。
     *
     * 只认 [AppPattern.audioMimeTypes] 里的类型 (规范值 + x- 别名), 不按 `audio/` 前缀放行 ——
     * 前缀会把 ogg/opus 等未申报格式也算成可直投。
     */
    fun isAudioMime(type: String?): Boolean = type != null &&
        AppPattern.audioMimeTypes.any { type.equals(it, ignoreCase = true) }

    /**
     * @param address 外部给的地址: 绝对路径 / file URI / content URI / http(s) 直链
     * @param mimeIsAudio 调用方已从 MIME 判定为音频 (Android intent 的 type、鸿蒙 want 的 type)
     * @param title 外部给的显示名 (Android 的 DISPLAY_NAME 等), 空则取地址末段
     * @return 直投音频载荷; null = 这不是清单内的音频, 由调用方按原有链路继续处理
     */
    fun targetFor(
        address: String,
        mimeIsAudio: Boolean = false,
        title: String? = null,
    ): AppRoute.AudioDirect? {
        if (address.isBlank()) return null
        val url = playableUrlOf(address) ?: return null
        val name = url.fileNameOf()
        if (!mimeIsAudio && !name.matches(AppPattern.audioFileRegex)) return null
        return AppRoute.AudioDirect(
            url = url,
            title = title?.takeIf { it.isNotBlank() } ?: name,
        )
    }
}
