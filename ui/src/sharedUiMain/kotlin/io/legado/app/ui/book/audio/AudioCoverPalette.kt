package io.legado.app.ui.book.audio

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import io.legado.app.help.image.BookImageLoaders
import io.legado.app.model.AudioPlayShared
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.utils.ColorUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 色相接近到这个度数以内视为同一路颜色 */
private const val GLOW_SAME_HUE_DEGREES = 20f

/** 无封面 (取色未就绪/加载失败) 时的光效配色: 由主题强调色延伸, 不出现无光的空档 */
@Composable
internal fun rememberFallbackGlowColors(): List<Color> {
    val accent = AppTheme.colors.accent
    return remember(accent) { glowColorsOf(emptyList(), accent) }
}

// ==================== 封面取色 (代表色/歌词色复刻原版; 辉光色为尖峰检测, 原版无辉光) ====================

/** 色相分桶数 (每桶 15°): 尖峰取色按 色相×亮度 二维直方图找局部极大值 */
private const val KEY_COLOR_HUE_BUCKETS = 24

/** 亮度分桶数: 覆盖有效亮度区间 [0.1, 0.9] */
private const val KEY_COLOR_LUM_BUCKETS = 5

/** 亮度分布直方图桶数: 取 P15/P85 分位供相对亮度重映射 */
private const val LUM_DIST_BUCKETS = 32

/** 色团 (峰格及其 3×3 邻域) 至少占总有效像素的比例, 低于此视为噪点 */
private const val KEY_COLOR_MIN_SHARE = 0.02f

/** 封面亮度分布窄于此值时, 相对亮度重映射退化为普通钳制 */
private const val LUM_SPREAD_MIN = 0.1f

/** 辉光亮度区间: 尖峰色亮度重映射的目标范围 */
private const val GLOW_LUM_MIN = 0.50f
private const val GLOW_LUM_MAX = 0.82f

/** 封面来源辉光色的饱和度窗口 */
private const val GLOW_SAT_MIN = 0.15f
private const val GLOW_SAT_MAX = 0.95f

/** 光效最多取几路封面尖峰色 (四边各一路) */
private const val MAX_KEY_COLORS = 4

/**
 * 边缘光效配色与歌词配色 (同源, 一次采样算齐)。
 *
 * @param lrcPrimary 歌词主色 (已唱/高亮), 同时是 SeekBar 已播层颜色
 * @param lrcSecondary 歌词次色 (未唱)
 * @param glowColors 边缘光效颜色 (封面尖峰色 1~4 路, 路数随封面色彩数变化)
 */
internal class AudioCoverPalette(
    val lrcPrimary: Color,
    val lrcSecondary: Color,
    val glowColors: List<Color>,
)

/** 封面取色统计: 平均代表色 + 尖峰色 (已按封面完成亮度/饱和度处理) */
private class CoverColorStats(val mean: Color, val keyColors: List<Color>)

/**
 * 封面取色:
 * - 缩放到 64px 最长边 (加载时已按 64px 请求, 这里的采样步长兜住更大的图)
 * - 过滤: alpha < 128 跳过; HSL 饱和度 <0.1 或 亮度 <0.1 或 >0.9 跳过
 * - 平均 RGB 作代表色 (复刻原版 `Bitmap.getRepresentativeColor`, 供歌词配色)
 * - 关键色用尖峰检测: 色相×亮度二维直方图取局部极大值, 只收封面里真实成团的颜色
 *
 * 一次性整块读回 (逐行 readPixels 在安卓端对 HARDWARE 位图每次都要整图拷贝), 通道走位运算,
 * HSL 复用同一个 FloatArray —— 与原版逐行等价且采样过程零分配。
 */
private fun ImageBitmap.coverColorStats(): CoverColorStats {
    val pixels = IntArray(width * height)
    readPixels(pixels)
    val step = max(1, (max(width, height) / 64f).roundToInt())
    val hsl = FloatArray(3)
    var rSum = 0L
    var gSum = 0L
    var bSum = 0L
    var count = 0
    val cellCount = KEY_COLOR_HUE_BUCKETS * KEY_COLOR_LUM_BUCKETS
    val cellR = LongArray(cellCount)
    val cellG = LongArray(cellCount)
    val cellB = LongArray(cellCount)
    val cellN = IntArray(cellCount)
    val lumDist = IntArray(LUM_DIST_BUCKETS)
    var y = 0
    while (y < height) {
        val rowStart = y * width
        var x = 0
        while (x < width) {
            val pixel = pixels[rowStart + x]
            if ((pixel ushr 24) >= 128) { // 原版 (pixel shr 24) and 0xFF >= 128
                val r = ColorUtils.red(pixel)
                val g = ColorUtils.green(pixel)
                val b = ColorUtils.blue(pixel)
                ColorUtils.RGBToHSL(r, g, b, hsl)
                if (hsl[1] >= 0.1f && hsl[2] >= 0.1f && hsl[2] <= 0.9f) {
                    rSum += r
                    gSum += g
                    bSum += b
                    count++
                    val hueIdx = (hsl[0] * KEY_COLOR_HUE_BUCKETS / 360f).toInt()
                        .coerceIn(0, KEY_COLOR_HUE_BUCKETS - 1)
                    val lumIdx = ((hsl[2] - 0.1f) / (0.8f / KEY_COLOR_LUM_BUCKETS))
                        .toInt().coerceIn(0, KEY_COLOR_LUM_BUCKETS - 1)
                    val cell = hueIdx * KEY_COLOR_LUM_BUCKETS + lumIdx
                    cellR[cell] += r
                    cellG[cell] += g
                    cellB[cell] += b
                    cellN[cell]++
                    lumDist[(hsl[2] * LUM_DIST_BUCKETS).toInt().coerceIn(0, LUM_DIST_BUCKETS - 1)]++
                }
            }
            x += step
        }
        y += step
    }
    // 全是黑白/透明时取中心像素 (复刻原版 pixels[size / 2]); 无分布可依, 亮度只做辉光区间钳制
    if (count == 0) {
        val center = Color(pixels[pixels.size / 2])
        ColorUtils.colorToHSL(center.toArgb(), hsl)
        hsl[1] = hsl[1].coerceIn(GLOW_SAT_MIN, GLOW_SAT_MAX)
        hsl[2] = hsl[2].coerceIn(GLOW_LUM_MIN, GLOW_LUM_MAX)
        return CoverColorStats(center, listOf(Color(ColorUtils.HSLToColor(hsl))))
    }
    val mean = Color(
        ColorUtils.argb((rSum / count).toInt(), (gSum / count).toInt(), (bSum / count).toInt())
    )
    val keyColors = peakKeyColors(cellR, cellG, cellB, cellN, lumDist, count)
    return CoverColorStats(mean, keyColors)
}

/** 累计亮度直方图取分位 (桶中点近似) */
private fun lumPercentile(dist: IntArray, total: Int, quantile: Float): Float {
    val target = (total * quantile).toInt().coerceAtLeast(1)
    var acc = 0
    for (i in dist.indices) {
        acc += dist[i]
        if (acc >= target) return (i + 0.5f) / dist.size
    }
    return 1f
}

/**
 * 尖峰取色: 封面像素按 色相×亮度 二维直方图聚格, 峰色 = 峰格内平均色, 只收封面里真实成团的颜色。
 * - 峰: 有像素的格中, 自身像素数不被任一有像素邻格超过者 (色相环形、亮度不环绕; 等值取索引最小者)
 * - 门槛: 峰格 3×3 邻域 (色相环形、亮度截取, 每像素只计一次) 计数 ≥ 总有效像素 × [KEY_COLOR_MIN_SHARE]
 * - 排序: 格自身像素数 × (0.5 + 0.5×饱和度); 峰间色相距 ≥ [GLOW_SAME_HUE_DEGREES] 去重
 * - 亮度: 按封面亮度分布 P15/P85 → [GLOW_LUM_MIN, GLOW_LUM_MAX] 线性重映射,
 *   分布过窄 (< [LUM_SPREAD_MIN]) 时退化为普通钳制; 饱和度只设温和下限 0.15
 */
private fun peakKeyColors(
    cellR: LongArray,
    cellG: LongArray,
    cellB: LongArray,
    cellN: IntArray,
    lumDist: IntArray,
    validCount: Int,
): List<Color> {
    val cells = KEY_COLOR_HUE_BUCKETS * KEY_COLOR_LUM_BUCKETS
    val smooth = IntArray(cells)
    for (i in 0 until cells) {
        val h = i / KEY_COLOR_LUM_BUCKETS
        val l = i % KEY_COLOR_LUM_BUCKETS
        var sum = 0
        for (dh in -1..1) {
            val hh = (h + dh + KEY_COLOR_HUE_BUCKETS) % KEY_COLOR_HUE_BUCKETS
            for (dl in maxOf(0, l - 1)..minOf(KEY_COLOR_LUM_BUCKETS - 1, l + 1)) {
                sum += cellN[hh * KEY_COLOR_LUM_BUCKETS + dl]
            }
        }
        smooth[i] = sum
    }
    val p15 = lumPercentile(lumDist, validCount, 0.15f)
    val p85 = lumPercentile(lumDist, validCount, 0.85f)
    val spread = p85 - p15
    val hsl = FloatArray(3)
    fun toned(avg: Color): Color {
        ColorUtils.colorToHSL(avg.toArgb(), hsl)
        hsl[1] = hsl[1].coerceIn(GLOW_SAT_MIN, GLOW_SAT_MAX)
        hsl[2] = if (spread >= LUM_SPREAD_MIN) {
            (GLOW_LUM_MIN + (hsl[2] - p15) / spread * (GLOW_LUM_MAX - GLOW_LUM_MIN))
                .coerceIn(GLOW_LUM_MIN, GLOW_LUM_MAX)
        } else {
            hsl[2].coerceIn(GLOW_LUM_MIN, GLOW_LUM_MAX)
        }
        return Color(ColorUtils.HSLToColor(hsl))
    }

    class Peak(val weight: Float, val color: Color)
    val peaks = ArrayList<Peak>()
    for (idx in 0 until cells) {
        if (cellN[idx] == 0 || smooth[idx] < validCount * KEY_COLOR_MIN_SHARE) continue
        val h = idx / KEY_COLOR_LUM_BUCKETS
        val l = idx % KEY_COLOR_LUM_BUCKETS
        var isPeak = true
        outer@ for (dh in -1..1) {
            val hh = (h + dh + KEY_COLOR_HUE_BUCKETS) % KEY_COLOR_HUE_BUCKETS
            for (dl in maxOf(0, l - 1)..minOf(KEY_COLOR_LUM_BUCKETS - 1, l + 1)) {
                val other = hh * KEY_COLOR_LUM_BUCKETS + dl
                // 峰竞争只比较格自身像素数, 空格不参与; 等值取索引最小者保证确定性
                if (other != idx && cellN[other] > 0 &&
                    (cellN[other] > cellN[idx] ||
                        (cellN[other] == cellN[idx] && other < idx))
                ) {
                    isPeak = false
                    break@outer
                }
            }
        }
        if (!isPeak) continue
        val avg = Color(
            ColorUtils.argb(
                (cellR[idx] / cellN[idx]).toInt(),
                (cellG[idx] / cellN[idx]).toInt(),
                (cellB[idx] / cellN[idx]).toInt(),
            )
        )
        ColorUtils.colorToHSL(avg.toArgb(), hsl)
        peaks += Peak(cellN[idx] * (0.5f + 0.5f * hsl[1]), avg)
    }
    val picked = ArrayList<Color>(MAX_KEY_COLORS)
    for (peak in peaks.sortedByDescending { it.weight }) {
        if (picked.size >= MAX_KEY_COLORS) break
        val tone = toned(peak.color)
        if (picked.none { it.hueDistance(tone) < GLOW_SAME_HUE_DEGREES }) picked += tone
    }
    return picked
}

/**
 * 复刻原版 `AudioPlayActivity.updateLrcColor`:
 * - meanColor → HSL; isLight = L > 0.6
 * - secondary: light → L-0.45 (下限 0.3); dark → L+0.45 (上限 0.7)
 * - primary: 基于 secondary 的 L 再 ±0.35 (下限 0.2 / 上限 0.8)
 * - 输出不透明色 (HSLToColor), 供歌词 setColors + SeekBar tint
 */
private fun adjustLrcColors(meanColor: Color): Pair<Color, Color> {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(meanColor.toArgb(), hsl)
    val l = hsl[2]
    val isLight = l > 0.6f
    val secondaryL = if (isLight) (l - 0.45f).coerceAtLeast(0.3f)
    else (l + 0.45f).coerceAtMost(0.7f)
    hsl[2] = secondaryL
    val secondary = Color(ColorUtils.HSLToColor(hsl))
    hsl[2] = if (isLight) (secondaryL - 0.35f).coerceAtLeast(0.2f)
    else (secondaryL + 0.35f).coerceAtMost(0.8f)
    val primary = Color(ColorUtils.HSLToColor(hsl))
    return primary to secondary
}

/** 把任意封面色规范成适合叠在暗背景上发光、又不至于糊成一片的色调 */
private fun Color.glowTone(): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(toArgb(), hsl)
    // 下限 0.35 为回退路径既有行为, 与封面路径的 GLOW_SAT_MIN 有意不同
    hsl[1] = hsl[1].coerceIn(0.35f, GLOW_SAT_MAX)
    hsl[2] = hsl[2].coerceIn(GLOW_LUM_MIN, GLOW_LUM_MAX)
    return Color(ColorUtils.HSLToColor(hsl))
}

/** 沿色相环偏移 (度): 由主歌词色延伸出相邻色 */
private fun Color.hueShifted(degrees: Float): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(toArgb(), hsl)
    hsl[0] = (hsl[0] + degrees + 360f) % 360f
    return Color(ColorUtils.HSLToColor(hsl))
}

/** 两个颜色的色相距离 (度), 取环上较近一侧 */
private fun Color.hueDistance(other: Color): Float {
    val a = FloatArray(3)
    val b = FloatArray(3)
    ColorUtils.colorToHSL(toArgb(), a)
    ColorUtils.colorToHSL(other.toArgb(), b)
    val diff = abs(a[0] - b[0])
    return if (diff > 180f) 360f - diff else diff
}

/**
 * 光效配色: 封面尖峰色直接透传 (取色侧已完成去重与限额);
 * 无任何封面色 (无封面/加载失败/有封面但全为噪点无尖峰/回退) 时由主歌词色沿色相环延伸补齐四路, 机制保留不变。
 */
private fun glowColorsOf(keyColors: List<Color>, primary: Color): List<Color> {
    if (keyColors.isEmpty()) {
        val tones = ArrayList<Color>(MAX_KEY_COLORS)
        var shift = 30f
        while (tones.size < MAX_KEY_COLORS) {
            tones += primary.hueShifted(shift).glowTone()
            shift += 30f
        }
        return tones
    }
    return keyColors
}

/**
 * 封面 → 歌词配色 + 边缘光效配色 (原版 updateCover → updateLrcColor 链路, 全端共享)。
 *
 * 封面 URL 变化时经 [BookImageLoaders] 加载封面 (只请求 64px 级别的小图, 磁盘缓存键只按 url,
 * 不会多下载一次), 一次采样同时算出平均代表色与关键色。
 * 未注册 loader / 加载失败 / 无封面 → null (调用方回落原版默认色)。
 *
 * keep-previous: 加载期间保留旧配色, 新色算出才换 (原版 updateLrcColor 无中间态, 不会先闪回默认色);
 * 但换到无封面/加载失败的书要回落默认色, 不能沿用上一本的配色 (同 SharedAudioCoverSlot 的语义)。
 */
@Composable
internal fun rememberAudioCoverPalette(
    coverUrl: String?,
    sourceOrigin: String? = null,
): AudioCoverPalette? {
    var palette by remember { mutableStateOf<AudioCoverPalette?>(null) }
    // 书源来源不是快照状态, 不拿它当 effect 键 (换书时不会更新); 进入效果时读当前值
    LaunchedEffect(coverUrl) {
        val origin = sourceOrigin ?: AudioPlayShared.book?.origin
        val bitmap = if (coverUrl.isNullOrBlank()) null else BookImageLoaders.getOrNull()
            ?.loadCoverOrNull(coverUrl, origin, widthPx = 64, heightPx = 64)
        palette = bitmap?.let { bmp ->
            withContext(Dispatchers.Default) {
                val stats = bmp.coverColorStats()
                val (primary, secondary) = adjustLrcColors(stats.mean)
                AudioCoverPalette(
                    lrcPrimary = primary,
                    lrcSecondary = secondary,
                    glowColors = glowColorsOf(stats.keyColors, primary),
                )
            }
        }
    }
    return palette
}
