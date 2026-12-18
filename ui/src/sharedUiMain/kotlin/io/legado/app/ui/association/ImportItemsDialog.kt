package io.legado.app.ui.association

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.SourceFilterRule
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppAutoCompleteField
import io.legado.app.ui.compose.component.AppCheckbox
import io.legado.app.ui.compose.component.AppDialog
import io.legado.app.ui.compose.component.AppDialogSizes
import io.legado.app.ui.compose.component.AppDialogSurface
import io.legado.app.ui.compose.component.AppDropdownMenu
import io.legado.app.ui.compose.component.AppSwitch
import io.legado.app.ui.compose.component.AppTextButton
import io.legado.app.ui.compose.component.appDialogSize
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.widget.dialog.CodeDialog
import io.legado.app.ui.widget.dialog.WaitDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.toJson
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add_group
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.custom_group_summary
import legado.ui.generated.resources.diy_edit_source_group
import legado.ui.generated.resources.diy_edit_source_group_title
import legado.ui.generated.resources.diy_source_group
import legado.ui.generated.resources.group_name
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.import_book_source
import legado.ui.generated.resources.import_replace_rule
import legado.ui.generated.resources.import_state_existing
import legado.ui.generated.resources.import_state_new
import legado.ui.generated.resources.import_state_update
import legado.ui.generated.resources.keep_enable
import legado.ui.generated.resources.keep_group
import legado.ui.generated.resources.keep_original_name
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.select_new_source
import legado.ui.generated.resources.select_update_source
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** 列表项与本地库的比对状态 (对照 app 端 Import*Dialog itemState 三态文案)。 */
enum class ImportItemState { NEW, UPDATE, EXISTING }

/**
 * 勾选导入对话框 VM 适配接口, 抹平各 Import*ViewModelShared 的字段名差异
 * (allSources/allRules、checkSources/checkRules), 供 [ImportItemsDialog] 统一渲染。
 */
interface ImportItemsVm {
    /** 提交任务所属作用域 (VM/会话寿命): 关闭等待提示不撤销已开始的写入。 */
    val scope: CoroutineScope

    /** 提交态由 VM 持有: 对话框重建后同批不能再次提交; 提交瞬间冻结本次负载。 */
    val submitState: StateFlow<ImportSubmitState>

    fun recordSubmitResult(result: ImportSubmitResult)

    fun beginSubmit(checked: List<Boolean>): Boolean

    fun endSubmit()

    /** 已提交但缓存维护失败/未完成时的缓存-only 重试: 不重写数据; null=成功, 否则新告警。 */
    suspend fun repairCaches(): String?

    /** 缓存维护协程被取消/未启动: 结束运行态, 转成可重试的未完成告警。 */
    fun markCacheInterrupted() = Unit

    /** 缓存-only 重试开始: 返回本次重试身份; null=未接纳, 调用方不得启动 IO。 */
    fun markCacheRetrying(): Long? = null

    /** 只结束指定身份的重试; null=成功, 非空=失败/未完成原因。 */
    fun finishCacheRetry(attempt: Long, warning: String?): Boolean = false

    /** 解析时算出的默认勾选, 只作 UI 勾选状态的初值 (勾选是纯 UI 瞬态状态, VM 不持有)。 */
    val defaultChecked: List<Boolean>
    fun itemLabel(index: Int): String
    fun itemState(index: Int): ImportItemState

    /** 确认导入: 等待真实写入结果, 失败抛异常; 提交后的缓存告警归 [ImportSubmitResult]. */
    suspend fun importSelectAwait(checked: List<Boolean>)
    fun itemJson(index: Int): String

    /** CodeDialog 保存回写, 默认不支持 (对照 app 端 ImportTxtTocRuleDialog 无 Callback)。 */
    fun updateItemFromJson(index: Int, json: String): Boolean = false
}

/**
 * 通用勾选导入对话框 (iOS/鸿蒙用): 逐条复选 + 新增/更新/已有标记 + 全选/取消全选 +
 * 单条 CodeDialog 源码预览/编辑 + 确认后仅入库勾选项。
 * 交互语义对照 app 端 Import*Dialog, 容器样式对照 CodeDialog/DesktopImportDialog (MD2+Arco)。
 */
@Composable
fun ImportItemsDialog(
    title: String,
    vm: ImportItemsVm,
    onDismiss: () -> Unit,
    onImported: (selectCount: Int) -> Unit = {},
    // 解析进行中/解析失败态 (desktop 在对话框内触发下载+解析, 需透传给 ImportListScaffold;
    // iOS/鸿蒙在调用点解析完成后才弹本对话框, 走默认值)
    loading: Boolean = false,
    errorText: String? = null,
    // 容器 Surface 尺寸约束 (默认统一窗口尺寸, 调用方可覆盖)
    surfaceModifier: Modifier = Modifier.appDialogSize(),
    titleActions: @Composable RowScope.(checked: MutableList<Boolean>, writing: Boolean) -> Unit = { _, _ -> },
    checkedState: MutableList<Boolean>? = null,
    onCheckedState: ((MutableList<Boolean>) -> Unit)? = null,
) {
    // 勾选是纯 UI 瞬态状态, 用 snapshot list 承载, 初值取 VM 解析时算出的默认勾选。
    // key 带默认勾选长度: deep link/桌面在对话框内解析, 条目是后到的
    val checked = remember(vm, vm.defaultChecked.size) {
        checkedState?.takeIf { it.size == vm.defaultChecked.size }
            ?: vm.defaultChecked.toMutableStateList().also { onCheckedState?.invoke(it) }
    }
    var openIndex by remember { mutableStateOf<Int?>(null) }
    // 写入进行中: 与转圈框可见分开 —— 关闭转圈 (返回键收起提示) 不中断也不解锁确认,
    // 写入期间禁止重复确认
    var writing by remember { mutableStateOf(vm.submitState.value is ImportSubmitState.Writing) }
    // 提交态归 VM: 重建/重组后仍能显示正在写、失败原因, 不会回到可编辑可提交
    val vmSubmitState by vm.submitState.collectAsState()
    // 提交跑在 VM/会话作用域: 收起等待提示或重组不取消已开始的写入
    val scope = vm.scope
    var waitVisible by remember { mutableStateOf(false) }
    // 写入失败提示 (列表保留供重试/取消勾选; 与解析错误 errorText 分开, 后者替代整个列表)
    var writeError by remember { mutableStateOf<String?>(null) }
    // 已提交: 只有缓存维护“真实结束且失败/未完成”才显示重试; 运行中不冒充失败
    val committedState = vmSubmitState as? ImportSubmitState.Committed
    val cacheRepair = committedState?.takeIf { !it.cacheRunning }?.warning
    var cacheBusy by remember { mutableStateOf(false) }
    LaunchedEffect(vmSubmitState) {
        writing = vmSubmitState is ImportSubmitState.Writing
        (vmSubmitState as? ImportSubmitState.Failed)?.let { writeError = it.message }
    }
    val stateNew = stringResource(Res.string.import_state_new)
    val stateUpdate = stringResource(Res.string.import_state_update)
    val stateExisting = stringResource(Res.string.import_state_existing)

    AppDialog(onDismissRequest = onDismiss, properties = AppDialogSizes.properties()) {
        AppDialogSurface(
            modifier = surfaceModifier,
        ) {
            ImportListScaffold(
                title = title,
                loading = loading,
                errorText = errorText,
                itemCount = checked.size,
                selectCount = checked.count { it },
                isSelectAll = checked.all { it },
                itemLabel = { vm.itemLabel(it) },
                itemState = {
                    when (vm.itemState(it)) {
                        ImportItemState.NEW -> stateNew
                        ImportItemState.UPDATE -> stateUpdate
                        ImportItemState.EXISTING -> stateExisting
                    }
                },
                itemChecked = { checked[it] },
                onItemChecked = { index, isChecked -> if (!writing) checked[index] = isChecked },
                onOpen = { if (!writing) openIndex = it },
                onToggleAll = {
                    if (!writing) {
                        val selectAll = checked.all { it }
                        checked.indices.forEach { checked[it] = !selectAll }
                    }
                },
                onCancel = onDismiss,
                onOk = {
                    if (!writing && vm.beginSubmit(checked.toList())) {
                        writing = true
                        waitVisible = true
                        // 提交瞬间的快照: 写入期间勾选变化不影响本次写入与回执数量
                        val selection = checked.toList()
                        val count = selection.count { it }
                        val submitJob = scope.launch {
                            when (val result = runImportSubmit { vm.importSelectAwait(selection) }) {
                                is ImportSubmitResult.Committed -> {
                                    vm.recordSubmitResult(result)
                                    waitVisible = false
                                    val warning = result.cacheWarning
                                    if (warning != null) {
                                        AppLog.put("导入已写入但刷新缓存失败\n$warning", null)
                                        Toasters.get().toast(warning)
                                    }
                                    onImported(
                                        (vm.submitState.value as? ImportSubmitState.Committed)?.count
                                            ?: count
                                    )
                                    if (warning == null) onDismiss()
                                }
                                is ImportSubmitResult.Failed -> {
                                    vm.recordSubmitResult(result)
                                    waitVisible = false
                                    writeError = result.message
                                }
                            }
                        }
                        // 唯一结算点: 正常完成/失败/取消/从未启动都在这里收口
                        submitJob.invokeOnCompletion { cause ->
                            vm.endSubmit()
                            writing = false
                            if (cause is CancellationException) {
                                // 数据已真实提交: 取消只结束显示; 若缓存维护尚未终结, 转成可重试的未完成态
                                waitVisible = false
                                vm.markCacheInterrupted()
                            }
                        }
                    }
                },
                okEnabled = !loading && errorText == null && !writing,
                noticeText = writeError,
                titleActions = { titleActions(checked, writing) },
            )
        }
        cacheRepair?.let { warning ->
            AppAlertDialog(
                title = "缓存刷新失败",
                message = warning,
                onDismissRequest = { onDismiss() },
                okButton = AlertButton(
                    text = "重试",
                    enabled = !cacheBusy && committedState.cacheRunning != true,
                    dismissOnClick = false,
                ) {
                    val attempt = vm.markCacheRetrying()
                    if (attempt != null) {
                        cacheBusy = true
                        val repairJob = scope.launch {
                            try {
                                val next = vm.repairCaches()
                                vm.finishCacheRetry(attempt, next)
                                if (next == null) {
                                    Toasters.get().toast("缓存已刷新")
                                    onDismiss()
                                }
                            } finally {
                                cacheBusy = false
                            }
                        }
                        repairJob.invokeOnCompletion { cause ->
                            if (cause is CancellationException) {
                                vm.finishCacheRetry(attempt, "缓存维护未完成（导入已提交），可重试缓存维护")
                            }
                        }
                    }
                },
                cancelButton = AlertButton(text = "关闭"),
            )
        }
    }

    // 写入转圈 (对照原版 WaitDialog.show + dismissSafe); 返回键只收起提示,
    // 不取消也不解锁写入协程, 与原版 WaitDialog 未设 onCancelListener 一致
    WaitDialog(visible = waitVisible, onDismissRequest = { waitVisible = false })

    openIndex?.let { index ->
        CodeDialog(
            code = vm.itemJson(index),
            disableEdit = false,
            onDismiss = { openIndex = null },
            onSave = { code ->
                vm.updateItemFromJson(index, code)
                openIndex = null
            },
        )
    }
}

/**
 * 书源勾选导入对话框，完整保留原版的选择新增/更新、自定义分组和保留属性选项。
 */
@Composable
fun ImportBookSourceItemsDialog(
    vm: ImportBookSourceViewModelShared,
    onDismiss: () -> Unit,
    onImported: (selectCount: Int) -> Unit = {},
    loading: Boolean = false,
    errorText: String? = null,
    checkedState: MutableList<Boolean>? = null,
    onCheckedState: ((MutableList<Boolean>) -> Unit)? = null,
) {
    val adapter = remember(vm) { ImportBookSourceItemsVm(vm) }
    val config = AppConfigProviders.get()
    var showGroupDialog by remember { mutableStateOf(false) }
    // vm.groupName/isAddGroup 是普通 var, 读它们不会触发重组, 故镜像一份 Compose 状态驱动标题回显
    var groupName by remember(vm) { mutableStateOf(vm.groupName) }
    var isAddGroup by remember(vm) { mutableStateOf(vm.isAddGroup) }
    var keepName by remember { mutableStateOf(config.importKeepName) }
    var keepGroup by remember { mutableStateOf(config.importKeepGroup) }
    var keepEnable by remember { mutableStateOf(config.importKeepEnable) }
    ImportItemsDialog(
        title = stringResource(Res.string.import_book_source),
        vm = adapter,
        onDismiss = onDismiss,
        onImported = onImported,
        loading = loading,
        errorText = errorText,
        checkedState = checkedState,
        onCheckedState = onCheckedState,
        titleActions = { checked, writing ->
            var showMenu by remember { mutableStateOf(false) }
            // 自定义源分组: 常显文本按钮 + 分组回显 (对照原版 import_source.xml showAsAction="always")
            val group = groupName?.takeIf { it.isNotBlank() }
            val groupTitle = if (group == null) {
                stringResource(Res.string.diy_source_group)
            } else {
                val name = stringResource(Res.string.diy_edit_source_group_title, group)
                if (isAddGroup) "+$name" else name
            }
            AppTextButton(
                text = groupTitle,
                color = AppTheme.colors.secondaryText,
                modifier = Modifier.align(Alignment.CenterVertically),
            ) { if (!writing) showGroupDialog = true }
            Box {
                IconButton(onClick = { if (!writing) showMenu = true }) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_more_vert),
                        contentDescription = null,
                        tint = AppTheme.colors.primaryText,
                    )
                }
                AppDropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(onClick = {
                        if (!writing) {
                            showMenu = false
                            adapter.selectNew(checked)
                        }
                    }) { Text(stringResource(Res.string.select_new_source)) }
                    DropdownMenuItem(onClick = {
                        if (!writing) {
                            showMenu = false
                            adapter.selectUpdate(checked)
                        }
                    }) { Text(stringResource(Res.string.select_update_source)) }
                    ImportOptionMenuItem(
                        text = stringResource(Res.string.keep_original_name),
                        checked = keepName,
                    ) {
                        if (!writing) {
                            keepName = !keepName
                            config.importKeepName = keepName
                        }
                    }
                    ImportOptionMenuItem(
                        text = stringResource(Res.string.keep_group),
                        checked = keepGroup,
                    ) {
                        if (!writing) {
                            keepGroup = !keepGroup
                            config.importKeepGroup = keepGroup
                        }
                    }
                    ImportOptionMenuItem(
                        text = stringResource(Res.string.keep_enable),
                        checked = keepEnable,
                    ) {
                        if (!writing) {
                            keepEnable = !keepEnable
                            config.importKeepEnable = keepEnable
                        }
                    }
                }
            }
        },
    )
    if (showGroupDialog) {
        ImportSourceGroupDialog(
            initialGroup = groupName.orEmpty(),
            initialAddGroup = isAddGroup,
            groupsProvider = { AppDbProviders.get().bookSourceDao.allGroups() },
            onConfirm = { group, addGroup ->
                groupName = group.ifBlank { null }
                isAddGroup = addGroup
                vm.groupName = groupName
                vm.isAddGroup = addGroup
                showGroupDialog = false
            },
            onDismiss = { showGroupDialog = false },
        )
    }
}

@Composable
private fun ImportOptionMenuItem(
    text: String,
    checked: Boolean,
    onClick: () -> Unit,
) {
    DropdownMenuItem(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppCheckbox(checked = checked, onCheckedChange = null)
            Text(
                text = text,
                color = AppTheme.colors.primaryText,
                modifier = Modifier.padding(start = DesignTokens.spacingDefault),
            )
        }
    }
}

/**
 * 替换规则勾选导入对话框, 保留原版的自定义分组菜单 (对照 app 端 ImportReplaceRuleDialog)。
 */
@Composable
fun ImportReplaceRuleItemsDialog(
    vm: ImportReplaceRuleViewModelShared,
    onDismiss: () -> Unit,
    onImported: (selectCount: Int) -> Unit = {},
    loading: Boolean = false,
    errorText: String? = null,
    checkedState: MutableList<Boolean>? = null,
    onCheckedState: ((MutableList<Boolean>) -> Unit)? = null,
) {
    val adapter = remember(vm) { ImportReplaceRuleItemsVm(vm) }
    var showGroupDialog by remember { mutableStateOf(false) }
    // 同书源侧: vm 的普通 var 不触发重组, 镜像 Compose 状态驱动标题回显
    var groupName by remember(vm) { mutableStateOf(vm.groupName) }
    var isAddGroup by remember(vm) { mutableStateOf(vm.isAddGroup) }
    ImportItemsDialog(
        title = stringResource(Res.string.import_replace_rule),
        vm = adapter,
        onDismiss = onDismiss,
        onImported = onImported,
        loading = loading,
        errorText = errorText,
        checkedState = checkedState,
        onCheckedState = onCheckedState,
        titleActions = { _, writing ->
            val group = groupName?.takeIf { it.isNotBlank() }
            val groupTitle = if (group == null) {
                stringResource(Res.string.diy_source_group)
            } else {
                val name = stringResource(Res.string.diy_edit_source_group_title, group)
                if (isAddGroup) "+$name" else name
            }
            AppTextButton(
                text = groupTitle,
                color = AppTheme.colors.secondaryText,
                modifier = Modifier.align(Alignment.CenterVertically),
            ) { if (!writing) showGroupDialog = true }
        },
    )
    if (showGroupDialog) {
        ImportSourceGroupDialog(
            initialGroup = groupName.orEmpty(),
            initialAddGroup = isAddGroup,
            groupsProvider = { AppDbProviders.get().replaceRuleDao.allGroups() },
            onConfirm = { group, addGroup ->
                groupName = group.ifBlank { null }
                isAddGroup = addGroup
                vm.groupName = groupName
                vm.isAddGroup = addGroup
                showGroupDialog = false
            },
            onDismiss = { showGroupDialog = false },
        )
    }
}

@Composable
internal fun ImportSourceGroupDialog(
    initialGroup: String,
    initialAddGroup: Boolean,
    groupsProvider: suspend () -> List<String>,
    onConfirm: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var groupName by remember(initialGroup) { mutableStateOf(initialGroup) }
    var addGroup by remember(initialAddGroup) { mutableStateOf(initialAddGroup) }
    // 已有分组候选 (对照 master alertCustomGroup 的 setFilterValues(allGroups())):
    // 书源取 bookSourceDao.allGroups(), 替换规则取 replaceRuleDao.allGroups(), 由调用方注入
    var groups by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        try {
            groups = groupsProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("加载自定义分组失败\n${e.message}", e)
        }
    }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.diy_edit_source_group),
        okButton = AlertButton(stringResource(Res.string.ok)) {
            onConfirm(groupName.trim(), addGroup)
        },
        cancelButton = AlertButton(
            text = stringResource(Res.string.cancel),
            onClick = onDismiss,
        ),
        content = {
            Column(Modifier.fillMaxWidth().padding(horizontal = DesignTokens.spacingDefault)) {
                // 开关块在输入框之上, 标题/副标题竖排占左 + 开关靠右
                // (对照原版 dialog_import_custom_group.xml 的 ConstraintLayout)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { addGroup = !addGroup }
                        .padding(vertical = DesignTokens.spacingDefault),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(Res.string.add_group),
                            color = AppTheme.colors.primaryText,
                        )
                        // 开关含义说明 (对照原版 tv_add_group_s)
                        Text(
                            text = stringResource(Res.string.custom_group_summary),
                            color = AppTheme.colors.secondaryText,
                        )
                    }
                    AppSwitch(
                        checked = addGroup,
                        onCheckedChange = null,
                        modifier = Modifier.padding(start = DesignTokens.spacingDefault),
                    )
                }
                // 自动补全输入框: 聚焦/输入时弹已有分组候选下拉 (对照 master editView.setFilterValues)
                AppAutoCompleteField(
                    value = groupName,
                    onValueChange = { groupName = it },
                    label = stringResource(Res.string.group_name),
                    values = groups,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}

/** 书源适配器 (对照 app 端 ImportBookSourceDialog: lastUpdateTime 比对 + 选新增/选更新)。 */
class ImportBookSourceItemsVm(
    private val vm: ImportBookSourceViewModelShared,
) : ImportItemsVm {
    override val defaultChecked: List<Boolean> get() = vm.defaultChecked

    override fun itemLabel(index: Int): String = vm.allSources[index].bookSourceName

    override fun itemState(index: Int): ImportItemState {
        val local = vm.checkSources[index]
        return when {
            local == null -> ImportItemState.NEW
            vm.allSources[index].lastUpdateTime > local.lastUpdateTime -> ImportItemState.UPDATE
            else -> ImportItemState.EXISTING
        }
    }

    /** 对照 app 端 selectNew: 全选/取消全选新增项。 */
    fun selectNew(checked: MutableList<Boolean>) {
        val status = vm.newSourceStatus
        val selectAllNew = status.indices.all { !status[it] || checked[it] }
        status.forEachIndexed { index, b ->
            if (b) checked[index] = !selectAllNew
        }
    }

    /** 对照 app 端 selectUpdate: 全选/取消全选更新项。 */
    fun selectUpdate(checked: MutableList<Boolean>) {
        val status = vm.updateSourceStatus
        val selectAllUpdate = status.indices.all { !status[it] || checked[it] }
        status.forEachIndexed { index, b ->
            if (b) checked[index] = !selectAllUpdate
        }
    }

    override val scope get() = vm.scope

    override val submitState get() = vm.submitState

    override suspend fun repairCaches(): String? = vm.repairCaches()

    override fun markCacheInterrupted() = vm.markCacheInterrupted()

    override fun markCacheRetrying(): Long? = vm.markCacheRetrying()

    override fun finishCacheRetry(attempt: Long, warning: String?): Boolean = vm.finishCacheRetry(attempt, warning)

    override fun recordSubmitResult(result: ImportSubmitResult) = vm.recordSubmitResult(result)

    override fun beginSubmit(checked: List<Boolean>): Boolean = vm.beginSubmit(checked)

    override fun endSubmit() = vm.endSubmit()

    override suspend fun importSelectAwait(checked: List<Boolean>) {
        vm.importSelectAwait(checked)
    }

    override fun itemJson(index: Int): String = GSON.toJson(vm.allSources[index])

    override fun updateItemFromJson(index: Int, json: String): Boolean =
        GSON.fromJsonObject<BookSource>(json).getOrNull()?.let {
            vm.allSources[index] = it
            true
        } ?: false
}

/** 替换规则适配器 (对照 app 端 ImportReplaceRuleDialog; 按 id 查本地, 内容变了算更新)。 */
class ImportReplaceRuleItemsVm(
    private val vm: ImportReplaceRuleViewModelShared,
) : ImportItemsVm {
    override val defaultChecked: List<Boolean> get() = vm.defaultChecked

    override fun itemLabel(index: Int): String {
        val item = vm.allRules[index]
        return if (item.group.isNullOrBlank()) item.name else "${item.name}(${item.group})"
    }

    override fun itemState(index: Int): ImportItemState {
        val local = vm.checkRules[index]
        val item = vm.allRules[index]
        return when {
            local == null -> ImportItemState.NEW
            replaceRuleChanged(item, local) -> ImportItemState.UPDATE

            else -> ImportItemState.EXISTING
        }
    }

    override val scope get() = vm.scope

    override val submitState get() = vm.submitState

    override suspend fun repairCaches(): String? = null

    override fun recordSubmitResult(result: ImportSubmitResult) = vm.recordSubmitResult(result)

    override fun beginSubmit(checked: List<Boolean>): Boolean = vm.beginSubmit(checked)

    override fun endSubmit() = vm.endSubmit()

    override suspend fun importSelectAwait(checked: List<Boolean>) {
        vm.importSelectAwait(checked)
    }

    override fun itemJson(index: Int): String = GSON.toJson(vm.allRules[index])

    override fun updateItemFromJson(index: Int, json: String): Boolean =
        GSON.fromJsonObject<ReplaceRule>(json).getOrNull()?.let {
            vm.allRules[index] = it
            true
        } ?: false
}

/** TXT 目录规则适配器 (对照 app 端 ImportTxtTocRuleDialog: 整体 != 比对, 无保存回写)。 */
class ImportTxtTocRuleItemsVm(
    private val vm: ImportTxtTocRuleViewModelShared,
) : ImportItemsVm {
    override val defaultChecked: List<Boolean> get() = vm.defaultChecked

    override fun itemLabel(index: Int): String = vm.allSources[index].name

    override fun itemState(index: Int): ImportItemState {
        val local = vm.checkSources[index]
        return when {
            local == null -> ImportItemState.NEW
            vm.allSources[index] != local -> ImportItemState.UPDATE
            else -> ImportItemState.EXISTING
        }
    }

    override val scope get() = vm.scope

    override val submitState get() = vm.submitState

    override suspend fun repairCaches(): String? = null

    override fun recordSubmitResult(result: ImportSubmitResult) = vm.recordSubmitResult(result)

    override fun beginSubmit(checked: List<Boolean>): Boolean = vm.beginSubmit(checked)

    override fun endSubmit() = vm.endSubmit()

    override suspend fun importSelectAwait(checked: List<Boolean>) {
        vm.importSelectAwait(checked)
    }

    override fun itemJson(index: Int): String = GSON.toJson(vm.allSources[index])
}

/** 字典规则适配器 (对照 app 端 ImportDictRuleDialog; 按 name 查本地, 内容变了算更新)。 */
class ImportDictRuleItemsVm(
    private val vm: ImportDictRuleViewModelShared,
) : ImportItemsVm {
    override val defaultChecked: List<Boolean> get() = vm.defaultChecked

    override fun itemLabel(index: Int): String = vm.allSources[index].name

    override fun itemState(index: Int): ImportItemState {
        val local = vm.checkSources[index]
        val item = vm.allSources[index]
        return when {
            local == null -> ImportItemState.NEW
            dictRuleChanged(item, local) -> ImportItemState.UPDATE

            else -> ImportItemState.EXISTING
        }
    }

    override val scope get() = vm.scope

    override val submitState get() = vm.submitState

    override suspend fun repairCaches(): String? = null

    override fun recordSubmitResult(result: ImportSubmitResult) = vm.recordSubmitResult(result)

    override fun beginSubmit(checked: List<Boolean>): Boolean = vm.beginSubmit(checked)

    override fun endSubmit() = vm.endSubmit()

    override suspend fun importSelectAwait(checked: List<Boolean>) {
        vm.importSelectAwait(checked)
    }

    override fun itemJson(index: Int): String = GSON.toJson(vm.allSources[index])

    override fun updateItemFromJson(index: Int, json: String): Boolean =
        GSON.fromJsonObject<DictRule>(json).getOrNull()?.let {
            vm.allSources[index] = it
            true
        } ?: false
}

/** 语音源适配器 (对照 app 端 ImportHttpTtsDialog: lastUpdateTime 比对, CodeDialog 可编辑回写)。 */
class ImportHttpTtsItemsVm(
    private val vm: ImportHttpTtsViewModelShared,
) : ImportItemsVm {
    override val defaultChecked: List<Boolean> get() = vm.defaultChecked

    override fun itemLabel(index: Int): String = vm.allSources[index].name

    override fun itemState(index: Int): ImportItemState {
        val local = vm.checkSources[index]
        return when {
            local == null -> ImportItemState.NEW
            vm.allSources[index].lastUpdateTime > local.lastUpdateTime -> ImportItemState.UPDATE
            else -> ImportItemState.EXISTING
        }
    }

    override val scope get() = vm.scope

    override val submitState get() = vm.submitState

    override suspend fun repairCaches(): String? = null

    override fun recordSubmitResult(result: ImportSubmitResult) = vm.recordSubmitResult(result)

    override fun beginSubmit(checked: List<Boolean>): Boolean = vm.beginSubmit(checked)

    override fun endSubmit() = vm.endSubmit()

    override suspend fun importSelectAwait(checked: List<Boolean>) {
        vm.importSelectAwait(checked)
    }

    override fun itemJson(index: Int): String = GSON.toJson(vm.allSources[index])

    override fun updateItemFromJson(index: Int, json: String): Boolean =
        // 回写与初次导入共用同一必需字段/文本提取校验, 不靠实体默认值生成空源
        runCatching { vm.decodeSource(json) }.getOrNull()?.let {
            vm.allSources[index] = it
            true
        } ?: false
}

/** 主题配置适配器 (对照 app 端 ImportThemeDialog: 整体 != 比对, 无 CodeDialog.Callback 不回写)。 */
class ImportThemeItemsVm(
    private val vm: ImportThemeViewModelShared,
) : ImportItemsVm {
    override val defaultChecked: List<Boolean> get() = vm.defaultChecked

    override fun itemLabel(index: Int): String = vm.allSources[index].themeName

    override fun itemState(index: Int): ImportItemState {
        val local = vm.checkSources[index]
        return when {
            local == null -> ImportItemState.NEW
            vm.allSources[index] != local -> ImportItemState.UPDATE
            else -> ImportItemState.EXISTING
        }
    }

    override val scope get() = vm.scope

    override val submitState get() = vm.submitState

    override suspend fun repairCaches(): String? = null

    override fun recordSubmitResult(result: ImportSubmitResult) = vm.recordSubmitResult(result)

    override fun beginSubmit(checked: List<Boolean>): Boolean = vm.beginSubmit(checked)

    override fun endSubmit() = vm.endSubmit()

    override suspend fun importSelectAwait(checked: List<Boolean>) {
        vm.importSelectAwait(checked)
    }

    override fun itemJson(index: Int): String = GSON.toJson(vm.allSources[index])
}

/** 筛选规则适配器 (对照 app 端 ImportSourceFilterRuleDialog; 按 id 查本地, 内容变了算更新)。 */
class ImportSourceFilterRuleItemsVm(
    private val vm: ImportSourceFilterRuleViewModelShared,
) : ImportItemsVm {
    override val defaultChecked: List<Boolean> get() = vm.defaultChecked

    override fun itemLabel(index: Int): String {
        val item = vm.allRules[index]
        return item.name.ifEmpty { item.pattern }
    }

    override fun itemState(index: Int): ImportItemState {
        val local = vm.checkRules[index]
        val item = vm.allRules[index]
        return when {
            local == null -> ImportItemState.NEW
            sourceFilterRuleChanged(item, local) -> ImportItemState.UPDATE

            else -> ImportItemState.EXISTING
        }
    }

    override val scope get() = vm.scope

    override val submitState get() = vm.submitState

    override suspend fun repairCaches(): String? = null

    override fun recordSubmitResult(result: ImportSubmitResult) = vm.recordSubmitResult(result)

    override fun beginSubmit(checked: List<Boolean>): Boolean = vm.beginSubmit(checked)

    override fun endSubmit() = vm.endSubmit()

    override suspend fun importSelectAwait(checked: List<Boolean>) {
        vm.importSelectAwait(checked)
    }

    override fun itemJson(index: Int): String = GSON.toJson(vm.allRules[index])

    override fun updateItemFromJson(index: Int, json: String): Boolean =
        GSON.fromJsonObject<SourceFilterRule>(json).getOrNull()?.let {
            vm.allRules[index] = it
            true
        } ?: false
}
