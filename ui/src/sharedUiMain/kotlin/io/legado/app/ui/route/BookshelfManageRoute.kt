package io.legado.app.ui.route

import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.getRealBookSort
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.canDeleteLocalSourceFile
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeType
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.service.ServiceLaunchers
import io.legado.app.help.toast.Toasters
import io.legado.app.model.CacheBookShared
import io.legado.app.model.MediaCachedChapter
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.group.GroupEditDialog
import io.legado.app.ui.book.group.GroupManageDialog
import io.legado.app.ui.book.group.GroupSelectDialog
import io.legado.app.ui.book.group.GroupViewModelShared
import io.legado.app.ui.book.manage.BookshelfManageCallbacks
import io.legado.app.ui.book.manage.BookshelfManagePlatformProviders
import io.legado.app.ui.book.manage.BookshelfManageScreen
import io.legado.app.ui.book.manage.BookshelfManageScreenModel
import io.legado.app.ui.book.manage.BookshelfManageState
import io.legado.app.ui.book.manage.BookshelfManageUiEvent
import io.legado.app.ui.book.manage.BookshelfManageViewModelShared
import io.legado.app.ui.book.manage.DeleteConfirmDialog
import io.legado.app.ui.book.manage.SourcePickerDialog
import io.legado.app.ui.bookshelf.CoverSlotRatio
import io.legado.app.ui.bookshelf.LocalBookCoverSlot
import io.legado.app.ui.compose.component.SelectAction
import io.legado.app.ui.compose.component.dragSelectable
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.toRouteRef
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.FlowBus
import io.legado.app.utils.format
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add_to_group
import legado.ui.generated.resources.allow_update
import legado.ui.generated.resources.change_source_batch
import legado.ui.generated.resources.check_selected_interval
import legado.ui.generated.resources.clear_cache
import legado.ui.generated.resources.clear_cache_success
import legado.ui.generated.resources.delete
import legado.ui.generated.resources.disable_update
import legado.ui.generated.resources.download_count
import legado.ui.generated.resources.export_all
import legado.ui.generated.resources.export_bookshelf
import legado.ui.generated.resources.loading
import legado.ui.generated.resources.local_book
import legado.ui.generated.resources.no_group
import legado.ui.generated.resources.screen
import legado.ui.generated.resources.selection_to_top
import legado.ui.generated.resources.selection_unpin
import org.jetbrains.compose.resources.stringResource

/**
 * 书架管理 shared 路由入口。
 * 通过 [ScreenModelStore] 复用 [BookshelfManageScreenModel], 渲染 [BookshelfManageScreen]。
 * 平台专属能力 (下载/导出/弹窗) 用 [ServiceLaunchers] / [CacheBookShared] / shared 对话框实现。
 */
@Composable
fun BookshelfManageRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.BookshelfManage
    val scope = rememberCoroutineScope()
    val platform = PlatformCapabilityProviders.get()
    // 批量换源/缓存扫描 VM (commonMain 下沉, 平台依赖经 BookshelfManagePlatformProviders 注入)
    val manageVm = remember(entry) {
        BookshelfManageViewModelShared(
            scope = scope,
            platform = BookshelfManagePlatformProviders.get(),
        )
    }
    val labels = rememberManageLabels()
    val screenLabel = stringResource(Res.string.screen)
    val noGroupLabel = stringResource(Res.string.no_group)
    val screenModel = screenModelStore.getOrCreateTyped(entry) {
        BookshelfManageScreenModel(
            screenLabel = screenLabel,
            noGroupLabel = noGroupLabel,
            // 对照原版 AppConfig.getBookSortByGroupId: 分组自定义排序 (bookSort>=0) 优先,
            // 否则回退全局 bookshelfSort
            resolveBookSort = { groupId ->
                val group = runCatching {
                    AppDbProviders.get().bookGroupDao.getByID(groupId)
                }.getOrNull()
                group?.getRealBookSort(AppConfigProviders.get().bookshelfSort)
                    ?: AppConfigProviders.get().bookshelfSort
            },
            // 缓存文件扫描委托 shared VM (对照 app 端 viewModel.loadCacheFiles)
            loadCacheFiles = { books -> manageVm.loadCacheFiles(books) },
        )
    }
    val uiState by screenModel.state.collectAsState()

    // 平台专属状态: downloadRunning (顶栏下载图标, 值变化才写去重)
    var downloadRunning by remember { mutableStateOf(CacheBookShared.isRun) }

    // 任务1: 事件按 bookUrl 细化为 per-key 滴答 (SnapshotStateMap)。
    // item 内只读自己 bookUrl 的 key, 单书事件仅使该书 item 失效重组,
    // 不再像旧 refreshTick 那样每滴答重建整个 state 导致整页重组。
    val bookTicks = remember { mutableStateMapOf<String, Int>() }

    // 任务3: 勾选集合独立于主 state 桥接为 per-key 勾选映射。
    // 单次勾选只写变化的 key, 仅对应行的勾选框区域重组。
    val checkedMap = remember { mutableStateMapOf<String, Boolean>() }
    var selectedCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        FlowBus.with(EventBus.UP_DOWNLOAD).collect { payload ->
            // 下载状态值变化才写, 避免服务级秒滴答 (payload="") 每帧触发顶栏重组
            val running = CacheBookShared.isRun
            if (running != downloadRunning) downloadRunning = running
            // 秒级服务滴答 payload 为空串, 无对应行, 丢弃 (节流/去重)
            when (payload) {
                is MediaCachedChapter -> {
                    // 媒体本体刚落盘 (歌词-only/清单不算): 合并成功事件并只刷新对应行
                    manageVm.mergeCachedChapter(payload.bookUrl, payload.chapterUrl)
                    bookTicks[payload.bookUrl] = (bookTicks[payload.bookUrl] ?: 0) + 1
                }

                else -> {
                    val bookUrl = payload as? String
                    if (!bookUrl.isNullOrEmpty()) {
                        // 合并同书事件: 同 key 滴答递增
                        bookTicks[bookUrl] = (bookTicks[bookUrl] ?: 0) + 1
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        FlowBus.with(EventBus.EXPORT_BOOK).collect { payload ->
            val bookUrl = payload as? String
            if (!bookUrl.isNullOrEmpty()) {
                bookTicks[bookUrl] = (bookTicks[bookUrl] ?: 0) + 1
            }
        }
    }
    // 对照原版 SAVE_CONTENT: 同步追加缓存章节到 cacheChapters, 并刷新该书行
    LaunchedEffect(Unit) {
        FlowBus.with(EventBus.SAVE_CONTENT).collect { payload ->
            val pair = payload as? Pair<*, *> ?: return@collect
            val book = pair.first as? Book ?: return@collect
            val chapter = pair.second as? BookChapter ?: return@collect
            manageVm.mergeCachedChapter(book.bookUrl, chapter.url)
            bookTicks[book.bookUrl] = (bookTicks[book.bookUrl] ?: 0) + 1
        }
    }
    // 单本书缓存扫描完成 (对照 app 端 upAdapterLiveData.observe → notifyItemChanged)
    LaunchedEffect(Unit) {
        manageVm.upAdapter.collect { urls ->
            urls.forEach { url ->
                bookTicks[url] = (bookTicks[url] ?: 0) + 1
            }
        }
    }
    // 勾选集合 diff 同步: 只写变化的 key (任务3), 全选/反选同样逐 key 写
    LaunchedEffect(Unit) {
        var lastSelected = emptySet<String>()
        screenModel.selected.collect { newSet ->
            newSet.forEach { url -> if (checkedMap[url] != true) checkedMap[url] = true }
            lastSelected.forEach { url -> if (!newSet.contains(url)) checkedMap.remove(url) }
            lastSelected = newSet
            if (newSet.size != selectedCount) selectedCount = newSet.size
        }
    }

    // 用路由 groupId 初始化分组 (对照 app 端 intent.getLongExtra("groupId", -1))
    LaunchedEffect(Unit) {
        screenModel.dispatch(BookshelfManageUiEvent.InitGroup(route.groupId))
    }

    // 书籍详情页删除结果: 刷新列表 (对照 app 端 BookshelfManageActivity 书籍列表 Flow 自动更新)
    LaunchedEffect(Unit) {
        navigator.resultsFor(entry.id).filter { it.key == RouteResults.BOOK_INFO }
            .collect { result ->
                if (result.payload is RouteResultPayload.Deleted) {
                    screenModel.dispatch(BookshelfManageUiEvent.InitGroup(route.groupId))
                }
            }
    }

    // 对话框状态
    var showLogDialog by remember { mutableStateOf(false) }
    var showGroupManage by remember { mutableStateOf(false) }
    var groupSelectTarget by remember { mutableStateOf<GroupSelectTarget?>(null) }
    var selectingGroupId by remember { mutableStateOf(0L) }
    var editingSelectedGroup by remember { mutableStateOf<BookGroup?>(null) }
    var addingSelectedGroup by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<DeleteTarget?>(null) }
    // 批量换源: 弹源选择对话框 + 进度 WaitDialog
    var showSourcePicker by remember { mutableStateOf(false) }
    var showBatchChangeSource by remember { mutableStateOf(false) }
    var batchChangeSourceText by remember { mutableStateOf("") }

    // 桥接 VM 批量换源状态流 (对照 app 端 batchChangeSourceState/ProcessLiveData observe)
    LaunchedEffect(Unit) {
        manageVm.batchChangeSourceState.collect { running ->
            showBatchChangeSource = running
        }
    }
    LaunchedEffect(Unit) {
        manageVm.batchChangeSourceProcess.collect { text ->
            batchChangeSourceText = text
        }
    }

    val listState = rememberLazyGridState()

    // 任务5: 分组名预计算 Map<groupId, String> (过滤 groupId>0, 对照原 groupName 语义),
    // 仅 groups 变化时重建; item 内 O(1) 直查/按位掩码过滤, 不再每 item 每次重组 O(分组数) 计算
    val groupNameMap = remember(uiState.groups) {
        uiState.groups.filter { it.groupId > 0 }.associate { it.groupId to it.groupName }
    }

    // 导出开关: 切换后立即刷新勾选状态(对照原版每次打开菜单重读配置)
    var exportUseReplace by remember { mutableStateOf(platform.exportUseReplace()) }
    var enableCustomExport by remember { mutableStateOf(platform.enableCustomExport()) }
    var exportToWebDav by remember { mutableStateOf(platform.exportToWebDav()) }

    // UiState → BookshelfManageState (不含 refreshTick/selected/downloadRunning:
    // 三者均已拆为独立状态, 事件/勾选不再重建本 state 实例, 不再整页重组)
    val state = remember(uiState, exportUseReplace, enableCustomExport, exportToWebDav) {
        BookshelfManageState(
            books = uiState.books,
            searchKey = uiState.searchKey,
            searchHint = uiState.searchHint,
            bookshelfTypeFilter = uiState.bookshelfTypeFilter,
            groups = uiState.groups,
            // 导出开关使用页面内状态, 切换回调会同步更新
            exportUseReplace = exportUseReplace,
            enableCustomExportChecked = enableCustomExport,
            exportToWebDav = exportToWebDav,
        )
    }

    val callbacks = remember(screenModel, navigator, scope, manageVm) {
        BookshelfManageCallbacks(
            onBack = { navigator.pop() },
            onQueryChange = { screenModel.dispatch(BookshelfManageUiEvent.SetQuery(it)) },
            onSelectAll = { all -> screenModel.dispatch(BookshelfManageUiEvent.SelectAll(all)) },
            onRevertSelection = { screenModel.dispatch(BookshelfManageUiEvent.RevertSelection) },
            // 批量栏主按钮: 弹分组选择对话框 (移入选中书籍到分组)
            onMainAction = {
                selectingGroupId = 0L
                groupSelectTarget = GroupSelectTarget.MoveSelection
            },
            // 批量栏溢出菜单: 返回 SelectAction 列表
            onSelectActions = {
                buildSelectActions(
                    screenModel = screenModel,
                    scope = scope,
                    labels = labels,
                    onDeleteSelection = { deleteTarget = DeleteTarget.Selection },
                    onAddToGroup = {
                        selectingGroupId = 0L
                        groupSelectTarget = GroupSelectTarget.AddSelection
                    },
                    onShowSourcePicker = { showSourcePicker = true },
                )
            },
            onToggle = { book, checked ->
                screenModel.dispatch(BookshelfManageUiEvent.Toggle(book, checked))
            },
            // 打开书籍详情页 (带 resultKey 以接收删除结果; 书架管理条目是 DB flow 实体,
            // 进入路由前拷贝隔离, toRouteRef 不再内部 copy); sharedToken = 被点封面自签的配对 token
            onOpenBook = { book, sharedToken ->
                navigator.push(
                    AppRoute.BookInfo(book.copy().toRouteRef()),
                    RouteResults.BOOK_INFO,
                    sharedToken = sharedToken,
                )
            },
            // 单项下载图标: 已全部缓存则跳过, 否则运行中停止/未运行开始 (对照 app 端 toggleDownload)
            onToggleDownload = { book ->
                val cs = manageVm.cacheChapterCount(book.bookUrl)
                if (cs != book.totalChapterNum) {
                    toggleDownload(book)
                }
            },
            // 单项下载状态查询
            isItemDownloading = { book ->
                CacheBookShared.cacheBookMap[book.bookUrl]?.isStop() == false
            },
            onOriginText = { book ->
                if (book.isLocal) labels.localBook else book.originName
            },
            // 缓存进度文案: 读 VM.cacheChapterCount (对照 app 端 cacheInfo)
            onCacheInfo = { book -> cacheInfo(book, manageVm, labels) },
            // 单项删除: 弹确认对话框
            onDeleteBook = { book -> deleteTarget = DeleteTarget.Single(book) },
            // 单项改分组: 弹分组选择对话框
            onEditGroup = { book ->
                selectingGroupId = book.group
                groupSelectTarget = GroupSelectTarget.EditSingle(book)
            },
            // 顶栏下载后续/停止
            onDownloadAfter = {
                downloadAfter(screenModel) { book -> manageVm.cacheChapterCount(book.bookUrl) }
            },
            // 顶栏全部下载/停止
            onDownloadAll = { downloadAll(screenModel) },
            // 分组管理对话框
            onShowGroupManage = { showGroupManage = true },
            onSelectGroupFromMenu = { group ->
                screenModel.dispatch(BookshelfManageUiEvent.SelectGroupFromMenu(group))
            },
            // 平台专属文件 I/O (对照 exportAllUseBookSource)
            onExportAllUseBookSource = { platform.exportAllUseBookSource() },
            // 导出开关切换 (对照 toggleEnableReplace / toggleCustomExport / toggleExportWebDav)
            onToggleEnableReplace = {
                platform.toggleExportUseReplace()
                exportUseReplace = platform.exportUseReplace()
            },
            onToggleCustomExport = {
                platform.toggleCustomExport()
                enableCustomExport = platform.enableCustomExport()
            },
            onToggleExportWebDav = {
                platform.toggleExportWebDav()
                exportToWebDav = platform.exportToWebDav()
            },
            // 平台专属导出配置弹窗 (对照 showExportConfig)
            onShowExportConfig = { platform.showExportConfig() },
            // 日志对话框
            onShowLog = { showLogDialog = true },
            onSetBookTypeFilter = { filter ->
                screenModel.dispatch(BookshelfManageUiEvent.SetBookTypeFilter(filter))
            },
        )
    }

    // 封面 slot: 复用 LocalBookCoverSlot (默认 SharedBookCover, 各端统一)
    // Modifier 透传: 让封面按封面框 60x80dp 尺寸渲染 (不可空实现)
    val bookCoverSlot = LocalBookCoverSlot.current
    BookshelfManageScreen(
        state = state,
        callbacks = callbacks,
        listState = listState,
        // 边缘滑动多选(对照原版 DragSelectTouchHelper setSlideArea(16,50) + activeSlideSelect):
        // 起手于左侧复选框列(56dp)进入拖选, ToggleAndReverse 语义;
        // 与长按拖拽排序按起手位置区分, 二者互不抢占
        listModifier = Modifier.dragSelectable(
            listState = listState,
            autoScrollScope = scope,
            isSelected = { index ->
                uiState.books.getOrNull(index)?.let { checkedMap[it.bookUrl] == true } ?: false
            },
            onSelectedChanged = { index, sel ->
                uiState.books.getOrNull(index)?.let {
                    screenModel.dispatch(BookshelfManageUiEvent.Toggle(it, sel))
                }
            },
        ),
        coverSlot = { book, modifier -> bookCoverSlot(book, modifier, CoverSlotRatio.NOVEL, 0) },
        downloadRunning = downloadRunning,
        selectedCount = selectedCount,
        checkedMap = checkedMap,
        bookTicks = bookTicks,
        groupNameMap = groupNameMap,
    )

    // 日志对话框
    if (showLogDialog) {
        AppLogDialog(onDismiss = { showLogDialog = false })
    }

    // 分组管理对话框
    if (showGroupManage) {
        val groupVm = remember(scope) { GroupViewModelShared(scope) }
        GroupManageDialog(
            groups = uiState.groups,
            onAddGroup = { addingSelectedGroup = true },
            onEditGroup = { editingSelectedGroup = it },
            onUpdateGroup = { groupVm.upGroup(it) },
            onPersistOrder = { ordered -> groupVm.upGroup(*ordered.toTypedArray()) },
            onDismiss = { showGroupManage = false },
            canAddGroup = { AppDbProviders.get().bookGroupDao.canAddGroup() },
        )
    }

    // 分组选择对话框 (移入分组/加入分组/单项改分组)
    groupSelectTarget?.let { target ->
        val groupVm = remember(scope) { GroupViewModelShared(scope) }
        GroupSelectDialog(
            initialGroupId = selectingGroupId,
            onConfirm = { groupId ->
                handleGroupSelect(target, groupId, screenModel, scope)
                groupSelectTarget = null
            },
            onDismiss = { groupSelectTarget = null },
            onPersistOrder = { ordered -> groupVm.upGroup(*ordered.toTypedArray()) },
            onAddGroup = { addingSelectedGroup = true },
            onEditGroup = { editingSelectedGroup = it },
        )
        if (addingSelectedGroup || editingSelectedGroup != null) {
            GroupEditDialog(
                group = editingSelectedGroup,
                onConfirm = { updated ->
                    if (addingSelectedGroup) {
                        groupVm.addGroup(
                            updated.groupName,
                            updated.bookSort,
                            updated.enableRefresh,
                            updated.cover,
                        ) { addingSelectedGroup = false }
                    } else {
                        groupVm.upGroup(updated) { editingSelectedGroup = null }
                    }
                },
                onDismiss = {
                    addingSelectedGroup = false
                    editingSelectedGroup = null
                },
                onDelete = { group ->
                    groupVm.delGroup(group) { editingSelectedGroup = null }
                },
            )
        }
    }

    // 删除确认对话框 (单项/批量)
    deleteTarget?.let { target ->
        // 单项: 只有能删本地源文件的书显示勾选 (远端引用书无本机源文件, 媒体/漫画目录书
        // 绝不删目录); 批量恒显示 (原版语义), 媒体目录书在删除执行时逐本过滤, 不改显示口径
        val showCheckbox = when (target) {
            is DeleteTarget.Single -> target.book.canDeleteLocalSourceFile()
            DeleteTarget.Selection -> true
        }
        DeleteConfirmDialog(
            showCheckbox = showCheckbox,
            initialDeleteOriginal = platform.getDeleteBookOriginal(),
            onConfirm = { deleteOriginal ->
                // 对照 app alertDelSelection / deleteBook: 持久化 deleteBookOriginal 偏好
                platform.setDeleteBookOriginal(deleteOriginal)
                handleDelete(target, deleteOriginal, manageVm, screenModel)
                deleteTarget = null
            },
            onDismiss = { deleteTarget = null },
        )
    }

    if (showSourcePicker) {
        val selection = screenModel.selection()
        val contextBook = selection.firstOrNull()
        if (contextBook == null) {
            showSourcePicker = false
        } else {
            var sources by remember { mutableStateOf<List<BookSource>>(emptyList()) }
            LaunchedEffect(Unit) {
                sources = AppDbProviders.get().bookSourceDao.enabled()
            }
            SourcePickerDialog(
                sources = sources,
                initialDelay = AppConfigProviders.get().batchChangeSourceDelay,
                onSourceSelected = { source ->
                    // 选中后关闭选择层；否则桌面端会保留已失效的独立换源界面。
                    showSourcePicker = false
                    manageVm.changeSource(selection, source)
                },
                onDelayChange = { delay ->
                    PreferenceProviders.get().putInt(PreferKey.batchChangeSourceDelay, delay)
                },
                onDismiss = { showSourcePicker = false },
            )
        }
    }

    // 批量换源进度 WaitDialog (对照 app 端 waitDialog + batchChangeSourceState)
    WaitDialog(
        visible = showBatchChangeSource,
        message = batchChangeSourceText.ifEmpty { labels.changeSourceBatch },
        onDismissRequest = {
            // 对照 app 端 waitDialog.onCancelListener = { coroutine.cancel() }
            manageVm.batchChangeSourceCoroutine?.cancel()
        },
    )
}

// ---- 平台专属操作辅助函数 ----

/** 单项下载图标点击: 运行中则移除下载任务, 否则开始下载 (对照 app 端 toggleDownload) */
private fun toggleDownload(book: Book) {
    val model = CacheBookShared.cacheBookMap[book.bookUrl]
    if (model != null && !model.isStop()) {
        ServiceLaunchers.get().removeCacheBookService(book.bookUrl)
    } else {
        ServiceLaunchers.get().startCacheBookService(book.bookUrl, 0, book.lastChapterIndex)
    }
}

/** 下载后续: 未运行则从当前进度起下载选中书籍 (跳过已全缓存), 运行中则停止 (对照 app 端 downloadAfter) */
private fun downloadAfter(
    screenModel: BookshelfManageScreenModel,
    cacheChapterCount: (Book) -> Int?,
) {
    val selection = screenModel.selection()
    if (selection.isEmpty()) return
    if (!CacheBookShared.isRun) {
        // 本地书内容即源文件, 不进入缓存下载 (与单项图标隐藏同一资格)
        selection.filterNot { it.isLocal }.forEach { book ->
            val cs = cacheChapterCount(book)
            if (cs != book.totalChapterNum) {
                ServiceLaunchers.get()
                    .startCacheBookService(
                        book.bookUrl,
                        book.durChapterIndex,
                        book.lastChapterIndex
                    )
            }
        }
    } else {
        ServiceLaunchers.get().stopCacheBookService()
    }
}

/** 全部下载: 未运行则从头下载选中书籍, 运行中则停止 (对照 app 端 downloadAll) */
private fun downloadAll(screenModel: BookshelfManageScreenModel) {
    val selection = screenModel.selection()
    if (selection.isEmpty()) return
    if (!CacheBookShared.isRun) {
        selection.filterNot { it.isLocal }.forEach { book ->
            ServiceLaunchers.get().startCacheBookService(book.bookUrl, 0, book.lastChapterIndex)
        }
    } else {
        ServiceLaunchers.get().stopCacheBookService()
    }
}

/** 缓存进度文案: 读 VM.cacheChapterCount (对照 app 端 cacheInfo) */
private fun cacheInfo(
    book: Book,
    vm: BookshelfManageViewModelShared,
    labels: ManageLabels,
): String? {
    if (book.isLocal) return null
    val count = vm.cacheChapterCount(book.bookUrl)
    return if (count == null) {
        labels.loading
    } else {
        labels.downloadCount.format(count, book.totalChapterNum)
    }
}

/**
 * 批量栏与缓存进度用到的文案。这些取值点都在普通函数 / 点击回调里 (非 Composition 期),
 * 无法调 stringResource, 故由 Composable 层一次性取好传入。
 */
private data class ManageLabels(
    val delete: String,
    val exportAll: String,
    val allowUpdate: String,
    val disableUpdate: String,
    val addToGroup: String,
    val exportBookshelf: String,
    val changeSourceBatch: String,
    val clearCache: String,
    val checkSelectedInterval: String,
    val loading: String,
    val downloadCount: String,
    val clearCacheSuccess: String,
    val localBook: String,
    val selectionToTop: String,
    val selectionUnpin: String,
)

@Composable
private fun rememberManageLabels(): ManageLabels = ManageLabels(
    delete = stringResource(Res.string.delete),
    exportAll = stringResource(Res.string.export_all),
    allowUpdate = stringResource(Res.string.allow_update),
    disableUpdate = stringResource(Res.string.disable_update),
    addToGroup = stringResource(Res.string.add_to_group),
    exportBookshelf = stringResource(Res.string.export_bookshelf),
    changeSourceBatch = stringResource(Res.string.change_source_batch),
    clearCache = stringResource(Res.string.clear_cache),
    checkSelectedInterval = stringResource(Res.string.check_selected_interval),
    loading = stringResource(Res.string.loading),
    downloadCount = stringResource(Res.string.download_count),
    clearCacheSuccess = stringResource(Res.string.clear_cache_success),
    localBook = stringResource(Res.string.local_book),
    selectionToTop = stringResource(Res.string.selection_to_top),
    selectionUnpin = stringResource(Res.string.selection_unpin),
)

/** 批量栏溢出菜单项 (对照 app 端 selectActions) */
private fun buildSelectActions(
    screenModel: BookshelfManageScreenModel,
    scope: kotlinx.coroutines.CoroutineScope,
    labels: ManageLabels,
    onDeleteSelection: () -> Unit,
    onAddToGroup: () -> Unit,
    onShowSourcePicker: () -> Unit,
): List<SelectAction> {
    val platform = PlatformCapabilityProviders.get()
    return listOf(
        SelectAction(labels.delete) { onDeleteSelection() },
        // 导出全部: 委托平台, 传入选中书籍 (对照 exportAll)
        SelectAction(labels.exportAll) {
            platform.exportAllBooks(screenModel.selection())
        },
        SelectAction(labels.selectionToTop) {
            upPinned(screenModel, scope, true)
        },
        SelectAction(labels.selectionUnpin) {
            upPinned(screenModel, scope, false)
        },
        SelectAction(labels.allowUpdate) {
            upCanUpdate(screenModel, scope, true)
        },
        SelectAction(labels.disableUpdate) {
            upCanUpdate(screenModel, scope, false)
        },
        SelectAction(labels.addToGroup) { onAddToGroup() },
        // 导出书架: 委托平台, 传入选中书籍 (对照 exportBookshelf)
        SelectAction(labels.exportBookshelf) {
            platform.exportBookshelf(screenModel.selection())
        },
        // 批量改源: 弹源选择对话框 (对照 showDialogFragment<SourcePickerDialog>)
        SelectAction(labels.changeSourceBatch) { onShowSourcePicker() },
        SelectAction(labels.clearCache) {
            clearCache(screenModel, scope, labels.clearCacheSuccess)
        },
        SelectAction(labels.checkSelectedInterval) {
            screenModel.dispatch(BookshelfManageUiEvent.CheckSelectedInterval)
        },
    )
}

/** 批量更新选中书籍的置顶标记, 数据变更由 Room flow 刷新列表 */
private fun upPinned(
    screenModel: BookshelfManageScreenModel,
    scope: kotlinx.coroutines.CoroutineScope,
    pinned: Boolean,
) {
    val urls = screenModel.selection().map { it.bookUrl }
    if (urls.isEmpty()) return
    scope.launch(IoDispatcher) {
        AppDbProviders.get().runInTransactionSuspending {
            urls.forEach { AppDbProviders.get().bookDao.upPinned(it, pinned) }
        }
    }
}

/** 批量更新选中书籍的 canUpdate 标记 (对照 app 端 upCanUpdate) */
private fun upCanUpdate(
    screenModel: BookshelfManageScreenModel,
    scope: kotlinx.coroutines.CoroutineScope,
    canUpdate: Boolean,
) {
    val selection = screenModel.selection()
    if (selection.isEmpty()) return
    scope.launch(IoDispatcher) {
        val array = Array(selection.size) { i ->
            selection[i].copy(canUpdate = canUpdate).apply {
                if (!canUpdate) removeType(BookType.updateError)
            }
        }
        AppDbProviders.get().bookDao.update(*array)
    }
}

/** 批量清除选中书籍缓存 (对照 app 端 clearCache) */
private fun clearCache(
    screenModel: BookshelfManageScreenModel,
    scope: kotlinx.coroutines.CoroutineScope,
    successLabel: String,
) {
    val selection = screenModel.selection()
    if (selection.isEmpty()) return
    scope.launch(IoDispatcher) {
        BookHelpShared.clearBookCache(selection)
        Toasters.get().toast(successLabel)
    }
}

/** 处理分组选择结果 (对照 app 端 upGroup 回调) */
private fun handleGroupSelect(
    target: GroupSelectTarget,
    groupId: Long,
    screenModel: BookshelfManageScreenModel,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    when (target) {
        is GroupSelectTarget.MoveSelection -> {
            // 主按钮: 选中书籍覆盖分组
            val selection = screenModel.selection()
            if (selection.isEmpty()) return
            scope.launch(IoDispatcher) {
                val array = Array(selection.size) { i ->
                    selection[i].copy(group = groupId)
                }
                AppDbProviders.get().bookDao.update(*array)
            }
        }

        is GroupSelectTarget.AddSelection -> {
            // 加入分组: 选中书籍位掩码 OR groupId
            val selection = screenModel.selection()
            if (selection.isEmpty()) return
            scope.launch(IoDispatcher) {
                val array = Array(selection.size) { i ->
                    selection[i].copy(group = selection[i].group or groupId)
                }
                AppDbProviders.get().bookDao.update(*array)
            }
        }

        is GroupSelectTarget.EditSingle -> {
            // 单项改分组: 覆盖该书籍分组
            val book = target.book
            scope.launch(IoDispatcher) {
                AppDbProviders.get().bookDao.update(book.copy(group = groupId))
            }
        }
    }
}

/** 处理删除确认 (对照 app 端 deleteBook / alertDelSelection) */
private fun handleDelete(
    target: DeleteTarget,
    deleteOriginal: Boolean,
    manageVm: BookshelfManageViewModelShared,
    screenModel: BookshelfManageScreenModel,
) {
    val books = when (target) {
        is DeleteTarget.Single -> listOf(target.book)
        DeleteTarget.Selection -> screenModel.selection()
    }
    if (books.isEmpty()) return
    manageVm.deleteBook(books, deleteOriginal)
}

// ---- 对话框状态类型 ----

/** 分组选择对话框模式 (对照 app 端 selectGroup requestCode 区分) */
private sealed class GroupSelectTarget {
    /** 主按钮: 选中书籍移入分组 (覆盖 group) */
    object MoveSelection : GroupSelectTarget()

    /** 批量"加入分组": 选中书籍位掩码 OR groupId */
    object AddSelection : GroupSelectTarget()

    /** 单项改分组: 覆盖该书籍 group */
    data class EditSingle(val book: Book) : GroupSelectTarget()
}

/** 删除确认对话框目标 */
private sealed class DeleteTarget {
    data class Single(val book: Book) : DeleteTarget()
    object Selection : DeleteTarget()
}
