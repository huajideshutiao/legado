package io.legado.app.ui.book.read.page

import kotlin.math.pow
import kotlin.math.roundToInt

fun ensureContrast(rgb: Int, background: Int): Int {
    val source = rgb and 0xFFFFFF
    if (contrastRatio(source, background) >= 3f) return source
    val target = if (contrastRatio(0x000000, background) >= contrastRatio(0xFFFFFF, background)) 0 else 255
    var low = 0f
    var high = 1f
    repeat(16) {
        val mid = (low + high) / 2f
        if (contrastRatio(mix(source, target, mid), background) >= 3f) high = mid else low = mid
    }
    return mix(source, target, high)
}

private fun mix(rgb: Int, target: Int, t: Float): Int {
    val r = (((rgb shr 16) and 0xFF) * (1f - t) + target * t).roundToInt()
    val g = (((rgb shr 8) and 0xFF) * (1f - t) + target * t).roundToInt()
    val b = ((rgb and 0xFF) * (1f - t) + target * t).roundToInt()
    return (r shl 16) or (g shl 8) or b
}

private fun contrastRatio(c1: Int, c2: Int): Float {
    val l1 = luminance(c1)
    val l2 = luminance(c2)
    return (maxOf(l1, l2) + 0.05f) / (minOf(l1, l2) + 0.05f)
}

private fun luminance(rgb: Int): Float {
    val r = linear((rgb shr 16) and 0xFF)
    val g = linear((rgb shr 8) and 0xFF)
    val b = linear(rgb and 0xFF)
    return 0.2126f * r + 0.7152f * g + 0.0722f * b
}

private fun linear(channel: Int): Float {
    val c = channel / 255f
    return if (c <= 0.03928f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
}
