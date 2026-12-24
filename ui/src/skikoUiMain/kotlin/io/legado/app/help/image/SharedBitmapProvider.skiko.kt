package io.legado.app.help.image

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.use
import kotlin.math.max
import kotlin.math.min

internal actual fun ImageBitmap.encodeToJpeg(quality: Int, maxDim: Int): ByteArray? =
    Image.makeFromBitmap(asSkiaBitmap()).use { image ->
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val scale = if (maxDim > 0) min(1f, maxDim.toFloat() / max(width, height)) else 1f
        val outWidth = (width * scale).toInt().coerceAtLeast(1)
        val outHeight = (height * scale).toInt().coerceAtLeast(1)
        Surface.makeRasterN32Premul(outWidth, outHeight).use { surface ->
            surface.canvas.clear(Color.WHITE)
            surface.canvas.drawImageRect(
                image,
                Rect(0f, 0f, width.toFloat(), height.toFloat()),
                Rect(0f, 0f, outWidth.toFloat(), outHeight.toFloat()),
                SamplingMode.DEFAULT,
                null,
                true,
            )
            surface.makeImageSnapshot().use { snapshot ->
                snapshot.encodeToData(EncodedImageFormat.JPEG, quality)?.use { it.bytes }
            }
        }
    }
