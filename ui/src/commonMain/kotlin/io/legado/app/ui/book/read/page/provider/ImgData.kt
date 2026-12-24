package io.legado.app.ui.book.read.page.provider

import io.legado.app.data.entities.Book
import io.legado.app.utils.resolveCssImageDimensions

/**
 * 图片占位符信息（`<img>` 的 src / style / onclick / width / height / alt），排版与列构造跨端共用。
 */
data class ImgData(
    val src: String,
    val style: String,
    val onclick: String,
    val width: String = "",
    val height: String = "",
    val alt: String = "",
)

internal data class ImageLayoutSpec(
    val effectiveStyle: String?,
    val width: String,
    val height: String,
    val widthIsCss: Boolean = false,
)

/** 识别明确的逐图模式标记，避免把原始 CSS 样式误当模式。 */
internal fun explicitImageStyle(style: String): String? {
    val marker = style.trim().uppercase()
    return when (marker) {
        Book.imgStyleDefault, Book.imgStyleFull, Book.imgStyleText, Book.imgStyleSingle -> marker
        else -> null
    }
}

/**
 * 解析单图最终模式与宽高：合法 CSS 宽高优先于 HTML 属性并覆盖手选模式为 DEFAULT；
 * 非尺寸/非法 CSS 不覆盖手选模式，未命中 CSS 时沿用属性与回退模式。
 */
internal fun resolveImageLayout(img: ImgData, fallback: String?): ImageLayoutSpec {
    explicitImageStyle(img.style)?.let { return ImageLayoutSpec(it, img.width, img.height) }
    if (img.style.isNotBlank()) {
        val dimensions = resolveCssImageDimensions(img.style)
        val cssWidth = dimensions.width
        val cssHeight = dimensions.height
        if (cssWidth != null || cssHeight != null) {
            return ImageLayoutSpec(
                Book.imgStyleDefault,
                cssWidth ?: img.width,
                cssHeight ?: img.height,
                widthIsCss = cssWidth != null,
            )
        }
    }
    return ImageLayoutSpec(fallback, img.width, img.height)
}

/** 解析图片宽高声明：支持纯数字/px 及百分比 %，其余（如 auto/非法值）返回 null。 */
private fun parseImageDim(raw: String, referencePx: Float, cssPixelScale: Float): Float? {
    val v = raw.trim().lowercase()
    if (v.isEmpty() || v == "auto") return null
    if (v.endsWith("%")) {
        val pct = v.dropLast(1).trim().toFloatOrNull() ?: return null
        if (!pct.isFinite() || pct <= 0f || pct > 100f) return null
        return referencePx * pct / 100f
    }
    val numeric = if (v.endsWith("px")) v.dropLast(2).trim() else v
    val cssPx = numeric.toFloatOrNull() ?: return null
    if (!cssPx.isFinite() || cssPx <= 0f) return null
    val pixelScale = cssPixelScale.takeIf { it.isFinite() && it > 0f } ?: 1f
    return (cssPx * pixelScale).takeIf { it.isFinite() && it > 0f }
}

/**
 * 计算图片在页面内的适配尺寸。
 *
 * - `FULL`：忽略声明的 width/height，按可视宽通栏（受 maxImageWidthPx 限宽，原图比例定高）；
 * - `SINGLE`：单页大图，不受 `maxImageWidthPx` 限制，忽略声明宽高；
 * - `TEXT`/`DEFAULT`：遵循声明宽高；单/双边声明统一按指定框等比缩放（允许放大），
 *   受既有最大宽度和可用高度约束；未声明时保持只缩不放。
 *
 * CSS width 百分比以真实可用栏宽 `visibleWidth` 为基准，再受 `maxW` 上限制约；
 * HTML 属性 width 百分比仍以 `maxW` 为基准；height 百分比仍以 `visH` 为基准。
 * 百分比参照已是布局 px，不再乘密度；数值/px 声明按 CSS px 乘 [cssPixelScale] 转成布局 px。
 * `rawSize == null` 时按声明宽高占位，避免图片加载完成前后尺寸跳变。
 */
internal fun resolveImageFitSize(
    rawSize: ImageSize?,
    effectiveUpper: String?,
    visibleWidth: Int,
    visibleHeight: Int,
    maxImageWidthPx: Int,
    width: String = "",
    height: String = "",
    cssPixelScale: Float = 1f,
    widthIsCss: Boolean = false,
): Pair<Float, Float> {
    val visW = visibleWidth.toFloat()
    val visH = visibleHeight.toFloat()
    val maxW = when (effectiveUpper) {
        Book.imgStyleSingle, Book.imgStyleText -> visW
        else -> if (maxImageWidthPx > 0) minOf(visibleWidth, maxImageWidthPx).toFloat() else visW
    }
    val widthReferencePx = if (widthIsCss) visW else maxW
    val rawW = rawSize?.width?.takeIf { it > 0 }?.toFloat()
    val rawH = rawSize?.height?.takeIf { it > 0 }?.toFloat()
    // FULL/SINGLE 忽略声明宽高：通栏/单页大图的呈现只由可视区域决定
    val ignoreSpec = effectiveUpper == Book.imgStyleFull || effectiveUpper == Book.imgStyleSingle
    if (rawW == null || rawH == null) {
        // 尺寸未知: 有声明宽度就按它定占位宽, 高度按 3:2 估, 加载完成前后不跳变
        val specW = if (ignoreSpec) null else parseImageDim(width, widthReferencePx, cssPixelScale)
        val specH = if (ignoreSpec) null else parseImageDim(height, visH, cssPixelScale)
        val boxW = specW?.coerceAtMost(maxW) ?: maxW
        val boxH = specH?.coerceAtMost(visH)
            ?: (boxW * 0.6f).coerceAtMost(visH * 0.5f).coerceAtLeast(minOf(100f, visH))
        return boxW to boxH
    }
    if (effectiveUpper == Book.imgStyleFull) {
        val fullH = rawH * maxW / rawW
        return getFitSize(maxW, fullH, maxW, visH)
    }
    if (ignoreSpec) {
        return getFitSize(rawW, rawH, maxW, visH)
    }
    val specW = parseImageDim(width, widthReferencePx, cssPixelScale)
    val specH = parseImageDim(height, visH, cssPixelScale)
    if (specW == null && specH == null) {
        return getFitSize(rawW, rawH, maxW, visH)
    }
    val boxW = minOf(specW ?: maxW, maxW)
    val boxH = minOf(specH ?: visH, visH)
    return getFitSize(boxW, rawH * boxW / rawW, boxW, boxH)
}
