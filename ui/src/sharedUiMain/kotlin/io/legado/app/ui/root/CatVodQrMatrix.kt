package io.legado.app.ui.root

/** ZXing BitMatrix 是 JVM/Android 实现细节；shared UI 仅持有模块布尔值。 */
data class CatVodQrMatrix(val width: Int, val height: Int, val modules: BooleanArray)

/** Android/Desktop 由平台返回编码器；native 无 CatVod UI 入口，返回 null。 */
internal expect fun catVodQrEncoder(): ((String) -> CatVodQrMatrix)?
