package io.legado.app.help.storage

import io.legado.app.constant.AppLog
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.config.LocalConfigKeys
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.ThemeConfigProviders
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile

internal fun isBackupZipName(name: String): Boolean =
    name.startsWith("backup", ignoreCase = true) && name.endsWith(".zip", ignoreCase = true)

/**
 * 挑出应淘汰的备份 zip 文件名: 只统计 `backup*.zip` 文件, 不按后缀或日期分组,
 * 保留本次写入的 [keepFileName] 并按修改时间从新到旧补足到 [maxCount] 份, 其余返回为淘汰项。
 */
fun backupExpiredNames(
    files: List<Pair<String, Long>>,
    maxCount: Int,
    keepFileName: String,
): Set<String> {
    if (maxCount <= 0) return emptySet()
    val backups = files.filter { isBackupZipName(it.first) }
        .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenByDescending { it.first })
    val keep = LinkedHashSet<String>()
    if (backups.any { it.first == keepFileName }) keep.add(keepFileName)
    for ((name) in backups) {
        if (keep.size >= maxCount) break
        keep.add(name)
    }
    return backups.mapNotNullTo(LinkedHashSet()) { (name) -> name.takeIf { it !in keep } }
}

fun pruneLocalBackupsInDir(backupDir: String, maxCount: Int, keepFileName: String) {
    if (maxCount <= 0) return
    try {
        val paths = BackupFileOps.listFiles(backupDir) ?: return
        val byName = paths.associateBy { it.substringAfterLast(BackupFileOps.separator) }
        val files = byName.entries.mapNotNull { (name, path) ->
            if (BackupFileOps.listFiles(path) != null) null
            else name to FileUtilsCommon.lastModified(path)
        }
        val expired = backupExpiredNames(files, maxCount, keepFileName)
        expired.forEach { name -> byName[name]?.let { BackupFileOps.delete(it) } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        AppLog.put("清理旧本地备份失败\n${e.message}", e)
    }
}

/**
 * 备份/恢复流程中平台专属环节的注入点。
 *
 * [BackupShared] / [RestoreShared] 承载全部纯逻辑, 只有 Android 独占的段
 * (SAF content:// 读写、config.xml 旧格式解析、恢复后图标/日夜间刷新、
 * LocalConfig.lastBackup) 通过本接口回调宿主。
 * 所有方法都有默认实现, 桌面/iOS/鸿蒙不注册即可跑通。
 */
interface BackupRestoreHook {

    /** 获取上次备份时间戳 (毫秒)。未记录时默认 0L。 */
    fun getLastBackup(): Long =
        PreferenceProviders.get().getLong(LocalConfigKeys.lastBackup, 0L)

    /** 更新上次备份时间戳 (毫秒)。 */
    fun setLastBackup(time: Long) {
        PreferenceProviders.get().putLong(LocalConfigKeys.lastBackup, time)
    }

    /** 备份开始 (app 端: LocalConfig.lastBackup = now)。 */
    fun onBackupStart() {}

    /**
     * 把备份 zip 复制到用户指定目录下的产物子目录; [maxBackupCount] > 0 时在写入成功后的
     * 同一次目录句柄/授权租约内按保留份数清理旧备份 (清理失败记日志不使备份失败)。
     *
     * @param destination 用户选定的书籍保存位置
     * @param subDir 保存位置下承载备份的子目录名 ([io.legado.app.constant.BOOK_BACKUP_DIR_NAME]);
     *   SAF 树引用端在树内建出同名子目录, 普通路径端由 [BackupFileOps.copyFile] 建父目录
     * @param maxBackupCount 最多保留份数, <= 0 表示不清理 (为 0 时上游不会发起备份)
     * @return true 表示宿主已处理 (app 端 content:// 走 SAF, native 端走目录授权), false 走默认文件复制与清理
     */
    fun copyBackupTo(
        zipFilePath: String,
        destination: String,
        fileName: String,
        subDir: String,
        maxBackupCount: Int = -1,
    ): Boolean = false

    /**
     * 解压备份 zip 到目录。
     *
     * @return true 表示宿主已处理 (app 端 content:// 走 FileDoc 输入流), false 走 [BackupFileOps.unZipToPath]
     */
    fun unZipBackup(zipPath: String, destDir: String): Boolean = false

    /** 本地 zip 恢复完成 (app 端: LocalConfig.lastBackup = now)。 */
    fun onRestoreFromZipFinished() {}

    /** config.json 不存在时读旧版 config.xml (app 端: XmlPullParser)。 */
    fun readLegacyConfig(dirPath: String): Map<String, Any?>? = null

    /** themeConfig.json 覆盖落盘后重载内存列表 (app 端: ThemeConfig.upConfig())。 */
    fun onThemeConfigRestored() {
        ThemeConfigProviders.get().upConfig()
    }

    /** 按当前莫奈跟随开关同步壁纸监听与派生色层（不触发完整 ZIP 恢复收尾或主题重算）。 */
    suspend fun onMonetFollowChanged() {}

    /** 图片原图实际变更后回调 ([paths] 为成功变更的绝对路径集合; 默认空实现)。 */
    suspend fun onImagesChanged(paths: Set<String>) {}

    /** 扩展 apk / TVBox 配置落盘后回调 (app/desktop: 重载扩展注册表与 TVBox 配置; 默认空实现)。 */
    suspend fun onPluginsChanged() {}

    /** 恢复完成后的 UI 钩子 (app 端: toast + LauncherIconHelp.changeIcon + ThemeConfig.applyDayNight)。 */
    suspend fun onRestoreFinished() {}
}

/** 默认实现 (无平台副作用), 宿主未注册时使用。 */
private object DefaultBackupRestoreHook : BackupRestoreHook

/** [BackupRestoreHook] 容器, 宿主启动早期注册一次。 */
object BackupRestoreHooks {

    @Volatile
    private var impl: BackupRestoreHook? = null

    fun register(hook: BackupRestoreHook) {
        impl = hook
    }

    fun get(): BackupRestoreHook = impl ?: DefaultBackupRestoreHook
}
