package io.legado.app.lib.permission

import android.util.Base64
import io.legado.app.App
import java.io.File

/** 保存用户配置与备份之外的一次性权限请求标记。 */
internal object PermissionRequestOnceStore {

    private const val DIRECTORY = "permission-request-once"

    fun hasRequested(key: String): Boolean = markerFile(key).exists()

    fun markRequested(key: String) {
        val marker = markerFile(key)
        marker.parentFile?.mkdirs()
        marker.createNewFile()
    }

    private fun markerFile(key: String): File {
        val name = Base64.encodeToString(
            key.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        return File(File(App.instance.noBackupFilesDir, DIRECTORY), "$name.once")
    }
}
