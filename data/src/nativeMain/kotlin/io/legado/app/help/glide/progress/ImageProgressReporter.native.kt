package io.legado.app.help.glide.progress

import io.legado.app.help.http.DownloadProgressRegistry

actual fun reportImageProgress(
    url: String,
    bytesRead: Long,
    totalBytes: Long,
    isComplete: Boolean
) = DownloadProgressRegistry.notify(url, bytesRead, totalBytes.takeIf { it > 0 })
