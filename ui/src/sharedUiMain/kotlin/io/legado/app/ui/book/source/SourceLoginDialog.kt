package io.legado.app.ui.book.source

// I18N KEYS (已注册于 ResourceProvider.jvm.kt):
//   "login_source" / "ok" / "show_login_header" / "del_login_header" / "log" /
//   "login_header" / "copy" / "success"

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.entities.BaseBook
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.login
import io.legado.app.data.entities.loginUi
import io.legado.app.data.entities.rule.FlexChildStyle
import io.legado.app.data.entities.rule.RowUi
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.coroutine.printStackTraceOnDebug
import io.legado.app.help.toast.Toasters
import io.legado.app.model.script.JsBindings
import io.legado.app.model.script.runScriptWithContext
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppDialogScaffold
import io.legado.app.ui.compose.component.AppDialogSizes
import io.legado.app.ui.compose.component.AppDropdownAnchor
import io.legado.app.ui.compose.component.AppDropdownMenu
import io.legado.app.ui.compose.component.AppFilletTextButton
import io.legado.app.ui.compose.component.AppSingleChoiceMenu
import io.legado.app.ui.compose.component.AppSwitchRow
import io.legado.app.ui.compose.component.AppUnderlineTextField
import io.legado.app.ui.compose.component.PasswordOutputTransformation
import io.legado.app.ui.compose.component.GridPackLayout
import io.legado.app.ui.compose.component.toGridPackSpec
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.screenModelScope
import io.legado.app.utils.FlowBus
import io.legado.app.utils.GSON
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.copy
import legado.ui.generated.resources.del_login_header
import legado.ui.generated.resources.ic_check
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.log
import legado.ui.generated.resources.login_header
import legado.ui.generated.resources.login_source
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.show_login_header
import legado.ui.generated.resources.success
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * 书源登录表单状态 (登录数据 + loginUi 行快照 + 已落盘基线)。
 *
 * 由调用方 (SourceLoginOverlayContent) 持有: 对话框被挂起 (登录 JS startBrowser 推
 * WebView 路由盖住) 再恢复时, [SourceLoginDialog] 重建但表单值不丢 —— 对照原版
 * SourceLoginDialog (DialogFragment) 被新 Activity 盖住后存活、用户输入保留的语义。
 */
class SourceLoginFormState {
    /** 表单值以 rowUi.name 为键：text/password 存文本，select 存选中项，toggle 存 "true"/"false" */
    val loginData = mutableStateMapOf<String, String>()

    /** loginUi 解析结果 (null = 未初始化/解析失败); 挂起恢复时据此跳过 rebuild 清空 */
    var loginUi: List<RowUi>? by mutableStateOf(null)

    /** 渲染用行快照 (rebuild 时同步) */
    val rows = mutableStateListOf<RowUi>()

    /** 已落盘的表单值 (rebuild 与每次成功落盘后刷新), 与当前值比较即"存在未保存改动" */
    private var savedSnapshot: Map<String, String> = emptyMap()

    /** 基线时刻的缓存原文: 关闭落盘前与当前缓存比对, 识别登录信息是否已被脚本改写 */
    private var savedCache: Map<String, String> = emptyMap()

    // 确认与关闭落盘会同时发生 (点完确认立刻关窗), 串行化避免同一份登录信息并发写入
    private val persistMutex = Mutex()

    /** 按 loginUi 行定义取出待落盘的表单值; 无登录信息行时为空 */
    fun collectLoginData(): HashMap<String, String> {
        val data = hashMapOf<String, String>()
        loginUi?.forEach { rowUi ->
            when (rowUi.type) {
                RowUi.Type.text, RowUi.Type.password,
                RowUi.Type.select, RowUi.Type.toggle ->
                    loginData[rowUi.name]?.let { data[rowUi.name] = it }
            }
        }
        return data
    }

    /**
     * rebuild 完成后调用: 以当前表单值作为已落盘基线。
     * [cacheInfo] 为 rebuild 读到的缓存原文 (可为 null = 无登录信息), 与表单值的差异
     * 来自选项归一化 (源改了选项列表后旧值不在列表里), 不能当作缓存被改写。
     */
    suspend fun markSaved(cacheInfo: Map<String, String>?) {
        persistMutex.withLock {
            savedSnapshot = collectLoginData()
            savedCache = cacheInfo.orEmpty()
        }
    }

    /**
     * 落盘登录信息 (AES 加密写缓存), 成功后刷新基线。
     * 空表单 = 清除已存登录信息 (确认按钮的既有语义)。
     */
    suspend fun persistLoginInfo(source: BaseSource, data: Map<String, String>): Boolean =
        persistMutex.withLock { write(source, data) }

    /**
     * 关闭对话框时落盘未确认的改动, 不执行书源登录脚本。
     * 未改动的表单不写: 空值写入会让书源把未登录状态判成已登录。
     * loginUi 解析失败 (表单不存在) 时同样不写, 否则会按空表单清掉已存登录信息。
     * 登录信息已被源脚本改写过时不写: 脚本结果比表单值新, 回写会把脚本存下的凭证冲掉。
     */
    suspend fun saveUnsavedChanges(source: BaseSource) {
        persistMutex.withLock {
            if (loginUi == null) return@withLock
            val data = collectLoginData()
            if (data == savedSnapshot) return@withLock
            if (source.getLoginInfoMap().orEmpty() != savedCache) return@withLock
            write(source, data)
        }
    }

    /** 调用方必须已持有 [persistMutex]: 基线与写入结果同步更新, 否则关闭落盘会重复写同一份数据 */
    private fun write(source: BaseSource, data: Map<String, String>): Boolean {
        val success = if (data.isEmpty()) {
            source.removeLoginInfo()
            true
        } else {
            source.putLoginInfo(GSON.toJson(data))
        }
        if (success) {
            savedSnapshot = data
            savedCache = data
        }
        return success
    }
}

/**
 * 书源登录对话框 (KMP 共享, app + desktop + iOS 复用)。
 *
 * 严格复刻 app 端 `io.legado.app.ui.login.SourceLoginDialog` 的 UI 结构与交互逻辑:
 * - 外壳: [AppDialogScaffold] (居中卡片, 高度自适应封顶 0.8 屏高), 顶栏 = 登录标题 + 确认按钮(ic_check)
 *   + 溢出菜单(查看/删除登录头 + 日志) 经壳的 titleActions; 无底栏 (确认在顶栏)。
 * - GridPackLayout(columnCount=12, rowUnitMinHeight=60dp) 承载 loginUi 各行
 * - 行类型: text/password/select/toggle/button, padding 与原 view 对齐
 * - 确认: loginData 空则 removeLoginInfo + 关闭; 否则 putLoginInfo + 执行 login() JS
 * - 关闭 (返回/外部点击): 表单有未确认改动时静默落盘登录信息, 不执行 login() JS
 * - 按钮行: action 为 URL 走 [onOpenUrl]; 否则拼 loginJs + buttonFunctionJS 走 evalJS
 *
 * 平台特有行为通过回调注入:
 * - [onOpenUrl]: app 端 openUrl(Intent) / 桌面端 browseUrl(Desktop.browse)
 * - 剪贴板复制: 内部用 [PlatformCapabilityProviders] (与 shared AppLogDialog 一致)
 * - toast: 内部用 [Toasters.get].toast (shared 抽象)
 * - AppLogDialog: 内部用 shared 版本按需弹出
 * - REFRESH_LOGIN_UI 事件: 内部用 [FlowBus.with] 订阅
 *
 * WebView 相关: 当 source.loginUi() 为空 (URL 登录场景) 时, 由各端
 * [BaseSource.showLoginDialog] 扩展直接打开 WebView, 不进入本对话框 (保留各端 actual)。
 *
 * @param source 待登录书源
 * @param onDismiss 关闭对话框 (返回键 / 外部点击)
 * @param onOpenUrl 按钮行 action 为绝对 URL 时调用, 由各端打开浏览器/WebView
 * @param book JS 上下文 book 绑定 (可空, 对应 app 端 IntentData.book)
 * @param chapter JS 上下文 chapter 绑定 (可空, 对应 app 端 IntentData.chapter)
 * @param baseUrl 登录脚本的页面地址，未提供时使用源地址
 */
@Composable
fun SourceLoginDialog(
    source: BaseSource,
    onDismiss: () -> Unit,
    onOpenUrl: (String) -> Unit,
    book: BaseBook? = null,
    chapter: BookChapter? = null,
    // 表单状态 (登录数据/行) 由调用方持有: 对话框被挂起 (登录 JS startBrowser 推 WebView
    // 路由盖住) 再恢复时保留用户已输入的值, 对照原版 DialogFragment 存活语义
    formState: SourceLoginFormState = remember { SourceLoginFormState() },
    baseUrl: String? = null,
) {
    val colors = AppTheme.colors
    // 登录/按钮 JS 需在对话框关闭后继续执行 (登录流程打开内部浏览器时会先关闭对话框,
    // 对齐原版: WebViewActivity 盖住对话框后登录 JS 仍在后台运行至完成):
    // rememberCoroutineScope 随组合销毁即取消, 会中断正在执行的登录 JS (如 startBrowserAwait
    // 等待验证结果), 故用独立 SupervisorJob scope, 由协程自身生命周期驱动。
    val scope = remember { screenModelScope("书源登录", IoDispatcher) }

    val titleText = stringResource(Res.string.login_source, source.getTag())
    val okText = stringResource(Res.string.ok)
    val showLoginHeaderText = stringResource(Res.string.show_login_header)
    val delLoginHeaderText = stringResource(Res.string.del_login_header)
    val logText = stringResource(Res.string.log)
    val loginHeaderText = stringResource(Res.string.login_header)
    val copyText = stringResource(Res.string.copy)
    val successText = stringResource(Res.string.success)

    // 表单值以 rowUi.name 为键：text/password 存文本，select 存选中项，toggle 存 "true"/"false"
    val loginData = formState.loginData
    val rows = formState.rows
    var showOverflow by remember { mutableStateOf(false) }
    var headerToShow by remember { mutableStateOf<String?>(null) }
    var showAppLog by remember { mutableStateOf(false) }

    val bindingsConfig: JsBindings.() -> Unit = {
        baseUrl?.let { put("baseUrl", it) }
    }

    suspend fun rebuild() {
        formState.loginUi = runCatching { source.loginUi(bindingsConfig) }.getOrNull()
        val info = source.getLoginInfoMap()
        loginData.clear()
        formState.loginUi?.forEach { rowUi ->
            when (rowUi.type) {
                RowUi.Type.text, RowUi.Type.password ->
                    loginData[rowUi.name] = info?.get(rowUi.name) ?: ""

                RowUi.Type.select -> {
                    val chars = rowUi.chars ?: emptyList()
                    val idx = chars.indexOf(info?.get(rowUi.name)).coerceAtLeast(0)
                    loginData[rowUi.name] = chars.getOrElse(idx) { "" }
                }

                RowUi.Type.toggle ->
                    loginData[rowUi.name] = (info?.get(rowUi.name) == "true").toString()
            }
        }
        rows.clear()
        formState.loginUi?.let { rows.addAll(it) }
        formState.markSaved(info)
    }

    LaunchedEffect(Unit) {
        // 首次进入才重建表单行 (loginUi 为空时); 挂起恢复时 formState 已初始化,
        // 跳过 rebuild 保留用户已输入的值。REFRESH_LOGIN_UI 事件仍强制重建 (原版语义)。
        if (formState.loginUi == null) rebuild()
        // 对照 app 端 observeEvent<Boolean>(EventBus.REFRESH_LOGIN_UI) { rebuild() }
        FlowBus.with(EventBus.REFRESH_LOGIN_UI).collect { event ->
            if (event is Boolean) rebuild()
        }
    }

    fun handleButtonClick(rowUi: RowUi) {
        scope.launch(IoDispatcher) {
            if (rowUi.action.isAbsUrl()) {
                onOpenUrl(rowUi.action!!)
            } else if (rowUi.action != null) {
                val buttonFunctionJS = rowUi.action!!
                val loginJS = source.getLoginJs() ?: ""
                runCatching {
                    runScriptWithContext {
                        source.evalJS("$loginJS\n$buttonFunctionJS") {
                            bindingsConfig()
                            put("result", { formState.collectLoginData() })
                            put("book", book)
                            put("chapter", chapter)
                        }
                    }
                }.onFailure { e ->
                    ensureActive()
                    AppLog.put("LoginUI Button ${rowUi.name} JavaScript error", e, true)
                }
            }
        }
    }

    fun login(data: Map<String, String>) {
        scope.launch(IoDispatcher) {
            // putLoginInfo 失败 (AES 加密/缓存写入异常) 时必须留在对话框,
            // 用户可修正后重试, 关掉就再没有提示机会
            if (!formState.persistLoginInfo(source, data)) {
                Toasters.get().toast("保存登录信息失败")
                return@launch
            }
            // 空表单只清除已存登录信息, 没有可执行的登录脚本
            if (data.isEmpty()) {
                withContext(mainDispatcher) { onDismiss() }
                return@launch
            }
            try {
                runScriptWithContext { source.login(bindingsConfig) }
                Toasters.get().toast(successText)
                withContext(mainDispatcher) { onDismiss() }
            } catch (e: Exception) {
                // 取消 (如对话框已关闭) 不是登录错误, 按协程约定继续抛出
                if (e is CancellationException) throw e
                AppLog.put("登录出错\n${e.message}", e)
                Toasters.get().toast("登录出错\n${e.message}")
                e.printStackTraceOnDebug()
            }
        }
    }

    AppDialogScaffold(
        onDismissRequest = onDismiss,
        title = titleText,
        titleActions = {
            IconButton(onClick = { login(formState.collectLoginData()) }) {
                Icon(
                    painter = painterResource(Res.drawable.ic_check),
                    contentDescription = okText,
                    tint = colors.primaryText
                )
            }
            Box {
                IconButton(onClick = { showOverflow = true }) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_more_vert),
                        contentDescription = null,
                        tint = colors.primaryText
                    )
                }
                AppDropdownMenu(
                    expanded = showOverflow,
                    onDismissRequest = { showOverflow = false }
                ) {
                    DropdownMenuItem(
                        onClick = {
                            showOverflow = false
                            source.getLoginHeader()?.let { headerToShow = it }
                                ?: Toasters.get().toast("没有请求头！")
                        }
                    ) {
                        Text(showLoginHeaderText)
                    }
                    DropdownMenuItem(
                        onClick = {
                            showOverflow = false
                            source.removeLoginHeader()
                        }
                    ) {
                        Text(delLoginHeaderText)
                    }
                    DropdownMenuItem(
                        onClick = {
                            showOverflow = false
                            showAppLog = true
                        }
                    ) {
                        Text(logText)
                    }
                }
            }
        },
        contentPadding = PaddingValues(0.dp),
        properties = AppDialogSizes.properties(),
    ) {
        LoginForm(rows, loginData) { handleButtonClick(it) }
    }

    // 登录头展示 + 复制按钮 (复刻 app 端 alert DSL)
    headerToShow?.let { loginHeader ->
        AppAlertDialog(
            onDismissRequest = { headerToShow = null },
            title = loginHeaderText,
            message = loginHeader,
            okButton = io.legado.app.ui.compose.component.AlertButton(
                text = copyText,
                onClick = { PlatformCapabilityProviders.get().copyToClipboard(loginHeader) }
            ),
        )
    }

    // 日志对话框 (复刻 app 端 showDialogFragment<AppLogDialog>())
    if (showAppLog) {
        AppLogDialog(onDismiss = { showAppLog = false })
    }
}

@Composable
private fun LoginForm(
    rows: List<RowUi>,
    loginData: MutableMap<String, String>,
    onButtonClick: (RowUi) -> Unit,
) {
    // 占格打包复刻原 GridLayout(columnCount=12) 先到先占格：rows>1 纵跨项占住的列，
    // 后续项在下一行绕开填空，而非流式换行挤到更下方
    val specs = rows.map { rowUi ->
        val defaultStyle =
            if (rowUi.type == RowUi.Type.text || rowUi.type == RowUi.Type.password) {
                FlexChildStyle(cols = 1)
            } else {
                FlexChildStyle.defaultStyle2
            }
        rowUi.style(defaultStyle).toGridPackSpec()
    }
    GridPackLayout(
        specs = specs,
        rowUnitMinHeight = 60.dp, // 原 view.minimumHeight = 60dp × rows
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
    ) {
        rows.forEach { rowUi ->
            // 原 GridLayout 单元格 0 margin，间距由各行自身 padding/按钮背景 inset 提供
            LoginRow(rowUi, Modifier, loginData, onButtonClick)
        }
    }
}

@Composable
private fun LoginRow(
    rowUi: RowUi,
    modifier: Modifier,
    loginData: MutableMap<String, String>,
    onButtonClick: (RowUi) -> Unit,
) {
    when (rowUi.type) {
        // 外围间距由 AppTextField 组件统一 (左右下各 4dp), 调用点不再叠加
        RowUi.Type.text -> AppUnderlineTextField(
            value = loginData[rowUi.name] ?: "",
            onValueChange = { loginData[rowUi.name] = it },
            label = rowUi.name,
            singleLine = false,
            modifier = modifier
        )

        RowUi.Type.password -> AppUnderlineTextField(
            value = loginData[rowUi.name] ?: "",
            onValueChange = { loginData[rowUi.name] = it },
            label = rowUi.name,
            visualTransformation = PasswordOutputTransformation,
            singleLine = true,
            modifier = modifier
        )

        // 原 select/toggle 行: setPadding(space.default)=8dp
        RowUi.Type.select -> SelectRow(rowUi, modifier.padding(DesignTokens.spacingDefault), loginData, onButtonClick)

        RowUi.Type.toggle -> AppSwitchRow(
            label = rowUi.name,
            checked = loginData[rowUi.name] == "true",
            modifier = modifier,
        ) {
            loginData[rowUi.name] = it.toString()
            onButtonClick(rowUi)
        }

        // 原 button 行: item_fillet_text, 内边距走组件基础样式
        else -> AppFilletTextButton(
            text = rowUi.name,
            modifier = modifier,
            onClick = { onButtonClick(rowUi) },
        )
    }
}

@Composable
private fun SelectRow(
    rowUi: RowUi,
    modifier: Modifier,
    loginData: MutableMap<String, String>,
    onButtonClick: (RowUi) -> Unit,
) {
    val colors = AppTheme.colors
    val chars = rowUi.chars ?: emptyList()
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(rowUi.name, color = colors.primaryText, modifier = Modifier.padding(end = DesignTokens.spacingDefault))
        // 与其它下拉同一外观 (当前值 + ▾); 热区占满标签以外的整行, 对照原版 spinner 的
        // LinearLayout.LayoutParams(0, MATCH_PARENT, 1f) 命中面
        AppDropdownAnchor(
            valueText = chars.getOrElse(chars.indexOf(loginData[rowUi.name])) { "" },
            modifier = Modifier.weight(1f),
            menuContent = { dismiss ->
                AppSingleChoiceMenu(chars, { index ->
                    val item = chars[index]
                    if (loginData[rowUi.name] != item) {
                        loginData[rowUi.name] = item
                        onButtonClick(rowUi)
                    }
                }, dismiss)
            },
        )
    }
}
