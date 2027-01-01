package io.legado.app.help.storage

import io.legado.app.constant.AppLog
import io.legado.app.constant.BOOK_BACKUP_DIR_NAME
import io.legado.app.constant.PreferKey
import io.legado.app.constant.ThreadSafeDateFormat
import io.legado.app.data.AppDbProviders
import io.legado.app.data.dao.sortedByLocalizedOrder
import io.legado.app.data.entities.ReadRecord
import io.legado.app.exception.InvalidBooksDirException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.DirectLinkUploadStoreProviders
import io.legado.app.help.HomeTabHelpShared
import io.legado.app.help.PinnedExploreHelp
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.config.ReadBookConfigProviders
import io.legado.app.help.config.ReadBookConfigShared
import io.legado.app.help.config.ThemeConfigProviders
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.book.bookSaveSubDir
import io.legado.app.help.book.effectiveBookSaveDir
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.i18n.AppStringKey
import io.legado.app.help.i18n.appString
import io.legado.app.help.ruleFileName
import io.legado.app.help.storage.BackupShared.backupLocked
import io.legado.app.help.sync.CloudImages
import io.legado.app.help.sync.CloudSources
import io.legado.app.help.sync.PluginBackupProviders
import io.legado.app.help.sync.SyncCategory
import io.legado.app.help.sync.SyncDataTarget
import io.legado.app.help.sync.SyncGroup
import io.legado.app.help.sync.TVBOX_BACKUP_FILES
import io.legado.app.help.sync.syncDataTargets
import io.legado.app.help.storage.BackupShared.backupPath
import io.legado.app.help.storage.BackupShared.mutex
import io.legado.app.utils.GSON
import io.legado.app.utils.normalizeFileName
import io.legado.app.utils.randomUUIDString
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.toJson
import io.legado.app.ui.compose.platform.syncGetString
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive

internal fun newWorkDir(prefix: String): String {
    val parent = bookSaveSubDir(AppFilesDirs.get().cacheDir, BOOK_BACKUP_DIR_NAME)
    BackupFileOps.createFolderIfNotExist(parent)
    return bookSaveSubDir(parent, prefix + randomUUIDString())
}

/**
 * 备份流程 (KMP 共享版, 全平台唯一实现)。
 *
 * # 职责
 * 条目收集 / JSON 序列化 / zip 打包 / 本地复制全部在这里,
 * app 端 [io.legado.app.help.storage.Backup] 只剩 autoBack 调度与 Android 钩子
 * (SAF content:// 复制、LocalConfig.lastBackup), 经
 * [BackupRestoreHooks] 注入, 保证各端走同一条核心路径。
 *
 * # 与原 app 端实现的对应
 * - 路径: [AppFilesDirs] 替代 appCtx.filesDir / externalFiles (同值)
 * - 配置 dump: [PreferenceProviders.getAll] 替代 defaultSharedPreferences.all (Android 同源)
 * - 文件 IO / zip: [BackupFileOps] 替代 FileUtils / ZipUtils (jvm actual 即原实现)
 * - 备份文件名/内容/顺序与原版逐项一致, 老备份文件可直接恢复
 */
object BackupShared {

    private const val TAG = "Backup"

    /** 主题配置文件名 (与 app 端 `ThemeConfig.configFileName` 一致)。 */
    const val THEME_CONFIG_FILE_NAME = "themeConfig.json"

    /** 主题配置落盘路径 (与 app 端 `ThemeConfig.configFilePath` 同值)。 */
    val themeConfigFilePath: String
        get() = AppFilesDirs.get().filesDir + BackupFileOps.separator + THEME_CONFIG_FILE_NAME

    /** 备份工作目录名 (相对于 [AppFilesDirs.filesDir])。 */
    private const val BACKUP_DIR_NAME = "backup"

    /** 备份 zip 临时文件名。 */
    private const val ZIP_FILE_NAME = "tmp_backup.zip"

    /** 备份文件名时间戳格式 (yyyy-MM-dd)。 */
    private val datePattern by lazy { ThreadSafeDateFormat("yyyy-MM-dd") }

    /** 互斥锁, 防止并发备份 (与 app 端 [io.legado.app.help.storage.Backup.mutex] 同语义)。 */
    private val mutex = Mutex()

    /** [RestoreShared.restoreFromZip] 解压备份所用的目录。 */
    val backupPath: String
        get() {
            val base = AppFilesDirs.get().filesDir
            return base + BackupFileOps.separator + BACKUP_DIR_NAME
        }

    /** 原版兼容保留的临时路径标识 (备份临时 zip 已移入各自任务目录，不再写入或清理此路径)。 */
    val zipFilePath: String
        get() {
            val base = AppFilesDirs.get().externalFilesDir ?: AppFilesDirs.get().filesDir
            return base + BackupFileOps.separator + ZIP_FILE_NAME
        }

    private val backupFileNames: Array<String> = arrayOf(
        "bookshelf.json",
        "bookmark.json",
        "keywordHighlight.json",
        "bookGroup.json",
        "bookSource.json",
        "bookSourceVariables.json",
        "sourceLogin.json",
        "replaceRule.json",
        "readRecord.json",
        "searchHistory.json",
        "sourceSub.json",
        "txtTocRule.json",
        "httpTTS.json",
        "keyboardAssists.json",
        "dictRule.json",
        "sourceFilterRule.json",
        "servers.json",
        ruleFileName,
        ReadBookConfigShared.configFileName,
        ReadBookConfigShared.shareConfigFileName,
        THEME_CONFIG_FILE_NAME,
        "config.json"
    )

    /** autoBack 自身的互斥, 避免多入口并发触发自动备份。 */
    private val autoBackMutex = Mutex()

    /** 备份保留数量为 0 时不进行备份 (自动与手动本地备份均不执行)。 */
    fun isBackupEnabled(): Boolean =
        PreferenceProviders.get().getInt(PreferKey.webDavMaxBackupCount, -1) != 0

    /** 检查是否满足每日自动备份条件 (距上次备份超过 1 天且未关闭备份)。 */
    fun shouldAutoBackup(): Boolean {
        val lastBackup = BackupRestoreHooks.get().getLastBackup()
        return isBackupEnabled() && lastBackup + 86_400_000L < systemCurrentTimeMillis()
    }

    /**
     * 本地自动备份 (有本地保存位置且距上次备份超过一天时触发)。
     *
     * 发起即返回 (启动路径用); 需要等它落完盘的收尾路径用 [autoBackAwait]。
     */
    fun autoBack(
        destinationPath: String? = effectiveBookSaveDir(),
    ) {
        Coroutine.async {
            autoBackAwait(destinationPath)
        }.onError {
            AppLog.put("自动备份失败\n${it.message}", it, tag = TAG)
        }
    }

    /**
     * 自动备份的可等待入口 (退出前收尾用)。
     *
     * 收尾路径必须等它跑完: [autoBack] 发起即返回, 调用方进程紧接着结束会把写到一半的
     * 备份截断 (文件名带时间戳, 不覆盖旧备份, 但会留下一个不可用的半成品)。
     */
    suspend fun autoBackAwait(
        destinationPath: String? = effectiveBookSaveDir(),
    ) {
        // 规则订阅的每日更新挂在自动备份这批时机上 (退出阅读页 / 退出程序 / 退到后台), 节流各算各的:
        // 订阅读自己的 RuleSub.update, 备份读 lastBackup, 互不推迟。
        // 发起即返回不在这里等: 订阅地址失效时等网络超时会把每次退出都拖住;
        // 挑选时已把该条订阅的下次尝试时间推到次日, 失败或中断都等次日时机再试, 不写半份数据。
        RuleSubAutoUpdate.run()
        if (!shouldAutoBackup()) return
        val localDirectory = destinationPath?.takeIf { it.isNotBlank() } ?: return
        autoBackMutex.withLock {
            if (!shouldAutoBackup()) return
            backupLocked(localDirectory)
        }
    }

    /**
     * 本地备份执行入口 (互斥锁保护), zip 落在 [destinationPath] 下的 [BOOK_BACKUP_DIR_NAME] 子目录。
     * Android 的 content:// 目录由 [BackupRestoreHook.copyBackupTo] 处理。
     *
     * @param destinationPath 本地备份目录 (书籍保存位置)
     * @return 已保留在本地的备份 zip 绝对路径
     * @throws InvalidBooksDirException 未设置保存位置时
     */
    suspend fun backupLocked(
        destinationPath: String? = effectiveBookSaveDir(),
    ): String? {
        if (!isBackupEnabled()) return null
        return mutex.withLock {
            backup(destinationPath)
        }
    }

    /**
     * 为一次 Web 下载生成独占的临时备份文件。
     *
     * 文件名包含 UUID，成品落在 cacheDir/backup 下；锁释放后后续备份不会覆盖已返回给响应流的文件。
     * 调用方必须在响应关闭时删除返回文件。
     */
    suspend fun backupForDownload(): String {
        return mutex.withLock {
            val directory = AppFilesDirs.get().cacheDir
            val fileName = "backup-download-${randomUUIDString()}.zip"
            val filePath = bookSaveSubDir(
                bookSaveSubDir(directory, BOOK_BACKUP_DIR_NAME),
                fileName,
            )
            var delivered = false
            var failure: Throwable? = null
            try {
                val result = backup(
                    destinationPath = directory,
                    localFileNameOverride = fileName,
                )
                delivered = true
                result
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                if (!delivered) {
                    cleanupArtifacts(filePath, failure)
                }
            }
        }
    }

    /**
     * 实际备份逻辑 (不加锁, 由 [backupLocked] 包装): 导出 JSON → 打包临时 zip → 落本地目录 → 清理临时产物。
     */
    private suspend fun backup(
        destinationPath: String?,
        localFileNameOverride: String? = null,
    ): String {
        val excludedCategories = BackupConfigShared.excludedBackupCategories()
        if (syncDataTargets.all { it.key in excludedCategories }) {
            throw NoStackTraceException(syncGetString("backup_no_category_selected"))
        }
        val localDirectory = destinationPath?.takeIf { it.isNotBlank() }
            ?: throw InvalidBooksDirException(appString(AppStringKey.no_books_dir))
        fun enabled(target: SyncDataTarget): Boolean = target.key !in excludedCategories
        val workDirPath = newWorkDir("backup-work-")
        val tempZipPath = workDirPath + BackupFileOps.separator + ZIP_FILE_NAME
        var failure: Throwable? = null
        try {
            val hooks = BackupRestoreHooks.get()
            AppLog.putDebug("开始备份 path:$destinationPath", tag = TAG)
            hooks.onBackupStart()
            val pathsWithImages = packBackupFiles(workDirPath, ::enabled)

            val localFileName = localFileNameOverride ?: nowZipFileName()
            val backupDir = bookSaveSubDir(localDirectory, BOOK_BACKUP_DIR_NAME)
            val localZipPath = bookSaveSubDir(backupDir, localFileName)
            if (!BackupFileOps.zipFiles(pathsWithImages, tempZipPath)) {
                error(syncGetString("backup_zip_failed"))
            }
            val maxLocalCount = if (localFileNameOverride == null) {
                PreferenceProviders.get().getInt(PreferKey.webDavMaxBackupCount, -1)
            } else {
                -1
            }
            if (!hooks.copyBackupTo(
                    tempZipPath,
                    localDirectory,
                    localFileName,
                    BOOK_BACKUP_DIR_NAME,
                    maxLocalCount,
                )
            ) {
                BackupFileOps.copyFile(tempZipPath, localZipPath)
                if (maxLocalCount > 0) {
                    pruneLocalBackupsInDir(backupDir, maxLocalCount, localFileName)
                }
            }
            currentCoroutineContext().ensureActive()
            return localZipPath
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            cleanupArtifacts(workDirPath, failure)
        }
    }

    /** 导出标准备份内容到 [workDirPath]，返回待打包文件/目录绝对路径列表。 */
    private suspend fun packBackupFiles(
        workDirPath: String,
        enabled: (SyncDataTarget) -> Boolean,
    ): List<String> {
        val reading = SyncDataTarget.Group(SyncGroup.READING)
        val bookSource = SyncDataTarget.Category(SyncCategory.BOOK_SOURCE)
        val sourceLogin = SyncDataTarget.Category(SyncCategory.SOURCE_LOGIN)
        val rules = SyncDataTarget.Group(SyncGroup.RULES)
        val config = SyncDataTarget.Group(SyncGroup.CONFIG)
        val imagesEnabled = enabled(reading) || enabled(config)
        val imageKeys = LinkedHashSet<String>()
        val aes = BackupAES()
        BackupFileOps.createFolderIfNotExist(workDirPath)
        val appDb = AppDbProviders.get()

            if (enabled(reading)) {
                writeListToJson(
                    CloudImages.exportBooks(appDb.bookDao.all().filterNot { it.isNotShelf }, imageKeys),
                    "bookshelf.json",
                    workDirPath,
                )
                writeListToJson(
                    CloudImages.exportGroups(appDb.bookGroupDao.all(), imageKeys),
                    "bookGroup.json",
                    workDirPath,
                )
                writeListToJson(appDb.bookmarkDao.all().sortedByLocalizedOrder(), "bookmark.json", workDirPath)
                writeListToJson(appDb.keywordHighlightDao.all(), "keywordHighlight.json", workDirPath)
                writeReadRecords(appDb.readRecordDao.all(), "readRecord.json", workDirPath)
            }
            if (enabled(bookSource)) {
                val bookSources = appDb.bookSourceDao.all()
                writeListToJson(bookSources, "bookSource.json", workDirPath)
                // 扩展 apk 与 TVBox 配置随书源分类打包 (无宿主端跳过)
                PluginBackupProviders.get()?.let { provider ->
                    val job = currentCoroutineContext()[Job]
                    val apks = provider.installedApks()
                    if (apks.isNotEmpty()) {
                        val apkDir = workDirPath + BackupFileOps.separator + "extensions"
                        BackupFileOps.createFolderIfNotExist(apkDir)
                        apks.forEach {
                            BackupFileOps.copyFile(it.path, apkDir + BackupFileOps.separator + it.pkgName + ".apk", job)
                        }
                    }
                    val tvboxFiles = TVBOX_BACKUP_FILES.map { provider.tvBoxFile(it) }.filter(BackupFileOps::exists)
                    if (tvboxFiles.isNotEmpty()) {
                        val tvboxDir = workDirPath + BackupFileOps.separator + "tvbox"
                        BackupFileOps.createFolderIfNotExist(tvboxDir)
                        tvboxFiles.forEach {
                            BackupFileOps.copyFile(
                                it, tvboxDir + BackupFileOps.separator + it.substringAfterLast(BackupFileOps.separator), job,
                            )
                        }
                    }
                }
                if (bookSources.isNotEmpty()) {
                    BackupFileOps.writeText(
                        workDirPath + BackupFileOps.separator + "bookSourceVariables.json",
                        CloudSources.snapshotVariables(bookSources, aes).toString()
                    )
                    if (enabled(sourceLogin)) {
                        BackupFileOps.writeText(
                            workDirPath + BackupFileOps.separator + "sourceLogin.json",
                            CloudSources.snapshotLogin(bookSources, aes).toString()
                        )
                    }
                }
            }
            if (enabled(rules)) {
                writeListToJson(appDb.replaceRuleDao.all(), "replaceRule.json", workDirPath)
                writeListToJson(appDb.ruleSubDao.all(), "sourceSub.json", workDirPath)
                writeListToJson(appDb.sourceFilterRuleDao.all(), "sourceFilterRule.json", workDirPath)
                writeListToJson(appDb.txtTocRuleDao.all(), "txtTocRule.json", workDirPath)
                writeListToJson(appDb.httpTTSDao.all(), "httpTTS.json", workDirPath)
                writeListToJson(appDb.keyboardAssistsDao.all(), "keyboardAssists.json", workDirPath)
                writeListToJson(appDb.dictRuleDao.all(), "dictRule.json", workDirPath)
            }
            if (enabled(config)) {
                writeListToJson(appDb.searchKeywordDao.all(), "searchHistory.json", workDirPath)
                GSON.toJson(appDb.serverDao.all()).let { json ->
                    val encrypted = aes.runCatching { encryptBase64(json) }.getOrDefault(json)
                    BackupFileOps.writeText(
                        workDirPath + BackupFileOps.separator + "servers.json",
                        encrypted
                    )
                }
            }

            currentCoroutineContext().ensureActive()

            // 3. 阅读界面配置 / 主题配置 (设置分类) 与直链上传规则 (规则分类)
            // runCatching 只兜 provider 取值 (某平台未注册时跳过该项); 写盘失败不吞,
            // 与原版一致直接中止整个备份, 避免"备份成功但缺文件"
            if (enabled(config)) {
                val readBookConfig = runCatching { ReadBookConfigProviders.get() }
                    .onFailure { AppLog.put("备份 readConfig 出错\n${it.message}", it) }
                    .getOrNull()
                if (readBookConfig != null) {
                    BackupFileOps.writeText(
                        workDirPath + BackupFileOps.separator + ReadBookConfigShared.configFileName,
                        GSON.toJson(CloudImages.exportStyles(readBookConfig.configList, imageKeys))
                    )
                    BackupFileOps.writeText(
                        workDirPath + BackupFileOps.separator + ReadBookConfigShared.shareConfigFileName,
                        GSON.toJson(CloudImages.exportStyles(readBookConfig.shareConfig, imageKeys))
                    )
                }
                val themeConfig = runCatching { ThemeConfigProviders.get() }
                    .onFailure { AppLog.put("备份 themeConfig 出错\n${it.message}", it) }
                    .getOrNull()
                if (themeConfig != null) {
                    BackupFileOps.writeText(
                        workDirPath + BackupFileOps.separator + THEME_CONFIG_FILE_NAME,
                        GSON.toJson(themeConfig.getConfigList())
                    )
                }
            }
            if (enabled(rules)) {
                // get() 未注册即返回 null (等价原版 getConfig() 为 null 时跳过), 无需 runCatching
                DirectLinkUploadStoreProviders.get()?.getConfig()?.let { rule ->
                    BackupFileOps.writeText(
                        workDirPath + BackupFileOps.separator + ruleFileName,
                        GSON.toJson(rule)
                    )
                }
            }

            currentCoroutineContext().ensureActive()

            // 4. config.json dump 全量配置 (设置分类; 过滤忽略项, webDavPassword 加密, 与原版一致)
            if (enabled(config)) {
                val configMap = mutableMapOf<String, Any>()
                PreferenceProviders.get().getAll().forEach { (key, value) ->
                    if (BackupConfigShared.keyIsNotIgnore(key)) {
                        when (key) {
                            PreferKey.webDavPassword -> {
                                val plain = when (value) {
                                    is JsonPrimitive -> value.content
                                    is String -> value
                                    else -> value.toString()
                                }
                                configMap[key] = aes.runCatching {
                                    encryptBase64(plain)
                                }.getOrDefault(plain)
                            }

                            // Set<String> (SharedPreferences 合法值类型) 转 List 再序列化,
                            // 否则 toJsonElement 走 toString() 分支写成字符串, 与原版 Gson 的数组不兼容
                            else -> value?.let {
                                configMap[key] = if (it is Set<*>) it.toList() else it
                            }
                        }
                    }
                }
                // homeTabs/exploreFavorites 真身在 filesDir JSON 文件, 内容塞回 config.json
                // 保持原有备份通道 (文件不存在说明从未使用, 跳过)
                listOf(
                    HomeTabHelpShared.FILE_NAME to HomeTabHelpShared.PREF_KEY,
                    PinnedExploreHelp.FILE_NAME to PinnedExploreHelp.PREF_KEY,
                ).forEach { (fileName, prefKey) ->
                    if (BackupConfigShared.keyIsNotIgnore(prefKey)) {
                        FilesJsonStore.readText(fileName)?.let { configMap[prefKey] = it }
                    }
                }
                BackupFileOps.writeText(
                    workDirPath + BackupFileOps.separator + "config.json",
                    GSON.toJson(CloudImages.exportSettings(configMap, imageKeys))
                )
            }

            currentCoroutineContext().ensureActive()

            val paths = backupFileNames.mapNotNull { name ->
                val p = workDirPath + BackupFileOps.separator + name
                if (BackupFileOps.exists(p)) p else null
            }
            val stagedPlugins = listOf("extensions", "tvbox")
                .map { workDirPath + BackupFileOps.separator + it }
                .filter(BackupFileOps::exists)
            val stagedImages = if (imagesEnabled) {
                CloudImages.stageBackupImages(workDirPath, imageKeys)
            } else {
                emptyList()
            }
            val pathsWithImages = paths + stagedPlugins + stagedImages
            if (pathsWithImages.isEmpty()) {
                throw NoStackTraceException(syncGetString("backup_selected_empty"))
            }
            return pathsWithImages
    }

    /** 清理本轮单个产物路径；主流程失败时清理异常作为 suppressed 附着而不覆盖原异常。 */
    private fun cleanupArtifacts(path: String, primaryFailure: Throwable?) {
        try {
            BackupFileOps.delete(path)
            check(!BackupFileOps.exists(path)) { syncGetString("backup_cleanup_failed", path) }
        } catch (cleanupFailure: Throwable) {
            if (primaryFailure == null) throw cleanupFailure
            if (cleanupFailure !== primaryFailure) primaryFailure.addSuppressed(cleanupFailure)
        }
    }

    /** 写入 List<Any> 为 JSON 到 [dirPath]/[fileName]。空列表跳过 (与原版一致)。 */
    private suspend fun writeListToJson(list: List<Any>, fileName: String, dirPath: String) {
        currentCoroutineContext().ensureActive()
        if (list.isEmpty()) {
            AppLog.putDebug("阅读备份 $fileName 列表为空", tag = TAG)
            return
        }
        AppLog.putDebug("阅读备份 $fileName 列表大小 ${list.size}", tag = TAG)
        BackupFileOps.writeText(
            dirPath + BackupFileOps.separator + fileName,
            GSON.toJson(list)
        )
    }

    /** 写入阅读记录为 1A+1C 紧凑 Map 结构 (区间融合 + 按书名归组)。空列表跳过。 */
    private suspend fun writeReadRecords(records: List<ReadRecord>, fileName: String, dirPath: String) {
        currentCoroutineContext().ensureActive()
        if (records.isEmpty()) {
            AppLog.putDebug("阅读备份 $fileName 列表为空", tag = TAG)
            return
        }
        val merged = ReadRecord.mergeIntervals(records)
        val recordMap = merged.groupBy { it.bookName }.mapValues { (_, list) ->
            list.map { listOf(it.startSec, it.endSec) }
        }
        val count = recordMap.values.sumOf { it.size }
        AppLog.putDebug("阅读备份 $fileName 原始 ${records.size} 条, 合并后 $count 条", tag = TAG)
        BackupFileOps.writeText(
            dirPath + BackupFileOps.separator + fileName,
            GSON.toJson(recordMap)
        )
    }

    /**
     * 生成当前备份 zip 文件名 (与原版 getNowZipFileName 一致)。
     *
     * 始终为带日期的文件名: `backup{yyyy-MM-dd}.zip` / `backup{yyyy-MM-dd}-{deviceName}.zip`。
     */
    fun nowZipFileName(): String {
        val backupDate = datePattern.format(systemCurrentTimeMillis())
        val deviceName = AppConfigProviders.get().webDavDeviceName
        return if (deviceName.isNotBlank()) {
            "backup${backupDate}-${deviceName}.zip"
        } else {
            "backup${backupDate}.zip"
        }.normalizeFileName()
    }

    /** 兼容保留的无参清理入口：各任务自行清理本次目录或文件，不再删除共享备份目录或临时路径。 */
    fun clearCache() = Unit
}
