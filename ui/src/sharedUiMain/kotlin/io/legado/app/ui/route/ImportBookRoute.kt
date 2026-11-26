package io.legado.app.ui.route

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.legado.app.constant.AppPattern
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.model.fileBook.LocalMediaDirType
import io.legado.app.ui.book.import.ImportFileItem
import io.legado.app.ui.book.import.local.ImportBookScreen
import io.legado.app.ui.book.import.local.ImportBookScreenModel
import io.legado.app.ui.book.import.local.ImportBookShared
import io.legado.app.ui.book.import.local.ImportBookUiActions
import io.legado.app.ui.book.import.local.ImportBookUiEvent
import io.legado.app.ui.compose.platform.AppBackHandler
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.FileFilter
import io.legado.app.ui.root.ImportStageDialog
import io.legado.app.ui.root.ImportStageHost
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.ScreenModelStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.audio
import legado.ui.generated.resources.book_type_comic
import legado.ui.generated.resources.explore_style_video
import legado.ui.generated.resources.import_media_dir
import org.jetbrains.compose.resources.getString

/**
 * 导入本地书籍 shared 路由入口。
 *
 * 通过 [ScreenModelStore] 复用 [ImportBookScreenModel], 渲染 [ImportBookScreen];
 * 可下沉状态 (selected/searchKey/sortState/refreshTick) 由 ScreenModel 托管,
 * 平台专属状态 (items/path/loading/emptyMsgVisible) 由 [PlatformCapabilityProviders]
 * 推送到 ScreenModel, 平台专属动作 (选择目录/扫描/上架/进入子目录/打开阅读页/过滤/排序)
 * 经 [PlatformCapabilityProviders] 派发到各端实现。
 *
 * 对照 app 端 [io.legado.app.ui.book.import.local.ImportBookActivity]。
 */
@Composable
fun ImportBookRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val screenModel = screenModelStore.getOrCreateTyped(entry) { ImportBookScreenModel() }
    val platform = PlatformCapabilityProviders.get()

    // 平台专属状态 (对照 Activity items/path/loading/emptyMsgVisible)
    val items by platform.importBookItems().collectAsState()
    val path by platform.importBookPath().collectAsState()
    val loading by platform.importBookLoading().collectAsState()
    val emptyMsgVisible by platform.importBookEmptyMsgVisible().collectAsState()

    // 离开页面时停掉本页发起的目录扫描 (对照原版 Activity 销毁即取消 scanDocJob)
    DisposableEffect(entry.id) {
        onDispose { platform.onImportBookPageCleared() }
    }

    // 平台状态推送到 ScreenModel, 供 selection/checkableCount 计算
    LaunchedEffect(items, path, loading, emptyMsgVisible) {
        screenModel.updatePlatformState(items, path, loading, emptyMsgVisible)
    }

    // 对照 onActivityCreated: sortState = viewModel.sort, 初始化目录 (原版 initData() 无条件执行);
    // 初始化自报是否还没有可用目录, 是则拉起一次选择器 (目录选择是导入本地书入口自身的语义,
    // 随页面进入即生效; 外部文件打开不经本页, 交启动请求消费侧直接分发, 见 LegadoApp ImportFile)
    LaunchedEffect(Unit) {
        screenModel.dispatch(ImportBookUiEvent.SetSort(AppConfigProviders.get().localBookImportSort))
        if (platform.initImportBookData()) platform.pickImportFolder()
    }

    val state by screenModel.state.collectAsState()
    // 本页动作挂页面请求 scope (模型持有, 真退出才撤), 不用组合期 rememberCoroutineScope
    val scope = screenModel.scope

    // 本页用户选择阶段: 阶段归模型, 本组合只呈现
    ImportStageDialog(screenModel.importStages)

    val actions = object : ImportBookUiActions<ImportFileItem> {
        override fun onBack() {
            navigator.pop()
        }

        // 对照 upSearchKey: 更新搜索关键字 + VM 过滤
        override fun onUpSearchKey(key: String) {
            screenModel.dispatch(ImportBookUiEvent.SetSearchKey(key))
            platform.updateImportBookFilter(key)
        }

        override fun onPickFolder() {
            platform.pickImportFolder()
        }

        // 目录书: 先定内容类型 (视频/音频/漫画), 再经既有“书籍目录”选择器选定目录并直接引用导入
        override fun onImportMediaDir() {
            scope.launch {
                val type = chooseMediaDirType(screenModel.importStages) ?: return@launch
                platform.importLocalMediaDir(type, scope)
            }
        }

        // 选文件导入: 面板多选 → 应用侧按扩展名复核 (面板过滤只是收敛可选范围) → 直接上架,
        // 不经列表勾选 (书放在提供方根目录这类选不到目录的位置也能导入)
        override fun onPickFiles() {
            scope.launch {
                val picked = withContext(IoDispatcher) {
                    PlatformServiceProviders.get().files.pickFiles(FileFilter.Books)
                }
                if (picked.isEmpty()) return@launch
                val (supported, unsupported) = picked.partition {
                    it.name.matches(AppPattern.bookImportFileRegex)
                }
                unsupported.forEach { Toasters.get().toast("不支持的文件: ${it.name}") }
                if (supported.isEmpty()) return@launch
                // 条目构造要读文件属性 (含路径映射), 推到 IO; 导入本身在平台自己的作用域里跑
                withContext(IoDispatcher) {
                    platform.importPickedBookFiles(
                        files = supported,
                        onComplete = {
                            screenModel.dispatch(ImportBookUiEvent.SelectAll(false))
                            screenModel.dispatch(ImportBookUiEvent.BumpRefreshTick)
                        },
                        scope = scope,
                    )
                }
            }
        }

        // 对照 upSort: 更新排序 + 持久化 + 重排当前列表
        override fun onUpSort(sort: Int) {
            screenModel.dispatch(ImportBookUiEvent.SetSort(sort))
            platform.updateImportBookSort(sort)
        }

        override fun onScanFolder() {
            platform.scanImportFolder()
        }

        override fun onAlertImportFileName() {
            platform.alertImportFileName()
        }

        override fun onSelectAll(selectAll: Boolean) {
            screenModel.dispatch(ImportBookUiEvent.SelectAll(selectAll))
        }

        override fun onRevertSelection() {
            screenModel.dispatch(ImportBookUiEvent.RevertSelection)
        }

        // 对照 addSelectionToBookshelf: 上架成功后清空 selected + refreshTick++
        override fun onAddSelectionToBookshelf() {
            platform.addImportSelectionToBookshelf(
                items = state.selected.toList(),
                onComplete = {
                    screenModel.dispatch(ImportBookUiEvent.SelectAll(false))
                    screenModel.dispatch(ImportBookUiEvent.BumpRefreshTick)
                },
                scope = scope,
            )
        }

        // 对照 onItemClick: isUpDir→goBackDir / isDir→nextDoc /
        // !isOnBookShelf→toggleSelect / else→startRead
        // upPath 会清空 selected, 所以 isUpDir/isDir 分支也清空
        override fun onItemClick(item: ImportFileItem) {
            when {
                item.isUpDir -> {
                    platform.goBackImportDir()
                    screenModel.dispatch(ImportBookUiEvent.SelectAll(false))
                }

                item.isDir -> {
                    platform.navigateImportDir(item)
                    screenModel.dispatch(ImportBookUiEvent.SelectAll(false))
                }

                !item.isOnBookShelf -> screenModel.dispatch(ImportBookUiEvent.Toggle(item))
                else -> platform.openImportedBookReader(item, scope, screenModel.importStages)
            }
        }

        // 对照 onItemLongClick: 可勾选条目长按打开阅读页; 目录长按直接把该目录上架为目录书
        // (内容类型仍先选, 省掉"先选类型再弹目录选择器"两步; 目录只被引用, 不复制其中文件)
        override fun onItemLongClick(item: ImportFileItem) {
            when {
                item.isUpDir -> Unit
                item.isDir -> scope.launch {
                    val type = chooseMediaDirType(screenModel.importStages) ?: return@launch
                    val dirRef = ImportBookShared.dirRefKeyOf(item) ?: return@launch
                    platform.importLocalMediaDir(type, scope, dirRef)
                }

                !item.isOnBookShelf ->
                    platform.openImportedBookReader(item, scope, screenModel.importStages)
            }
        }
    }
    // 对照原版 setupBackPress { goBackDir() }: 有上级目录时返回键逐级返回, 到根目录才退出页面
    val backStack by navigator.backStack.collectAsState()
    val isTopEntry = backStack.lastOrNull()?.id == entry.id
    val hasParentDir by platform.importBookHasParentDir().collectAsState()
    AppBackHandler(enabled = isTopEntry && hasParentDir) {
        // 与列表里点"返回上级"同形: 上一级列表不含已选中的条目, 不清空会让"加入书架"
        // 作用到当前不可见的条目上 (远程书籍页的返回键分支同理)
        platform.goBackImportDir()
        screenModel.dispatch(ImportBookUiEvent.SelectAll(false))
    }

    ImportBookScreen(state = state, actions = actions)
}

/**
 * 目录书内容类型三选一 (溢出菜单“导入媒体目录”与目录长按两个入口共用)。
 *
 * @return 选定的类型; 用户取消返回 null
 */
private suspend fun chooseMediaDirType(stages: ImportStageHost): LocalMediaDirType? {
    val selected = stages.choose(
        getString(Res.string.import_media_dir),
        listOf(
            getString(Res.string.explore_style_video),
            getString(Res.string.audio),
            getString(Res.string.book_type_comic),
        ),
    ) ?: return null
    return when (selected) {
        0 -> LocalMediaDirType.video
        1 -> LocalMediaDirType.audio
        else -> LocalMediaDirType.comic
    }
}
