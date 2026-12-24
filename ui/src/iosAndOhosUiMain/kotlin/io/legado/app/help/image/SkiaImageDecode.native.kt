package io.legado.app.help.image

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlin.coroutines.cancellation.CancellationException
import org.jetbrains.skia.Color
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.use
import org.jetbrains.skia.svg.SVGDOM
import org.jetbrains.skia.svg.SVGLengthContext

/** iOS/鸿蒙共用的 Skia 栅格解码：转换结果独立持有像素，源 Image 在 use 内关闭。 */
internal fun decodeSkiaImageBitmap(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return try {
        Image.makeFromEncoded(bytes).use { image ->
            image.toComposeImageBitmap()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

/** iOS/鸿蒙共用的 Skia SVG 兜底渲染：自有 Data/SVGDOM/root/Surface/snapshot 在 use 内关闭。 */
internal fun decodeSkiaSvgBitmap(bytes: ByteArray, maxDim: Int): ImageBitmap? {
    return try {
        Data.makeFromBytes(bytes).use { data ->
            SVGDOM(data).use { dom ->
                val intrinsic = dom.root?.use { root ->
                    root.getIntrinsicSize(SVGLengthContext(2048f, 2048f, 90f))
                } ?: return null
                val srcW = intrinsic.x
                val srcH = intrinsic.y
                if (srcW <= 0f || srcH <= 0f) return null
                val target = if (maxDim > 0) maxDim else 2048
                val ratio = minOf(1f, target.toFloat() / maxOf(srcW, srcH))
                val w = (srcW * ratio).toInt().coerceAtLeast(1)
                val h = (srcH * ratio).toInt().coerceAtLeast(1)
                dom.setContainerSize(w.toFloat(), h.toFloat())
                Surface.makeRasterN32Premul(w, h).use { surface ->
                    surface.canvas.clear(Color.TRANSPARENT)
                    dom.render(surface.canvas)
                    surface.makeImageSnapshot().use { snapshot ->
                        snapshot.toComposeImageBitmap()
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
