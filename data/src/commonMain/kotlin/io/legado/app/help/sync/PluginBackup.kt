package io.legado.app.help.sync

import kotlin.concurrent.Volatile

data class InstalledApk(val pkgName: String, val path: String)

/**
 * 扩展与 TVBox 的备份/云同步平台面 (iOS/鸿蒙无宿主, 未注册即跳过相关项)。
 * 实现由 app/desktop 启动序列经 [PluginBackupProviders.register] 注册。
 */
interface PluginBackupProvider {

    /** 已装扩展 apk (等注册表装载完成后枚举)。 */
    suspend fun installedApks(): List<InstalledApk>

    /** 已装扩展 [pkgName] 的生效 apk 路径 (本机未装时为私有形态的落盘路径)。 */
    fun apkPathOf(pkgName: String): String

    /**
     * 校验并落盘一份已下载的 apk (覆盖校验同安装流程, 不逐包重扫, 由调用方收尾一次重载);
     * 本机版本更高 / 签名不符 / 无法解析的包记 AppLog 不落盘, 返回 false。
     */
    suspend fun installApk(path: String): Boolean

    /** 插件自身设置快照: sourceId → {key: value} JSON (值带类型标签, 键有序); 按偏好文件枚举, 不依赖装载状态。 */
    suspend fun readExtensionPrefs(): Map<String, String>

    /** 按快照逐源整份写入; 快照里没有的源在 [clearMissing] 时清空。 */
    suspend fun writeExtensionPrefs(prefs: Map<String, String>, clearMissing: Boolean)

    /** TVBox 文件 [name] 的本地路径 (filesDir/tvbox/<name>)。 */
    fun tvBoxFile(name: String): String
}

/** TVBox 随备份/同步进出的文件 (jar 与 Node bundle 不存, 恢复后首次使用重新拉取)。 */
val TVBOX_BACKUP_FILES = listOf("config.json", "config_url.txt", "sites.json", "sources.json")

object PluginBackupProviders {
    @Volatile
    private var impl: PluginBackupProvider? = null

    fun register(impl: PluginBackupProvider) {
        this.impl = impl
    }

    fun get(): PluginBackupProvider? = impl
}
