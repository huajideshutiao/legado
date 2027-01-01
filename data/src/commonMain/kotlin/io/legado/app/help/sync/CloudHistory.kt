package io.legado.app.help.sync

import io.legado.app.help.AppWebDavShared
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.help.storage.RestoreMode
import io.legado.app.help.storage.RestoreShared
import io.legado.app.help.storage.isBackupZipName
import io.legado.app.help.storage.newWorkDir
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.AlphanumComparator
import kotlinx.coroutines.withContext

object CloudHistory {

    suspend fun list(): List<String> = withContext(IoDispatcher) {
        AppWebDavShared.checkAuthorization()
        syncWebDav(AppWebDavShared.rootWebDavUrl).listFiles()
            .filter { !it.isDir && isArchiveFileName(it.displayName) }
            .sortedWith { a, b ->
                if (a.lastModify > 0 && b.lastModify > 0 && a.lastModify != b.lastModify) {
                    b.lastModify.compareTo(a.lastModify)
                } else {
                    AlphanumComparator.compare(b.displayName, a.displayName)
                }
            }
            .map { it.displayName }
    }

    suspend fun restore(name: String, mode: RestoreMode): Unit = withContext(IoDispatcher) {
        val relativeName = checkedRelativeName(name)
        AppWebDavShared.checkAuthorization()
        val zipDav = syncWebDav(AppWebDavShared.rootWebDavUrl + relativeName)
        if (!zipDav.exists()) {
            throw WebDavException(syncGetString("cloud_history_not_found", name))
        }
        val sep = BackupFileOps.separator
        val workDir = newWorkDir("cloud-history-restore-")
        val zipPath = workDir + sep + relativeName
        try {
            zipDav.downloadTo(zipPath, replaceExisting = true)
            RestoreShared.restoreFromZip(zipPath, mode)
        } finally {
            BackupFileOps.delete(workDir)
        }
    }

    private fun checkedRelativeName(name: String): String {
        require(isArchiveFileName(name)) {
            syncGetString("cloud_history_invalid_path", name)
        }
        return name
    }

    private fun isArchiveFileName(fileName: String): Boolean =
        isBackupZipName(fileName) &&
            fileName.none { it == '/' || it == '\\' || it == '?' || it == '#' || it == '%' }
}
