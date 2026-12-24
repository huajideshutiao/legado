package io.legado.app.help.image

import androidx.compose.ui.graphics.ImageBitmap
import io.legado.app.help.writeBytesAtomically
import io.legado.app.model.fileBook.BitmapProvider
import io.legado.app.utils.File
import io.legado.app.utils.InputStream
import io.legado.app.utils.readAllAndClose
import kotlin.coroutines.cancellation.CancellationException

private const val COVER_MAX_DIM = 2048

object SharedBitmapProvider : BitmapProvider {

    override fun decodeStreamAndCompressToJpeg(
        input: InputStream,
        outFile: File,
        quality: Int
    ): Boolean = decodeBytesAndCompressToJpeg(input.readAllAndClose(), outFile, quality)

    override fun decodeBytesAndCompressToJpeg(
        bytes: ByteArray,
        outFile: File,
        quality: Int
    ): Boolean {
        val jpeg = bytes.toCoverJpeg(quality.coerceIn(0, 100)) ?: return false
        check(writeBytesAtomically(outFile.path, jpeg)) {
            "整份写入失败, 目标保持原内容: ${outFile.path}"
        }
        return true
    }

    private fun ByteArray.toCoverJpeg(quality: Int): ByteArray? = try {
        if (isEmpty()) {
            null
        } else {
            val bitmap = decodeBytesSampled(this, COVER_MAX_DIM) ?: decodeSvgFallback(this, COVER_MAX_DIM)
            bitmap?.encodeToJpeg(quality, COVER_MAX_DIM)?.takeIf { it.isNotEmpty() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

internal expect fun ImageBitmap.encodeToJpeg(quality: Int, maxDim: Int): ByteArray?
