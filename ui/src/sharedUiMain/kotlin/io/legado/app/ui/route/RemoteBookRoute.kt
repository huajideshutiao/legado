package io.legado.app.ui.route

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.legado.app.constant.AppConst.DEFAULT_WEBDAV_ID
import io.legado.app.constant.AppPattern.videoFileRegex
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.Server
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.HelpVersion
import io.legado.app.help.config.LocalConfigKeys
import io.legado.app.help.config.LocalConfigProviders
import io.legado.app.help.config.LocalConfigShared
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.toast.Toasters
import io.legado.app.model.remote.RemoteBook
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.import.chooseMediaDirType
import io.legado.app.ui.book.import.remote.RemoteBookScreen
import io.legado.app.ui.book.import.remote.RemoteBookSort
import io.legado.app.ui.book.import.remote.RemoteBookUiActions
import io.legado.app.ui.book.import.remote.RemoteBookUiState
import io.legado.app.ui.book.import.remote.RemoteBookScreenModel
import io.legado.app.ui.book.import.remote.ServerConfigDialog
import io.legado.app.ui.book.import.remote.ServerConfigViewModelShared
import io.legado.app.ui.book.import.remote.ServersDialog
import io.legado.app.ui.book.import.remote.ServersViewModelShared
import io.legado.app.ui.compose.platform.AppBackHandler
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.ImportStageDialog
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.rememberRouteVisibleState
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.RouteEntryId
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.widget.dialog.HelpDialog
import kotlinx.coroutines.launch

/**
 * 远程书籍 shared 路由入口。
 *
 * 通过 [RemoteBookViewModelShared] 承载 WebDav 连接与文件操作, 渲染 [RemoteBookScreen]。
 * [onStartRead] 由 VM 在已上架书籍点击时触发 (对照 app 端 startReadBook)。
 * 服务器配置/帮助/日志弹窗在路由内以本地状态驱动, 复用已下沉的 shared 端 Dialog 组件。
 */
@Composable
fun RemoteBookRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    // 页面持有者: 业务 scope / 现有 RemoteBookViewModelShared / 选择阶段都挂在模型上 (随 entry 存活),
    // 不在组合期 remember —— 配置重建不再作废业务请求, 也不再保存旧 navigator 闭包
    val screenModel = screenModelStore.getOrCreateTyped(entry) { RemoteBookScreenModel() }
    val shared = screenModel.shared
    val scope = screenModel.scope

    // 待交导航: 由**当前**路由组合消费 (模型只放目标, 不存 navigator)
    // 待交导航: 由当前本页**真正可见**时逐条 push, push 后再消费本条。
    // 被别的页盖住/退后台只保留结果 (不抢当前页), 回到本页再交付; 真退出时模型 onCleared 清空。
    val pendingNavs by screenModel.pendingNavigation.collectAsState()
    val pageVisible by rememberRouteVisibleState()
    // 本次导航压入的条目身份 → 它的源路径: 返回时按条目是否还在栈上来判定, 与导航本身同一身份
    val pushedSourcePaths = remember { mutableStateMapOf<RouteEntryId, String>() }
    LaunchedEffect(pendingNavs, pageVisible) {
        if (!pageVisible) return@LaunchedEffect
        pendingNavs.forEach { (navId, nav) ->
            pushedSourcePaths[navigator.push(nav.route, RouteResults.READER)] = nav.sourcePath
            screenModel.consumeNavigation(navId)
        }
    }

    // 本页用户选择阶段 (压缩包缺包确认/候选): 阶段归模型, 本组合只呈现
    ImportStageDialog(screenModel.importStages)

    val items by shared.items.collectAsState()
    val path by shared.currentPath.collectAsState()
    val loading by shared.isLoading.collectAsState()
    val dirDepth by shared.dirDepth.collectAsState()

    var selected by remember { mutableStateOf<Set<RemoteBook>>(emptySet()) }
    var searchKey by remember { mutableStateOf("") }
    var sortKeyState by remember { mutableStateOf(RemoteBookSort.Default) }

    // 弹窗显示状态 (服务器配置 / WebDav 帮助 / 日志 / 重新加入书架确认 / 服务器编辑)
    var showServersDialog by remember { mutableStateOf(false) }
    var showWebDavHelp by remember { mutableStateOf(false) }
    var showLogDialog by remember { mutableStateOf(false) }
    var showServerConfigDialog by remember { mutableStateOf(false) }
    var editingServerId by remember { mutableStateOf<Long?>(null) }

    val appDb = remember { AppDbProviders.get() }
    val servers by appDb.serverDao.observeAll().collectAsState(initial = emptyList())
    val serversVm = remember(scope) { ServersViewModelShared(scope) }
    val serverConfigVm = remember(scope) { ServerConfigViewModelShared(scope) }

    // 对照 RemoteBookActivity.onActivityCreated: 首次帮助 + initData + upPath
    LaunchedEffect(Unit) {
        // 版本标记存 "local" prefs (LocalConfigStore), 与原版 LocalConfig 同存储
        val local = LocalConfigProviders.get()
        val isLastHelp = LocalConfigShared.isLastVersion(
            lastVersion = HelpVersion.webDavBookHelp,
            versionKey = LocalConfigKeys.webDavBookHelpVersion,
            firstOpenKey = LocalConfigKeys.firstOpenWebDavBook,
            getInt = local::getInt,
            getBoolean = local::getBoolean,
            putInt = local::putInt,
        )
        if (!isLastHelp) showWebDavHelp = true
        shared.initData { shared.upPath() }
    }

    // 返场 (从播放器/阅读页回来) 只重核刚打开的那一项: 不联网刷新列表, 也不常驻观察库
    var everVisible by remember { mutableStateOf(false) }
    LaunchedEffect(pageVisible) {
        if (!pageVisible) return@LaunchedEffect
        if (!everVisible) {
            everVisible = true
            return@LaunchedEffect
        }
        // 已出栈的导航即已返回: 取它自己的源路径重核, 多条待导航各按各的条目归还
        val liveIds = navigator.backStack.value.mapTo(HashSet()) { it.id }
        val returnedPaths = pushedSourcePaths.filterKeys { it !in liveIds }.values.toList()
        pushedSourcePaths.keys.retainAll(liveIds)
        returnedPaths.forEach { sourcePath ->
            shared.recheckShelfStatus(sourcePath) { isOnShelf ->
                // 只调整这一条: 已入架即摘掉它的勾选, 未入架保持原样, 其余条目与勾选都不动
                if (isOnShelf) selected = selected.filterNot { it.path == sourcePath }.toSet()
            }
        }
    }

    val emptyMsgVisible = items.isEmpty() && !loading
    fun isCheckable(item: RemoteBook): Boolean =
        !item.isUpDir && !item.isDir && !item.isOnBookShelf

    val checkableCount = items.count { isCheckable(it) }

    val actions = object : RemoteBookUiActions<RemoteBook> {
        override fun onBack() {
            navigator.pop()
        }

        // 对照 BaseImportBookActivity.upSearchKey: 更新本地关键字 + VM 过滤
        override fun onUpSearchKey(key: String) {
            searchKey = key
            shared.updateFilter(key)
        }

        // 对照 app upPath: 清空选中 + 显式刷新当前目录 (绕过本页目录缓存)
        override fun onUpPath() {
            selected = emptySet()
            shared.refresh()
        }

        // 对照 app sortCheck: 切换排序状态后 upPath 重新请求
        override fun onSortCheck(sortKey: RemoteBookSort) {
            shared.sortCheck(
                newSortKey = sortKey,
                onSortChanged = { newKey, _ -> sortKeyState = newKey },
                reorderCurrent = false,
            )
            selected = emptySet()
            shared.upPath()
        }

        override fun onShowServersDialog() {
            showServersDialog = true
        }

        override fun onShowWebDavHelp() {
            showWebDavHelp = true
        }

        override fun onShowLogDialog() {
            showLogDialog = true
        }

        // 对照 app selectAll: 全选可勾选项或清空
        override fun onSelectAll(selectAll: Boolean) {
            selected = if (selectAll) items.filter { isCheckable(it) }.toSet() else emptySet()
        }

        // 对照 app revertSelection: 可勾选项集合减去当前选中
        override fun onRevertSelection() {
            selected = items.filter { isCheckable(it) }.toSet() - selected
        }

        // 对照 app addSelectionToBookshelf: 导入完成后摘掉 VM 交还的选中项
        override fun onAddSelectionToBookshelf() {
            shared.addSelectionToBookshelf(selected) { removePaths ->
                // 只移除 VM 交还的路径 (它已按代次/来源/目录收敛), 不整片清空:
                // 同目录期间新勾的别的条目、以及新目录的勾选都不会被旧批次清掉
                if (removePaths.isNotEmpty()) {
                    selected = selected.filterNot { it.path in removePaths }.toSet()
                }
            }
        }

        // 对照 app onItemClick: 上级目录/子目录/勾选/已上架阅读
        override fun onItemClick(item: RemoteBook) {
            when {
                item.isUpDir -> {
                    if (shared.dirList.isNotEmpty()) {
                        shared.dirList.removeLastOrNull()
                        selected = emptySet()
                        shared.upPath()
                    }
                }

                item.isDir -> {
                    shared.dirList.add(item)
                    selected = emptySet()
                    shared.upPath()
                }

                !item.isOnBookShelf -> {
                    selected = if (item in selected) selected - item else selected + item
                }

                else -> shared.startRead(item)
            }
        }

        // 长按: 已上架条目 (含视频) 进详情; 未上架视频仍直接播 (未入架临时书)
        override fun onItemLongClick(item: RemoteBook) {
            if (item.isUpDir) return
            if (item.isDir) {
                // 目录长按: 已导入则直接打开那本目录书; 未导入先选内容类型再导入
                if (item.isOnBookShelf) {
                    shared.startRead(item)
                    return
                }
                scope.launch {
                    val type = chooseMediaDirType(screenModel.importStages) ?: return@launch
                    shared.importDirBook(item.path, type) { book ->
                        if (book != null) {
                            Toasters.get().toast("已导入目录书：${book.name}")
                            shared.refresh()
                        }
                    }
                }
                return
            }
            // 已上架条目 (含视频) 长按进入原书详情; 未上架视频仍直接播临时书
            if (item.isOnBookShelf) {
                shared.openBookInfo(item) { book ->
                    screenModel.openBookInfo(book, item.path)
                }
                return
            }
            if (item.filename.matches(videoFileRegex)) {
                // 导航交本页待交机制, 不在此捕获 navigator
                shared.playVideo(item) { book, sourcePath -> screenModel.openVideo(book, sourcePath) }
            }
        }

        // 右上角菜单: 当前目录已导入则打开, 否则选类型后导入
        override fun onImportCurrentDir() {
            scope.launch {
                val dirRef = shared.currentDirRef() ?: return@launch
                if (shared.findDirBook(dirRef) != null) {
                    shared.openDirBook(dirRef)
                    return@launch
                }
                val type = chooseMediaDirType(screenModel.importStages) ?: return@launch
                shared.importDirBook(dirRef, type) { book ->
                    if (book != null) {
                        Toasters.get().toast("已导入目录书：${book.name}")
                        shared.refresh()
                    }
                }
            }
        }
    }

    val state = RemoteBookUiState(
        items = items,
        selected = selected,
        path = path,
        loading = loading,
        emptyMsgVisible = emptyMsgVisible,
        searchKey = searchKey,
        checkableCount = checkableCount,
        sortKeyState = sortKeyState,
    )
    RemoteBookScreen(state = state, actions = actions)

    // 对照原版 setupBackPress { goBackDir() }: 有上级目录时返回键逐级返回, 到根目录才退出页面
    val backStack by navigator.backStack.collectAsState()
    val isTopEntry = backStack.lastOrNull()?.id == entry.id
    // 深度内返回只退上一级目录: 栈顶远程页存在目录深度时不让根层预览整页出栈
    LaunchedEffect(pageVisible, isTopEntry, dirDepth) {
        navigator.setPredictiveBackPreviewSuppressed(
            entry.id, pageVisible && isTopEntry && dirDepth > 0,
        )
    }
    DisposableEffect(entry.id) {
        onDispose { navigator.setPredictiveBackPreviewSuppressed(entry.id, false) }
    }
    AppBackHandler(enabled = isTopEntry && shared.dirList.isNotEmpty()) {
        shared.dirList.removeLastOrNull()
        selected = emptySet()
        shared.upPath()
    }

    // 服务器配置对话框 (对照 app showDialogFragment<ServersDialog>)
    if (showServersDialog) {
        val initialServerId = remember { AppConfigProviders.get().remoteServerId }
        ServersDialog(
            servers = servers,
            initialServerId = initialServerId,
            onAddServer = {
                showServersDialog = false
                editingServerId = null
                showServerConfigDialog = true
            },
            onEditServer = { id ->
                showServersDialog = false
                editingServerId = id
                showServerConfigDialog = true
            },
            onDeleteServer = { server ->
                serversVm.delete(server)
            },
            onSelectDefault = {
                PreferenceProviders.get().putLong(PreferKey.remoteServerId, DEFAULT_WEBDAV_ID)
                showServersDialog = false
                selected = emptySet()
                shared.initData { shared.upPath() }
            },
            onConfirm = { id ->
                PreferenceProviders.get().putLong(PreferKey.remoteServerId, id)
                showServersDialog = false
                selected = emptySet()
                shared.initData { shared.upPath() }
            },
            // 对照 app onDialogDismiss: 弹窗关闭后重新 initData + upPath
            onDismiss = {
                showServersDialog = false
                selected = emptySet()
                shared.initData { shared.upPath() }
            },
        )
    }

    // 服务器配置编辑对话框 (对照 app showDialogFragment<ServerConfigDialog>)
    if (showServerConfigDialog) {
        // var delegate 不支持智能转换, 取局部 val 让 id 在 else 分支收敛为 Long
        val editingServer by produceState<Server?>(null, editingServerId) {
            val id = editingServerId
            value = if (id == null) Server() else appDb.serverDao.get(id)
        }
        ServerConfigDialog(
            server = editingServer,
            onSave = { server ->
                serverConfigVm.save(server) {
                    showServerConfigDialog = false
                    // 对照 app onDialogDismiss: 保存后重新 initData + upPath
                    selected = emptySet()
                    shared.initData { shared.upPath() }
                }
            },
            onDismiss = {
                showServerConfigDialog = false
                // 对照 app onDialogDismiss: 关闭后重新 initData + upPath
                selected = emptySet()
                shared.initData { shared.upPath() }
            },
        )
    }

    // WebDav 帮助对话框 (对照 app showHelp("webDavBookHelp"))
    if (showWebDavHelp) {
        HelpDialog(fileName = "webDavBookHelp", onDismiss = { showWebDavHelp = false })
    }

    // 应用日志对话框 (对照 app showDialogFragment<AppLogDialog>)
    if (showLogDialog) {
        AppLogDialog(onDismiss = { showLogDialog = false })
    }
}
