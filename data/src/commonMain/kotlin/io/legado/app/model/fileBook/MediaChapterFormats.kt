package io.legado.app.model.fileBook

import io.legado.app.constant.AppPattern

/**
 * 本地媒体目录可当作章节的文件后缀, 以及在线音视频章节缓存迁移的后缀白名单。
 *
 * 音频清单是目录扫描/缓存识别共用的“章节媒体”集合 (含 ogg/opus 等容器格式), 与对外系统申报的
 * 音频类型 (`AppPattern.audioFileTypes`) 不是同一集合: 申报只承诺四端播放链可播的格式, 目录扫描
 * 则按本端播放器实际能吃下的容器放宽。歌词 `.lrc` 是媒体侧车, 只参与缓存迁移/孤儿清理。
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

    /** 章节缓存迁移/孤儿清理认的后缀: 媒体 + 可选歌词。 */
    val cacheSuffixes: Set<String> =
        (videoSuffixes + audioSuffixes + "lrc").mapTo(HashSet()) { it.lowercase() }
}
