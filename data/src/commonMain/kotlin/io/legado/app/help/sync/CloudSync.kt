package io.legado.app.help.sync

import io.legado.app.constant.AppLog
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.compress.StreamDecompressor
import io.legado.app.help.compress.gzipCompress
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.help.storage.BackupRestoreHooks
import io.legado.app.help.storage.newWorkDir
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class SyncDirection { OFF, PULL, PUSH, BOTH }

data class SyncSelection(
    val enabled: Boolean = true,
    val direction: SyncDirection = SyncDirection.BOTH,
)

enum class SyncCategory(val key: String) {
    BOOKSHELF("bookshelf"),
    BOOK_SOURCE("bookSource"),
    SOURCE_LOGIN("sourceLogin"),
    BOOKMARK("bookmark"),
    KEYWORD_HIGHLIGHT("keywordHighlight"),
    PROGRESS("progress"),
    READ_RECORD("readRecord"),
    REPLACE_RULE("replaceRule"),
    SOURCE_FILTER_RULE("sourceFilterRule"),
    TXT_TOC_RULE("txtTocRule"),
    SOURCE_SUB("sourceSub"),
    DICT_RULE("dictRule"),
    HTTP_TTS("httpTTS"),
    KEYBOARD_ASSISTS("keyboardAssists"),
    SEARCH_HISTORY("searchHistory"),
    READ_CONFIG("readConfig"),
    THEME_CONFIG("themeConfig"),
    SETTINGS("settings"),
    UPLOAD_RULE("uploadRule"),
    SERVERS("servers"),
}

enum class SyncAction { SYNC, BOTH, RESTORE, OVERWRITE }

enum class SyncGroup(val key: String) {
    READING("reading"),
    SOURCES("sources"),
    RULES("rules"),
    CONFIG("config"),
}

val SyncGroup.categories: List<SyncCategory>
    get() = when (this) {
        SyncGroup.READING -> listOf(
            SyncCategory.BOOKSHELF,
            SyncCategory.PROGRESS,
            SyncCategory.READ_RECORD,
            SyncCategory.BOOKMARK,
            SyncCategory.KEYWORD_HIGHLIGHT,
        )
        SyncGroup.SOURCES -> listOf(
            SyncCategory.BOOK_SOURCE,
            SyncCategory.SOURCE_LOGIN,
        )
        SyncGroup.RULES -> listOf(
            SyncCategory.REPLACE_RULE,
            SyncCategory.SOURCE_FILTER_RULE,
            SyncCategory.TXT_TOC_RULE,
            SyncCategory.SOURCE_SUB,
            SyncCategory.DICT_RULE,
            SyncCategory.HTTP_TTS,
            SyncCategory.UPLOAD_RULE,
            SyncCategory.KEYBOARD_ASSISTS,
        )
        SyncGroup.CONFIG -> listOf(
            SyncCategory.READ_CONFIG,
            SyncCategory.THEME_CONFIG,
            SyncCategory.SETTINGS,
            SyncCategory.SEARCH_HISTORY,
            SyncCategory.SERVERS,
        )
    }

val SyncCategory.syncGroup: SyncGroup?
    get() = SyncGroup.entries.firstOrNull { this in it.categories }

val highFrequencySyncCategories: Set<SyncCategory> = setOf(
    SyncCategory.PROGRESS,
    SyncCategory.BOOKMARK,
    SyncCategory.KEYWORD_HIGHLIGHT,
    SyncCategory.REPLACE_RULE,
    SyncCategory.SOURCE_FILTER_RULE,
    SyncCategory.TXT_TOC_RULE,
    SyncCategory.SOURCE_SUB,
    SyncCategory.DICT_RULE,
    SyncCategory.HTTP_TTS,
    SyncCategory.UPLOAD_RULE,
    SyncCategory.KEYBOARD_ASSISTS,
    SyncCategory.READ_CONFIG,
    SyncCategory.THEME_CONFIG,
    SyncCategory.SETTINGS,
    SyncCategory.SEARCH_HISTORY,
    SyncCategory.SERVERS,
)

val dailySyncCategories: Set<SyncCategory> = setOf(
    SyncCategory.BOOKSHELF,
    SyncCategory.READ_RECORD,
    SyncCategory.BOOK_SOURCE,
    SyncCategory.SOURCE_LOGIN,
    SyncCategory.PROGRESS,
)

private const val AUTO_DAILY_INTERVAL_MS = 86_400_000L

val selectableSyncCategories: List<SyncCategory> = SyncCategory.entries

data class SyncResult(
    val category: SyncCategory,
    val message: String,
    val conflict: Boolean = false,
    val failed: Boolean = false,
    val forceBoth: Boolean = false,
)

internal fun syncWebDav(url: String): WebDav =
    AppWebDavShared.webDavForDefaultConfig(url)
        ?: throw WebDavException(syncGetString("cloud_sync_webdav_not_ready"))

internal val syncJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

private const val CLOUD_DOCUMENT_VERSION = 1
private const val CONTENT_TYPE_GZIP = "application/gzip"
private const val SYNC_SUB_DIR = "sync/"
private const val MAX_SUMMARY_LENGTH = 200

private fun decodeCloudDocument(bytes: ByteArray): JsonObject {
    val plain = StreamDecompressor.decompress(bytes, "gzip")
        ?: throw IllegalArgumentException(syncGetString("cloud_sync_doc_gzip_invalid"))
    val root = syncJson.parseToJsonElement(plain.decodeToString()) as? JsonObject
        ?: throw IllegalArgumentException(syncGetString("cloud_sync_doc_root_invalid"))
    if (root["version"] != JsonPrimitive(CLOUD_DOCUMENT_VERSION)) {
        throw IllegalArgumentException(syncGetString("cloud_sync_doc_version_invalid"))
    }
    return root["data"] as? JsonObject
        ?: throw IllegalArgumentException(syncGetString("cloud_sync_doc_data_missing"))
}

private fun encodeCloudDocument(document: JsonObject): ByteArray =
    gzipCompress(
        JsonObject(
            mapOf(
                "version" to JsonPrimitive(CLOUD_DOCUMENT_VERSION),
                "data" to document,
            )
        ).toString().encodeToByteArray()
    )

private fun normalizeTarget(target: Pair<String, String>): Pair<String, String> =
    (if (target.first.endsWith("/")) target.first else "${target.first}/") to target.second

private fun currentBinding(): Pair<String, String> = normalizeTarget(
    AppWebDavShared.withConfigBatch {
        AppWebDavShared.rootWebDavUrl to AppConfigProviders.get().webDavAccount
    }
)

private fun scopeKeyOf(root: String, account: String): String = MD5Utils.md5Encode("$root\n$account")

@Serializable
private data class RemoteFileInfo(val lastModify: Long, val size: Long)

// 拉取时保留的本地书、忽略的设置等不算下一轮的本机修改。
@Serializable
private data class SyncBaseline(
    val remote: JsonObject,
    val applied: JsonObject? = null,
    val file: RemoteFileInfo? = null,
) {
    val local: JsonObject get() = applied ?: remote
}

internal class SyncRound(
    val root: String,
    val account: String,
) {
    /** 本轮下载的扩展 apk 暂存目录 (有宿主且选了书源分类才有); 分类全部处理完后统一安装。 */
    var apkStagingDir: String? = null

    /** 已暂存 apk: 清单 key → 暂存路径。 */
    val stagedApks = LinkedHashMap<String, String>()

    /** 本轮书源分类附件已落地 (apk 暂存或 TVBox 文件落盘), 收尾须安装 apk 并重载插件。 */
    var bookSourceApplied = false

    fun checkBinding() {
        val (currentRoot, currentAccount) = currentBinding()
        if (currentRoot != root || currentAccount != account) {
            throw WebDavException(syncGetString("cloud_sync_target_changed"))
        }
    }

    fun webDav(url: String): WebDav = syncWebDav(url)
}

object CloudSync {

    private val runMutex = Mutex()
    private val directionsLock = SynchronizedObject()
    private val directionsCache = HashMap<String, Map<String, String>>()

    private val localDir: String
        get() = "${AppFilesDirs.get().filesDir}${BackupFileOps.separator}cloudSync"

    private val directionsDir: String
        get() = "$localDir${BackupFileOps.separator}directions"

    private fun directionsFile(scope: String): String =
        "$directionsDir${BackupFileOps.separator}$scope.json"

    fun currentTarget(): Pair<String, String> = currentBinding()

    fun selectionSnapshot(target: Pair<String, String>): Map<SyncCategory, SyncSelection> {
        val (root, account) = normalizeTarget(target)
        return synchronized(directionsLock) {
            val map = directionsLocked(scopeKeyOf(root, account))
            SyncCategory.entries.associateWith {
                SyncSelection(enabledOf(map, it), directionValueOf(map, it))
            }
        }
    }

    fun directionsSnapshot(target: Pair<String, String>): Map<SyncCategory, SyncDirection> =
        selectionSnapshot(target).mapValues { (_, selection) ->
            if (selection.enabled) selection.direction else SyncDirection.OFF
        }

    fun direction(category: SyncCategory): SyncDirection {
        val (root, account) = currentBinding()
        val map = readDirectionsMap(root, account)
        return directionOf(map, category)
    }

    private fun autoTimesFile(scope: String): String =
        "$localDir${BackupFileOps.separator}auto${BackupFileOps.separator}$scope.json"

    private fun readAutoTimes(scope: String): Map<String, Long> {
        val path = autoTimesFile(scope)
        if (!BackupFileOps.exists(path)) return emptyMap()
        return syncJson.decodeFromString<Map<String, Long>>(BackupFileOps.readText(path))
    }

    private fun writeAutoTimes(scope: String, times: Map<String, Long>) {
        val dir = "$localDir${BackupFileOps.separator}auto"
        BackupFileOps.createFolderIfNotExist(dir)
        BackupFileOps.writeText(
            autoTimesFile(scope),
            JsonObject(times.mapValues { JsonPrimitive(it.value) }).toString(),
        )
    }

    fun pendingAutoCategories(
        target: Pair<String, String> = currentBinding(),
        dailyOnly: Boolean = false,
    ): Set<SyncCategory> {
        val dirs = directionsSnapshot(target)
        val (root, account) = normalizeTarget(target)
        val lastTimes = readAutoTimes(scopeKeyOf(root, account))
        val now = systemCurrentTimeMillis()
        val daily = dailySyncCategories.filter {
            (dailyOnly || it != SyncCategory.PROGRESS) && dirs[it] != SyncDirection.OFF &&
                now - (lastTimes[it.key] ?: 0L) >= AUTO_DAILY_INTERVAL_MS
        }
        if (dailyOnly) return daily.toSet()
        val high = highFrequencySyncCategories.filter {
            it != SyncCategory.PROGRESS && dirs[it] != SyncDirection.OFF
        }
        return (high + daily).toSet()
    }

    suspend fun runAuto(
        target: Pair<String, String> = currentBinding(),
        onStartup: Boolean = false,
        dailyOnly: Boolean = false,
    ): List<SyncResult> = runMutex.withLock {
        val pending = pendingAutoCategories(target, dailyOnly)
        if (pending.isEmpty()) return@withLock emptyList()
        val results = runLocked(pending, SyncAction.SYNC, null, target, auto = true, onStartup = onStartup)
        val failed = results.filter { it.failed }.mapTo(HashSet()) { it.category }
        val completedDaily = pending.filter {
            it in dailySyncCategories && it !in failed
        }
        if (completedDaily.isNotEmpty()) {
            val (root, account) = normalizeTarget(target)
            val scope = scopeKeyOf(root, account)
            val times = readAutoTimes(scope).toMutableMap()
            val now = systemCurrentTimeMillis()
            completedDaily.forEach { times[it.key] = now }
            writeAutoTimes(scope, times)
        }
        results.filter { it.failed || it.conflict }.forEach {
            AppLog.put("自动同步 ${it.category.key}: ${it.message}")
        }
        results
    }

    fun setSelection(
        selection: Map<SyncCategory, SyncSelection>,
        target: Pair<String, String>,
    ) {
        val bookSourceEnabled = selection[SyncCategory.BOOK_SOURCE]?.enabled != false
        val next = LinkedHashMap<String, String>()
        for (dataTarget in syncDataTargets) {
            val category = dataTarget.categories.first()
            val item = selection[category] ?: SyncSelection()
            val key = storageKey(category)
            val enabled = if (category == SyncCategory.SOURCE_LOGIN) {
                item.enabled && bookSourceEnabled
            } else {
                item.enabled
            }
            val direction = item.direction.takeUnless { it == SyncDirection.OFF } ?: SyncDirection.BOTH
            next[key] = direction.name
            next["$key.enabled"] = enabled.toString()
        }
        val (root, account) = normalizeTarget(target)
        val scope = scopeKeyOf(root, account)
        synchronized(directionsLock) {
            BackupFileOps.createFolderIfNotExist(directionsDir)
            val json = JsonObject(next.mapValues { JsonPrimitive(it.value) }).toString()
            BackupFileOps.writeText(directionsFile(scope), json)
            directionsCache[scope] = next
        }
    }

    private fun groupDirectionKey(group: SyncGroup): String = "group.${group.key}"

    private fun independentDirectionKey(category: SyncCategory): String = "data.${category.key}"

    private fun storageKey(category: SyncCategory): String = when (category) {
        SyncCategory.BOOK_SOURCE, SyncCategory.SOURCE_LOGIN -> independentDirectionKey(category)
        else -> category.syncGroup?.let(::groupDirectionKey) ?: independentDirectionKey(category)
    }

    private fun readDirectionsMap(root: String, account: String): Map<String, String> =
        synchronized(directionsLock) { directionsLocked(scopeKeyOf(root, account)) }

    private fun enabledOf(map: Map<String, String>, category: SyncCategory): Boolean {
        val key = storageKey(category)
        val enabled = map["$key.enabled"]?.toBooleanStrictOrNull()
            ?: (parseDirection(map[key]) != SyncDirection.OFF)
        return enabled && (category != SyncCategory.SOURCE_LOGIN || enabledOf(map, SyncCategory.BOOK_SOURCE))
    }

    private fun directionValueOf(map: Map<String, String>, category: SyncCategory): SyncDirection =
        parseDirection(map[storageKey(category)])?.takeUnless { it == SyncDirection.OFF }
            ?: if (category == SyncCategory.SOURCE_LOGIN) {
                directionValueOf(map, SyncCategory.BOOK_SOURCE)
            } else {
                SyncDirection.BOTH
            }

    private fun directionOf(map: Map<String, String>, category: SyncCategory): SyncDirection =
        if (enabledOf(map, category)) directionValueOf(map, category) else SyncDirection.OFF

    suspend fun run(
        categories: Set<SyncCategory>,
        action: SyncAction,
        preferLocal: Boolean? = null,
        target: Pair<String, String> = currentBinding(),
        auto: Boolean = false,
        onStartup: Boolean = false,
    ): List<SyncResult> = runMutex.withLock {
        runLocked(categories, action, preferLocal, target, auto, onStartup)
    }

    private suspend fun runLocked(
        categories: Set<SyncCategory>,
        action: SyncAction,
        preferLocal: Boolean?,
        target: Pair<String, String>,
        auto: Boolean,
        onStartup: Boolean,
    ): List<SyncResult> {
        val (root, account) = normalizeTarget(target)
        val round = SyncRound(root, account)
        AppWebDavShared.checkAuthorization(root to account)
        round.checkBinding()
        // apk 落盘须等本轮全部分类 (含信任记录所在的设置) 处理完, 先暂存
        round.apkStagingDir = if (SyncCategory.BOOK_SOURCE in categories && PluginBackupProviders.get() != null) {
            newWorkDir("cloud-apks-")
        } else {
            null
        }
        return try {
            val files = if (auto && action == SyncAction.SYNC) readDirectory(round) else emptyMap()
            val results = ArrayList<SyncResult>()
            for (category in SyncCategory.entries) {
                if (category !in categories) continue
                val shelf = if (category == SyncCategory.PROGRESS && !auto &&
                    SyncCategory.BOOKSHELF in categories
                ) results.firstOrNull { it.category == SyncCategory.BOOKSHELF } else null
                val result = when {
                    shelf?.conflict == true ->
                        SyncResult(category, syncGetString("cloud_sync_progress_waiting_shelf"))
                    shelf != null && shelf.failed && preferLocal != null ->
                        SyncResult(category, shelf.message, failed = true)
                    else -> try {
                        processCategory(
                            round, category, action, preferLocal,
                            file = files[category.documentName],
                            onStartup = onStartup,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        SyncResult(category, summaryMessage(e, syncGetString("cloud_sync_failed")), failed = true)
                    }
                }
                results.add(result)
            }
            if (round.bookSourceApplied) finishPlugins(round, results)
            results
        } finally {
            round.apkStagingDir?.let(BackupFileOps::delete)
        }
    }

    /** 安装本轮暂存的 apk 并重载扩展与 TVBox (仅 TVBox 文件落地也要重载; 无宿主端为 no-op); 跳过条数记入书源分类结果。 */
    private suspend fun finishPlugins(round: SyncRound, results: MutableList<SyncResult>) {
        val provider = PluginBackupProviders.get() ?: return
        var skipped = 0
        for (path in round.stagedApks.values) {
            if (!provider.installApk(path)) skipped++
        }
        BackupRestoreHooks.get().onPluginsChanged()
        if (skipped == 0) return
        val index = results.indexOfFirst { it.category == SyncCategory.BOOK_SOURCE }
        if (index < 0) return
        val result = results[index]
        results[index] = result.copy(
            message = result.message + "；" + syncGetString("plugin_install_skipped", skipped),
        )
    }

    private fun directionsLocked(scope: String): Map<String, String> {
        directionsCache[scope]?.let { return it }
        val path = directionsFile(scope)
        val loaded = if (BackupFileOps.exists(path)) {
            syncJson.decodeFromString<Map<String, String>>(BackupFileOps.readText(path))
        } else {
            emptyMap()
        }
        directionsCache[scope] = loaded
        return loaded
    }

    private fun parseDirection(raw: String?): SyncDirection? =
        SyncDirection.entries.firstOrNull { it.name == raw }

    private fun scopeDir(root: String, account: String): String =
        "$localDir${BackupFileOps.separator}base${BackupFileOps.separator}${scopeKeyOf(root, account)}"

    private val SyncCategory.documentName get() = "$key.json"

    private fun baselineFile(root: String, account: String, category: SyncCategory): String =
        "${scopeDir(root, account)}${BackupFileOps.separator}${category.documentName}"

    private fun readBaseline(round: SyncRound, category: SyncCategory): SyncBaseline? {
        val path = baselineFile(round.root, round.account, category)
        if (!BackupFileOps.exists(path)) return null
        return try {
            syncJson.decodeFromString(SyncBaseline.serializer(), BackupFileOps.readText(path))
        } catch (e: SerializationException) {
            throw IllegalStateException(syncGetString("cloud_sync_baseline_invalid", category.key), e)
        }
    }

    private fun writeBaseline(round: SyncRound, category: SyncCategory, baseline: SyncBaseline) {
        BackupFileOps.createFolderIfNotExist(scopeDir(round.root, round.account))
        BackupFileOps.writeText(
            baselineFile(round.root, round.account, category),
            syncJson.encodeToString(SyncBaseline.serializer(), baseline),
        )
    }

    private fun documentUrl(root: String, category: SyncCategory): String =
        "$root$SYNC_SUB_DIR${category.documentName}"

    private suspend fun readDirectory(round: SyncRound): Map<String, RemoteFileInfo> {
        val files = try {
            round.webDav("${round.root}$SYNC_SUB_DIR").listFiles()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("无法读取云端同步目录，改为逐项核对", e)
            return emptyMap()
        }
        return buildMap {
            for (file in files) {
                if (!file.isDir && file.lastModify > 0 && file.size > 0) {
                    put(file.urlName.substringAfterLast('/'), RemoteFileInfo(file.lastModify, file.size))
                }
            }
        }
    }

    private suspend fun readRemoteDocument(
        round: SyncRound,
        category: SyncCategory,
        file: RemoteFileInfo?,
    ): SyncBaseline? {
        val bytes = round.webDav(documentUrl(round.root, category)).downloadIfExists() ?: return null
        return SyncBaseline(decodeCloudDocument(bytes), file = file?.takeIf { it.size == bytes.size.toLong() })
    }

    private fun summaryMessage(e: Exception, fallback: String): String =
        e.message?.takeIf { it.isNotBlank() }?.take(MAX_SUMMARY_LENGTH) ?: fallback

    private suspend fun processCategory(
        round: SyncRound,
        category: SyncCategory,
        action: SyncAction,
        preferLocal: Boolean?,
        file: RemoteFileInfo?,
        onStartup: Boolean,
    ): SyncResult {
        val dirMap = readDirectionsMap(round.root, round.account)
        val dir = if (action == SyncAction.BOTH) {
            SyncDirection.BOTH
        } else {
            directionOf(dirMap, category)
        }
        if (action == SyncAction.SYNC && dir == SyncDirection.OFF) {
            return SyncResult(category, syncGetString("cloud_sync_direction_off_skipped"))
        }
        round.checkBinding()
        if (category == SyncCategory.PROGRESS) {
            CloudProgress.sync(round, dir, action)
            return SyncResult(category, syncGetString("cloud_sync_progress_done"))
        }

        val baseline = if (action == SyncAction.RESTORE) null else readBaseline(round, category)
        // 同一秒内等长的改动无法从目录判断，启动时仍逐个读取正文。
        val checkedLocal = if (!onStartup && file != null && baseline != null && file == baseline.file &&
            (dir != SyncDirection.PUSH || baseline.applied == null)
        ) {
            val current = snapshot(category)
            if (current == baseline.local) return SyncResult(category, syncGetString("cloud_sync_same_noop"))
            current
        } else null

        fun complete(next: SyncBaseline, message: String): SyncResult {
            if (next != baseline) writeBaseline(round, category, next)
            return SyncResult(category, syncGetString(message))
        }

        suspend fun push(document: JsonObject, message: String): SyncResult {
            uploadDocument(round, category, document)
            return complete(SyncBaseline(document), message)
        }

        val downloaded = readRemoteDocument(round, category, file)
        if (downloaded == null) {
            return when (action) {
                SyncAction.RESTORE -> SyncResult(category, syncGetString("cloud_sync_cloud_missing_restore"))
                SyncAction.SYNC, SyncAction.BOTH -> if (dir == SyncDirection.PUSH || dir == SyncDirection.BOTH) {
                    push(snapshot(category), "cloud_sync_initialized")
                } else {
                    SyncResult(category, syncGetString("cloud_sync_cloud_missing_restore"))
                }
                SyncAction.OVERWRITE -> push(snapshot(category), "cloud_sync_initialized")
            }
        }
        val remote = downloaded.remote
        suspend fun pull(message: String, localBody: JsonObject? = null): SyncResult {
            val applied = applyDocument(
                round, category, remote, isRestore = action == SyncAction.RESTORE, localBody = localBody,
            )
            return complete(downloaded.copy(applied = applied.takeUnless { it == remote }), message)
        }

        if (action == SyncAction.RESTORE) return pull("cloud_sync_restored_latest")
        val local = checkedLocal ?: snapshot(category)
        if (action == SyncAction.OVERWRITE) {
            return if (remote != local) push(local, "cloud_sync_overwrote_cloud")
            else complete(downloaded, "cloud_sync_overwrite_same")
        }

        val localUnchanged = local == baseline?.local
        val remoteUnchanged = remote == baseline?.remote
        return when {
            local == remote -> complete(downloaded, "cloud_sync_same_noop")
            dir == SyncDirection.PUSH -> push(local, "cloud_sync_pushed")
            localUnchanged && remoteUnchanged ->
                complete(downloaded.copy(applied = baseline.applied), "cloud_sync_same_noop")
            dir == SyncDirection.PULL || localUnchanged -> pull("cloud_sync_pulled", local)
            remoteUnchanged -> push(local, "cloud_sync_pushed")
            preferLocal == null -> SyncResult(
                category,
                syncGetString("cloud_sync_conflict"),
                conflict = true,
                forceBoth = action == SyncAction.BOTH,
            )
            preferLocal -> push(local, "cloud_sync_prefer_local_done")
            else -> pull("cloud_sync_prefer_remote_done")
        }
    }

    private suspend fun uploadDocument(
        round: SyncRound,
        category: SyncCategory,
        document: JsonObject,
    ) {
        round.checkBinding()
        val syncDir = round.webDav("${round.root}$SYNC_SUB_DIR")
        if (!syncDir.makeAsDir()) throw WebDavException(syncGetString("cloud_sync_create_dir_failed"))
        CloudImages.uploadAttachments(round.root, document)
        round.checkBinding()
        round.webDav(documentUrl(round.root, category))
            .upload(encodeCloudDocument(document), CONTENT_TYPE_GZIP)
    }

    private suspend fun snapshot(category: SyncCategory): JsonObject = when (category) {
        SyncCategory.BOOKSHELF -> CloudImages.attachManifest(category, CloudShelf.snapshot())
        SyncCategory.BOOK_SOURCE -> CloudImages.attachManifest(category, CloudSources.snapshot(false))
        SyncCategory.SOURCE_LOGIN -> CloudSources.snapshot(true)
        SyncCategory.SETTINGS, SyncCategory.READ_CONFIG ->
            CloudImages.attachManifest(category, CloudSettings.snapshot(category.key))
        SyncCategory.THEME_CONFIG, SyncCategory.SERVERS, SyncCategory.UPLOAD_RULE ->
            CloudSettings.snapshot(category.key)
        SyncCategory.BOOKMARK, SyncCategory.KEYWORD_HIGHLIGHT, SyncCategory.READ_RECORD,
        SyncCategory.REPLACE_RULE, SyncCategory.SOURCE_FILTER_RULE, SyncCategory.TXT_TOC_RULE,
        SyncCategory.SOURCE_SUB, SyncCategory.DICT_RULE, SyncCategory.HTTP_TTS,
        SyncCategory.KEYBOARD_ASSISTS, SyncCategory.SEARCH_HISTORY -> CloudRecords.snapshot(category.key)
        SyncCategory.PROGRESS -> throw IllegalArgumentException(syncGetString("cloud_sync_progress_not_json_snapshot"))
    }

    private suspend fun applyDocument(
        round: SyncRound,
        category: SyncCategory,
        target: JsonObject,
        isRestore: Boolean,
        localBody: JsonObject? = null,
    ): JsonObject {
        round.checkBinding()
        when (category) {
            SyncCategory.BOOKSHELF, SyncCategory.SETTINGS, SyncCategory.READ_CONFIG -> {
                val userTarget = JsonObject(target - CloudImages.MANIFEST_FIELD)
                val changedImages = LinkedHashSet<String>()
                try {
                    CloudImages.downloadAttachments(
                        round.root, category, userTarget, target[CloudImages.MANIFEST_FIELD], changedImages,
                    )
                    val bodySame = localBody != null &&
                        JsonObject(localBody - CloudImages.MANIFEST_FIELD) == userTarget
                    val appliedUser = when {
                        bodySame -> userTarget
                        category == SyncCategory.BOOKSHELF -> CloudShelf.apply(userTarget)
                        else -> CloudSettings.apply(category.key, userTarget, isRestore)
                    }
                    return CloudImages.attachManifest(category, appliedUser)
                } finally {
                    if (changedImages.isNotEmpty()) {
                        BackupRestoreHooks.get().onImagesChanged(changedImages)
                    }
                }
            }
            SyncCategory.BOOK_SOURCE -> {
                // 整类替换语义: 返回远端文档本身作基线 (apk 在本轮末尾才装, 此处不能重算清单)
                round.bookSourceApplied = true
                round.stagedApks += CloudImages.downloadAttachments(
                    round.root, category, target, target[CloudImages.MANIFEST_FIELD],
                    LinkedHashSet(), round.apkStagingDir,
                )
                return CloudSources.apply(target, login = false)
            }
            SyncCategory.SOURCE_LOGIN -> return CloudSources.apply(target, login = true)
            SyncCategory.THEME_CONFIG, SyncCategory.SERVERS, SyncCategory.UPLOAD_RULE ->
                return CloudSettings.apply(category.key, target, isRestore)
            SyncCategory.BOOKMARK, SyncCategory.KEYWORD_HIGHLIGHT, SyncCategory.READ_RECORD,
            SyncCategory.REPLACE_RULE, SyncCategory.SOURCE_FILTER_RULE, SyncCategory.TXT_TOC_RULE,
            SyncCategory.SOURCE_SUB, SyncCategory.DICT_RULE, SyncCategory.HTTP_TTS,
            SyncCategory.KEYBOARD_ASSISTS, SyncCategory.SEARCH_HISTORY ->
                CloudRecords.apply(category.key, target)
            SyncCategory.PROGRESS -> throw IllegalArgumentException(syncGetString("cloud_sync_progress_not_json_apply"))
        }
        return target
    }
}
