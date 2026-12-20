package io.legado.app.ui.route

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.RadioButton
import androidx.compose.material.RadioButtonDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.sp
import io.legado.app.constant.AppLog
import io.legado.app.constant.DirUsage
import io.legado.app.constant.PreferKey
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.effectiveBookSaveDir
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.HelpVersion
import io.legado.app.help.config.LocalConfigKeys
import io.legado.app.help.config.LocalConfigProviders
import io.legado.app.help.config.LocalConfigShared
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.storage.BackupCategory
import io.legado.app.help.storage.BackupConfigShared
import io.legado.app.help.storage.BackupShared
import io.legado.app.help.storage.RestoreMode
import io.legado.app.help.storage.RestoreShared
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppCheckbox
import io.legado.app.ui.compose.component.AppSelectorDialog
import io.legado.app.ui.compose.component.AppTitleBar
import io.legado.app.ui.compose.preference.rememberPrefState
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.config.BackupConfigScreen
import io.legado.app.ui.config.BackupConfigScreenModel
import io.legado.app.ui.config.BackupConfigUiEvent
import io.legado.app.ui.dialog.NumberPickerDialog
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.FileFilter
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.reselectBookSaveDir
import io.legado.app.ui.widget.dialog.HelpDialog
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.auto_backup_no_book_save_dir
import legado.ui.generated.resources.backup_dir_unwritable
import legado.ui.generated.resources.backup_fail
import legado.ui.generated.resources.backup_no_destination
import legado.ui.generated.resources.backup_restore
import legado.ui.generated.resources.backup_success
import legado.ui.generated.resources.backup_category_book_source
import legado.ui.generated.resources.backup_category_bookmark
import legado.ui.generated.resources.backup_category_bookshelf
import legado.ui.generated.resources.backup_category_images
import legado.ui.generated.resources.backup_category_read_record
import legado.ui.generated.resources.backup_category_rules
import legado.ui.generated.resources.backup_category_search_history
import legado.ui.generated.resources.backup_category_settings
import legado.ui.generated.resources.backup_content
import legado.ui.generated.resources.backup_content_all
import legado.ui.generated.resources.backup_content_selected
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.help
import legado.ui.generated.resources.ic_help
import legado.ui.generated.resources.loading
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.restore
import legado.ui.generated.resources.restore_ignore
import legado.ui.generated.resources.restore_mode_merge
import legado.ui.generated.resources.restore_mode_merge_summary
import legado.ui.generated.resources.restore_mode_overwrite
import legado.ui.generated.resources.restore_mode_overwrite_summary
import legado.ui.generated.resources.restore_mode_title
import legado.ui.generated.resources.select_restore_file
import legado.ui.generated.resources.unlimited
import legado.ui.generated.resources.web_dav_account_s
import legado.ui.generated.resources.web_dav_pw_s
import legado.ui.generated.resources.web_dav_url_s
import legado.ui.generated.resources.webdav_max_backup_count_keep
import legado.ui.generated.resources.webdav_max_backup_count_t
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * BackupConfig 路由下沉函数: 装配 shared [BackupConfigScreenModel] + [BackupConfigScreen]。
 *
 * 点击型交互经构造函数 lambda 注入:
 * - 从本地 zip 恢复: 用 [PlatformServiceProviders] 文件选择器 + [RestoreShared] 实现
 *   (对照 app 端 restoreDoc.launch + viewModel.restore)
 * - 备份忽略项: 用 [AppAlertDialog] 多选列表 + [BackupConfigShared] 实现
 *   (对照 app 端 backupIgnore alert multiChoiceItems)
 * - 备份: [BackupShared.backupLocked] + [WaitDialog] (对照 app 端 BackupConfigHost.backup + WaitDialog)
 * - 恢复: [AppWebDavShared.checkAuthorization] (只校验, 不建目录) + [AppWebDavShared.getBackupNames]
 *   + [AppSelectorDialog] +
 *   [AppWebDavShared.restoreWebDav] + [WaitDialog]; WebDav 无备份时弹 [AppAlertDialog] 回退本地
 *   (对照 app 端 BackupConfigHost.restore + viewModel.loadBackupNames + selector + restoreWebDav)
 */
@Composable
fun BackupConfigRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val appConfig = remember { AppConfigProviders.get() }

    // Summary 占位符 (对照 app 端 getString(R.string.xxx))
    val webDavUrlSStr = stringResource(Res.string.web_dav_url_s)
    val webDavAccountSStr = stringResource(Res.string.web_dav_account_s)
    val webDavPwSStr = stringResource(Res.string.web_dav_pw_s)
    // 未设置书籍保存位置时靠 WebDav 兜底: 网盘也未配就不存在备份出口, 两种情形分别告知
    val autoBackupNoDirWarning = stringResource(Res.string.auto_backup_no_book_save_dir)
    val noBackupDestinationWarning = stringResource(Res.string.backup_no_destination)
    // 保存位置已设置但写不进去时不静默丢本地副本, 逐次告知
    val backupDirUnwritableWarning = stringResource(Res.string.backup_dir_unwritable)
    val bookSaveDirPref by rememberPrefState(PreferKey.defaultBookTreeUri) {
        it.getStringOrNull(PreferKey.defaultBookTreeUri)
    }
    val webDavUrlPref by rememberPrefState(PreferKey.webDavUrl) {
        it.getStringOrNull(PreferKey.webDavUrl)
    }
    val webDavAccountPref by rememberPrefState(PreferKey.webDavAccount) {
        it.getStringOrNull(PreferKey.webDavAccount)
    }
    val webDavDirPref by rememberPrefState(PreferKey.webDavDir) {
        it.getStringOrNull(PreferKey.webDavDir)
    }
    val webDavDeviceNamePref by rememberPrefState(PreferKey.webDavDeviceName) {
        it.getStringOrNull(PreferKey.webDavDeviceName)
    }
    // 密码摘要跟随偏好: 认证失败时底层会清空已存密码, 摘要若只在进页时算一次,
    // 会继续显示旧星号, 让用户误以为密码还在
    val webDavPasswordPref by rememberPrefState(PreferKey.webDavPassword) {
        it.getStringOrNull(PreferKey.webDavPassword)
    }
    // 顶栏标题 (对照 app 端 R.string.backup_restore)
    val titleStr = stringResource(Res.string.backup_restore)
    // 动作/对话框文案 (对照 app 端 R.string.restore/select_restore_file/ok/cancel)
    val restoreStr = stringResource(Res.string.restore)
    val selectRestoreFileStr = stringResource(Res.string.select_restore_file)
    val okStr = stringResource(Res.string.ok)
    val cancelStr = stringResource(Res.string.cancel)
    // 备份成功/失败 toast (对照 app 端 R.string.backup_success / backup_fail)
    val backupSuccessStr = stringResource(Res.string.backup_success)
    val backupFailStr = stringResource(Res.string.backup_fail)
    // 恢复列表加载等待文案 (对照 app 端 R.string.loading)
    val loadingStr = stringResource(Res.string.loading)

    val webDavMaxBackupCountPref by rememberPrefState(PreferKey.webDavMaxBackupCount) {
        it.getInt(PreferKey.webDavMaxBackupCount, 0)
    }
    val unlimitedStr = stringResource(Res.string.unlimited)
    val keepBackupCountStr = stringResource(
        Res.string.webdav_max_backup_count_keep, webDavMaxBackupCountPref
    )
    val webDavMaxBackupCountSummary =
        if (webDavMaxBackupCountPref > 0) keepBackupCountStr else unlimitedStr
    val backupExcludePref by rememberPrefState(PreferKey.backupExclude) {
        it.getString(PreferKey.backupExclude)
    }
    val excludedBackupCategoryKeys = remember(backupExcludePref) {
        BackupConfigShared.excludedBackupCategories()
    }
    val selectedBackupCategoryCount =
        BackupCategory.entries.count { it.key !in excludedBackupCategoryKeys }
    val backupContentTitleStr = stringResource(Res.string.backup_content)
    val backupContentAllStr = stringResource(Res.string.backup_content_all)
    val backupContentSelectedStr = stringResource(
        Res.string.backup_content_selected,
        selectedBackupCategoryCount,
        BackupCategory.entries.size,
    )
    val backupContentSummary =
        if (selectedBackupCategoryCount == BackupCategory.entries.size) backupContentAllStr
        else backupContentSelectedStr

    // 帮助对话框 (对照 app 端 menu_help + 首次进入 showHelp("webDavHelp"))
    var showHelpDialog by remember { mutableStateOf(false) }
    var showRestoreIgnore by remember { mutableStateOf(false) }
    // WaitDialog 状态 + 后台任务 Job (取消用), 对照 app 端 WaitDialog.from(activity) + onCancelListener
    var waitDialogMessage by remember { mutableStateOf<String?>(null) }
    var backupRestoreJob by remember { mutableStateOf<Job?>(null) }
    // WebDav 备份列表 selector 状态 (对照 app 端 activity.selector)
    var showRestoreSelector by remember { mutableStateOf(false) }
    var backupNames by remember { mutableStateOf<List<String>>(emptyList()) }
    // WebDav 无备份时回退本地 alert (对照 app 端 activity.alert "WebDav无备份文件")
    var showNoBackupAlert by remember { mutableStateOf(false) }
    var showMaxBackupCountDialog by remember { mutableStateOf(false) }
    var showBackupContentDialog by remember { mutableStateOf(false) }
    var restoreTarget by remember { mutableStateOf<RestoreTarget?>(null) }
    var restoreMode by remember { mutableStateOf(RestoreMode.MERGE) }

    // lateinit 让 onBackup lambda 内可引用 screenModel.dispatch
    // (factory 内部 lambda 延迟执行, 实际调用时 screenModel 已赋值)
    lateinit var screenModel: BackupConfigScreenModel

    // 启动备份协程: WaitDialog 显示 backup 文案, 完成后自动隐藏, Job 暂存供 WaitDialog 取消
    // (对照 app 端 WaitDialog.from(activity).setText("备份") + viewModel.backup)
    // 协程跑在 screenModel.scope (生命周期与 ScreenModel 绑定, 而非组合), 修复组合销毁后
    // 延迟回调 scope.launch 抛 ForgottenCoroutineScopeException
    val startBackup: (String?, Boolean) -> Unit = { backupPath, uploadToWebDav ->
        backupRestoreJob = screenModel.scope.launch {
            // 对照 app 端 ConfigViewModel.backup: "备份中…" → backupLocked → 成功 toast 备份成功
            waitDialogMessage = "备份中…"
            try {
                withContext(IoDispatcher) {
                    // 对照 app 端 WebDav 配置变更即刷新 authorization (upWebDavConfig):
                    // KMP 无 prefs 变更承接, 备份前显式 upConfig 刷新, 失败不阻断本地备份
                    runCatching { AppWebDavShared.upConfig() }
                        .onFailure {
                            AppLog.put("BackupConfigRoute onBackup upConfig 失败\n${it.message}", it)
                        }
                }
                withContext(IoDispatcher) {
                    BackupShared.backupLocked(backupPath, uploadToWebDav)
                }
                // 对照 app 端 onSuccess { toastOnUi(R.string.backup_success) }
                Toasters.get().toast(backupSuccessStr)
            } catch (e: CancellationException) {
                // 取消不当作失败上报 (对照 app 端 Coroutine dispatchCallback 的 isActive 守卫)
                throw e
            } catch (e: Exception) {
                // 对照 app 端 onError { AppLog.put("备份出错\n...") + toastOnUi(R.string.backup_fail, ...) }
                AppLog.put("备份出错\n${e.message}", e)
                Toasters.get().toast(backupFailStr.format(e.message))
            } finally {
                waitDialogMessage = null
            }
        }
    }

    // 从本地 zip 恢复: 先 SAF 选文件, 选定后弹恢复模式选择框, 确认后再带 RestoreMode 执行恢复
    val startRestoreFromLocal: () -> Unit = {
        backupRestoreJob = screenModel.scope.launch {
            val path = withContext(IoDispatcher) {
                PlatformServiceProviders.get().files
                    .pickFile(FileFilter(extensions = listOf("zip")))
            } ?: return@launch
            restoreMode = RestoreMode.MERGE
            restoreTarget = RestoreTarget.LocalZip(path)
        }
    }

    // 恢复模式确认后执行: WebDAV 名称与本地 zip 路径共用同一入口
    val startRestore: (RestoreTarget, RestoreMode) -> Unit = { target, mode ->
        restoreTarget = null
        backupRestoreJob = screenModel.scope.launch {
            waitDialogMessage = "恢复中…"
            try {
                when (target) {
                    is RestoreTarget.WebDav ->
                        try {
                            withContext(IoDispatcher) { AppWebDavShared.restoreWebDav(target.name, mode) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 对照 app 端 onError { AppLog.put("WebDav恢复出错\n...") + toastOnUi("WebDav恢复出错\n...") }
                            AppLog.put("WebDav恢复出错\n${e.message}", e)
                            Toasters.get().toast("WebDav恢复出错\n${e.message}")
                        }
                    is RestoreTarget.LocalZip ->
                        withContext(IoDispatcher) { RestoreShared.restoreFromZip(target.path, mode) }
                }
            } finally {
                waitDialogMessage = null
            }
        }
    }

    screenModel = screenModelStore.getOrCreateTyped(entry) {
        BackupConfigScreenModel(
            // 备份: 临时包先产出, 再按出口分发 —— 网盘配置了就上传, "书籍保存位置"可用就落本地,
            // 两者各走各的, 缺一个不影响另一个 (未设置保存位置时不再拦住整次备份)
            onBackup = { uploadToWebDav ->
                val services = PlatformServiceProviders.get()
                screenModel.scope.launch {
                    val savedPath = effectiveBookSaveDir()
                    val canWrite = savedPath != null && withContext(IoDispatcher) {
                        services.files.checkWrite(savedPath, DirUsage.BookTree)
                    }
                    val backupPath = if (canWrite) {
                        savedPath
                    } else if (uploadToWebDav) {
                        // 有网盘出口: 本地副本跳过, 备份照常上传
                        if (savedPath != null) Toasters.get().toast(backupDirUnwritableWarning)
                        null
                    } else {
                        // 仅本地备份 (长按) 时本地是唯一出口: 拉起目录选择器, 取消即中止
                        if (!reselectBookSaveDir()) return@launch
                        effectiveBookSaveDir()
                    }
                    startBackup(backupPath, uploadToWebDav)
                }
            },
            // 恢复: upConfig + getBackupNames, 有则 AppSelectorDialog 选 → restoreWebDav; 无则 alert 回退本地
            // (对照 app 端 BackupConfigHost.restore + viewModel.loadBackupNames + selector + restoreWebDav)
            onRestore = {
                backupRestoreJob = screenModel.scope.launch {
                    // 对照 app 端 loadBackupNames: 列表加载显示 R.string.loading
                    waitDialogMessage = loadingStr
                    try {
                        withContext(IoDispatcher) {
                            // 恢复是只读入口: 只校验认证拿到可用凭据, 不建目录
                            runCatching { AppWebDavShared.checkAuthorization() }
                                .onFailure {
                                    AppLog.put(
                                        "BackupConfigRoute onRestore 认证校验失败\n${it.message}",
                                        it
                                    )
                                }
                        }
                        // 对照 app 端 loadBackupNames onSuccess/onError:
                        // 拉取失败 toast "WebDavError\n{msg}" 后仍按空列表走"无备份"回退本地;
                        // 坚果云列表 >700 条时 toast 清理提示
                        var names: List<String> = emptyList()
                        var errorMsg: String? = null
                        var tooManyHint: String? = null
                        withContext(IoDispatcher) {
                            try {
                                names = AppWebDavShared.getBackupNames()
                                if (AppWebDavShared.isJianGuoYun && names.size > 700) {
                                    tooManyHint = "由于坚果云限制列出文件数量，部分备份可能未显示，请及时清理旧备份"
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                AppLog.put("获取WebDav备份列表出错\n${e.message}", e)
                                errorMsg = "WebDavError\n${e.message}"
                            }
                        }
                        waitDialogMessage = null
                        errorMsg?.let { Toasters.get().toast(it) }
                        tooManyHint?.let { Toasters.get().toast(it) }
                        if (names.isNotEmpty()) {
                            backupNames = names
                            showRestoreSelector = true
                        } else {
                            showNoBackupAlert = true
                        }
                    } finally {
                        // 正常完成/取消/异常均清 WaitDialog
                        waitDialogMessage = null
                    }
                }
            },
            onRestoreFromLocal = {
                // 对照 app 端 restoreDoc.launch (HandleFileContract.FILE + allowExtensions=zip)
                startRestoreFromLocal()
            },
            onRestoreIgnore = { showRestoreIgnore = true },
        )
    }
    val state by screenModel.state.collectAsState()

    LaunchedEffect(Unit) {
        // 对照原版 onViewCreated: 首次进入弹 webDavHelp (LocalConfig.backupHelpVersionIsLast)
        // 版本标记存 "local" prefs (LocalConfigStore), 与 app 端 LocalConfig 同存储, 老用户升级不重复弹
        val local = LocalConfigProviders.get()
        val isLastHelp = LocalConfigShared.isLastVersion(
            lastVersion = HelpVersion.backupHelp,
            versionKey = LocalConfigKeys.backupHelpVersion,
            firstOpenKey = LocalConfigKeys.firstBackup,
            getInt = local::getInt,
            getBoolean = local::getBoolean,
            putInt = local::putInt,
        )
        if (!isLastHelp) showHelpDialog = true
    }

    // 地址/账号/子目录/设备名摘要随偏好刷新 (对照原版 onSharedPreferenceChanged 即时刷 summary):
    // keyed effect 首跑即初始化, 此后偏好变更(含本页对话框确认)自动重算
    LaunchedEffect(webDavUrlPref) {
        screenModel.dispatch(
            BackupConfigUiEvent.UpdateWebDavUrlSummary(
                appConfig.webDavUrl.ifBlank { webDavUrlSStr }
            )
        )
    }
    LaunchedEffect(webDavAccountPref) {
        screenModel.dispatch(
            BackupConfigUiEvent.UpdateWebDavAccountSummary(
                appConfig.webDavAccount.ifBlank { webDavAccountSStr }
            )
        )
    }
    LaunchedEffect(webDavDirPref) {
        screenModel.dispatch(
            BackupConfigUiEvent.UpdateWebDavDirSummary(appConfig.webDavDir)
        )
    }
    LaunchedEffect(webDavDeviceNamePref) {
        screenModel.dispatch(
            BackupConfigUiEvent.UpdateWebDavDeviceNameSummary(appConfig.webDavDeviceName)
        )
    }
    // 密码摘要随密码偏好刷新: 认证失败会把已存密码清掉, 不重算会继续显示旧星号
    LaunchedEffect(webDavPasswordPref) {
        val pw = webDavPasswordPref.orEmpty()
        screenModel.dispatch(
            BackupConfigUiEvent.UpdateWebDavPasswordSummary(
                if (pw.isEmpty()) webDavPwSStr else "*".repeat(pw.length)
            )
        )
    }

    Column(Modifier.fillMaxSize()) {
        AppTitleBar(
            title = titleStr,
            onBack = { navigator.pop() },
            actions = {
                // 对照 app 端 menu_help → showHelp("webDavHelp")
                IconButton(onClick = { showHelpDialog = true }) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_help),
                        contentDescription = stringResource(Res.string.help),
                        tint = AppTheme.colors.primaryText,
                    )
                }
            },
        )
        BackupConfigScreen(
            webDavUrlSummary = state.webDavUrlSummary,
            webDavAccountSummary = state.webDavAccountSummary,
            webDavPasswordSummary = state.webDavPasswordSummary,
            webDavDirSummary = state.webDavDirSummary,
            webDavDeviceNameSummary = state.webDavDeviceNameSummary,
            webDavMaxBackupCountSummary = webDavMaxBackupCountSummary,
            backupContentSummary = backupContentSummary,
            bookSaveDirWarning = when {
                !bookSaveDirPref.isNullOrBlank() -> null
                webDavAccountPref.isNullOrBlank() -> noBackupDestinationWarning
                else -> autoBackupNoDirWarning
            },
            onBookSaveDirPick = { screenModel.scope.launch { reselectBookSaveDir() } },
            onWebDavBackup = { screenModel.dispatch(BackupConfigUiEvent.Backup) },
            onWebDavBackupLong = { screenModel.dispatch(BackupConfigUiEvent.BackupLocal) },
            onWebDavRestore = { screenModel.dispatch(BackupConfigUiEvent.Restore) },
            onWebDavRestoreLong = { screenModel.dispatch(BackupConfigUiEvent.RestoreFromLocal) },
            onRestoreIgnore = { screenModel.dispatch(BackupConfigUiEvent.RestoreIgnore) },
            onBackupContent = { showBackupContentDialog = true },
            onWebDavConfigChanged = {
                screenModel.dispatch(BackupConfigUiEvent.WebDavConfigChanged)
            },
            onWebDavMaxBackupCount = { showMaxBackupCountDialog = true },
        )
    }

    // 备份忽略项多选对话框 (对照 app 端 backupIgnore: alert multiChoiceItems)
    if (showRestoreIgnore) {
        val titles = remember { BackupConfigShared.ignoreTitle.toList() }
        val keys = remember { BackupConfigShared.ignoreKeys.toList() }
        // 对照 app 端 checkedItems = BooleanArray(ignoreKeys.size) { ignoreConfig[keys[it]] ?: false }
        // 用 mutableStateListOf 让勾选状态变化能触发 Checkbox 重组
        val checkedStates = remember {
            mutableStateListOf<Boolean>().apply {
                repeat(keys.size) { add(BackupConfigShared.ignoreConfig[keys[it]] ?: false) }
            }
        }
        AppAlertDialog(
            onDismissRequest = {
                // 对照 app 端 onDismiss { saveIgnoreConfig() }
                BackupConfigShared.saveIgnoreConfig()
                showRestoreIgnore = false
            },
            title = stringResource(Res.string.restore_ignore),
            okButton = AlertButton(text = stringResource(Res.string.ok)) {
                BackupConfigShared.saveIgnoreConfig()
                showRestoreIgnore = false
            },
        ) {
            // 多选列表 (对照 app 端 multiChoiceItems 交互; 样式为 Compose 近似: 左右不叠加额外边距(内容槽 8dp) + 上下 8 + 12 间距 + toggleable Checkbox)
            Column {
                titles.forEachIndexed { index, title ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checkedStates[index],
                                role = Role.Checkbox,
                                onValueChange = {
                                    checkedStates[index] = it
                                    BackupConfigShared.ignoreConfig[keys[index]] = it
                                },
                            )
                            .padding(vertical = DesignTokens.spacingDefault),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.spacingMd),
                    ) {
                        AppCheckbox(
                            checked = checkedStates[index],
                            onCheckedChange = null,
                        )
                        Text(
                            text = title,
                            color = AppTheme.colors.primaryText,
                            fontSize = 16.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    // 备份/恢复进度对话框 (对照 app 端 WaitDialog.from(activity).setText + onCancelListener)
    waitDialogMessage?.let { msg ->
        WaitDialog(
            visible = true,
            message = msg,
            onDismissRequest = {
                // 对照 app 端 onCancelListener = { viewModel.cancelBackupRestore() }
                backupRestoreJob?.cancel()
                waitDialogMessage = null
            },
        )
    }

    // WebDav 备份列表 selector (对照 app 端 activity.selector(title, items))
    if (showRestoreSelector) {
        AppSelectorDialog(
            onDismissRequest = { showRestoreSelector = false },
            title = selectRestoreFileStr,
            items = backupNames,
            onItemSelected = { index ->
                val name = backupNames.getOrNull(index)
                if (name != null) {
                    showRestoreSelector = false
                    restoreMode = RestoreMode.MERGE
                    restoreTarget = RestoreTarget.WebDav(name)
                }
            },
        )
    }

    // WebDav 无备份 alert (对照 app 端 activity.alert "WebDav无备份文件, 将从本地备份恢复")
    if (showNoBackupAlert) {
        AppAlertDialog(
            onDismissRequest = { showNoBackupAlert = false },
            title = restoreStr,
            okButton = AlertButton(text = okStr) {
                showNoBackupAlert = false
                // 回退本地: 同 onRestoreFromLocal (对照 app 端 alert okButton { restoreFromLocal() })
                startRestoreFromLocal()
            },
            cancelButton = AlertButton(text = cancelStr),
        ) {
            // 对照 app 端 setMessage("WebDav无备份文件\n将从本地备份恢复。")
            Text(
                text = "WebDav无备份文件\n将从本地备份恢复。",
                color = AppTheme.colors.primaryText,
            )
        }
    }

    // 备份保留数量数值选择器: 1..30 = 保留份数, 中性按钮不限制写 0
    if (showMaxBackupCountDialog) {
        NumberPickerDialog(
            title = stringResource(Res.string.webdav_max_backup_count_t),
            value = if (webDavMaxBackupCountPref == 0) 5 else webDavMaxBackupCountPref,
            range = 1..30,
            neutralButtonText = stringResource(Res.string.unlimited),
            onNeutral = {
                PreferenceProviders.get().putInt(PreferKey.webDavMaxBackupCount, 0)
                showMaxBackupCountDialog = false
            },
            onConfirm = { PreferenceProviders.get().putInt(PreferKey.webDavMaxBackupCount, it) },
            onDismiss = { showMaxBackupCountDialog = false },
        )
    }

    // 备份内容分类多选: 全不选时禁用确定, 确认后写入排除列表并由 rememberPrefState 刷新 Summary
    if (showBackupContentDialog) {
        val backupCategoryTitles = listOf(
            stringResource(Res.string.backup_category_bookshelf),
            stringResource(Res.string.backup_category_bookmark),
            stringResource(Res.string.backup_category_read_record),
            stringResource(Res.string.backup_category_book_source),
            stringResource(Res.string.backup_category_rules),
            stringResource(Res.string.backup_category_search_history),
            stringResource(Res.string.backup_category_settings),
            stringResource(Res.string.backup_category_images),
        )
        val selectedBackupCategories = remember {
            mutableStateListOf<BackupCategory>().apply {
                addAll(
                    BackupCategory.entries.filter {
                        BackupConfigShared.isBackupCategoryEnabled(it)
                    }
                )
            }
        }
        AppAlertDialog(
            onDismissRequest = { showBackupContentDialog = false },
            title = backupContentTitleStr,
            okButton = AlertButton(
                text = okStr,
                enabled = selectedBackupCategories.isNotEmpty(),
                onClick = {
                    val excluded = BackupCategory.entries
                        .filterNot { it in selectedBackupCategories }
                        .map { it.key }
                        .toSet()
                    BackupConfigShared.setExcludedBackupCategories(excluded)
                    showBackupContentDialog = false
                },
            ),
            cancelButton = AlertButton(text = cancelStr),
        ) {
            Column {
                BackupCategory.entries.forEachIndexed { index, category ->
                    val checked = category in selectedBackupCategories
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checked,
                                role = Role.Checkbox,
                                onValueChange = { enabled ->
                                    if (enabled) selectedBackupCategories.add(category)
                                    else selectedBackupCategories.remove(category)
                                },
                            )
                            .padding(vertical = DesignTokens.spacingDefault),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.spacingMd),
                    ) {
                        AppCheckbox(checked = checked, onCheckedChange = null)
                        Text(
                            text = backupCategoryTitles[index],
                            color = AppTheme.colors.primaryText,
                            fontSize = 16.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    // 恢复模式选择框: WebDAV 选定备份名或本地选定 zip 后弹出, 确认后再执行恢复
    restoreTarget?.let { target ->
        val restoreModeTitle = stringResource(Res.string.restore_mode_title)
        val mergeTitle = stringResource(Res.string.restore_mode_merge)
        val mergeSummary = stringResource(Res.string.restore_mode_merge_summary)
        val overwriteTitle = stringResource(Res.string.restore_mode_overwrite)
        val overwriteSummary = stringResource(Res.string.restore_mode_overwrite_summary)
        AppAlertDialog(
            onDismissRequest = { restoreTarget = null },
            title = restoreModeTitle,
            okButton = AlertButton(text = okStr) {
                startRestore(target, restoreMode)
            },
            cancelButton = AlertButton(text = cancelStr),
        ) {
            Column(Modifier.selectableGroup()) {
                RestoreModeOptionRow(
                    title = mergeTitle,
                    summary = mergeSummary,
                    selected = restoreMode == RestoreMode.MERGE,
                    onClick = { restoreMode = RestoreMode.MERGE },
                )
                RestoreModeOptionRow(
                    title = overwriteTitle,
                    summary = overwriteSummary,
                    selected = restoreMode == RestoreMode.OVERWRITE,
                    onClick = { restoreMode = RestoreMode.OVERWRITE },
                )
            }
        }
    }

    // 帮助对话框 (对照 app 端 showHelp("webDavHelp"): menu_help + 首次进入)
    if (showHelpDialog) {
        HelpDialog(fileName = "webDavHelp", onDismiss = { showHelpDialog = false })
    }
}

private sealed interface RestoreTarget {
    data class WebDav(val name: String) : RestoreTarget
    data class LocalZip(val path: String) : RestoreTarget
}

@Composable
private fun RestoreModeOptionRow(
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = DesignTokens.spacingMd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.spacingMd),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = colors.accent,
                unselectedColor = colors.secondaryText,
            ),
        )
        Column(Modifier.weight(1f)) {
            Text(title, color = colors.primaryText, fontSize = 16.sp)
            Text(
                summary,
                color = colors.secondaryText,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = DesignTokens.spacingDefault),
            )
        }
    }
}
