package io.legado.app.help.storage

import io.legado.app.constant.AppLog
import io.legado.app.help.config.LocalConfigKeys
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.ThemeConfigProviders
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile

/** 备份 zip 文件名 (含可选设备名后缀), 本地与云端清理都只认这一族。 */
val backupZipFileNameRegex =
    Regex("""^backup\d{4}-\d{2}-\d{2}(?:-.+)?\.zip$""", RegexOption.IGNORE_CASE)

private val backupZipSuffixRegex =
    Regex("""^backup\d{4}-\d{2}-\d{2}(?:-(.+))?\.zip$""", RegexOption.IGNORE_CASE)

/** 备份文件名的设备后缀 (`backup{日期}-{后缀}.zip`); 无后缀返回 null。 */
fun backupDeviceSuffix(name: String): String? =
    backupZipSuffixRegex.matchEntire(name)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

/**
 * 从备份文件名集合中挑出 [keepFileName] 同设备后缀组的保留项: 本次刚写入的 [keepFileName] 必留,
 * 同组其余按文件名倒序补足 [maxCount] 份。其他设备后缀的备份不参与也不因此被淘汰。
 */
fun backupKeepNames(
    names: List<String>,
    keepFileName: String,
    maxCount: Int,
): Set<String> {
    val suffix = backupDeviceSuffix(keepFileName)
    val keep = LinkedHashSet<String>()
    keep.add(keepFileName)
    for (name in (names + keepFileName).distinct().filter {
        backupZipFileNameRegex.matches(it) && backupDeviceSuffix(it) == suffix
    }.sortedDescending()) {
        if (keep.size >= maxCount) break
        keep.add(name)
    }
    return keep
}

/**
 * 同设备后缀组内应被淘汰的旧备份文件名: 仅非目录、符合备份命名且与 [keepFileName] 同后缀组,
 * 保留 [keepFileName] 及同组按名称倒序前 [maxCount] 份; 其他设备后缀的文件不会出现在结果中。
 */
fun backupExpiredNames(
    entries: List<Pair<String, Boolean>>,
    keepFileName: String,
    maxCount: Int,
): Set<String> {
    if (maxCount <= 0) return emptySet()
    val suffix = backupDeviceSuffix(keepFileName)
    val names = entries.filter { (name, isDir) ->
        !isDir && backupZipFileNameRegex.matches(name)
    }.map { it.first }
    val keep = backupKeepNames(names, keepFileName, maxCount)
    return names.filterTo(LinkedHashSet()) { it !in keep && backupDeviceSuffix(it) == suffix }
}

/** 普通路径目录旧备份清理: 过滤子目录后按设备后缀分组淘汰同组过期备份; 失败仅记日志不阻断备份。 */
fun pruneLocalBackupsInDir(backupDir: String, maxCount: Int, keepFileName: String) {
    if (maxCount <= 0) return
    try {
        val paths = BackupFileOps.listFiles(backupDir) ?: return
        val byName = paths.associateBy { it.substringAfterLast(BackupFileOps.separator) }
        val expired = backupExpiredNames(
            byName.map { (name, path) -> name to (BackupFileOps.listFiles(path) != null) },
            keepFileName,
            maxCount,
        )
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
 * LocalConfig.lastBackup、背景图上传 WebDav) 通过本接口回调宿主。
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
     * 同一次目录句柄/授权租约内按设备后缀清理旧备份 (清理失败记日志不使备份失败)。
     *
     * @param destination 用户选定的书籍保存位置
     * @param subDir 保存位置下承载备份的子目录名 ([io.legado.app.constant.BOOK_BACKUP_DIR_NAME]);
     *   SAF 树引用端在树内建出同名子目录, 普通路径端由 [BackupFileOps.copyFile] 建父目录
     * @param maxBackupCount 同设备后缀组保留份数, <= 0 表示不清理
     * @return true 表示宿主已处理 (app 端 content:// 走 SAF, native 端走目录授权), false 走默认文件复制与清理
     */
    fun copyBackupTo(
        zipFilePath: String,
        destination: String,
        fileName: String,
        subDir: String,
        maxBackupCount: Int = 0,
    ): Boolean = false

    /** 备份收尾 (app 端: 上传阅读背景图到 WebDav)。 */
    suspend fun onBackupFinished(uploadToWebDav: Boolean) {}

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
