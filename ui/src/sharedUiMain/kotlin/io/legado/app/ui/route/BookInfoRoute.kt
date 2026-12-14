package io.legado.app.ui.route

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.addType
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isLocalTxt
import io.legado.app.help.book.isRss
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.isWebFile
import io.legado.app.help.book.removeType
import io.legado.app.help.book.toggleBookshelfCore
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.showSourceLogin
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.book.info.BookInfoCover
import io.legado.app.ui.book.info.BookInfoMenuState
import io.legado.app.ui.book.info.BookInfoScreen
import io.legado.app.ui.book.info.BookInfoScreenModel
import io.legado.app.ui.book.info.BookInfoUiActions
import io.legado.app.ui.book.info.BookInfoUiEvent
import io.legado.app.ui.book.info.LocalBlurCoverBgSlot
import io.legado.app.ui.book.manage.ShelfDeleteConfirmDialog
import io.legado.app.ui.book.manage.ShelfDeleteRequest
import io.legado.app.ui.book.manage.confirmShelfDelete
import io.legado.app.ui.book.manage.startShelfDelete
import io.legado.app.ui.book.changesource.onBookSourceChangeCommitted
import io.legado.app.ui.book.search.SearchScope
import io.legado.app.model.chapter.ChapterProgressStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppOverlay
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.LocalSharedCoverBinding
import io.legado.app.ui.root.ImportStageDialog
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.rememberRouteVisibleState
import io.legado.app.ui.root.OnRouteLifecycle
import io.legado.app.ui.root.PageSystemBarAppearance
import io.legado.app.ui.root.PageSystemBarAppearanceEffect
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.TocSelectionKind
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.rememberSharedCoverDestinationBinding
import io.legado.app.ui.root.toRouteRef
import io.legado.app.ui.root.toReadRoute
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.FlowBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.clear_cache_success
import legado.ui.generated.resources.need_more_time_load_content
import org.jetbrains.compose.resources.stringResource

/**
 * 书籍详情页 shared 路由入口。
 * 通过 [ScreenModelStore] 复用 [BookInfoScreenModel], 渲染 [BookInfoScreen]。
 */
@Composable
fun BookInfoRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.BookInfo
    // BookRef -> Book (toRouteRef/asBook 不再内部拷贝: DB-flow 边界已在书架/搜索书架区块
    // 显式 copy, 此处直接共享路由快照; 页面字段变更统一由绑定 Session 合并并发布)
    val book = route.book.asBook()

    val screenModel = screenModelStore.getOrCreateTyped(entry) {
        BookInfoScreenModel(book, route.book)
    }
    val state by screenModel.state.collectAsState()
    // Session 换址/换源后本 entry 的冷恢复种子也要跟着变键; 等 UI 拿到已接纳书再写回路由。
    LaunchedEffect(entry.id, state.book?.bookUrl, state.book?.origin) {
        val accepted = state.book ?: return@LaunchedEffect
        val seed = route.book.asBook()
        if (accepted.bookUrl != seed.bookUrl || accepted.origin != seed.origin) {
            navigator.updateBookRef(entry.id, accepted.sessionCopy().toRouteRef())
        }
    }
    val scope = rememberCoroutineScope()
    // 本页封面端点的共享身份: 页转场 token 来自发起方 (被点的卡片) 经导航带过来的 entry.sharedToken,
    // 大图 token 由本页自签 —— 两者都只在本页唯一, 不依赖封面 URL 与页面栈位置
    // (entryKey 用 entry.id: 同一位置换页时必须换大图 token, 否则会顶着一张旧配对)
    val coverBinding = rememberSharedCoverDestinationBinding(entry.id.value, entry.sharedToken)

    // 整书换源弹窗显示开关 (对照原版长按来源 showDialogFragment(ChangeBookSourceDialog))
    var showChangeSourceDialog by remember { mutableStateOf(false) }

    // 详情页初装只触发 Session 的普通装载; 分组/字数/目录文案均由 Session 状态观察更新。
    // 首次组合即开工, 首帧数据仍来自路由快照; 失败沿模型既有提示通道。
    val needMoreTimeLabel = stringResource(Res.string.need_more_time_load_content)
    val clearCacheSuccessLabel = stringResource(Res.string.clear_cache_success)
    LaunchedEffect(screenModel) {
        screenModel.ensureLoaded()
    }

    // 下架确认框待决请求 (共享确认框: 当前四端统一由本页弹, 用户选完清空)
    var shelfDeleteRequest by remember { mutableStateOf<ShelfDeleteRequest?>(null) }

    // 书架结果: null=下架成功 (书已删, 返回), true=已上架, false=失败
    val onShelfResult: (Boolean?) -> Unit = { result ->
        if (result == null) navigator.pop(RouteResultPayload.Deleted)
        else screenModel.dispatch(BookInfoUiEvent.UpdateBookshelf(result))
    }

    fun acceptedBook(): Book = screenModel.currentBook() ?: book

    val actions = object : BookInfoUiActions {
        // 返回栈由导航器统一管理
        override fun onBack() {
            navigator.pop()
        }

        // 编辑: 用当前已接纳书生成冷恢复种子, 不拿进页时的旧路由快照
        override fun onEdit() {
            navigator.push(
                AppRoute.BookInfoEdit(acceptedBook().sessionCopy().toRouteRef()),
                RouteResults.BOOK_INFO_EDIT,
            )
        }

        // 阅读: 按类型分发到对应阅读路由; webFile 需下载导入, 平台专属
        override fun onReadClick() {
            val b = acceptedBook()
            if (b.isWebFile) {
                // webFile: 下载导入后跳阅读 (对照 onReadClick isWebFile + readBook)
                PlatformCapabilityProviders.get().handleWebFileRead(
                    b,
                    scope = screenModel.pageScope,
                    onWaitDialog = { show, handle -> screenModel.upWaitDialog(show, handle) },
                    stages = screenModel.importStages,
                    onSuccess = { navBook ->
                        // 导入后的书是新的已接纳目标: 重绑 Session 并更新本页冷恢复种子。
                        // 导航仍经待交路由状态, 重建后由当前组合消费。
                        scope.launch {
                            val importedRef = navBook.sessionCopy().toRouteRef()
                            screenModel.rebind(importedRef)
                            navigator.updateBookRef(entry.id, importedRef)
                            screenModel.postReaderNav(AppRoute.Reader(importedRef))
                            screenModel.ensureLoaded()
                        }
                    }
                )
                return
            }
            // 未入架书的临时身份只落在交给阅读器的副本上, 不改 Session 里的公共实体
            val inShelf = screenModel.session?.state?.value?.inBookshelf ?: state.inBookshelf
            val targetBook = if (!inShelf) {
                b.sessionCopy().apply { addType(BookType.notShelf) }
            } else {
                b.sessionCopy()
            }
            val targetRef = targetBook.toRouteRef()
            val target = when {
                targetBook.isAudio -> AppRoute.AudioPlay(targetRef)
                targetBook.isVideo -> AppRoute.VideoPlay(targetRef)
                targetBook.isImage -> AppRoute.MangaReader(targetRef)
                targetBook.isRss -> AppRoute.ReadRss(targetRef)
                else -> AppRoute.Reader(targetRef)
            }
            navigator.push(target, RouteResults.READER)
        }

        // 来源点击: 编辑书源 (对照 Activity editSourceResult, 非 ChangeSource)
        override fun onOriginClick() {
            val b = acceptedBook()
            if (b.isLocal) return
            navigator.push(AppRoute.BookSourceEdit(b.origin), RouteResults.BOOK_SOURCE_EDIT)
        }

        // 来源长按: 换源弹窗 (对照原版 showDialogFragment(ChangeBookSourceDialog), 全高底部弹窗同阅读页)
        override fun onOriginLongClick() {
            showChangeSourceDialog = true
        }

        // 目录: 只传当前已接纳书, 目录内容由目标 Session 自己装载
        override fun onTocClick() {
            navigator.push(
                AppRoute.Toc(acceptedBook().sessionCopy().toRouteRef()),
                RouteResults.TOC,
            )
        }

        // 分享: 构建书籍信息 JSON, 通过平台能力分享
        override fun onShare() {
            val b = acceptedBook()
            val json = buildJsonObject {
                put("bookUrl", b.bookUrl)
                put("tocUrl", b.tocUrl)
                put("origin", b.origin)
                put("originName", b.originName)
                put("name", b.name)
                put("author", b.author)
                put("kind", b.kind)
                put("coverUrl", b.coverUrl)
                put("customCoverUrl", b.customCoverUrl)
                put("intro", b.intro)
                put("customIntro", b.customIntro)
                put("type", b.type)
                put("wordCount", b.wordCount)
            }
            PlatformCapabilityProviders.get().shareText("[$json]")
        }

        // 刷新: 用户显式下拉/菜单刷新目录书时重扫, 由 Session 统一提交并发布
        override fun onRefresh() {
            screenModel.refreshBook(forceMediaDirReload = true)
        }

        // 上传: 委托平台 (依赖确认弹窗 + WebDav)
        override fun onUploadBook() {
            PlatformCapabilityProviders.get().uploadBook(acceptedBook().sessionCopy())
        }

        // 下载到本地: 委托平台 (依赖 FileBook/Uri)
        override fun onDownloadToLocal() {
            PlatformCapabilityProviders.get().downloadBookToLocal(
                acceptedBook().sessionCopy(),
                scope = screenModel.pageScope,
            )
        }

        // 登录: 统一登录入口, URL 登录桌面端直开登录窗口 (2026-08-07);
        // 表单登录弹 Overlay (带上当前书, 对照原版 menu_login 预置 IntentData.book)
        override fun onLogin() {
            val b = acceptedBook().sessionCopy()
            val source = screenModel.bookSource
            showSourceLogin(source?.getKey() ?: b.origin, source, b)
        }

        // 评论: Android 恢复原版 BottomSheet 对话框 (全功能交互+提交), 其余平台回退共享列表页
        override fun onOpenCommentDialog() {
            val b = acceptedBook()
            if (PlatformCapabilityProviders.get().showReviewListDialog(b, null, -1)) return
            navigator.push(AppRoute.ReviewList(b.toRouteRef()))
        }

        // 源变量: 委托平台弹窗 (需 BookSource 对象)
        override fun onSetSourceVariable() {
            PlatformCapabilityProviders.get().showSourceVariableDialog(acceptedBook().sessionCopy())
        }

        // 书籍变量: 委托平台弹窗 (需 BookSource 对象)
        override fun onSetBookVariable() {
            PlatformCapabilityProviders.get().showBookVariableDialog(acceptedBook().sessionCopy())
        }

        // 复制书籍 URL
        override fun onCopyBookUrl() {
            PlatformCapabilityProviders.get().copyToClipboard(acceptedBook().bookUrl)
        }

        // 复制目录 URL
        override fun onCopyTocUrl() {
            PlatformCapabilityProviders.get().copyToClipboard(acceptedBook().tocUrl)
        }

        // 切换可更新: 由 Session 合并最新行/临时态, 不就地改公共实体
        override fun onToggleCanUpdate() {
            val accepted = acceptedBook()
            val displayBook = screenModel.state.value.book
            val oldValue = displayBook
                ?.takeIf { it.bookUrl == accepted.bookUrl && it.origin == accepted.origin }
                ?.canUpdate ?: accepted.canUpdate
            val newValue = !oldValue
            val session = screenModel.session ?: return
            scope.launch(IoDispatcher) {
                try {
                    val updated = session.updateMetadata(
                        BookContentKey(accepted.bookUrl, accepted.origin),
                    ) { latest ->
                        latest.canUpdate = newValue
                        if (!newValue) latest.removeType(BookType.updateError)
                    }
                    screenModel.dispatch(
                        BookInfoUiEvent.ShowBook(updated, screenModel.lastedTitleOf(updated))
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    AppLog.put("更新可更新状态失败\n${e.message}", e)
                }
            }
        }

        // 切换拆分长章: 由 Session 一次解析并提交, 不再自行改 config / 重载两次
        override fun onToggleSplitLongChapter() {
            val b = acceptedBook()
            val newValue = !b.config.splitLongChapter
            screenModel.applyTocRule(b.tocUrl, newValue)
            if (!newValue) Toasters.get().toastLong(needMoreTimeLabel)
        }

        // 清缓存 (对照原版 BookInfoViewModel.clearCache), toast 成败
        override fun onClearCache() {
            val b = acceptedBook()
            scope.launch(IoDispatcher) {
                runCatching { BookHelpShared.clearBookCache(listOf(b)) }
                    .onSuccess { Toasters.get().toast(clearCacheSuccessLabel) }
                    .onFailure { Toasters.get().toast("清理缓存出错\n${it.message}") }
            }
        }

        // 日志: 弹窗
        override fun onShowLog() {
            navigator.showOverlay(AppOverlay.Dialog(key = "app_log"))
        }

        // 书名点击：按原版带入书名并立即搜索。
        override fun onNameClick() {
            navigator.push(AppRoute.Search(key = acceptedBook().name, submit = true))
        }

        // 封面点击: 查看大图 (payload 随带书源身份: 图片查看器按书源走防盗链 header +
        // coverDecodeJs 封面解密完整链路, 与列表封面 SharedBookCover 同款身份;
        // 本地书/无书源不传, 保持裸 GET)
        override fun onCoverClick() {
            val b = acceptedBook()
            b.getDisplayCover()?.let { cover ->
                navigator.showOverlay(
                    AppOverlay.Dialog(
                        key = "photo",
                        payload = cover,
                        sourceOrigin = b.origin.takeIf { !b.isLocal && it.isNotBlank() },
                        // 本页封面端点自签的大图 token: 查看器拿同一个值当自己的 key,
                        // 两端才配得上对 (封面 URL 已不再参与配对)
                        photoToken = coverBinding.photoToken,
                    )
                )
            }
        }

        // 封面长按: 换封面弹窗
        override fun onCoverLongClick() {
            val b = acceptedBook()
            val payload = "${b.name}\n${b.getRealAuthor()}"
            navigator.showOverlay(AppOverlay.Dialog(key = "change_cover", payload = payload))
        }

        // 分组点击: 选择分组弹窗
        override fun onGroupClick() {
            val group = acceptedBook().group
            navigator.showOverlay(
                AppOverlay.Dialog(
                    key = "group_select",
                    payload = group.toString()
                )
            )
        }

        // 书架: 上架/下架, 委托平台 (下架确认统一走共享 startShelfDelete, 不再由能力面弹系统 alert)
        override fun onShelfClick() {
            // 上架/下架核心会按事务结果回写传入实体, 传隔离副本, 不原地改 Session 的公共书
            val b = acceptedBook().sessionCopy()
            val platform = PlatformCapabilityProviders.get()
            val inShelf = screenModel.session?.state?.value?.inBookshelf ?: state.inBookshelf
            if (!inShelf) {
                scope.launch {
                    // 同址异源: 库里若有同书址的另一个来源行, 不能拿临时书把该行顶掉
                    val stored = withContext(IoDispatcher) {
                        AppDbProviders.get().bookDao.getBook(b.bookUrl)
                    }
                    if (stored != null && stored.origin != b.origin) {
                        AppLog.put("上架失败: 同书址已属于另一来源(${stored.origin})")
                        Toasters.get().toast("同书址已属于另一来源，未修改书架")
                        return@launch
                    }
                    platform.toggleBookshelf(
                        b, inBookshelf = false,
                        scope = screenModel.pageScope,
                        onComplete = onShelfResult,
                        onWaitDialog = { show, handle -> screenModel.upWaitDialog(show, handle) },
                        stages = screenModel.importStages,
                        // 上架时把已接纳目录一并落库 (对照原 addToBookshelf)
                        chapters = screenModel.session?.state?.value?.chapters,
                    )
                }
                return
            }
            // 下架: 共享确认框 + 勾选值 (见 startShelfDelete)
            scope.launch {
                // 同址异源: 不能按临时书下架并删掉另一来源记录的本地原件
                val stored = withContext(IoDispatcher) {
                    AppDbProviders.get().bookDao.getBook(b.bookUrl)
                }
                if (stored != null && stored.origin != b.origin) {
                    AppLog.put("下架失败: 同书址已属于另一来源(${stored.origin})")
                    Toasters.get().toast("同书址已属于另一来源，未修改书架")
                    return@launch
                }
                shelfDeleteRequest = startShelfDelete(b, onShelfResult)
            }
        }

        // 搜索作者: :: 探索直接用内存 bookSource (对照 master search(): IntentData.source =
        // curBookSource 不查库, ExploreShow 变体 source 直传); 普通搜索跳 Search
        override fun onSearchAuthor(author: String, submit: Boolean) {
            val tmp = author.split("::", limit = 2)
            if (tmp.size > 1) {
                val source = screenModel.bookSource ?: return
                navigator.push(AppRoute.ExploreShow(source, tmp[0], tmp[1]))
            } else {
                navigator.push(
                    AppRoute.Search(
                        key = tmp[0],
                        searchScope = screenModel.bookSource?.takeIf { it.searchUrl != null }
                            ?.let { SearchScope(it).toString() },
                        submit = submit,
                    )
                )
            }
        }

        // 搜索分类: :: 探索需 BookSource, 加载后跳 ExploreShow; 普通搜索限定当前书源
        override fun onSearchKind(kind: String, submit: Boolean) {
            val tmp = kind.split("::", limit = 2)
            if (tmp.size > 1) {
                val source = screenModel.bookSource ?: return
                navigator.push(AppRoute.ExploreShow(source, tmp[0], tmp[1]))
            } else {
                navigator.push(
                    AppRoute.Search(
                        key = tmp[0],
                        searchScope = screenModel.bookSource?.takeIf { it.searchUrl != null }
                            ?.let { SearchScope(it).toString() },
                        submit = submit,
                    )
                )
            }
        }

        // 简介动作: JS 派发, 委托平台 (需 BookSource + JS 引擎)
        override fun onDispatchIntroAction(action: String) {
            val js = action.trim().ifEmpty { return }
            PlatformCapabilityProviders.get().evalIntroAction(acceptedBook().sessionCopy(), js)
        }

        // 查看简介图片 (同封面: 带书源身份, 简介图防盗链/解密与封面同链路)
        override fun onShowPhoto(src: String) {
            val b = acceptedBook()
            navigator.showOverlay(
                AppOverlay.Dialog(
                    key = "photo",
                    payload = src,
                    sourceOrigin = b.origin.takeIf { !b.isLocal && it.isNotBlank() },
                )
            )
        }
    }

    // 刷新处理器挂本页 Lifecycle 的"在栈期间" (STARTED), 不挂组合存亡
    OnRouteLifecycle(
        onEnter = { navigator.registerRefreshHandler(entry.id, actions::onRefresh) },
        onLeave = { navigator.unregisterRefreshHandler(entry.id) },
    )

    // 事件订阅作用域: 各 launch 独立收集路由结果与 FlowBus
    LaunchedEffect(Unit) {
        coroutineScope {
            // 换封面对话框返回：只把新封面交给 Session 合并保存, 不就地改公共书实体
            launch {
                navigator.overlayResults
                    .filter { it.key == RouteResults.OVERLAY_CHANGE_COVER }
                    .collect { result ->
                        val coverUrl = (result.payload as? RouteResultPayload.ChangeCover)?.coverUrl
                            ?: return@collect
                        // 在架书交 Session 合并；未入架书只把隔离副本发布到当前会话，均不原地改实体
                        screenModel.applyCustomCover(coverUrl)
                    }
            }
            // 分组选择: 在架/普通元数据交 Session 合并最新行或临时态;
            // 只有未上架且选了分组时仍走上架统一核心
            launch {
                navigator.overlayResults
                    .filter { it.key == RouteResults.OVERLAY_GROUP_SELECT }
                    .collect { result ->
                        val groupId = (result.payload as? RouteResultPayload.GroupSelect)?.groupId
                            ?: return@collect
                        val session = screenModel.session ?: return@collect
                        val accepted = session.state.value.book
                        val inShelf = session.state.value.inBookshelf
                        val chapters = session.state.value.chapters
                        scope.launch {
                            try {
                                val updated = session.updateMetadata(
                                    BookContentKey(accepted.bookUrl, accepted.origin),
                                ) { latest ->
                                    latest.group = groupId
                                }
                                if (!inShelf && groupId > 0) {
                                    updated.toggleBookshelfCore(
                                        inBookshelf = false,
                                        chapters = chapters,
                                    )
                                } else {
                                    screenModel.dispatch(
                                        BookInfoUiEvent.ShowBook(
                                            updated,
                                            screenModel.lastedTitleOf(updated),
                                        )
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                currentCoroutineContext().ensureActive()
                                AppLog.put("更新分组失败\n${e.message}", e)
                            }
                        }
                    }
            }
            // 对照 Activity observeLiveBus: EventBus.REFRESH_BOOK_INFO → refreshBook
            launch {
                FlowBus.with(EventBus.REFRESH_BOOK_INFO).collect {
                    screenModel.refreshBook()
                }
            }
            // 路由结果统一收集: resultsFor 按 entry 返回同一个 Channel, 每页只应收集一次,
            // 多次 filter+collect 会互相抢元素 (首个 collector 吃掉全部回执, 不匹配的 key 被丢弃),
            // 导致目录/换源/书源编辑/阅读器回执丢失。改为单 collect + when 分发 (同 ReaderRoute)。
            launch {
                navigator.resultsFor(entry.id).collect { result ->
                    when (result.key) {
                        // 书籍信息编辑返回: 编辑页已按 Session 合并保存, 这里只更新本页冷恢复种子
                        // 与封面重载; 不再拿回执覆盖当前 Session 状态。
                        RouteResults.BOOK_INFO_EDIT -> {
                            val edited = (result.payload as? RouteResultPayload.BookEdited)?.book
                                ?: return@collect
                            // 回执实体可能落后于 Session; 冷恢复只取已接纳书, 不把编辑草稿写回当前状态
                            val seed = screenModel.currentBook() ?: edited
                            navigator.updateBookRef(entry.id, seed.sessionCopy().toRouteRef())
                            screenModel.dispatch(BookInfoUiEvent.BumpCoverTick)
                        }

                        // 书源编辑返回: 采用回传的已保存 source; 源名交 Session 合并最新行/临时态
                        RouteResults.BOOK_SOURCE_EDIT -> {
                            val source =
                                (result.payload as? RouteResultPayload.BookSourceEdit)?.source
                                    ?: return@collect
                            screenModel.bookSource = source
                            val session = screenModel.session ?: return@collect
                            val accepted = session.state.value.book
                            scope.launch {
                                try {
                                    val updated = session.updateMetadata(
                                        BookContentKey(accepted.bookUrl, accepted.origin),
                                    ) { latest ->
                                        latest.originName = source.bookSourceName
                                    }
                                    screenModel.dispatch(
                                        BookInfoUiEvent.ShowBook(
                                            updated,
                                            screenModel.lastedTitleOf(updated),
                                        )
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    currentCoroutineContext().ensureActive()
                                    AppLog.put("更新书籍来源信息失败\n${e.message}", e)
                                }
                            }
                        }

                        // 目录返回: 先按 Session 当前完整目录解析最终章址; 书签非 RSS 先写选择,
                        // RSS 只把 tocSelection 交给目标页消费并保存 (本页不重复写)。
                        RouteResults.TOC -> {
                            val payload = result.payload as? RouteResultPayload.Toc
                                ?: return@collect
                            val session = screenModel.session ?: return@collect
                            val accepted = session.state.value.book
                            val expectedKey = BookContentKey(accepted.bookUrl, accepted.origin)
                            // 详情页身份校验: 目录点击实际书与当前接纳书不一致时拒绝
                            if (payload.bookKey != null && payload.bookKey != expectedKey) {
                                return@collect
                            }
                            val chapterHandoff = payload.selectionKind ==
                                TocSelectionKind.Chapter && !accepted.isRss
                            if (chapterHandoff) {
                                // 已知章址缺失时拒绝本次选择, 不回退旧序号
                                val chapterUrl = payload.chapterUrl
                                if (!chapterUrl.isNullOrBlank()) {
                                    val target = accepted.sessionCopy().toRouteRef().toReadRoute(
                                        tocSelection = ChapterSelection(
                                            bookKey = expectedKey,
                                            chapterUrl = chapterUrl,
                                            position = payload.chapterPos,
                                        )
                                    )
                                    navigator.push(target, RouteResults.READER)
                                }
                                return@collect
                            }

                            val chapters = session.state.value.chapters
                            val chapter = when (payload.selectionKind) {
                                TocSelectionKind.Chapter -> payload.chapterUrl?.let { url ->
                                    chapters.firstOrNull { it.url == url }
                                }
                                TocSelectionKind.Bookmark -> {
                                    val url = payload.chapterUrl?.takeIf { it.isNotBlank() }
                                    if (url != null) chapters.firstOrNull { it.url == url }
                                    else chapters.firstOrNull { it.index == payload.chapterIndex }
                                }
                            }
                            if (payload.selectionKind == TocSelectionKind.Chapter && chapter == null) {
                                // 点击章址已不在最新目录: 不按旧序号误定位
                                return@collect
                            }
                            if (chapter == null && !payload.chapterUrl.isNullOrBlank()) {
                                // 书签带了旧章址但已不在最新目录: 该选择失效, 不再按序号猜
                                return@collect
                            }
                            val targetIndex = chapter?.index ?: payload.chapterIndex
                            if (accepted.isRss) {
                                val tocSelection = chapter?.let {
                                    ChapterSelection(
                                        bookKey = expectedKey,
                                        chapterUrl = it.url,
                                        position = payload.chapterPos,
                                    )
                                }
                                val target = accepted.sessionCopy().toRouteRef().toReadRoute(
                                    chapterIndex = targetIndex,
                                    chapterPos = payload.chapterPos,
                                    tocSelection = tocSelection,
                                )
                                navigator.push(target, RouteResults.READER)
                            } else {
                                // 书签非 RSS: 先按最新目录+章址写选择, 再导航, 不再 push 后异步写旧序号
                                if (chapter != null) {
                                    try {
                                        ChapterProgressStore.writeSelection(
                                            accepted,
                                            chapter.url,
                                            payload.chapterPos,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        currentCoroutineContext().ensureActive()
                                        AppLog.put("保存目录选择失败\n${e.message}", e)
                                    }
                                }
                                val target = accepted.sessionCopy().toRouteRef().toReadRoute(
                                    chapterIndex = targetIndex,
                                    chapterPos = payload.chapterPos,
                                )
                                navigator.push(target, RouteResults.READER)
                            }
                        }

                        // 阅读器返回: 进度与书架状态已由共享 Session/Room 统一观察;
                        // 只需保持外部删除的 Deleted 透传。
                        RouteResults.READER -> {
                            if (result.payload is RouteResultPayload.Deleted) {
                                navigator.pop(RouteResultPayload.Deleted)
                            }
                        }
                    }
                }
            }
        }
    }

    // 四态注入 (对照 BookInfoActivity.Content: isLandscape/useDevFeat/isDarkTheme/isEInkMode)
    val currentBook = state.book ?: book
    // isLandscape: 窗口宽度 > 高度 (跨平台, 对照 Android LocalConfiguration.orientation)
    val containerSize = LocalWindowInfo.current.containerSize
    val isLandscape = containerSize.width > containerSize.height
    // isDarkTheme: 背景色亮度反推 (= 背景为深色; 对照 Activity.isDarkTheme)
    val isDarkTheme = AppTheme.colors.isDark
    // useDevFeat: 竖屏 + 开启横向布局 + 非视频 (对照 Activity Content)
    val useDevFeat = AppConfigProviders.get().bookInfoHorizontalLayout &&
        !currentBook.isVideo && !isLandscape

    // 计算 menuState (对照 Activity Content 内 menuState 构造)。
    // isLocal 用 origin 判定而非 Book.isLocal 扩展: 原版菜单的“上传到 WebDav”项就是
    // `book?.origin == BookType.localTag` (archive BookInfoActivity:229), 而扩展把
    // origin.startsWith(webDavTag) 也算 local (webDav 书两套结论相反)。
    val menuState = BookInfoMenuState(
        isLocal = currentBook.origin == BookType.localTag,
        isWebDav = currentBook.origin.startsWith(BookType.webDavTag),
        hasSource = screenModel.bookSource != null,
        sourceHasLogin = screenModel.bookSource?.hasLogin() == true,
        sourceHasReviewRule = !screenModel.bookSource?.reviewRule?.reviewUrl.isNullOrBlank(),
        canUpdate = currentBook.canUpdate,
        isLocalTxt = currentBook.isLocalTxt,
        splitLongChapter = currentBook.config.splitLongChapter,
        bookUrl = currentBook.bookUrl,
        tocUrl = currentBook.tocUrl,
    )
    val screenState = state.copy(
        book = currentBook,
        menuState = menuState,
        isLandscape = isLandscape,
        useDevFeat = useDevFeat,
        isDarkTheme = isDarkTheme,
        isEInkMode = AppConfigProviders.get().isEInkMode,
    )

    // 封面重载的配置级信号: 与书架同一个来源 (NOTIFY_MAIN / BOOKSHELF_REFRESH)。设置里换默认封面
    // 图集 / 重烘焙后**缓存产物路径可能不变**, 只能靠 reloadTick 失效 (SharedBookCover 的默认封面
    // 缓存键就拼了它); 详情页不再由每次 ShowBook 顺带 bump coverTick, 故必须显式接上这个信号
    var coverConfigTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        launch { FlowBus.with(EventBus.NOTIFY_MAIN).collect { coverConfigTick++ } }
        launch { FlowBus.with(EventBus.BOOKSHELF_REFRESH).collect { coverConfigTick++ } }
    }

    // 模糊封面背景依赖平台 Glide/AndroidView, 由平台通过 CompositionLocal 注入;
    // 封面统一走 BookInfoCover (内部委托 LocalBookCoverSlot 默认 SharedBookCover), 简介图各端共用 SharedIntroImage
    val isEInkMode = screenState.isEInkMode
    val blurCoverBgSlot = LocalBlurCoverBgSlot.current
    // 本页封面端点在这里认下共享身份: 页转场 token 来自 entry (发起方卡片交出), 大图 token 本页自签
    // 状态栏图标明暗: 页顶展示模糊封面背景图时用浅色图标 (图上叠了压暗蒙层), 否则按主题底色
    // 亮度定 (底色浅 → 深色图标), 对齐原版 applyDevFeatLayout 的两支 setLightStatusBar。
    // 与原版的差异: 原版按"当前是哪个布局分支"定 (背景图分支恒浅色), 这里改按"背景图是否
    // 真的画在页顶"(页面把该事实报上来) —— 无背景图可画时原版会给浅色图标压在页面底色上
    // (E-Ink 纯白底 / 背景图未加载出来时图标看不见), 属原版缺陷, 不复刻
    var blurCoverPainted by remember { mutableStateOf(false) }
    PageSystemBarAppearanceEffect(
        appearance = {
            PageSystemBarAppearance(
                // 背景图分支恒浅色 (底是图 + 压暗蒙层), 无背景图分支按主题底色
                lightStatusBarIcons = if (blurCoverPainted) false else !isDarkTheme,
            )
        },
    )
    CompositionLocalProvider(LocalSharedCoverBinding provides coverBinding) {
    BookInfoScreen(
        state = screenState,
        actions = actions,
        blurCoverBgSlot = { modifier, land ->
            // 适配 (Modifier,Boolean)->Unit 到 (Book?,Int,Boolean,Boolean,Modifier,Boolean)->Unit 签名;
            // 重载计数与 coverSlot 同源: 换默认封面图集/重烘焙后模糊背景也必须失效,
            // 只传 coverTick 会让背景一直用旧图 (三端 actual 都把这一位当失效 key; 鸿蒙无该 slot 实现)
            blurCoverBgSlot(
                currentBook,
                state.coverTick + coverConfigTick,
                state.inBookshelf,
                isEInkMode,
                modifier,
                land
            )
        },
        coverSlot = { book, modifier ->
            // coverTick (真换了封面) 与 coverConfigTick (默认封面图集/配置变更) 两个信号合成一个
            // 重载计数传给组件: 任一变化都重载, 都不变则复用已解位图不重走图片管线
            BookInfoCover(book, state.coverTick + coverConfigTick, modifier)
        },
        onBlurCoverPaintedChange = { blurCoverPainted = it },
    )
    } // CompositionLocalProvider(封面共享身份)

    // 导入链用户选择阶段 (下载项 / 压缩包条目 / 不支持格式确认): 阶段归页面模型,
    // 本组合只负责呈现 —— 重建即重读同一阶段, 已结算的阶段不会重显
    ImportStageDialog(screenModel.importStages)

    // 整书换源弹窗 (对照原版长按来源 → ChangeBookSourceDialog 全高底部弹窗, 与阅读页换源同款)
    if (showChangeSourceDialog) {
        ChangeSourceDialogHost(
            book = screenModel.currentBook() ?: book,
            onSourceChanged = { source, newBook, toc ->
                screenModel.session?.let { session ->
                    // 换源会迁移/替换实体, 成功回调需要的是换源前的旧书身份
                    val oldBook = session.state.value.book.sessionCopy()
                    scope.launch {
                        val result = runCatching {
                            withContext(IoDispatcher) {
                                session.changeSource(source, newBook, toc)
                            }
                        }
                        result.onSuccess { loaded ->
                            // 提交成功后才移交换源会话归属; 失败/取消保留旧归属
                            onBookSourceChangeCommitted(oldBook, loaded.book)
                            // 成功才换绑定/更新本页冷恢复种子并关闭弹窗; 失败保持原态与弹窗
                            val accepted = loaded.book
                            screenModel.bookSource = source
                            navigator.updateBookRef(entry.id, accepted.sessionCopy().toRouteRef())
                            showChangeSourceDialog = false
                        }.onFailure {
                            AppLog.put("换源失败\n${it.message}", it, true)
                        }
                    }
                }
            },
            onEditSource = { origin ->
                navigator.push(AppRoute.BookSourceEdit(origin), RouteResults.BOOK_SOURCE_EDIT)
            },
            onBookSourceManage = { navigator.push(AppRoute.BookSourceManage) },
            onDismiss = { showChangeSourceDialog = false },
        )
    }

    // 下架确认框统一走共享组件 (可删源的本地书带"删除源文件"勾选, 媒体目录/远端书不带)
    ShelfDeleteConfirmDialog(
        request = shelfDeleteRequest,
        onConfirm = { target, deleteOriginal ->
            shelfDeleteRequest = null
            confirmShelfDelete(target, deleteOriginal, onShelfResult)
        },
        onDismiss = { shelfDeleteRequest = null },
    )

    // webFile 下载导入成功后的阅读导航: 每请求一条待交结果, 真实分发后只消费本条。
    // 只在本页真正可见时交付: 被盖住/退后台保留结果 (不抢当前页), 回到本页再 push
    val readerNavs by screenModel.pendingReaderNavs.collectAsState()
    val navPageVisible by rememberRouteVisibleState()
    LaunchedEffect(readerNavs, navPageVisible) {
        if (!navPageVisible) return@LaunchedEffect
        readerNavs.forEach { (navId, navRoute) ->
            navigator.push(navRoute, RouteResults.READER)
            screenModel.consumeReaderNav(navId)
        }
    }

    // 等待对话框 (对照 app 端 BookInfoActivity.upWaitDialogStatus, webFile 流程加载指示);
    // 按归属句柄逐条呈现: 句柄即能力面等待方持有的那个, 关闭也只动确切 handle,
    // 交错下载/导入的框互不覆盖
    val waits by screenModel.waits.collectAsState()
    waits.forEach { (waitHandle, waitVisible) ->
        key(waitHandle) {
            WaitDialog(
                visible = waitVisible,
                handle = waitHandle,
                onDismissRequest = { screenModel.upWaitDialog(false, waitHandle) },
            )
        }
    }
}
