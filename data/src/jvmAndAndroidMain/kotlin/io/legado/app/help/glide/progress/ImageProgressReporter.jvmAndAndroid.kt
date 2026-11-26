package io.legado.app.help.glide.progress

actual fun reportImageProgress(
    url: String,
    bytesRead: Long,
    totalBytes: Long,
    isComplete: Boolean
) = ProgressManager.LISTENER.onProgress(url, bytesRead, totalBytes, isComplete)
