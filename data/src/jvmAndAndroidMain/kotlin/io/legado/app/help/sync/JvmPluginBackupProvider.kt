package io.legado.app.help.sync

import android.content.Context
import android.content.SharedPreferences
import io.legado.app.help.extension.MangaExtensionHostProviders
import io.legado.app.help.extension.MangaExtensionManager
import io.legado.app.model.tvbox.TvBoxManager
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File

/**
 * [PluginBackupProvider] 的 JVM+Android 实现: apk 经 [io.legado.app.help.extension.MangaExtensionHost],
 * 插件自身设置走两端同契约的 `source_<id>` 偏好 (Android 真实 SharedPreferences / 桌面 stub),
 * 按偏好文件枚举不依赖扩展装载状态; TVBox 文件落 filesDir/tvbox。
 *
 * @param prefDir 偏好文件目录: Android = dataDir/shared_prefs (source_<id>.xml), 桌面 = filesDir
 *   (shared-prefs-source_<id>-<摘要>.json)
 */
class JvmPluginBackupProvider(
    private val context: Context,
    private val prefDir: File,
) : PluginBackupProvider {

    private val host get() = checkNotNull(MangaExtensionHostProviders.getOrNull()) { "扩展宿主未注册" }

    override suspend fun installedApks(): List<InstalledApk> {
        awaitRegistry()
        val installed = MangaExtensionManager.loadedExtensions.value.values +
            MangaExtensionManager.notLoadedExtensions.value.values
        return installed.map { InstalledApk(it.pkgName, host.apkPathOf(it.pkgName)) }.sortedBy { it.pkgName }
    }

    override fun apkPathOf(pkgName: String): String = host.apkPathOf(pkgName)

    override suspend fun installApk(path: String): Boolean = host.installApk(path)

    override suspend fun readExtensionPrefs(): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (id in sourcePrefIds()) {
            val entries = prefsOf(id).snapshotJson()
            if (entries.isNotEmpty()) result[id.toString()] = entries.toString()
        }
        return result
    }

    /** 同步写盘 (commit): 写完立即按文件枚举的快照须能看到刚建的偏好文件。 */
    override suspend fun writeExtensionPrefs(prefs: Map<String, String>, clearMissing: Boolean) {
        for ((sourceId, json) in prefs) {
            val entries = syncJson.parseToJsonElement(json) as? JsonObject
                ?: throw IllegalArgumentException("插件设置格式无效: $sourceId")
            val editor = prefsOf(sourceId.toLong()).edit().clear()
            entries.forEach { (key, value) -> editor.putEntry(key, value.jsonObject) }
            check(editor.commit()) { "插件设置写入失败: $sourceId" }
        }
        if (!clearMissing) return
        for (id in sourcePrefIds()) {
            if (id.toString() !in prefs) check(prefsOf(id).edit().clear().commit()) { "插件设置清空失败: $id" }
        }
    }

    override fun tvBoxFile(name: String): String = File(TvBoxManager.tvBoxDir(), name).path

    /** 注册表未装载时先装载 (冷启动竞态下避免把"还没装载"当成"没有扩展")。 */
    private suspend fun awaitRegistry() {
        MangaExtensionManager.init()
        MangaExtensionManager.awaitInitialized()
    }

    private fun sourcePrefIds(): List<Long> =
        prefDir.listFiles()?.mapNotNull { SOURCE_PREF_FILE.matchEntire(it.name)?.groupValues?.get(1)?.toLongOrNull() }
            ?.sorted().orEmpty()

    private fun prefsOf(sourceId: Long): SharedPreferences =
        context.getSharedPreferences("source_$sourceId", Context.MODE_PRIVATE)

    private fun SharedPreferences.snapshotJson(): JsonObject = buildJsonObject {
        getAll().toSortedMap().forEach { (key, value) -> put(key, prefEntry(value)) }
    }

    private fun prefEntry(value: Any?): JsonObject = buildJsonObject {
        when (value) {
            is String -> { put("t", "s"); put("v", value) }
            is Boolean -> { put("t", "b"); put("v", value) }
            is Int -> { put("t", "i"); put("v", value) }
            is Long -> { put("t", "l"); put("v", value) }
            is Float -> { put("t", "f"); put("v", value.toDouble()) }
            is Set<*> -> { put("t", "ss"); put("v", JsonArray(value.map { JsonPrimitive(it.toString()) })) }
            else -> Unit
        }
    }

    private fun SharedPreferences.Editor.putEntry(key: String, entry: JsonObject): SharedPreferences.Editor {
        val value = entry.getValue("v")
        return when (entry.getValue("t").jsonPrimitive.content) {
            "s" -> putString(key, value.jsonPrimitive.content)
            "b" -> putBoolean(key, value.jsonPrimitive.boolean)
            "i" -> putInt(key, value.jsonPrimitive.int)
            "l" -> putLong(key, value.jsonPrimitive.long)
            "f" -> putFloat(key, value.jsonPrimitive.float)
            "ss" -> putStringSet(key, value.jsonArray.map { it.jsonPrimitive.content }.toSet())
            else -> throw IllegalArgumentException("未知插件设置类型")
        }
    }

    private companion object {
        val SOURCE_PREF_FILE = Regex("""^(?:shared-prefs-)?source_(\d+)(?:-[0-9a-f]+\.json|\.xml)$""")
    }
}
