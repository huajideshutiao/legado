package io.legado.app.model.fileBook

import io.legado.app.constant.AppPattern

/**
 * 本地媒体目录可当作章节的文件后缀。
 *
 * 音频清单是目录扫描识别媒体章节用的集合 (含 ogg/opus 等容器格式), 与对外系统申报的音频类型
 * (`AppPattern.audioFileTypes`) 不是同一集合: 申报只承诺四端播放链可播的格式, 目录扫描则按本端
 * 播放器实际能吃下的容器放宽。
 */
object MediaChapterFormats {

    /** 可作媒体章节的音频后缀。 */
    val audioSuffixes: List<String> = listOf(
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma", "ape", "amr", "mka", "aif", "aiff",
    )

    /** 可作媒体章节的视频后缀 (与外部投递/播放器支持同一份清单)。 */
    val videoSuffixes: List<String> = AppPattern.videoFileTypes.map { it.first }

    val audioRegex: Regex =
        Regex(".*\\.(${audioSuffixes.joinToString("|") { it }})$", RegexOption.IGNORE_CASE)

    val videoRegex: Regex =
        Regex(".*\\.(${videoSuffixes.joinToString("|") { it }})$", RegexOption.IGNORE_CASE)
}
