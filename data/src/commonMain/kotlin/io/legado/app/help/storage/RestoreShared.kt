package io.legado.app.help.storage

import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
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
import io.legado.app.help.DirectLinkUploadStoreProviders
import io.legado.app.help.HomeTabHelpShared
import io.legado.app.help.PinnedExploreHelp
import io.legado.app.help.source.SourceHelp
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.upType
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.ReadBookConfigProviders
import io.legado.app.help.config.ReadBookConfigShared
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.ruleFileName
import io.legado.app.help.storage.RestoreShared.restoreLocked
import io.legado.app.help.storage.RestoreShared.restoreOldRecord
import io.legado.app.model.fileBook.FileBook
import io.legado.app.utils.GSON
import io.legado.app.utils.decodeAnyMapOrNull
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.midnightSecFromDayKey
import io.legado.app.utils.prevDayKey
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString

/**
 * 恢复流程 (KMP 共享版, 全平台唯一实现)。
 *
 * # 职责
 * 解压后的 JSON 读取 / 批量写库 / 配置文件回写 / prefs 写回全部在这里,
 * app 端 [io.legado.app.help.storage.Restore] 只剩 Android 钩子 (SAF content://
 * 解压、config.xml 旧格式解析、主题重载、恢复后 toast/图标/日夜间刷新),
 * 经 [BackupRestoreHooks] 注入, 保证 WebDav 与本地恢复走同一条核心路径。
 *
 * # 与原 app 端实现的对应
 * - 恢复顺序、忽略项判断、servers.json 解密、prefs 类型映射均与原版逐项一致
 * - java.util.Calendar 的旧格式阅读记录迁移算法改用 [prevDayKey] / [midnightSecFromDayKey]
 */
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

    /**
     * 恢复入口 (互斥锁保护)。
     *
     * @param path 已解压的备份目录绝对路径 (对应 [BackupShared.backupPath])
     */
    suspend fun restoreLocked(path: String) {
        mutex.withLock {
            restore(path)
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
     */
    suspend fun restoreFromZip(zipPath: String): Boolean {
        val hooks = BackupRestoreHooks.get()
        val destPath = BackupShared.backupPath
        runCatching {
            BackupFileOps.delete(destPath)
            if (!hooks.unZipBackup(zipPath, destPath)) {
                BackupFileOps.unZipToPath(zipPath, destPath)
            }
        }.onFailure {
            AppLog.put("复制解压文件出错\n${it.message}", it, tag = TAG)
            return false
        }
        return runCatching {
            restoreLocked(destPath)
            hooks.onRestoreFromZipFinished()
            true
        }.onFailure {
            AppLog.put("恢复备份出错\n${it.message}", it, toast = true, tag = TAG)
        }.getOrDefault(false)
    }

    /**
     * 实际恢复逻辑 (不加锁, 由 [restoreLocked] 包装)。
     *
     * 步骤与原版逐项对应:
     * 1. 逐个 JSON 文件 → DAO 批量 insert (含阅读记录新旧格式)
     * 2. servers.json 解密 → serverDao
     * 3. 直链上传规则 / 主题配置 / 阅读界面配置 (忽略项生效)
     * 4. config.json (无则 config.xml) → prefs 写回
     * 5. 阅读配置项从 prefs 刷新 + 宿主 UI 钩子
     */
    private suspend fun restore(path: String) {
        val hooks = BackupRestoreHooks.get()
        val aes = BackupAES()
        val appDb = AppDbProviders.get()
        val sep = BackupFileOps.separator

        // 1. DAO 数据恢复收敛至单一原子事务 (事务保护 + 消除高频失效分发开销)
        appDb.runInTransactionSuspending {
            fileToListT<Book>(path, "bookshelf.json")?.let { books ->
                books.forEach { book -> book.upType() }
                books.filter { book -> book.isLocal }
                    .forEach { book -> book.coverUrl = FileBook.getCoverPath(book.bookUrl) }
                val newBooks = arrayListOf<Book>()
                val updateBooks = arrayListOf<Book>()
                val ignoreLocalBook = BackupConfigShared.ignoreLocalBook
                val existingUrls = appDb.bookDao.allBookUrlsWithName().map { it.bookUrl }.toHashSet()
                books.forEach { book ->
                    if (ignoreLocalBook && book.isLocal) {
                        return@forEach
                    }
                    if (book.bookUrl in existingUrls) {
                        updateBooks.add(book)
                    } else {
                        newBooks.add(book)
                    }
                }
                if (updateBooks.isNotEmpty()) {
                    appDb.bookDao.update(*updateBooks.toTypedArray())
                }
                if (newBooks.isNotEmpty()) {
                    appDb.bookDao.insert(*newBooks.toTypedArray())
                }
            }
            fileToListT<Bookmark>(path, "bookmark.json")?.let {
                appDb.bookmarkDao.insert(*it.toTypedArray())
            }
            fileToListT<KeywordHighlight>(path, "keywordHighlight.json")?.let {
                appDb.keywordHighlightDao.insert(*it.toTypedArray())
            }
            fileToListT<BookGroup>(path, "bookGroup.json")?.let {
                appDb.bookGroupDao.insert(*it.toTypedArray())
            }
            fileToListT<BookSource>(path, "bookSource.json")?.let {
                appDb.bookSourceDao.insert(*it.toTypedArray())
                // 恢复备份 REPLACE 整批书源行: 全量失效源缓存
                SourceHelp.evictAll()
            }
            fileToListT<OldRssSource>(path, "rssSources.json")?.let {
                appDb.bookSourceDao.insert(*it.map { old -> old.toBookSource() }.toTypedArray())
                SourceHelp.evictAll()
            }
            fileToListT<ReplaceRule>(path, "replaceRule.json")?.let {
                appDb.replaceRuleDao.insert(*it.toTypedArray())
            }
            fileToListT<SearchKeyword>(path, "searchHistory.json")?.let {
                appDb.searchKeywordDao.insert(*it.toTypedArray())
            }
            fileToListT<RuleSub>(path, "sourceSub.json")?.let {
                appDb.ruleSubDao.insert(*it.toTypedArray())
            }
            fileToListT<TxtTocRule>(path, "txtTocRule.json")?.let {
                appDb.txtTocRuleDao.insert(*it.toTypedArray())
            }
            fileToListT<HttpTTS>(path, "httpTTS.json")?.let {
                appDb.httpTTSDao.insert(*it.toTypedArray())
            }
            fileToListT<DictRule>(path, "dictRule.json")?.let {
                appDb.dictRuleDao.insert(*it.toTypedArray())
            }
            fileToListT<SourceFilterRule>(path, "sourceFilterRule.json")?.let {
                appDb.sourceFilterRuleDao.insert(*it.toTypedArray())
            }
            fileToListT<KeyboardAssist>(path, "keyboardAssists.json")?.let {
                appDb.keyboardAssistsDao.insert(*it.toTypedArray())
            }

            currentCoroutineContext().ensureActive()
            restoreReadRecord(path)

            // 2. servers.json 解密 (若加密, 与原版同逻辑)
            runCatching {
                val serversFile = path + sep + "servers.json"
                if (BackupFileOps.exists(serversFile)) {
                    var json = BackupFileOps.readText(serversFile)
                    if (!json.isJsonArray()) {
                        json = aes.decryptStr(json)
                    }
                    GSON.fromJsonArray<Server>(json).getOrNull()?.let {
                        appDb.serverDao.insert(*it.toTypedArray())
                    }
                }
            }.onFailure {
                // 块内 serverDao.insert 是挂起取消点, 首行 ensureActive 把取消放出去, 不当成"恢复出错"记日志
                currentCoroutineContext().ensureActive()
                AppLog.put("恢复服务器配置出错\n${it.message}", it, tag = TAG)
            }
        }

        currentCoroutineContext().ensureActive()

        // 3.1 直链上传规则 (原版: ACache.put(ruleFileName, json) 原样写回)
        runCatching {
            val ruleFile = path + sep + ruleFileName
            if (BackupFileOps.exists(ruleFile)) {
                DirectLinkUploadStoreProviders.get()
                    ?.putConfigJson(BackupFileOps.readText(ruleFile))
            }
        }.onFailure {
            AppLog.put("恢复直链上传出错\n${it.message}", it, tag = TAG)
        }

        // 3.2 主题配置: 覆盖 themeConfig.json 后重载 (原版 delete + copyTo + ThemeConfig.upConfig())
        runCatching {
            val themeConfigFile = path + sep + BackupShared.THEME_CONFIG_FILE_NAME
            if (BackupFileOps.exists(themeConfigFile)) {
                BackupFileOps.delete(BackupShared.themeConfigFilePath)
                BackupFileOps.copyFile(themeConfigFile, BackupShared.themeConfigFilePath)
                hooks.onThemeConfigRestored()
            }
        }.onFailure {
            AppLog.put("恢复主题出错\n${it.message}", it, tag = TAG)
        }

        // 3.3 阅读界面配置 (备份忽略项勾选「阅读界面」时跳过, 与原版一致)
        if (!BackupConfigShared.ignoreReadConfig) {
            runCatching {
                val readConfigFile = path + sep + ReadBookConfigShared.configFileName
                if (BackupFileOps.exists(readConfigFile)) {
                    val readBookConfig = ReadBookConfigProviders.get()
                    BackupFileOps.delete(readBookConfig.configFilePath)
                    BackupFileOps.copyFile(readConfigFile, readBookConfig.configFilePath)
                    readBookConfig.initConfigs()
                }
            }.onFailure {
                AppLog.put("恢复阅读界面出错\n${it.message}", it, tag = TAG)
            }
            runCatching {
                val shareConfigFile = path + sep + ReadBookConfigShared.shareConfigFileName
                if (BackupFileOps.exists(shareConfigFile)) {
                    val readBookConfig = ReadBookConfigProviders.get()
                    BackupFileOps.delete(readBookConfig.shareConfigFilePath)
                    BackupFileOps.copyFile(shareConfigFile, readBookConfig.shareConfigFilePath)
                    readBookConfig.initShareConfig()
                }
            }.onFailure {
                AppLog.put("恢复阅读界面出错\n${it.message}", it, tag = TAG)
            }
        }

        currentCoroutineContext().ensureActive()

        // 4. config.json → prefs 写回; 无 config.json 时读旧版 config.xml (宿主钩子)
        runCatching {
            val configMap = mutableMapOf<String, Any?>()
            val configFile = path + sep + "config.json"
            if (BackupFileOps.exists(configFile)) {
                decodeAnyMapOrNull(BackupFileOps.readText(configFile))?.let { configMap.putAll(it) }
            } else {
                hooks.readLegacyConfig(path)?.let { configMap.putAll(it) }
            }
            val prefs = PreferenceProviders.get()
            // WebDav 四项作为一批提交: 与配置快照读取共用同一把窄锁, 避免快照读到半批配置
            val webDavValues = configMap.filterKeys { it in WEB_DAV_CONFIG_KEYS }
            configMap.forEach { (key, value) ->
                if (key in WEB_DAV_CONFIG_KEYS) return@forEach
                if (key != "useZhLayout" && BackupConfigShared.keyIsNotIgnore(key)) {
                    when (key) {
                        // 真身在 filesDir JSON 文件: 恢复直接写回文件 (writeText 自带失败兜底)
                        HomeTabHelpShared.PREF_KEY ->
                            FilesJsonStore.writeText(HomeTabHelpShared.FILE_NAME, value.toString())

                        PinnedExploreHelp.PREF_KEY ->
                            FilesJsonStore.writeText(PinnedExploreHelp.FILE_NAME, value.toString())

                        else -> runCatching { putPrefByType(prefs, key, value) }
                            .onFailure {
                                // 单 key 失败只跳过该 key, 不中断整批: 桌面端 java.util.prefs
                                // key ≤ 80 / value ≤ 8192, 历史备份中的动态超长 key
                                // (如 video_progress_<超长url>) 会在此抛 IllegalArgumentException
                                AppLog.put(
                                    "恢复配置项失败, 已跳过: $key\n${it.message}",
                                    it,
                                    tag = TAG
                                )
                            }
                    }
                }
            }
            if (webDavValues.isNotEmpty()) {
                AppWebDavShared.withConfigBatch {
                    webDavValues.forEach { (key, value) ->
                        if (!BackupConfigShared.keyIsNotIgnore(key)) return@forEach
                        if (key == PreferKey.webDavPassword) {
                            runCatching { aes.decryptStr(value.toString()) }
                                .getOrNull()?.let { prefs.putString(key, it) }
                                ?: run {
                                    // 解密失败: 若当前 webDavPassword 也为空, 用密文兜底
                                    if (prefs.getString(PreferKey.webDavPassword, "").isBlank()) {
                                        prefs.putString(key, value.toString())
                                    }
                                }
                        } else {
                            runCatching { putPrefByType(prefs, key, value) }
                                .onFailure {
                                    AppLog.put(
                                        "恢复配置项失败, 已跳过: $key\n${it.message}",
                                        it,
                                        tag = TAG
                                    )
                                }
                        }
                    }
                }
            }
            // 这两个 key 恢复写的是文件不是 prefs, 清内存缓存让下次读取重新 load
            HomeTabHelpShared.invalidate()
            PinnedExploreHelp.invalidate()
        }.onFailure {
            AppLog.put("恢复配置出错\n${it.message}", it, tag = TAG)
        }

        // 5. 阅读配置项从 prefs 刷新 (与原版 ReadBookConfig.apply { ... } 一致)
        runCatching {
            val prefs = PreferenceProviders.get()
            ReadBookConfigProviders.get().apply {
                comicStyleSelect = prefs.getInt(PreferKey.comicStyleSelect, 0)
                readStyleSelect = prefs.getInt(PreferKey.readStyleSelect, 0)
                shareLayout = prefs.getBoolean(PreferKey.shareLayout, false)
                hideStatusBar = prefs.getBoolean(PreferKey.hideStatusBar, false)
                hideNavigationBar = prefs.getBoolean(PreferKey.hideNavigationBar, false)
                autoReadSpeed = prefs.getInt(PreferKey.autoReadSpeed, 46)
            }
        }.onFailure {
            AppLog.put("刷新阅读配置出错\n${it.message}", it, tag = TAG)
        }

        currentCoroutineContext().ensureActive()
        // 5.5 图集落位: customImg/、bg/ 恢复到文件根; oldCovers/ 是独立命名空间,
        // 恢复到平台 coversDir, 避免与 customImg/covers 混用。
        runCatching {
            val filesBase = AppFilesDirs.get().externalFilesDir ?: AppFilesDirs.get().filesDir
            listOf("customImg", "bg").forEach { dirName ->
                val srcDir = path + sep + dirName
                if (BackupFileOps.exists(srcDir)) {
                    copyImageDirToRoot(srcDir, filesBase + sep + dirName)
                }
            }
        }.onFailure {
            AppLog.put("恢复图集出错\n${it.message}", it, tag = TAG)
        }
        val coversDir = AppFilesDirs.get().coversDir
        if (coversDir != null) {
            val oldCoversSrc = listOf(
                path + sep + "oldCovers",
                path + sep + "coverCache"
            ).firstOrNull { BackupFileOps.exists(it) }
            if (oldCoversSrc != null) {
                try {
                    copyImageDirToRoot(oldCoversSrc, coversDir)
                } catch (e: Exception) {
                    AppLog.put("恢复本地与遗留封面出错\n${e.message}", e, tag = TAG)
                    throw e
                }
            }
        }

        // 6. 宿主 UI 钩子 (app 端: toast 成功 + 图标切换 + 日夜间应用)
        // 配置 (含 WebDav 账号密码/地址) 刚被整批覆盖: 旧凭据必须重建,
        // 否则恢复后仍用旧凭据请求。恢复已成功, 认证失败只记日志不打断;
        // 重建放后台入口: 挂在本流程的页面作用域上会在用户退页时被抢断
        AppWebDavShared.reloadAuthorizationInBackground {
            AppLog.put("恢复后 WebDav 凭据重建失败\n${it.message}", it, tag = TAG)
        }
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

    /**
     * 恢复阅读记录。
     *
     * 兼容两类备份结构：
     * 1. 1A 紧凑映射 (Map<String, List<List<Long>>>): `{ "书名": [ [startSec, endSec], ... ] }`
     * 2. 传统对象数组: `[ {"bookName": "...", "startSec": ..., "endSec": ...}, ... ]`
     *    与远古累计时长 `[ {"bookName": "...", "readTime": ..., "lastRead": ...}, ... ]` (走 [restoreOldRecord] 迁移)
     *
     * 导入前统一经 [ReadRecord.mergeIntervals] 融合重叠与接续切片后批量写入。
     */
    private suspend fun restoreReadRecord(path: String) {
        val file = path + BackupFileOps.separator + "readRecord.json"
        if (!BackupFileOps.exists(file)) return
        val json = runCatching { BackupFileOps.readText(file) }.getOrNull()?.trim() ?: return
        if (json.isEmpty()) return

        val dao = AppDbProviders.get().readRecordDao
        val nowSec = systemCurrentTimeMillis() / 1000
        val rawRecords = arrayListOf<ReadRecord>()

        if (json.startsWith("{")) {
            // 1A 紧凑映射结构: { "书名": [ [startSec, endSec], ... ] }
            runCatching {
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
            }.onFailure {
                AppLog.put("readRecord.json 紧凑格式解析出错\n${it.message}", it, toast = true, tag = TAG)
            }
        } else {
            // 兼容传统 JSON 数组格式
            val backups = runCatching {
                GSON.fromJsonArray<ReadRecordBackup>(json).getOrThrow()
            }.onFailure {
                AppLog.put("readRecord.json 读取解析出错\n${it.message}", it, toast = true, tag = TAG)
            }.getOrNull()

            backups?.forEach { b ->
                if (b.bookName.isEmpty()) return@forEach
                if (b.startSec > 0 && b.endSec > b.startSec) {
                    rawRecords.add(ReadRecord(b.bookName, b.day, b.startSec, b.endSec))
                } else if (b.readTime > 0) {
                    val endSec0 = if (b.lastRead > 0) b.lastRead / 1000 else nowSec
                    val day0 = if (b.day != 0) b.day else ReadRecord.dayKey(endSec0)
                    restoreOldRecord(rawRecords, b.bookName, day0, b.readTime / 1000, endSec0)
                }
            }
        }

        if (rawRecords.isNotEmpty()) {
            val merged = ReadRecord.mergeIntervals(rawRecords)
            dao.insert(*merged.toTypedArray())
        }
    }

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
     * 通用: 读 JSON 文件 → 反序列化为 List<T>。
     *
     * 文件不存在返回 null; 解析失败记录日志并 toast (与原版一致), 不抛。
     */
    private inline fun <reified T> fileToListT(path: String, fileName: String): List<T>? {
        return runCatching {
            val file = path + BackupFileOps.separator + fileName
            if (!BackupFileOps.exists(file)) {
                AppLog.putDebug("阅读恢复备份 $fileName 文件不存在", tag = TAG)
                return null
            }
            val json = BackupFileOps.readText(file)
            GSON.fromJsonArray<T>(json).getOrThrow()
        }.onFailure {
            AppLog.put("$fileName\n读取解析出错\n${it.message}", it, toast = true, tag = TAG)
        }.getOrNull()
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

    /**
     * 把 Any? 配置值按类型写入 [PreferenceProviders]。
     *
     * 与 app 端 [io.legado.app.help.storage.Restore] 中 `defaultSharedPreferences.edit`
     * 分支同语义: 支持 Int/Boolean/Long/Float/Double/String 五种类型, Long/Double 超出
     * Int 范围走 putLong, 否则走 putInt (与 app 端完全一致)。
     */
    private fun putPrefByType(
        prefs: io.legado.app.help.config.PreferenceProvider,
        key: String,
        value: Any?
    ) {
        when (value) {
            is Int -> prefs.putInt(key, value)
            is Boolean -> prefs.putBoolean(key, value)
            is Long -> {
                if (value >= Int.MIN_VALUE && value <= Int.MAX_VALUE) {
                    prefs.putInt(key, value.toInt())
                } else {
                    prefs.putLong(key, value)
                }
            }
            is Float -> prefs.putFloat(key, value)
            is Double -> {
                if (value == value.toLong().toDouble()) {
                    val longValue = value.toLong()
                    if (longValue >= Int.MIN_VALUE && longValue <= Int.MAX_VALUE) {
                        prefs.putInt(key, longValue.toInt())
                    } else {
                        prefs.putLong(key, longValue)
                    }
                } else {
                    prefs.putFloat(key, value.toFloat())
                }
            }
            is String -> prefs.putString(key, value)
        }
    }
}
