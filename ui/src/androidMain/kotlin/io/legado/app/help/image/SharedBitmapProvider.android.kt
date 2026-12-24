package io.legado.app.help.image

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import java.io.ByteArrayOutputStream
import kotlin.math.max

internal actual fun ImageBitmap.encodeToJpeg(quality: Int, maxDim: Int): ByteArray? {
    val src = asAndroidBitmap()
    if (src.width <= 0 || src.height <= 0) return null
    val srcMax = max(src.width, src.height)
    val scale = if (maxDim > 0 && srcMax > maxDim) maxDim.toFloat() / srcMax else 1f
    val width = (src.width * scale).toInt().coerceAtLeast(1)
    val height = (src.height * scale).toInt().coerceAtLeast(1)
    val scaled = width != src.width || height != src.height
    if (!scaled && !src.hasAlpha()) return src.compressToJpeg(quality)
    val dst = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return try {
        val canvas = Canvas(dst)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(
            src,
            Rect(0, 0, src.width, src.height),
            Rect(0, 0, width, height),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        dst.compressToJpeg(quality)
    } finally {
        dst.recycle()
    }
}

private fun Bitmap.compressToJpeg(quality: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    return if (compress(Bitmap.CompressFormat.JPEG, quality, out)) out.toByteArray() else null
}
