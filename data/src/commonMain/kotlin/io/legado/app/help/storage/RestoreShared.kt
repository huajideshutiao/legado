package io.legado.app.help.storage

import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbAccessor
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.KeywordHighlight
import io.legado.app.data.entities.OldRssSource
import io.legado.app.data.entities.ReadRecord
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.entities.Server
import io.legado.app.data.entities.SourceFilterRule
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.data.entities.toBookSource
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.DirectLinkUploadRule
import io.legado.app.help.DirectLinkUploadStoreProviders
import io.legado.app.help.HomeTabHelpShared
import io.legado.app.help.PinnedExploreHelp
import io.legado.app.help.book.ContentProcessorProviders
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.upType
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.ReadBookConfigProviders
import io.legado.app.help.config.ReadBookConfigShared
import io.legado.app.help.config.ReadStyleConfig
import io.legado.app.help.config.ThemeConfigData
import io.legado.app.help.config.decodePreferenceMap
import io.legado.app.help.config.putPrefByType
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.ruleFileName
import io.legado.app.help.source.SearchBookFilter
import io.legado.app.help.storage.RestoreShared.restoreLocked
import io.legado.app.help.sync.CloudSources
import io.legado.app.help.sync.PluginBackupProviders
import io.legado.app.help.sync.TVBOX_BACKUP_FILES
import io.legado.app.help.sync.syncJson
import io.legado.app.help.storage.RestoreShared.restoreOldRecord
import io.legado.app.model.fileBook.FileBook
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.midnightSecFromDayKey
import io.legado.app.utils.postEvent
import io.legado.app.utils.prevDayKey
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject

/** 恢复模式: 合并保留本机多余项 / 覆盖删除本机多余的网络书与规则。 */
enum class RestoreMode {
    MERGE,
    OVERWRITE,
}

object RestoreShared {

    private const val TAG = "Restore"

    /** WebDav 配置项: 恢复时作为一批提交, 与配置快照读取共用同一把窄锁。 */
    private val WEB_DAV_CONFIG_KEYS = setOf(
        PreferKey.webDavUrl,
        PreferKey.webDavDir,
        PreferKey.webDavAccount,
        PreferKey.webDavPassword,
    )

    /** 互斥锁, 防止并发恢复 (与原版 mutex 同语义)。 */
    private val mutex = Mutex()

    private inline fun <T> parseRestoreFile(fileName: String, block: () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("$fileName: ${e.message ?: e.toString()}", e)
        }

    private inline fun <T> readSelectedFile(
        path: String,
        fileName: String,
        parse: (String) -> T,
    ): T? {
        val file = path + BackupFileOps.separator + fileName
        if (!BackupFileOps.exists(file)) return null
        return parseRestoreFile(fileName) { parse(BackupFileOps.readText(file)) }
    }

    private fun parseJsonObjectRoot(text: String): JsonObject =
        syncJson.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalArgumentException(syncGetString("cloud_sync_doc_root_invalid"))

    private inline fun <reified T> parseListFile(path: String, fileName: String): List<T>? =
        readSelectedFile(path, fileName) { text -> GSON.fromJsonArray<T>(text).getOrThrow() }

    private fun parseServersFile(path: String, aes: BackupAES): List<Server>? =
        readSelectedFile(path, "servers.json") { text ->
            val json = if (text.isJsonArray()) text else aes.decryptStr(text)
            GSON.fromJsonArray<Server>(json).getOrThrow()
        }

    /** 兼容紧凑 Map、数组 startSec/endSec 与旧 readTime/lastRead 格式; 空文件按空记录处理。 */
    private fun parseReadRecordFile(path: String): List<ReadRecord>? {
        val file = path + BackupFileOps.separator + "readRecord.json"
        if (!BackupFileOps.exists(file)) return null
        return parseRestoreFile("readRecord.json") {
            val json = BackupFileOps.readText(file).trim()
            if (json.isEmpty()) {
                emptyList()
            } else {
                val nowSec = systemCurrentTimeMillis() / 1000
                val rawRecords = arrayListOf<ReadRecord>()
                if (json.startsWith("{")) {
                    val map = GSON.decodeFromString<Map<String, List<List<Long>>>>(json)
                    map.forEach { (bookName, intervals) ->
                        if (bookName.isNotEmpty()) {
                            intervals.forEach { interval ->
                                if (interval.size >= 2) {
                                    val s = interval[0]
                                    val e = interval[1]
                                    if (e > s) {
                                        rawRecords.add(ReadRecord(bookName, ReadRecord.dayKey(s), s, e))
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val backups = GSON.fromJsonArray<ReadRecordBackup>(json).getOrThrow()
                    backups.forEach { b ->
                        if (b.bookName.isEmpty()) return@forEach
                        if (b.startSec > 0 && b.endSec > b.startSec) {
                            val day = if (b.day != 0) b.day else ReadRecord.dayKey(b.startSec)
                            rawRecords.add(ReadRecord(b.bookName, day, b.startSec, b.endSec))
                        } else if (b.readTime > 0) {
                            val endSec0 = if (b.lastRead > 0) b.lastRead / 1000 else nowSec
                            val day0 = if (b.day != 0) b.day else ReadRecord.dayKey(endSec0)
                            restoreOldRecord(rawRecords, b.bookName, day0, b.readTime / 1000, endSec0)
                        }
                    }
                }
                rawRecords
            }
        }
    }

    /**
     * 恢复入口 (互斥锁保护)。
     *
     * @param path 已解压的备份目录绝对路径 (对应 [BackupShared.backupPath])
     * @param mode 恢复模式; 默认合并, 保留本机多余项
     */
    suspend fun restoreLocked(path: String, mode: RestoreMode = RestoreMode.MERGE) {
        mutex.withLock {
            restore(path, mode)
        }
    }

    /**
     * 从本地 zip 文件恢复 (解压 → [restoreLocked])。
     *
     * 与原版 `Restore.restore(context, uri)` 同语义: 先清空备份工作目录残留, 解压 zip 到
     * [BackupShared.backupPath] 再恢复; Android 的 content:// 由
     * [BackupRestoreHook.unZipBackup] 处理。
     *
     * @param zipPath 本地 zip 文件路径 (Android 可为 content:// uri)
     * @param mode 恢复模式; 默认合并
     */
    suspend fun restoreFromZip(
        zipPath: String,
        mode: RestoreMode = RestoreMode.MERGE,
    ) {
        val hooks = BackupRestoreHooks.get()
        val destPath = BackupShared.backupPath
        BackupFileOps.delete(destPath)
        check(!BackupFileOps.exists(destPath)) { syncGetString("backup_cleanup_failed", destPath) }
        if (!hooks.unZipBackup(zipPath, destPath)) {
            BackupFileOps.unZipToPath(zipPath, destPath)
        }
        currentCoroutineContext().ensureActive()
        check(!BackupFileOps.listFiles(destPath).isNullOrEmpty()) { syncGetString("restore_zip_empty") }
        restoreLocked(destPath, mode)
        hooks.onRestoreFromZipFinished()
    }

    /**
     * 实际恢复逻辑 (不加锁, 由 [restoreLocked] 包装)。
     *
     * 1. 事务前集中解析并解密实际选择恢复且存在的文件 (缺失或忽略项跳过, 失败直接抛出)
     * 2. 单一原子 DAO 事务写库 (失败回滚并抛出)
     * 3. 事务外落地变量/登录/规则/主题/阅读界面/配置/图集 (失败如实说明可能部分写入)
     * 4. 全部成功后执行缓存刷新与宿主成功钩子
     */
    private suspend fun restore(path: String, mode: RestoreMode) {
        val hooks = BackupRestoreHooks.get()
        val aes = BackupAES()
        val appDb = AppDbProviders.get()
        val sep = BackupFileOps.separator

        val parsedBooks = parseListFile<Book>(path, "bookshelf.json")
        val parsedBookmarks = parseListFile<Bookmark>(path, "bookmark.json")
        val parsedKeywordHighlights = parseListFile<KeywordHighlight>(path, "keywordHighlight.json")
        val parsedBookGroups = parseListFile<BookGroup>(path, "bookGroup.json")
        val parsedBookSources = parseListFile<BookSource>(path, "bookSource.json")
        val parsedRssSources = parseListFile<OldRssSource>(path, "rssSources.json")
        val parsedReplaceRules = parseListFile<ReplaceRule>(path, "replaceRule.json")
        val parsedSearchKeywords = parseListFile<SearchKeyword>(path, "searchHistory.json")
        val parsedRuleSubs = parseListFile<RuleSub>(path, "sourceSub.json")
        val parsedTxtTocRules = parseListFile<TxtTocRule>(path, "txtTocRule.json")
        val parsedHttpTTS = parseListFile<HttpTTS>(path, "httpTTS.json")
        val parsedKeyboardAssists = parseListFile<KeyboardAssist>(path, "keyboardAssists.json")
        val parsedDictRules = parseListFile<DictRule>(path, "dictRule.json")
        val parsedSourceFilterRules = parseListFile<SourceFilterRule>(path, "sourceFilterRule.json")
        val parsedServers = parseServersFile(path, aes)
        val parsedReadRecords = parseReadRecordFile(path)
        val parsedVariables = readSelectedFile(path, "bookSourceVariables.json") { text ->
            CloudSources.decodeVariables(parseJsonObjectRoot(text), aes)
        }
        val parsedLogin = readSelectedFile(path, "sourceLogin.json") { text ->
            CloudSources.decodeLogin(parseJsonObjectRoot(text), aes)
        }
        val parsedUploadRule = readSelectedFile(path, ruleFileName) { text ->
            GSON.fromJsonObject<DirectLinkUploadRule>(text).getOrThrow()
        }
        val themeConfigText = readSelectedFile(path, BackupShared.THEME_CONFIG_FILE_NAME) { text ->
            GSON.fromJsonArray<ThemeConfigData>(text).getOrThrow().let { text }
        }
        val ignoreReadConfig = BackupConfigShared.ignoreReadConfig
        val readConfigText = if (ignoreReadConfig) null else {
            readSelectedFile(path, ReadBookConfigShared.configFileName) { text ->
                GSON.fromJsonArray<ReadStyleConfig>(text).getOrThrow().let { text }
            }
        }
        val shareConfigText = if (ignoreReadConfig) null else {
            readSelectedFile(path, ReadBookConfigShared.shareConfigFileName) { text ->
                GSON.fromJsonObject<ReadStyleConfig>(text).getOrThrow().let { text }
            }
        }
        val configFile = path + sep + "config.json"
        val rawConfigMap = if (BackupFileOps.exists(configFile)) {
            parseRestoreFile("config.json") { decodePreferenceMap(BackupFileOps.readText(configFile)) }
        } else {
            parseRestoreFile("config.xml") { hooks.readLegacyConfig(path).orEmpty() }
        }
        val configMap = LinkedHashMap<String, Any?>()
        for ((key, value) in rawConfigMap) {
            if (!BackupConfigShared.keyIsNotIgnore(key)) continue
            configMap[key] = if (key == PreferKey.webDavPassword) {
                parseRestoreFile(PreferKey.webDavPassword) { aes.decryptStr(value.toString()) }
            } else {
                value
            }
        }
        val clearMissingSourceData = mode == RestoreMode.OVERWRITE && parsedBookSources != null

        currentCoroutineContext().ensureActive()
        var removedBookSources: List<BookSource> = emptyList()
        appDb.runInTransactionSuspending {
            restoreBooks(appDb, mode, parsedBooks)
            restoreListTable(parsedBookmarks, mode, { appDb.bookmarkDao.clear() }) { list ->
                appDb.bookmarkDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedKeywordHighlights, mode, { appDb.keywordHighlightDao.clear() }) { list ->
                appDb.keywordHighlightDao.insert(*list.toTypedArray())
            }
            restoreBookGroups(appDb, mode, parsedBookGroups)
            removedBookSources = restoreBookSources(appDb, mode, parsedBookSources, parsedRssSources)
            restoreListTable(parsedReplaceRules, mode, { appDb.replaceRuleDao.clear() }) { list ->
                appDb.replaceRuleDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedSearchKeywords, mode, { appDb.searchKeywordDao.deleteAll() }) { list ->
                appDb.searchKeywordDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedRuleSubs, mode, { appDb.ruleSubDao.clear() }) { list ->
                appDb.ruleSubDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedTxtTocRules, mode, { appDb.txtTocRuleDao.clear() }) { list ->
                appDb.txtTocRuleDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedHttpTTS, mode, { appDb.httpTTSDao.clear() }) { list ->
                appDb.httpTTSDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedDictRules, mode, { appDb.dictRuleDao.clear() }) { list ->
                appDb.dictRuleDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedSourceFilterRules, mode, { appDb.sourceFilterRuleDao.clear() }) { list ->
                appDb.sourceFilterRuleDao.insert(*list.toTypedArray())
            }
            restoreListTable(parsedKeyboardAssists, mode, { appDb.keyboardAssistsDao.clear() }) { list ->
                appDb.keyboardAssistsDao.insert(*list.toTypedArray())
            }

            currentCoroutineContext().ensureActive()
            restoreReadRecords(appDb, parsedReadRecords)
            restoreListTable(parsedServers, mode, { appDb.serverDao.clear() }) { list ->
                appDb.serverDao.insert(*list.toTypedArray())
            }
        }

        currentCoroutineContext().ensureActive()

        try {
            for (source in removedBookSources) source.setVariable(null)
            parsedVariables?.let {
                CloudSources.applyVariables(variables = it, clearMissing = clearMissingSourceData)
            }
            parsedLogin?.let {
                CloudSources.applyLogin(
                    data = it,
                    clearMissing = clearMissingSourceData,
                )
            }
            parsedUploadRule?.let { rule ->
                val store = DirectLinkUploadStoreProviders.get() ?: throw IllegalStateException(
                    syncGetString("cloud_settings_upload_store_not_registered")
                )
                store.restoreConfig(rule)
            }
            if (themeConfigText != null) {
                BackupFileOps.writeText(BackupShared.themeConfigFilePath, themeConfigText)
                hooks.onThemeConfigRestored()
            }
            if (readConfigText != null || shareConfigText != null) {
                val cfg = ReadBookConfigProviders.get()
                if (readConfigText != null) {
                    BackupFileOps.writeText(cfg.configFilePath, readConfigText)
                    cfg.initConfigs()
                }
                if (shareConfigText != null) {
                    BackupFileOps.writeText(cfg.shareConfigFilePath, shareConfigText)
                    cfg.initShareConfig()
                }
            }

            currentCoroutineContext().ensureActive()
            val prefs = PreferenceProviders.get()
            val webDavValues = configMap.filterKeys { it in WEB_DAV_CONFIG_KEYS }
            configMap.forEach { (key, value) ->
                if (key in WEB_DAV_CONFIG_KEYS) return@forEach
                when (key) {
                    HomeTabHelpShared.PREF_KEY ->
                        BackupFileOps.writeText(
                            FilesJsonStore.path(HomeTabHelpShared.FILE_NAME),
                            value.toString()
                        )

                    PinnedExploreHelp.PREF_KEY ->
                        BackupFileOps.writeText(
                            FilesJsonStore.path(PinnedExploreHelp.FILE_NAME),
                            value.toString()
                        )

                    else -> prefs.putPrefByType(key, value)
                }
            }
            if (webDavValues.isNotEmpty()) {
                AppWebDavShared.withConfigBatch {
                    webDavValues.forEach { (key, value) ->
                        if (key == PreferKey.webDavPassword) prefs.putString(key, value.toString())
                        else prefs.putPrefByType(key, value)
                    }
                }
            }

            ReadBookConfigProviders.get().apply {
                comicStyleSelect = prefs.getInt(PreferKey.comicStyleSelect, 0)
                readStyleSelect = prefs.getInt(PreferKey.readStyleSelect, 0)
                shareLayout = prefs.getBoolean(PreferKey.shareLayout, false)
                hideStatusBar = prefs.getBoolean(PreferKey.hideStatusBar, false)
                hideNavigationBar = prefs.getBoolean(PreferKey.hideNavigationBar, false)
                autoReadSpeed = prefs.getInt(PreferKey.autoReadSpeed, 46)
            }

            currentCoroutineContext().ensureActive()
            val filesBase = AppFilesDirs.get().externalFilesDir ?: AppFilesDirs.get().filesDir
            listOf("customImg", "bg").forEach { dirName ->
                val srcDir = path + sep + dirName
                if (BackupFileOps.exists(srcDir)) {
                    copyImageDirToRoot(srcDir, filesBase + sep + dirName)
                }
            }
            val coversDir = AppFilesDirs.get().coversDir
            if (coversDir != null) {
                val oldCoversSrc = listOf(
                    path + sep + "oldCovers",
                    path + sep + "coverCache"
                ).firstOrNull { BackupFileOps.exists(it) }
                if (oldCoversSrc != null) {
                    copyImageDirToRoot(oldCoversSrc, coversDir)
                }
            }
            // 扩展 apk 须在 config.json (含信任记录) 之后、收尾重载之前落盘; TVBox 配置同批覆盖
            PluginBackupProviders.get()?.let { provider ->
                BackupFileOps.listFiles(path + sep + "extensions")?.forEach { apk ->
                    currentCoroutineContext().ensureActive()
                    provider.installApk(apk)
                }
                val job = currentCoroutineContext()[Job]
                for (name in TVBOX_BACKUP_FILES) {
                    val src = path + sep + "tvbox" + sep + name
                    if (BackupFileOps.exists(src)) BackupFileOps.copyFile(src, provider.tvBoxFile(name), job)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("恢复事务外落地失败，数据可能已部分写入\n${e.message}", e, tag = TAG)
            throw IllegalStateException(
                syncGetString("restore_partial_write_failed", e.message ?: e.toString()),
                e,
            )
        }

        currentCoroutineContext().ensureActive()
        // 配置 (含 WebDav 账号密码/地址) 刚被整批覆盖: 旧凭据必须重建,
        // 否则恢复后仍用旧凭据请求。恢复已成功, 认证失败只记日志不打断;
        // 重建放后台入口: 挂在本流程的页面作用域上会在用户退页时被抢断
        AppWebDavShared.reloadAuthorizationInBackground {
            AppLog.put("恢复后 WebDav 凭据重建失败\n${it.message}", it, tag = TAG)
        }
        SearchBookFilter.reload()
        ContentProcessorProviders.get().upReplaceRules()
        HomeTabHelpShared.invalidate()
        PinnedExploreHelp.invalidate()
        postEvent(EventBus.NOTIFY_MAIN, "")
        postEvent(EventBus.BOOKSHELF_REFRESH, "")
        hooks.onRestoreFinished()
    }

    /**
     * 备份 zip 内目录递归复制到指定物理目录并覆盖同名文件。用于 customImg/、bg/，以及
     * 独立的 oldCovers/ (及历史 coverCache/) → AppFilesDirs.coversDir；旧备份缺少这些目录时由调用方跳过。
     * 目录判断用 [BackupFileOps.listFiles] 非 null (File.listFiles 语义: 非目录才返回 null)。
     *
     * 设置点与手动封面都存相对引用 (主题背景/启动图为裸文件名 → customImg 图集目录、
     * 手动封面 `covers/<字节数>.jpg`),
     * 落位后无需重写任何路径; 旧备份里的绝对路径不做迁移, 读取端按绝对路径处理。
     */
    private fun copyImageDirToRoot(srcDir: String, dstDir: String) {
        BackupFileOps.listFiles(srcDir)?.forEach { entry ->
            if (BackupFileOps.listFiles(entry) != null) {
                copyImageDirToRoot(
                    entry,
                    dstDir + BackupFileOps.separator + entry.substringAfterLast(BackupFileOps.separator)
                )
            } else {
                BackupFileOps.createFolderIfNotExist(dstDir)
                val destFile =
                    dstDir + BackupFileOps.separator + entry.substringAfterLast(BackupFileOps.separator)
                BackupFileOps.copyFile(entry, destFile)
            }
        }
    }

    /** 恢复阅读记录: 合并备份与本机同书名记录，融合绝对区间后写回。 */
    private suspend fun restoreReadRecords(
        appDb: AppDbAccessor,
        backupRecords: List<ReadRecord>?,
    ) {
        if (backupRecords.isNullOrEmpty()) return
        val dao = appDb.readRecordDao
        val bookNames = backupRecords.mapNotNullTo(LinkedHashSet()) {
            it.bookName.takeIf { name -> name.isNotEmpty() }
        }
        if (bookNames.isEmpty()) return
        val localRecords = dao.all().filter { it.bookName in bookNames }
        val merged = ReadRecord.mergeIntervals(backupRecords + localRecords)
        bookNames.forEach { dao.deleteByName(it) }
        if (merged.isNotEmpty()) dao.insert(*merged.toTypedArray())
    }

    private suspend fun <T> restoreListTable(
        items: List<T>?,
        mode: RestoreMode,
        clear: suspend () -> Unit,
        insert: suspend (List<T>) -> Unit,
    ) {
        if (items == null) return
        if (mode == RestoreMode.OVERWRITE) clear()
        if (items.isNotEmpty()) insert(items)
    }

    /** bookSource.json 与 rssSources.json 合并到同一目标集合: 至少一个存在时 OVERWRITE 先清空。 */
    private suspend fun restoreBookSources(
        appDb: AppDbAccessor,
        mode: RestoreMode,
        parsedSources: List<BookSource>?,
        parsedRssSources: List<OldRssSource>?,
    ): List<BookSource> {
        if (parsedSources == null && parsedRssSources == null) return emptyList()
        val sources = ArrayList<BookSource>()
        parsedSources?.let { sources.addAll(it) }
        parsedRssSources?.let { list ->
            list.forEach { sources.add(it.toBookSource()) }
        }
        val removed = if (mode == RestoreMode.OVERWRITE) {
            val keepUrls = sources.mapTo(HashSet()) { it.bookSourceUrl }
            appDb.bookSourceDao.all().filter { it.bookSourceUrl !in keepUrls }
        } else {
            emptyList()
        }
        if (mode == RestoreMode.OVERWRITE) appDb.bookSourceDao.clear()
        if (sources.isNotEmpty()) appDb.bookSourceDao.insert(*sources.toTypedArray())
        return removed
    }

    private suspend fun restoreBookGroups(
        appDb: AppDbAccessor,
        mode: RestoreMode,
        groups: List<BookGroup>?,
    ) {
        if (groups == null) return
        if (mode == RestoreMode.OVERWRITE) appDb.bookGroupDao.deleteUserGroups()
        if (groups.isNotEmpty()) appDb.bookGroupDao.insert(*groups.toTypedArray())
        ensurePresetBookGroups(appDb)
    }

    /** 幂等确保 4 个系统预置分组存在 (默认项对照 [io.legado.app.data.AppDatabaseDefaultData])。 */
    private suspend fun ensurePresetBookGroups(appDb: AppDbAccessor) {
        val dao = appDb.bookGroupDao
        val presets = listOf(
            BookGroup(BookGroup.IdAll, "全部", order = -10, enableRefresh = true, show = true),
            BookGroup(BookGroup.IdLocal, "本地", order = -9, enableRefresh = false, show = true),
            BookGroup(BookGroup.IdUngrouped, "未分组", order = -7, enableRefresh = true, show = true),
            BookGroup(BookGroup.IdError, "更新失败", order = -1, enableRefresh = true, show = true),
        )
        val missing = presets.filter { dao.getByID(it.groupId) == null }
        if (missing.isNotEmpty()) dao.insert(*missing.toTypedArray())
    }

    /**
     * 事务内恢复 bookshelf.json。
     *
     * - 过滤 isNotShelf; ignoreLocalBook 开启时只跳过备份中的纯本地书 (webDav:: 文件书照常恢复);
     * - OVERWRITE 只删除不在备份中的非纯本地书 (网络书与 webDav:: 文件书按备份为准),
     *   本机纯本地书一律保留不删;
     * - 备份条目与本机另一条不同 bookUrl 的纯本地书撞 (name, author) 时跳过并记日志;
     *   其余 bookUrl 存在就 update (唯一索引冲突回退 insert), 不存在就 insert。
     */
    private suspend fun restoreBooks(
        appDb: AppDbAccessor,
        mode: RestoreMode,
        backupBooks: List<Book>?,
    ) {
        if (backupBooks == null) return
        val books = backupBooks.filterNot { it.isNotShelf }
        books.forEach { it.upType() }
        val bookDao = appDb.bookDao
        val ignoreLocalBook = BackupConfigShared.ignoreLocalBook

        val effectiveBooks = if (ignoreLocalBook) books.filterNot { it.isPureLocal() } else books

        if (mode == RestoreMode.OVERWRITE) {
            val backupUrls = effectiveBooks.mapTo(HashSet()) { it.bookUrl }
            val toDelete = bookDao.all().filter { !it.isPureLocal() && it.bookUrl !in backupUrls }
            if (toDelete.isNotEmpty()) {
                bookDao.deleteByBookUrls(toDelete.map { it.bookUrl })
            }
        }

        for (b in effectiveBooks) {
            if (b.isLocal) b.coverUrl = FileBook.getCoverPath(b.bookUrl)
            val occupiedLocal = bookDao.getBook(b.name, b.author)
                ?.takeIf { it.isPureLocal() && it.bookUrl != b.bookUrl }
            if (occupiedLocal != null) {
                AppLog.put("恢复书籍跳过: 同名同作者本地书已存在 ${b.name}(${b.author})", tag = TAG)
                continue
            }
            if (bookDao.getBook(b.bookUrl) != null) {
                try {
                    bookDao.update(b)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (e.message?.contains("UNIQUE constraint failed", ignoreCase = true) == true) {
                        bookDao.insert(b)
                    } else {
                        throw e
                    }
                }
            } else {
                bookDao.insert(b)
            }
        }
    }

    private fun Book.isPureLocal(): Boolean = isLocal && getRemoteUrl() == null

    /**
     * 旧格式 readRecord 迁移算法 (与 app 端 [io.legado.app.help.storage.Restore.restoreOldRecord] 完全一致)。
     *
     * 旧格式 readRecord 只有累计 readTime (毫秒) + lastRead (毫秒), 没有具体阅读时间段。
     * 本算法按天倒推分割 readTime 为多个 session 段:
     * 1. 当天窗口: 从 endSec 向前最多 16h (或当天已过时间, 取小), 插入第一段
     * 2. 之后每天: 窗口固定 4:00-20:00 (20 - 4 = 16h), 最多 16h, 继续向前倒推
     * 3. 直到 readTime 分配完
     *
     * 用 [prevDayKey] / [midnightSecFromDayKey] 替代 app 端 java.util.Calendar,
     * 保证 commonMain 跨平台可用 (jvmAndAndroid/iOS/ohos actual 行为等价)。
     */
    private fun restoreOldRecord(
        records: MutableList<ReadRecord>,
        bookName: String, day: Int, remainingSecs: Long, endSec: Long
    ) {
        var remaining = remainingSecs
        var curDay = day

        val maxBack = minOf(16L * 3600, (endSec - midnightSecFromDayKey(curDay)).coerceAtLeast(0))
        val seg0 = minOf(remaining, maxBack)
        if (seg0 > 0) {
            records.add(ReadRecord(bookName, curDay, endSec - seg0, endSec))
            remaining -= seg0
        }
        curDay = prevDayKey(curDay)
        while (remaining > 0) {
            val winEnd = midnightSecFromDayKey(curDay) + 20L * 3600
            val seg = minOf(remaining, 16L * 3600)
            records.add(ReadRecord(bookName, curDay, winEnd - seg, winEnd))
            remaining -= seg
            curDay = prevDayKey(curDay)
        }
    }

    /**
     * 兼容 app 端 [io.legado.app.help.storage.Restore.ReadRecordBackup] 数据结构。
     *
     * 含旧字段 (readTime/lastRead), 桌面端仅识别新格式 (startSec/endSec)。
     */
    @kotlinx.serialization.Serializable
    private data class ReadRecordBackup(
        val bookName: String = "",
        val day: Int = 0,
        val startSec: Long = 0,
        val endSec: Long = 0,
        // 旧字段, 仅用于兼容旧备份 (桌面端不解析, app 端用)
        val readTime: Long = 0,
        val lastRead: Long = 0
    )
}
