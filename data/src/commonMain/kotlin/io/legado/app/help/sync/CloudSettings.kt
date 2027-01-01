package io.legado.app.help.sync

import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Server
import io.legado.app.data.readSnapshot
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.DirectLinkUploadRule
import io.legado.app.help.DirectLinkUploadStoreProviders
import io.legado.app.help.HomeTabHelpShared
import io.legado.app.help.PinnedExploreHelp
import io.legado.app.help.config.PreferenceProvider
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.ReadBookConfigProviders
import io.legado.app.help.config.ReadStyleConfig
import io.legado.app.help.config.ThemeConfigData
import io.legado.app.help.config.ThemeConfigProviders
import io.legado.app.help.config.preferenceInteger
import io.legado.app.help.config.preferenceValue
import io.legado.app.help.config.putPrefByType
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.storage.BackupAES
import io.legado.app.help.storage.BackupConfigShared
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.help.storage.BackupRestoreHooks
import io.legado.app.help.storage.BackupShared
import io.legado.app.help.storage.FilesJsonStore
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.postEvent
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.longOrNull

@Serializable
private data class WebDavSyncGroup(
    val url: String,
    val dir: String,
    val account: String,
    val password: String,
) {
    override fun toString(): String = "WebDavSyncGroup(redacted)"
}

private val UPLOAD_RULE_EMPTY = JsonPrimitive("null")

private val SETTINGS_FILES = listOf(
    HomeTabHelpShared.PREF_KEY to HomeTabHelpShared.FILE_NAME,
    PinnedExploreHelp.PREF_KEY to PinnedExploreHelp.FILE_NAME,
)

private val BOTTOM_BAR_PREF_KEYS = setOf(
    PreferKey.bottomNavItemOrder, PreferKey.showHome, PreferKey.showDiscovery,
    PreferKey.bottomBarHeight, PreferKey.bottomBarIconSize, PreferKey.bottomBarLabelMode,
)

private val THEME_BACKGROUND_KEYS = setOf(
    PreferKey.bgImage, PreferKey.bgImageN,
    PreferKey.bgImageBlurring, PreferKey.bgImageNBlurring,
)

private val WEB_DAV_CONN_KEYS = setOf(
    PreferKey.webDavUrl, PreferKey.webDavDir, PreferKey.webDavAccount, PreferKey.webDavPassword,
)

// 自动同步开关与备份保留策略只随手动 ZIP, 不进云同步
private val ZIP_ONLY_PREF_KEYS = setOf(
    PreferKey.syncBookProgress, PreferKey.syncBookProgressPlus, PreferKey.syncWebDavBooks,
    PreferKey.webDavMaxBackupCount,
)

private val THEME_LIST_SERIALIZER = ListSerializer(ThemeConfigData.serializer())
private val READ_LIST_SERIALIZER = ListSerializer(ReadStyleConfig.serializer())
private val SERVER_LIST_SERIALIZER = ListSerializer(Server.serializer())

internal object CloudSettings {

    suspend fun snapshot(key: String): JsonObject = withContext(IoDispatcher) {
        when (key) {
            "settings" -> settingsDoc(PreferenceProviders.get())
            "readConfig" -> {
                val cfg = ReadBookConfigProviders.get()
                JsonObject(
                    mapOf(
                        "configList" to syncJson.encodeToJsonElement(
                            READ_LIST_SERIALIZER,
                            CloudImages.exportStyles(cfg.configList),
                        ),
                        "shareConfig" to syncJson.encodeToJsonElement(
                            ReadStyleConfig.serializer(),
                            CloudImages.exportStyles(cfg.shareConfig),
                        ),
                    )
                )
            }
            "themeConfig" -> JsonObject(
                mapOf(
                    "configList" to syncJson.encodeToJsonElement(
                        THEME_LIST_SERIALIZER,
                        ThemeConfigProviders.get().getConfigList(),
                    )
                )
            )
            "servers" -> {
                val aes = BackupAES()
                val rows = AppDbProviders.get().readSnapshot { serverDao.all() }
                    .sortedWith(compareBy({ it.sortNumber }, { it.id }))
                JsonObject(
                    mapOf(
                        "servers" to JsonPrimitive(aes.encryptBase64(syncJson.encodeToString(SERVER_LIST_SERIALIZER, rows))),
                        "webDav" to webDavEntry(aes),
                    )
                )
            }
            "uploadRule" -> uploadDoc(DirectLinkUploadStoreProviders.get()?.getConfig(), BackupAES())
            else -> throw IllegalArgumentException(syncGetString("cloud_settings_unsupported_category", key))
        }
    }

    suspend fun apply(key: String, target: JsonObject, isRestore: Boolean = false): JsonObject = withContext(IoDispatcher) {
        when (key) {
            "settings" -> return@withContext applySettings(target)
            "readConfig" -> applyReadConfig(target)
            "themeConfig" -> applyThemeConfig(target)
            "servers" -> return@withContext applyServers(target, isRestore)
            "uploadRule" -> applyUploadRule(target)
            else -> throw IllegalArgumentException(syncGetString("cloud_settings_unsupported_category", key))
        }
        target
    }

    private fun settingsDoc(prefs: PreferenceProvider): JsonObject {
        val filesJson = LinkedHashMap<String, JsonElement>()
        for ((prefKey, fileName) in SETTINGS_FILES) {
            if (!BackupConfigShared.keyIsNotIgnore(prefKey)) continue
            val text = FilesJsonStore.readText(fileName)
            if (text != null) filesJson[prefKey] = JsonPrimitive(text)
        }
        return settingsDoc(CloudImages.exportSettings(filteredPrefs(prefs)), JsonObject(filesJson))
    }

    private fun settingsDoc(values: Map<String, Any>, files: JsonObject): JsonObject {
        val prefs = values.keys.sorted().associateWith { encodePrefValue(values.getValue(it)) }
        return JsonObject(mapOf("prefs" to JsonObject(prefs), "files" to files))
    }

    private fun isSyncedPreferenceKey(key: String): Boolean =
        key !in BackupConfigShared.ignoreKeys &&
            key !in WEB_DAV_CONN_KEYS &&
            key !in ZIP_ONLY_PREF_KEYS &&
            BackupConfigShared.keyIsNotIgnore(key)

    private fun filteredPrefs(prefs: PreferenceProvider): Map<String, Any> = buildMap {
        for ((key, raw) in prefs.getAll()) {
            if (!isSyncedPreferenceKey(key)) continue
            preferenceValue(key, raw)?.let { put(key, it) }
        }
    }

    private fun encodePrefValue(value: Any): JsonObject {
        val (type, jsonValue) = when (value) {
            is String -> "string" to JsonPrimitive(value)
            is Int -> "int" to JsonPrimitive(value)
            is Long -> "long" to JsonPrimitive(value)
            is Float -> "float" to JsonPrimitive(value)
            else -> "bool" to JsonPrimitive(value as Boolean)
        }
        return JsonObject(mapOf("t" to JsonPrimitive(type), "v" to jsonValue))
    }

    private fun decodePrefValue(key: String, element: JsonElement): Any {
        val obj = element as? JsonObject
        val type = (obj?.get("t") as? JsonPrimitive)?.contentOrNull
        val value = obj?.get("v") as? JsonPrimitive
        val decoded = when {
            value == null -> null
            value.isString -> value.content.takeIf { type == "string" }
            type == "int" || type == "long" -> value.longOrNull?.let { preferenceInteger(key, it) }
            type == "float" -> value.floatOrNull
            type == "bool" -> value.booleanOrNull
            else -> null
        }
        return requireNotNull(decoded) { syncGetString("cloud_settings_invalid_preference", key) }
    }

    private suspend fun applySettings(target: JsonObject): JsonObject {
        val prefsObj = target["prefs"] as? JsonObject
        val filesObj = target["files"] as? JsonObject
        require(prefsObj != null && filesObj != null && filesObj.values.all { it is JsonPrimitive && it.isString }) {
            syncGetString("cloud_settings_invalid_document")
        }
        val incoming = prefsObj.filterKeys(::isSyncedPreferenceKey).mapValues { (key, value) ->
            decodePrefValue(key, value)
        }
        val prefs = PreferenceProviders.get()
        val current = filteredPrefs(prefs)
        val bottomBarChanged = BOTTOM_BAR_PREF_KEYS.any { incoming[it] != current[it] }
        val themeBackgroundChanged = THEME_BACKGROUND_KEYS.any { incoming[it] != current[it] }
        val monetFollowChanged = incoming[PreferKey.monetWallpaperFollow] != current[PreferKey.monetWallpaperFollow]

        for (key in current.keys) {
            if (key !in incoming) prefs.remove(key)
        }
        for ((key, value) in incoming) prefs.putPrefByType(key, value)

        for ((prefKey, fileName) in SETTINGS_FILES) {
            val el = filesObj[prefKey]
            val path = FilesJsonStore.path(fileName)
            if (el is JsonPrimitive && el.isString) {
                BackupFileOps.writeText(path, el.content)
                if (prefKey == HomeTabHelpShared.PREF_KEY) HomeTabHelpShared.invalidate()
                else PinnedExploreHelp.invalidate()
            } else if (BackupFileOps.exists(path)) {
                BackupFileOps.delete(path)
            }
        }

        if (monetFollowChanged) BackupRestoreHooks.get().onMonetFollowChanged()
        postEvent(EventBus.NOTIFY_MAIN, "")
        postEvent(EventBus.BOOKSHELF_REFRESH, "")
        if (bottomBarChanged || themeBackgroundChanged) postEvent(EventBus.RECREATE, "")
        return settingsDoc(incoming, filesObj)
    }

    private fun applyReadConfig(target: JsonObject) {
        val listEl = target["configList"] as? JsonArray
            ?: throw IllegalArgumentException(syncGetString("cloud_settings_read_config_missing_list"))
        val shareEl = target["shareConfig"] as? JsonObject
            ?: throw IllegalArgumentException(syncGetString("cloud_settings_read_config_missing_share"))
        val targetList = syncJson.decodeFromJsonElement(READ_LIST_SERIALIZER, listEl)
        val targetShare = syncJson.decodeFromJsonElement(ReadStyleConfig.serializer(), shareEl)
        val cfg = ReadBookConfigProviders.get()
        if (cfg.configList != targetList || cfg.shareConfig != targetShare) {
            cfg.replaceStylesSync(targetList, targetShare)
            postEvent(EventBus.NOTIFY_MAIN, "")
            postEvent(EventBus.BOOKSHELF_REFRESH, "")
        }
    }

    private suspend fun applyThemeConfig(target: JsonObject) {
        val listEl = target["configList"] as? JsonArray
            ?: throw IllegalArgumentException(syncGetString("cloud_settings_theme_missing_list"))
        val targetList = syncJson.decodeFromJsonElement(THEME_LIST_SERIALIZER, listEl)
        val themeProvider = ThemeConfigProviders.get()
        val listJson = syncJson.encodeToJsonElement(THEME_LIST_SERIALIZER, targetList)
        if (themeProvider.getConfigList() != targetList) {
            val path = FilesJsonStore.path(BackupShared.THEME_CONFIG_FILE_NAME)
            BackupFileOps.writeText(path, listJson.toString())
            themeProvider.upConfig()
            themeProvider.applyThemeMode()
            postEvent(EventBus.NOTIFY_MAIN, "")
        }
    }

    private fun webDavEntry(aes: BackupAES): JsonPrimitive {
        val group = AppWebDavShared.withConfigBatch { readWebDavGroup(PreferenceProviders.get()) }
        return JsonPrimitive(aes.encryptBase64(syncJson.encodeToString(WebDavSyncGroup.serializer(), group)))
    }

    private suspend fun applyServers(target: JsonObject, isRestore: Boolean): JsonObject {
        val aes = BackupAES()
        val serversCipher = (target["servers"] as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException(syncGetString("cloud_settings_servers_missing"))
        val webDavCipher = (target["webDav"] as? JsonPrimitive)?.contentOrNull
        val targetServers = syncJson.decodeFromString(SERVER_LIST_SERIALIZER, aes.decryptStr(serversCipher))
        require(targetServers.map { it.id }.toSet().size == targetServers.size) {
            syncGetString("cloud_settings_servers_duplicate_id")
        }
        val group = webDavCipher?.let { cipher ->
            syncJson.decodeFromString(WebDavSyncGroup.serializer(), aes.decryptStr(cipher))
        }

        val db = AppDbProviders.get()
        db.runInTransactionSuspending {
            db.serverDao.clear()
            if (targetServers.isNotEmpty()) db.serverDao.insert(*targetServers.toTypedArray())
        }
        if (isRestore && group != null) applyRestoredWebDavGroup(group)
        return JsonObject(target + ("webDav" to webDavEntry(aes)))
    }

    private fun applyUploadRule(target: JsonObject) {
        val aes = BackupAES()
        val cipher = (target["uploadRule"] as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException(syncGetString("cloud_settings_upload_rule_missing"))
        val plain = aes.decryptStr(cipher).trim()
        val rule = if (plain == "null" || plain.isEmpty()) {
            null
        } else {
            syncJson.decodeFromString(DirectLinkUploadRule.serializer(), plain)
        }
        val store = DirectLinkUploadStoreProviders.get()
            ?: throw IllegalStateException(syncGetString("cloud_settings_upload_store_not_registered"))
        store.restoreConfig(rule)
    }

    private fun uploadDoc(rule: DirectLinkUploadRule?, aes: BackupAES): JsonObject =
        JsonObject(
            mapOf(
                "uploadRule" to JsonPrimitive(
                    aes.encryptBase64(
                        if (rule == null) UPLOAD_RULE_EMPTY.content
                        else syncJson.encodeToString(DirectLinkUploadRule.serializer(), rule)
                    )
                )
            )
        )

    private fun readWebDavGroup(prefs: PreferenceProvider) = WebDavSyncGroup(
        url = prefs.getString(PreferKey.webDavUrl, ""),
        dir = prefs.getString(PreferKey.webDavDir, "legado"),
        account = prefs.getString(PreferKey.webDavAccount, ""),
        password = prefs.getString(PreferKey.webDavPassword, ""),
    )

    private fun applyRestoredWebDavGroup(group: WebDavSyncGroup) {
        val prefs = PreferenceProviders.get()
        var changed = false
        AppWebDavShared.withConfigBatch {
            val current = readWebDavGroup(prefs)
            if (current.account.isNotEmpty() && current.password.isNotEmpty()) return@withConfigBatch
            if (group != current) {
                prefs.putString(PreferKey.webDavUrl, group.url)
                prefs.putString(PreferKey.webDavDir, group.dir)
                prefs.putString(PreferKey.webDavAccount, group.account)
                prefs.putString(PreferKey.webDavPassword, group.password)
                changed = true
            }
        }
        if (changed) AppWebDavShared.reloadAuthorizationInBackground()
    }
}
