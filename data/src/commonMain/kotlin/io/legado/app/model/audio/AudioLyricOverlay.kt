package io.legado.app.model.audio

import io.legado.app.constant.PreferKey
import io.legado.app.help.config.PreferenceProvider
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.model.Lrc
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * 桌面歌词浮窗的会话态与样式 (Android 悬浮窗 / 桌面独立窗口共用)。
 *
 * 开关不落偏好: 只在本次播放会话内有效, 会话真正终结时由
 * [AudioPlaySession.endSession] 复位; 切章/暂停恢复/切前台都不动它。
 * 样式落偏好 (随配置备份), 位置落本机偏好 (备份排除, 见 PreferKey 注释)。
 */
object AudioLyricOverlay {

    /** 是否显示浮窗 (本次播放会话内有效, 默认关)。 */
    private val enabledState = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> get() = enabledState

    /** 开关显式变更代数: 申请权限期间任何一端显式开/关都使迟到回执作废 (不重开已关的开关)。 */
    private val enabledRevisionState = MutableStateFlow(0)
    val enabledRevision: Int get() = enabledRevisionState.value

    /** 样式键: 外部写入 (含恢复备份) 后刷新 [styleState]; 位置键不在此列。 */
    private val stylePrefKeys = setOf(
        PreferKey.audioLyricOverlayDisplayMode,
        PreferKey.audioLyricOverlayWidth,
        PreferKey.audioLyricOverlayFontSize,
        PreferKey.audioLyricOverlayTextColor,
        PreferKey.audioLyricOverlayBackgroundAlpha,
        PreferKey.audioLyricOverlayShowNextLine,
    )

    /** 样式首次读取延后到实际消费时: 偏好 provider 在宿主启动序列里晚于音频 provider 注册。 */
    private val styleState by lazy {
        val prefs = PreferenceProviders.get()
        MutableStateFlow(readStyle(prefs)).also { state ->
            prefs.addPreferenceChangeListener { key ->
                if (key in stylePrefKeys) {
                    state.value = readStyle(prefs)
                }
            }
        }
    }

    val style: StateFlow<LyricOverlayStyle> get() = styleState

    fun setEnabled(enabled: Boolean) {
        enabledRevisionState.update { it + 1 }
        enabledState.value = enabled
    }

    /** 会话真正终结时清开关 (新会话默认关)。 */
    fun resetSession() {
        enabledRevisionState.update { it + 1 }
        enabledState.value = false
    }

    /**
     * 改样式并落盘。调用方按控件落定时机调用 (拖动中不逐帧写偏好)。
     */
    fun updateStyle(transform: (LyricOverlayStyle) -> LyricOverlayStyle) {
        val prefs = PreferenceProviders.get()
        val next = transform(readStyle(prefs)).normalized()
        prefs.putString(PreferKey.audioLyricOverlayDisplayMode, next.displayMode.name)
        prefs.putInt(PreferKey.audioLyricOverlayWidth, next.widthDp)
        prefs.putInt(PreferKey.audioLyricOverlayFontSize, next.fontSizeSp)
        prefs.putInt(PreferKey.audioLyricOverlayTextColor, next.textColorArgb)
        prefs.putInt(PreferKey.audioLyricOverlayBackgroundAlpha, next.backgroundAlphaPercent)
        prefs.putBoolean(PreferKey.audioLyricOverlayShowNextLine, next.showNextLine)
        styleState.value = next
    }

    private fun readStyle(prefs: PreferenceProvider): LyricOverlayStyle {
        return LyricOverlayStyle(
            displayMode = LyricOverlayDisplayMode.valueOf(
                prefs.getString(
                    PreferKey.audioLyricOverlayDisplayMode,
                    LyricOverlayDisplayMode.BILINGUAL.name,
                )
            ),
            widthDp = prefs.getInt(
                PreferKey.audioLyricOverlayWidth,
                LyricOverlayStyle.DEFAULT_WIDTH_DP,
            ),
            fontSizeSp = prefs.getInt(
                PreferKey.audioLyricOverlayFontSize,
                LyricOverlayStyle.DEFAULT_FONT_SIZE_SP,
            ),
            textColorArgb = prefs.getInt(
                PreferKey.audioLyricOverlayTextColor,
                LyricOverlayStyle.DEFAULT_TEXT_COLOR,
            ),
            backgroundAlphaPercent = prefs.getInt(
                PreferKey.audioLyricOverlayBackgroundAlpha,
                LyricOverlayStyle.DEFAULT_BACKGROUND_ALPHA_PERCENT,
            ),
            showNextLine = prefs.getBoolean(
                PreferKey.audioLyricOverlayShowNextLine,
                LyricOverlayStyle.DEFAULT_SHOW_NEXT_LINE,
            ),
        ).normalized()
    }
}

/**
 * 浮窗显示内容: 只解析单个歌词条目的 [io.legado.app.model.LrcLine.text], 不合并相邻句。
 * 次行是否显示下一句由 [LyricOverlayStyle.showNextLine] 决定。
 *
 * 原文是 `\n` 之前的第一段, 译文是 `\n` 之后追加的全部内容。
 */
enum class LyricOverlayDisplayMode {
    /** 原文和翻译: 原样使用完整 `line.text`, 与歌词控件排版同一份文本。 */
    BILINGUAL,

    /** 只显示原文: 第一段。 */
    ORIGINAL_ONLY,

    /** 优先显示翻译: `\n` 之后的全部译文; 缺译文回原文。 */
    TRANSLATION_PREFERRED,
}

/** 把当前歌词条目文本按显示模式解析成浮窗要展示的一段文本。 */
fun LyricOverlayDisplayMode.resolve(text: String?): String {
    val raw = text.orEmpty()
    return when (this) {
        LyricOverlayDisplayMode.BILINGUAL -> raw
        LyricOverlayDisplayMode.ORIGINAL_ONLY -> raw.substringBefore('\n')
        LyricOverlayDisplayMode.TRANSLATION_PREFERRED ->
            raw.substringAfter('\n', "").takeIf { it.isNotBlank() }
                ?: raw.substringBefore('\n')
    }
}

/**
 * 次行要显示的下一句: 开关关闭、当前行未开始、末句或下一句空白都为 null。
 * 下一句按与当前行相同的显示模式解析。
 */
fun Lrc?.nextLineText(style: LyricOverlayStyle, index: Int): String? {
    if (!style.showNextLine || index < 0) return null
    return this?.lines?.getOrNull(index + 1)
        ?.let { style.displayMode.resolve(it.text) }
        ?.takeIf { it.isNotBlank() }
}

/**
 * 把当前歌词时间轴按显示模式序列化为系统歌词组件可读的 LRC。
 *
 * 鸿蒙桌面歌词组件只接受 LRC (时间标签 + 歌词文本), 不提供自定义样式; 显示模式在这里
 * 落到文本本身: 双语拆成同一时间戳的连续两条, 只显示原文/翻译则各取一段。
 * 系统对 lyric 元数据要求小于 40960 字节 (官方文档), 超出部分按整行截断, 不发送半条时间轴。
 */
fun Lrc.toOverlayLrcText(displayMode: LyricOverlayDisplayMode): String {
    if (!hasTimeline) return ""
    val out = StringBuilder()
    var bytes = 0
    for (line in lines) {
        if (line.timeMs < 0) continue
        for (part in displayMode.resolve(line.text).split('\n')) {
            val row = "[${formatLrcTime(line.timeMs)}]$part\r\n"
            val rowBytes = row.encodeToByteArray().size
            if (bytes + rowBytes >= MAX_LYRIC_METADATA_BYTES) return out.toString()
            out.append(row)
            bytes += rowBytes
        }
    }
    return out.toString()
}

private const val MAX_LYRIC_METADATA_BYTES = 40_960

private fun formatLrcTime(ms: Int): String {
    val minute = ms / 60_000
    val second = (ms % 60_000) / 1000
    val milli = ms % 1000
    return "${minute.toString().padStart(2, '0')}:" +
        "${second.toString().padStart(2, '0')}." +
        milli.toString().padStart(3, '0')
}

/**
 * 浮窗样式。
 *
 * @param displayMode 当前行展示原文、译文还是两者 (见 [LyricOverlayDisplayMode])
 * @param widthDp 浮窗宽度
 * @param fontSizeSp 字号
 * @param textColorArgb 文字颜色 (ARGB)
 * @param backgroundAlphaPercent 背景黑色不透明度百分比 0..100
 * @param showNextLine 次行是否显示下一句歌词
 */
data class LyricOverlayStyle(
    val displayMode: LyricOverlayDisplayMode = LyricOverlayDisplayMode.BILINGUAL,
    val widthDp: Int = DEFAULT_WIDTH_DP,
    val fontSizeSp: Int = DEFAULT_FONT_SIZE_SP,
    val textColorArgb: Int = DEFAULT_TEXT_COLOR,
    val backgroundAlphaPercent: Int = DEFAULT_BACKGROUND_ALPHA_PERCENT,
    val showNextLine: Boolean = DEFAULT_SHOW_NEXT_LINE,
) {

    /** 把越界值 (含偏好里被手改的旧值) 收进合法区间。 */
    fun normalized(): LyricOverlayStyle = copy(
        widthDp = widthDp.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP),
        fontSizeSp = fontSizeSp.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP),
        backgroundAlphaPercent = backgroundAlphaPercent.coerceIn(MIN_BACKGROUND_ALPHA_PERCENT, 100),
    )

    companion object {
        const val MIN_WIDTH_DP = 160
        const val MAX_WIDTH_DP = 480
        const val DEFAULT_WIDTH_DP = 320
        const val MIN_FONT_SIZE_SP = 12
        const val MAX_FONT_SIZE_SP = 40
        const val DEFAULT_FONT_SIZE_SP = 20

        /** 0xFFFFFFFF (不透明白), 存 Int 偏好。 */
        const val DEFAULT_TEXT_COLOR = -1
        const val MIN_BACKGROUND_ALPHA_PERCENT = 0
        const val DEFAULT_BACKGROUND_ALPHA_PERCENT = 30
        const val DEFAULT_SHOW_NEXT_LINE = false
    }
}
