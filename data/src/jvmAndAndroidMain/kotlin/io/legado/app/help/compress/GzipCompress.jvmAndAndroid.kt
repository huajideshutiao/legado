package io.legado.app.help.compress

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

internal actual fun gzipCompress(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}
