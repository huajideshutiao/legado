package io.legado.app.help.config

import io.legado.app.constant.PreferKey

/**
 * 莫奈取色的派生色层 (commonMain 可读, 只有 Android 端会写入: 其余端没有系统壁纸通道)。
 *
 * 派生色与用户主题色 (cAccent/cBackground/cBBackground 及夜间三键) 分开存放:
 * 跟随开启时主题读取优先用本层, 关闭跟随时删掉本层并回落到用户主题色,
 * 用户主题色全程不被改写。
 *
 * 存六个色值 (日 accent/background/bottomBackground + 夜同名三键) 打包成的逗号分隔字符串;
 * 缺失或解析不全一律按"无派生色"处理。
 */
object MonetColorPalette {

    private const val VALUE_COUNT = 6

    /** 跟随开启且派生色完整时返回 (accent, background, bottomBackground), 否则 null。 */
    fun readOrNull(isNight: Boolean): Triple<Int, Int, Int>? {
        if (!PreferenceProviders.get().getBoolean(PreferKey.monetWallpaperFollow, false)) return null
        val values = readValues() ?: return null
        val offset = if (isNight) 3 else 0
        return Triple(values[offset], values[offset + 1], values[offset + 2])
    }

    fun save(
        dayAccent: Int,
        dayBackground: Int,
        dayBottomBackground: Int,
        nightAccent: Int,
        nightBackground: Int,
        nightBottomBackground: Int,
    ) {
        PreferenceProviders.get().putString(
            PreferKey.monetColorPalette,
            listOf(
                dayAccent, dayBackground, dayBottomBackground,
                nightAccent, nightBackground, nightBottomBackground,
            ).joinToString(",")
        )
    }

    fun clear() {
        PreferenceProviders.get().remove(PreferKey.monetColorPalette)
    }

    /** 原始六值 (日三 + 夜三); 缺失或损坏返回 null。 */
    fun readValues(): IntArray? {
        val raw = PreferenceProviders.get().getStringOrNull(PreferKey.monetColorPalette) ?: return null
        val parts = raw.split(',')
        if (parts.size != VALUE_COUNT) return null
        return parts.map { it.toIntOrNull() ?: return null }.toIntArray()
    }
}
