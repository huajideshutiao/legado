package io.legado.app.help.compress

import io.legado.app.help.storage.NativeZipCodec

internal actual fun gzipCompress(bytes: ByteArray): ByteArray =
    NativeZipCodec.gzipCompress(bytes)
