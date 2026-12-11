package io.legado.app.ui.root

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter

/** QR 内容编码复用宿主既有 ZXing core。 */
internal actual fun catVodQrEncoder(): ((String) -> CatVodQrMatrix)? = ::encodeCatVodQrMatrix

private fun encodeCatVodQrMatrix(content: String): CatVodQrMatrix {
    val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4)
    val matrix = MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
    val modules = BooleanArray(matrix.width * matrix.height)
    for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
        modules[y * matrix.width + x] = matrix.get(x, y)
    }
    return CatVodQrMatrix(matrix.width, matrix.height, modules)
}
