package io.legado.app.help.storage

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import io.legado.app.App
import io.legado.app.constant.AppLog
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.extension.MangaExtensionManager
import io.legado.app.help.image.invalidateGalleryImages
import io.legado.app.help.storage.BackupRestoreHook
import io.legado.app.help.storage.BackupRestoreHooks
import io.legado.app.lib.theme.MonetColorExtract
import io.legado.app.model.BookCover
import io.legado.app.model.tvbox.TvBoxManager
import io.legado.app.ui.book.tvbox.TvBoxServiceProviders
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.FileDoc
import io.legado.app.utils.copyToDocumentAtomically
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.delete
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.list
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream

/**
 * 备份 (app 端薄壳)。
 *
 * 条目收集 / 序列化 / zip 打包全部在 [BackupShared], 本 object 只留 Android 专属段:
 * autoBack 调度 + SAF(content://) 复制 + LocalConfig.lastBackup,
 * 经 [AndroidBackupRestoreHook] 注入 shared, 保证与桌面/iOS 走同一条核心路径。
 */
object Backup {

    /** 兼容保留路径标识 (filesDir/backup), 与 [BackupShared.backupPath] 同值；新备份不再使用此工作目录。 */
    val backupPath: String get() = BackupShared.backupPath

    /** 兼容保留临时路径标识, 与 [BackupShared.zipFilePath] 同值；备份临时 zip 已不再写入此处。 */
    val zipFilePath: String get() = BackupShared.zipFilePath

    /**
     * 本地自动备份 (有本地保存位置且距上次备份超过一天时触发)。
     */
    @Suppress("UNUSED_PARAMETER")
    fun autoBack(context: Context) {
        BackupShared.autoBack()
    }

    fun clearCache() {
        BackupShared.clearCache()
    }

    /**
     * 复制备份 zip 到 SAF 目录 (content scheme 专用) 下的 [subDir] 子目录 (不存在则建)。
     *
     * 目标名上已有同名旧文档时由 [copyToDocumentAtomically] 先把它挪成契约过渡件, 就位成功后删
     * 过渡件, 失败则改回目标名 —— 不会旧件已清而新件没写成。备份包含图集与封面, zip 体积
     * 可能很大, 按流写, 不整份读进内存; 写不成时抛异常 (调用方按失败上报), 提供方不做同目录就位
     * 时由该入口按既有回落直写 (目标名上可能出现半截)。
     */
    @Throws(Exception::class)
    fun copyBackup(
        srcZipPath: String,
        uri: Uri,
        fileName: String,
        subDir: String,
        maxBackupCount: Int = -1,
    ) {
        val treeDoc = FileDoc.fromDir(uri)
        // SAF 树引用不能拼路径: 子目录在树内建出 (提供方拒绝建目录时如实报失败)
        val targetDir = try {
            treeDoc.createFolderIfNotExist(subDir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw NoStackTraceException(syncGetString("backup_create_dir_failed", subDir))
        }
        FileInputStream(srcZipPath).use { inputS ->
            if (!copyToDocumentAtomically(App.instance, targetDir.uri, fileName, inputS)) {
                throw NoStackTraceException(syncGetString("backup_write_failed", fileName))
            }
        }
        if (maxBackupCount > 0) {
            try {
                val docs = targetDir.list()?.filter { !it.isDir } ?: return
                val expired = backupExpiredNames(
                    docs.map { it.name to it.lastModified },
                    maxBackupCount,
                    fileName,
                )
                docs.forEach { doc ->
                    if (doc.name in expired) doc.delete()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("清理旧本地备份失败\n${e.message}", e)
            }
        }
    }
}

/**
 * 备份/恢复流程中 Android 专属环节的实现, 由 App 启动早期注册到 [BackupRestoreHooks]。
 */
object AndroidBackupRestoreHook : BackupRestoreHook {

    override fun getLastBackup(): Long = LocalConfig.lastBackup

    override fun setLastBackup(time: Long) {
        LocalConfig.lastBackup = time
    }

    override fun onBackupStart() {
        LocalConfig.lastBackup = System.currentTimeMillis()
    }

    /** content:// 目录走 SAF 复制与同目录旧备份清理; 普通路径交回 shared 默认实现。 */
    override fun copyBackupTo(
        zipFilePath: String,
        destination: String,
        fileName: String,
        subDir: String,
        maxBackupCount: Int,
    ): Boolean {
        if (!destination.isContentScheme()) return false
        Backup.copyBackup(zipFilePath, destination.toUri(), fileName, subDir, maxBackupCount)
        return true
    }

    override fun unZipBackup(zipPath: String, destDir: String): Boolean =
        Restore.unZipBackup(zipPath, destDir)

    override fun onRestoreFromZipFinished() {
        LocalConfig.lastBackup = System.currentTimeMillis()
    }

    override fun readLegacyConfig(dirPath: String): Map<String, Any?>? =
        Restore.readLegacyConfigXml(dirPath)

    override fun onThemeConfigRestored() {
        Restore.upThemeConfig()
    }

    override suspend fun onMonetFollowChanged() {
        withContext(Dispatchers.Main) {
            MonetColorExtract.syncFollowAfterRestore(App.instance)
        }
    }

    override suspend fun onImagesChanged(paths: Set<String>) {
        invalidateGalleryImages(paths) { BookCover.evictDrawableCache() }
    }

    /** 扩展 apk / TVBox 配置已落盘: 偏好与文件都是新值, 重载扩展注册表与 TVBox 配置。 */
    override suspend fun onPluginsChanged() {
        MangaExtensionManager.onRestoreFinished()
        TvBoxManager.reloadPersisted()
        TvBoxServiceProviders.getOrNull()?.reloadSources()
    }

    override suspend fun onRestoreFinished() {
        // 偏好已被恢复覆盖, 扩展仓库/信任/启用表等内存态随之重载; 莫奈跟随开关也已被覆盖:
        // 同轮把进程内监听注册态与派生色层对齐到新 pref (派生色层不随备份, 恢复后按本机壁纸重建)
        onPluginsChanged()
        onMonetFollowChanged()
        Restore.onRestoreFinished()
    }
}

/** 宿主启动早期注册一次 (任何备份/恢复之前)。 */
fun registerAndroidBackupRestoreHook() {
    BackupRestoreHooks.register(AndroidBackupRestoreHook)
}
