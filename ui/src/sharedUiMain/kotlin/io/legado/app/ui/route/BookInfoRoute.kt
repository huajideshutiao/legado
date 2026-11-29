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
import io.legado.app.help.IntentData
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.addType
import io.legado.app.help.book.changeSourceTo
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
import io.legado.app.ui.book.info.LocalIntroImageSlot
import io.legado.app.ui.book.manage.ShelfDeleteConfirmDialog
import io.legado.app.ui.book.manage.ShelfDeleteRequest
import io.legado.app.ui.book.manage.confirmShelfDelete
import io.legado.app.ui.book.manage.startShelfDelete
import io.legado.app.ui.book.search.SearchScope
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppOverlay
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookRef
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
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.ui.widget.dialog.WaitDialogHandle
import io.legado.app.utils.FlowBus
import io.legado.app.utils.systemCurrentTimeMillis
import io.legado.app.utils.systemNanoTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.clear_cache_success
import legado.ui.generated.resources.error_load_toc
import legado.ui.generated.resources.need_more_time_load_content
import legado.ui.generated.resources.no_group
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
    // 显式 copy, 此处直接共享路由快照; 页面改动走 bookDao.update 落库, 快照随 DB 一致)
    val book = route.book.asBook()

    val screenModel = screenModelStore.getOrCreateTyped(entry) { BookInfoScreenModel(book) }
    val state by screenModel.state.collectAsState()
    val scope = rememberCoroutineScope()
    // 本页封面端点的共享身份: 页转场 token 来自发起方 (被点的卡片) 经导航带过来的 entry.sharedToken,
    // 大图 token 由本页自签 —— 两者都只在本页唯一, 不依赖封面 URL 与页面栈位置
    // (entryKey 用 entry.id: 同一位置换页时必须换大图 token, 否则会顶着一张旧配对)
    val coverBinding = rememberSharedCoverDestinationBinding(entry.id.value, entry.sharedToken)

    // 搜索结果进入的书 (对照 app 端 BaseReadViewModel.upBook 的 isSearchBook)
    val isSearchBook = route.book is BookRef.Search

    // 当前书源 (对照 Activity viewModel.curBookSource, 供菜单与标签搜索限定当前书源) 由模型持有:
    // 宿主重建后仍可读, 不随组合丢失 (落地加载只在首次开工时查一次源)

    // 整书换源弹窗显示开关 (对照原版长按来源 showDialogFragment(ChangeBookSourceDialog))
    var showChangeSourceDialog by remember { mutableStateOf(false) }

    // 状态初始化 (对照 BaseReadViewModel.upBook + Activity showBook + upWordCount + upGroup)
    val noGroupLabel = stringResource(Res.string.no_group)
    val errorLoadTocLabel = stringResource(Res.string.error_load_toc)
    val needMoreTimeLabel = stringResource(Res.string.need_more_time_load_content)
    val clearCacheSuccessLabel = stringResource(Res.string.clear_cache_success)
    // 落地加载在首次组合即开工 (对照原版 onActivityCreated → upBook): 不再等页面转场结束 ——
    // 那个转场标志已随容器变换一并删除, 而详情页首帧数据本就来自路由快照, 早一次查库/回源
    // 不会让首帧变化 (结果经 StateFlow 到达, 与动画无关)
    // 一次性守卫放在 ScreenModel.bootStarted (不放在 remember): 从目录页/
    // 阅读页/编辑页 pop 回本页时本页会再组合一次, 只拿 bookUrl 当 key 会让整段
    // 落地加载每次返回都重跑 (多打一次回源); 且工作体在 scope 里 launch, 不归本 effect 管,
    // 重跑就是并发双跑 + 竞写 bookSource, RSS 书还会二次执行 url 处理
    LaunchedEffect(book.bookUrl) {
        if (screenModel.bootStarted) return@LaunchedEffect
        screenModel.bootStarted = true
        val boot = scope.launch(IoDispatcher) {
            val db = AppDbProviders.get()
            val source = if (book.isLocal) null else db.bookSourceDao.getBookSource(book.origin)
            screenModel.bookSource = source
            // 检查是否在书架 (对照 upBook / master loadBookInfo 的 inBookshelf 语义:
            // 书架的唯一定位是 bookUrl; 同名异源书不算在架, 否则加载目录会误把搜索/发现
            // 的书 replace+insert 进书架。同名查询仅用于 isSearchBook 的同源合并, 不参与在架判定)
            val dbBook = db.bookDao.getBook(book.bookUrl)
                ?: db.bookDao.getBook(book.name, book.author)
            val inShelf = if (isSearchBook) dbBook?.origin == book.origin
            else db.bookDao.getBook(book.bookUrl) != null
            screenModel.dispatch(BookInfoUiEvent.UpdateBookshelf(inShelf))
            // 搜索来源的同名异源书: 对齐 master loadBookInfo else 分支 addType(notShelf),
            // 标记为临时书 (目录/阅读不落库, 阅读器退出清理)
            if (isSearchBook && dbBook != null && dbBook.origin != book.origin) {
                book.addType(io.legado.app.constant.BookType.notShelf)
            }
            // 搜索来源的书已在书架且同源时改用书架那本 (保留阅读进度/分组等);
            // 同名异源仍用搜索书 (带 notShelf 标记, 对齐 master loadBookInfo 的异源分支),
            // 否则标记落在被丢弃对象上且 UI 会误显示书架书为"未在架"
            val curBook =
                if (isSearchBook && dbBook?.origin == book.origin) dbBook else book
            // RSS 书: tocUrl 空时补抓取地址 (详情/目录同一地址); 不改 bookUrl ——
            // 主键换成常量 "data:" 会让多本 RSS 书挤在同一行
            if (curBook.isRss && curBook.tocUrl.isEmpty()) {
                curBook.tocUrl = curBook.bookUrl
            }
            // 换实例 (搜索书并回书架那本) 才要重新展示一次 —— ShowBook
            // 同时带最新章文案模板 (旧实现在此只 bump tick, 文案停在未套模板的初值)。
            // 未换实例的普通书不展示: 构造时的 initialBook 已是同一份快照, 多余 dispatch 只会
            // 整页重组一次 (旧实现它还顺带把 coverTick+1, 即闪封面的又一跳)
            if (curBook !== book) {
                screenModel.dispatch(
                    BookInfoUiEvent.ShowBook(curBook, screenModel.lastedTitleOf(curBook))
                )
            }
            // 路由快照里已知的阅读进度/最新章先行上屏: 对照原版 upBook 同步置 curBook → showBook →
            // tvLasted, 最新章文案在回源/查库之前就已写好 (进度为空时保留初值)
            screenModel.dispatch(
                BookInfoUiEvent.UpdateToc(
                    tocText = curBook.durChapterTitle
                        ?.takeIf { it.isNotBlank() }
                        ?: screenModel.state.value.tocText,
                    lastedTitle = screenModel.lastedTitleOf(curBook),                )
            )
            // 以下三条链并行推进 (分组名 / 字数 / 自动加载目录): 原来是一条协程里顺序等完
            // (分组→字数→目录), 目录链常含回源网络请求, 排在最后决定整页何时补齐。
            // wordCountVersion 必须在任何链开工前记下 —— 下面任一链收尾都会 ShowBook 换代。
            val wordCountVersion = screenModel.currentBookVersion()
            launch {
                // 加载分组名 (对照 Activity upGroup: 空→no_group)
                val groupName = try {
                    db.bookGroupDao.getGroupNames(curBook.group).joinToString(",")
                } catch (e: Throwable) {
                    ""
                }
                screenModel.dispatch(BookInfoUiEvent.UpdateGroup(groupName.takeIf { it.isNotEmpty() }
                    ?: noGroupLabel))
            }
            launch {
                // 字数信息 (对照 Activity upKinds: 字数 + 本地书文件大小, 逗号拼接; 后续刷新由 upShowBook 重算)
                screenModel.dispatch(
                    BookInfoUiEvent.UpdateWordCount(
                        screenModel.wordCountTextOf(curBook),
                        wordCountVersion,
                    )
                )
            }
            launch {
                // 自动加载书籍信息/目录 (对照 upBook 的 tocUrl 分支)
                when {
                    curBook.tocUrl.isEmpty() -> screenModel.refresh(
                        curBook, source, errorLoadTocLabel,
                        runPreUpdateJs = inShelf, isSearchBook = isSearchBook,
                    )

                    !inShelf || curBook.totalChapterNum == 0 ->
                        screenModel.loadToc(curBook, source, errorLoadTocLabel)

                    else -> {
                        val chapters = db.bookChapterDao.getChapterList(curBook.bookUrl)
                        if (chapters.isEmpty()) {
                            screenModel.loadToc(curBook, source, errorLoadTocLabel)
                        } else {
                            screenModel.dispatch(
                                BookInfoUiEvent.UpdateToc(
                                    tocText = curBook.durChapterTitle.orEmpty(),
                                    lastedTitle = screenModel.lastedTitleOf(curBook),
                                )
                            )
                        }
                    }
                }
            }
        }
        // 等完本段工作, 只为在组合体被摘掉 (推走/返回) 时能感知取消:
        // boot 跑在 [scope] (组合期作用域) 上, 不随本 effect 取消, 也不随本 effect 重启重跑;
        // 已开工标记又挂在跟 entry 同命的 ScreenModel 上 —— 不在此处解除就会永久停在
        // "只有快照、没目录/字数/回源"的半加载态。故一并取消 + 回滚标记, 下次进入本页重跑
        try {
            boot.join()
        } catch (e: CancellationException) {
            boot.cancel()
            screenModel.bootStarted = false
            throw e
        }
    }

    // 下架确认框待决请求 (共享确认框: 当前四端统一由本页弹, 用户选完清空)
    var shelfDeleteRequest by remember { mutableStateOf<ShelfDeleteRequest?>(null) }

    // 书架结果: null=下架成功 (书已删, 返回), true=已上架, false=失败
    val onShelfResult: (Boolean?) -> Unit = { result ->
        if (result == null) navigator.pop(RouteResultPayload.Deleted)
        else screenModel.dispatch(BookInfoUiEvent.UpdateBookshelf(result))
    }

    val actions = object : BookInfoUiActions {
        // 返回栈由导航器统一管理
        override fun onBack() {
            navigator.pop()
        }

        // 编辑: 复用路由持有的同一 BookRef (原地编辑需反映回详情)
        override fun onEdit() {
            navigator.push(AppRoute.BookInfoEdit(route.book), RouteResults.BOOK_INFO_EDIT)
        }

        // 阅读: 按类型分发到对应阅读路由; webFile 需下载导入, 平台专属
        override fun onReadClick() {
            val b = state.book ?: book
            if (b.isWebFile) {
                // webFile: 下载导入后跳阅读 (对照 onReadClick isWebFile + readBook)
                PlatformCapabilityProviders.get().handleWebFileRead(
                    b,
                    scope = screenModel.pageScope,
                    onWaitDialog = { show, handle -> screenModel.upWaitDialog(show, handle) },
                    stages = screenModel.importStages,
                    onSuccess = { navBook ->
                        // 结果经页面 scope 与待交路由状态: 旧成功闭包不直接 navigator.push,
                        // 重建后由当前组合消费, 真退出随 pageScope 撤未提交工作
                        screenModel.pageScope.launch {
                            screenModel.dispatch(
                                BookInfoUiEvent.ShowBook(
                                    navBook,
                                    screenModel.lastedTitleOf(navBook)
                                )
                            )
                            screenModel.dispatch(BookInfoUiEvent.UpdateBookshelf(true))
                            screenModel.postReaderNav(AppRoute.Reader(navBook.toRouteRef()))
                        }
                    }
                )
                return
            }
            if (!state.inBookshelf) {
                b.addType(BookType.notShelf)
            }
            // 目录内存交接 (对照原版 BookInfoActivity.startReadActivity:
            // IntentData.chapterList = viewModel.chapterListData.value)。
            // 不交接时阅读/播放页只能读 DB, 未加书架的书目录不落库 → 落空后走回源重拉。
            // 在架书目录已落库 (DB 为权威), 不写避免残留过期内存目录 (与 TOC 交接的
            // !inBookshelf 条件一致)。
            if (!screenModel.state.value.inBookshelf) {
                IntentData.chapterList = screenModel.loadedChapterList
            }
            val target = when {
                b.isAudio -> AppRoute.AudioPlay(b.toRouteRef())
                b.isVideo -> AppRoute.VideoPlay(b.toRouteRef())
                b.isImage -> AppRoute.MangaReader(b.toRouteRef())
                b.isRss -> AppRoute.ReadRss(b.toRouteRef())
                else -> AppRoute.Reader(b.toRouteRef())
            }
            navigator.push(target, RouteResults.READER)
        }

        // 来源点击: 编辑书源 (对照 Activity editSourceResult, 非 ChangeSource)
        override fun onOriginClick() {
            if (book.isLocal) return
            navigator.push(AppRoute.BookSourceEdit(book.origin), RouteResults.BOOK_SOURCE_EDIT)
        }

        // 来源长按: 换源弹窗 (对照原版 showDialogFragment(ChangeBookSourceDialog), 全高底部弹窗同阅读页)
        override fun onOriginLongClick() {
            showChangeSourceDialog = true
        }

        // 目录
        override fun onTocClick() {
            // 对照 app 端 BookInfoActivity: 未加书架的书目录不落库, 用内存章节表跨页传递;
            // 书籍取刷新后的 state.book, 否则 totalChapterNum 还是进页时的旧值(目录会被截断)
            IntentData.chapterList = screenModel.loadedChapterList
            navigator.push(
                AppRoute.Toc((state.book ?: book).toRouteRef()),
                RouteResults.TOC,
            )
        }

        // 分享: 构建书籍信息 JSON, 通过平台能力分享
        override fun onShare() {
            val b = state.book ?: book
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

        // 刷新: 用户显式下拉/菜单刷新目录书时重扫
        override fun onRefresh() {
            screenModel.refresh(
                state.book ?: book,
                screenModel.bookSource,
                errorLoadTocLabel,
                isSearchBook = isSearchBook,
                forceMediaDirReload = true,
            )
        }

        // 上传: 委托平台 (依赖确认弹窗 + WebDav)
        override fun onUploadBook() {
            PlatformCapabilityProviders.get().uploadBook(state.book ?: book)
        }

        // 下载到本地: 委托平台 (依赖 FileBook/Uri)
        override fun onDownloadToLocal() {
            PlatformCapabilityProviders.get().downloadBookToLocal(
                state.book ?: book,
                scope = screenModel.pageScope,
            )
        }

        // 置顶: 更新 order + durChapterTime
        override fun onTopBook() {
            val b = state.book ?: book
            scope.launch(IoDispatcher) {
                b.order = AppDbProviders.get().bookDao.minOrder() - 1
                b.durChapterTime = systemCurrentTimeMillis()
                AppDbProviders.get().bookDao.update(b)
            }
        }

        // 登录: 统一登录入口, URL 登录桌面端直开登录窗口 (2026-08-07);
        // 表单登录弹 Overlay (带上当前书, 对照原版 menu_login 预置 IntentData.book)
        override fun onLogin() {
            val b = state.book ?: book
            val source = screenModel.bookSource
            showSourceLogin(source?.getKey() ?: b.origin, source, b)
        }

        // 评论: Android 恢复原版 BottomSheet 对话框 (全功能交互+提交), 其余平台回退共享列表页
        override fun onOpenCommentDialog() {
            // 用刷新后的 state.book (与 setSourceVariable/目录入口同口径),
            // 不用进页时的路由快照 —— 搜索书进页会被换成库里那本
            val b = state.book ?: book
            if (PlatformCapabilityProviders.get().showReviewListDialog(b, null, -1)) return
            navigator.push(AppRoute.ReviewList(b.toRouteRef()))
        }

        // 源变量: 委托平台弹窗 (需 BookSource 对象)
        override fun onSetSourceVariable() {
            PlatformCapabilityProviders.get().showSourceVariableDialog(state.book ?: book)
        }

        // 书籍变量: 委托平台弹窗 (需 BookSource 对象)
        override fun onSetBookVariable() {
            PlatformCapabilityProviders.get().showBookVariableDialog(state.book ?: book)
        }

        // 复制书籍 URL
        override fun onCopyBookUrl() {
            PlatformCapabilityProviders.get().copyToClipboard((state.book ?: book).bookUrl)
        }

        // 复制目录 URL
        override fun onCopyTocUrl() {
            PlatformCapabilityProviders.get().copyToClipboard((state.book ?: book).tocUrl)
        }

        // 切换可更新: 修改 book + 驱动重组 + 入库
        override fun onToggleCanUpdate() {
            val b = state.book ?: return
            b.canUpdate = !b.canUpdate
            screenModel.dispatch(BookInfoUiEvent.BumpBookTick)
            if (state.inBookshelf) {
                if (!b.canUpdate) b.removeType(BookType.updateError)
                scope.launch(IoDispatcher) { AppDbProviders.get().bookDao.update(b) }
            }
        }

        // 切换拆分长章: 修改 config + 驱动重组 + 重新加载书籍信息
        override fun onToggleSplitLongChapter() {
            val b = state.book ?: return
            val newValue = !b.config.splitLongChapter
            b.config.splitLongChapter = newValue
            screenModel.dispatch(BookInfoUiEvent.BumpBookTick)
            screenModel.refresh(b, screenModel.bookSource, errorLoadTocLabel, isSearchBook = isSearchBook)
            if (!newValue) Toasters.get().toastLong(needMoreTimeLabel)
        }

        // 清缓存 (对照原版 BookInfoViewModel.clearCache), toast 成败
        override fun onClearCache() {
            val b = state.book ?: book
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
            navigator.push(AppRoute.Search(key = (state.book ?: book).name, submit = true))
        }

        // 封面点击: 查看大图 (payload 随带书源身份: 图片查看器按书源走防盗链 header +
        // coverDecodeJs 封面解密完整链路, 与列表封面 SharedBookCover 同款身份;
        // 本地书/无书源不传, 保持裸 GET)
        override fun onCoverClick() {
            val b = state.book ?: book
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
            val b = state.book ?: book
            val payload = "${b.name}\n${b.getRealAuthor()}"
            navigator.showOverlay(AppOverlay.Dialog(key = "change_cover", payload = payload))
        }

        // 分组点击: 选择分组弹窗
        override fun onGroupClick() {
            val group = (state.book ?: book).group
            navigator.showOverlay(
                AppOverlay.Dialog(
                    key = "group_select",
                    payload = group.toString()
                )
            )
        }

        // 书架: 上架/下架, 委托平台 (下架确认统一走共享 startShelfDelete, 不再由能力面弹系统 alert)
        override fun onShelfClick() {
            val b = state.book ?: book
            val platform = PlatformCapabilityProviders.get()
            if (!state.inBookshelf) {
                platform.toggleBookshelf(
                    b, inBookshelf = false,
                    scope = screenModel.pageScope,
                    onComplete = onShelfResult,
                    onWaitDialog = { show, handle -> screenModel.upWaitDialog(show, handle) },
                    stages = screenModel.importStages,
                    // 上架时把已装载的目录一并落库 (对照原 addToBookshelf), 否则进阅读页要回源再拉一次
                    chapters = screenModel.loadedChapterList,
                )
                return
            }
            // 下架: 共享确认框 + 勾选值 (见 startShelfDelete)
            shelfDeleteRequest = startShelfDelete(b, onShelfResult)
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
            PlatformCapabilityProviders.get().evalIntroAction(state.book ?: book, js)
        }

        // 查看简介图片 (同封面: 带书源身份, 简介图防盗链/解密与封面同链路)
        override fun onShowPhoto(src: String) {
            val b = state.book ?: book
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
            // 换封面对话框返回：同步当前书籍封面并驱动详情封面、模糊背景重载。
            launch {
                navigator.overlayResults
                    .filter { it.key == RouteResults.OVERLAY_CHANGE_COVER }
                    .collect { result ->
                        val coverUrl = (result.payload as? RouteResultPayload.ChangeCover)?.coverUrl
                            ?: return@collect
                        val b = screenModel.state.value.book ?: book
                        b.customCoverUrl = coverUrl
                        if (screenModel.state.value.inBookshelf) {
                            withContext(IoDispatcher) { AppDbProviders.get().bookDao.update(b) }
                        }
                        screenModel.dispatch(BookInfoUiEvent.BumpCoverTick)
                    }
            }
            // 分组选择对话框返回：应用分组 + 落库 + 刷新分组名 (对照 app 端 upGroup + saveBook)
            launch {
                navigator.overlayResults
                    .filter { it.key == RouteResults.OVERLAY_GROUP_SELECT }
                    .collect { result ->
                        val groupId = (result.payload as? RouteResultPayload.GroupSelect)?.groupId
                            ?: return@collect
                        val b = screenModel.state.value.book ?: book
                        b.group = groupId
                        // 上架/落库走统一核心 (对照原版 upGroup → viewModel.addToBookshelf):
                        // 补 order、迁移同名书进度、去 notShelf 后 update/insert、目录入库。
                        // 上一版在架分支只 update、不在架分支只换 type 位 → 排序与进度不迁移、目录不入库
                        if (screenModel.state.value.inBookshelf || groupId > 0) {
                            withContext(IoDispatcher) {
                                b.toggleBookshelfCore(inBookshelf = false, chapters = screenModel.loadedChapterList)
                            }
                            screenModel.dispatch(BookInfoUiEvent.UpdateBookshelf(true))
                        }
                        // 刷新分组名 label (对照 app 端 upGroup → loadGroup)
                        val groupName = try {
                            AppDbProviders.get().bookGroupDao
                                .getGroupNames(groupId).joinToString(",")
                        } catch (e: Throwable) {
                            ""
                        }
                        screenModel.dispatch(
                            BookInfoUiEvent.UpdateGroup(
                                groupName.takeIf { it.isNotEmpty() } ?: noGroupLabel
                            )
                        )
                    }
            }
            // 对照 Activity observeLiveBus: EventBus.REFRESH_BOOK_INFO → refreshBook
            launch {
                FlowBus.with(EventBus.REFRESH_BOOK_INFO).collect {
                    val b = screenModel.state.value.book ?: book
                    screenModel.refresh(
                        b,
                        screenModel.bookSource,
                        errorLoadTocLabel,
                        isSearchBook = isSearchBook
                    )
                }
            }
            // 路由结果统一收集: resultsFor 按 entry 返回同一个 Channel, 每页只应收集一次,
            // 多次 filter+collect 会互相抢元素 (首个 collector 吃掉全部回执, 不匹配的 key 被丢弃),
            // 导致目录/换源/书源编辑/阅读器回执丢失。改为单 collect + when 分发 (同 ReaderRoute)。
            launch {
                navigator.resultsFor(entry.id).collect { result ->
                    when (result.key) {
                        // 书籍信息编辑返回: 接收编辑后的 Book 替换内存对象 (对照 app 端
                        // viewModel.upEditBook → bookData.postValue(IntentData.book as? Book)):
                        // 只驱动 UI 更新, 不网络重拉不写 DB (网络重拉会把刚保存的
                        // customCoverUrl 顶回旧值)
                        RouteResults.BOOK_INFO_EDIT -> {
                            val edited = (result.payload as? RouteResultPayload.BookEdited)?.book
                                ?: return@collect
                            screenModel.dispatch(
                                BookInfoUiEvent.ShowBook(
                                    edited,
                                    screenModel.lastedTitleOf(edited),
                                )
                            )
                            screenModel.dispatch(BookInfoUiEvent.BumpCoverTick)
                        }

                        // 书源编辑返回: 直接采用回传的已保存 source 对象 (对照 master
                        // upSource → curBookSource = IntentData.source, 不查库); 同步赋值
                        // 消除返回后立刻点登录/看菜单读到旧源的竞态
                        RouteResults.BOOK_SOURCE_EDIT -> {
                            val source =
                                (result.payload as? RouteResultPayload.BookSourceEdit)?.source
                                    ?: return@collect
                            screenModel.bookSource = source
                            // 顺手同步源名到内存 book (对照 refresh 内 originName 同步, 不落库),
                            // 消除改源名后详情页来源行/后续传阅读页仍显示旧名
                            val b = screenModel.state.value.book ?: book
                            if (b.originName != source.bookSourceName) {
                                b.originName = source.bookSourceName
                                screenModel.dispatch(BookInfoUiEvent.BumpBookTick)
                            }
                        }

                        // 目录返回: 选章节跳阅读, 未选则删书 (对照 app 端 BookInfoActivity tocActivityResult)
                        RouteResults.TOC -> {
                            val payload = result.payload as? RouteResultPayload.Toc
                            val b = screenModel.state.value.book ?: book
                            if (payload != null) {
                                // 对照原版 tocActivityResult: 先把 book.durChapterIndex/durChapterPos
                                // 改为选中章节, 再打开阅读 (只带 chapterChanged, 不带
                                // chapterIndex/chapterPos 定位 extra) —— 阅读页属正常打开而非跳转,
                                // 不触发 lastBookProgress 快照机制 (返回不弹"恢复进度"对话框)
                                b.durChapterIndex = payload.chapterIndex
                                b.durChapterPos = payload.chapterPos
                                // 目录选章的一次性 Book 交接 (对照 archive startReadActivity:
                                // IntentData.book = book, Intent 只带 chapterChanged): 固定槽写一次,
                                // 四类内容页按交接代次读一次即删, 选章不进路由持久化定位;
                                // 章节点击恒交接, 同章去重由目标按实际运行章判定 (快照判据会漏发/误发)
                                val chapterHandoff =
                                    payload.selectionKind == TocSelectionKind.Chapter && !b.isRss
                                val tocHandoff = if (chapterHandoff) {
                                    systemNanoTime().also { IntentData.book = b }
                                } else null
                                val target = when {
                                    b.isAudio -> AppRoute.AudioPlay(b.toRouteRef(), tocHandoff = tocHandoff)
                                    b.isVideo -> AppRoute.VideoPlay(b.toRouteRef(), tocHandoff = tocHandoff)
                                    b.isImage -> AppRoute.MangaReader(
                                        b.toRouteRef(), tocHandoff = tocHandoff,
                                        // 目录快照旧语义原值随新鲜交接内存传递 (不入导航快照)
                                        chapterChanged = payload.chapterChanged && chapterHandoff,
                                    )
                                    b.isRss -> AppRoute.ReadRss(b.toRouteRef())
                                    else -> AppRoute.Reader(b.toRouteRef(), tocHandoff = tocHandoff)
                                }
                                // 目录内存交接 (对照原版 startReadActivity: IntentData.chapterList
                                // = chapterListData.value)。onTocClick 写入的 IntentData.chapterList
                                // 已被目录页消费 (取一次即失效), 阅读页打开前重新写入内存目录;
                                // 未加书架的书目录不落库, 不交接则阅读页读库落空后回源重拉目录
                                // (表现为打开阅读页的加载空白/卡顿)。在架书优先 DB (目录页反转等
                                // 已持久化, DB 为最新权威), 不做交接避免残留旧实例
                                if (!screenModel.state.value.inBookshelf) {
                                    IntentData.chapterList = screenModel.loadedChapterList
                                }
                                // 同步 push: 目录页的 pop 与本次 push 落在同一批 dispatch,
                                // 组合只看到最终栈 → 一次单段前进转场。中间夹 await 落库
                                // (Room 整行写几十毫秒) 会让返回动画先播一截再改判前进, 出栈页
                                // 换动画角色必然跳一帧
                                navigator.push(target, RouteResults.READER)
                                // 章节交接的进度写入归目标 owner (实际章判定后提交所选章), 详情不再提前
                                // PATCH —— 同章去重时不得把章内位置预写成 0; 书签/RSS 保持既有即时 PATCH
                                if (!chapterHandoff) {
                                    scope.launch(IoDispatcher) {
                                        AppDbProviders.get().bookDao.upDurChapter(
                                            b.bookUrl, b.durChapterIndex, b.durChapterPos
                                        )
                                    }
                                }
                            }
                            // 原版此处还有 `if (!inBookshelf) viewModel.delBook()` 回收临时书,
                            // 本分支不需要: 未入架的书从不落库 (详情页 saveBook/章节 insert 均有
                            // inBookshelf 门禁, 目录页的写库对无 books 行的书被 FK 约束挡掉),
                            // 无库可清; 删了反而会误弹确认框并退出详情页。
                        }

                        // 阅读器返回: 刷新阅读进度 + 书架状态 (对照 app 端 readBookResult launcher)
                        RouteResults.READER -> {
                            val b = screenModel.state.value.book ?: book
                            // 书籍可能在阅读中被加入书架/删除, 重新查询 DB 同步状态
                            scope.launch(IoDispatcher) {
                                val inShelf =
                                    AppDbProviders.get().bookDao.getBook(b.bookUrl) != null
                                screenModel.dispatch(BookInfoUiEvent.UpdateBookshelf(inShelf))
                                // 刷新目录文案为当前阅读章节 (对照 Activity upLoading(false, listOf()))
                                screenModel.dispatch(
                                    BookInfoUiEvent.UpdateToc(
                                        tocText = b.durChapterTitle ?: "",
                                        lastedTitle = null,
                                    )
                                )
                            }
                            // 阅读器返回 Deleted: 透传删除 (对照 Activity RESULT_DELETED)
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

    // L3: 模糊封面背景 / 简介图依赖平台 Glide/AndroidView, 由平台通过 CompositionLocal 注入;
    // 封面统一走 BookInfoCover (内部委托 LocalBookCoverSlot 默认 SharedBookCover)
    val isEInkMode = screenState.isEInkMode
    val blurCoverBgSlot = LocalBlurCoverBgSlot.current
    val introImageSlot = LocalIntroImageSlot.current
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
        introImageSlot = { src, onClick ->
            introImageSlot(src, onClick)
        },
    )
    } // CompositionLocalProvider(封面共享身份)

    // 导入链用户选择阶段 (下载项 / 压缩包条目 / 不支持格式确认): 阶段归页面模型,
    // 本组合只负责呈现 —— 重建即重读同一阶段, 已结算的阶段不会重显
    ImportStageDialog(screenModel.importStages)

    // 整书换源弹窗 (对照原版长按来源 → ChangeBookSourceDialog 全高底部弹窗, 与阅读页换源同款)
    if (showChangeSourceDialog) {
        ChangeSourceDialogHost(
            book = state.book ?: book,
            onSourceChanged = { source, newBook, toc ->
                showChangeSourceDialog = false
                // bookSource 由模型持有, 换源后不随组合重建丢失, 这里同步当前源
                screenModel.bookSource = source
                scope.launch(IoDispatcher) {
                    runCatching {
                        val oldBook = screenModel.state.value.book ?: book
                        oldBook.changeSourceTo(newBook, toc, screenModel.state.value.inBookshelf)
                    }.onFailure {
                        AppLog.put("换源失败\n${it.message}", it, true)
                    }
                    screenModel.dispatch(
                        BookInfoUiEvent.ShowBook(newBook, screenModel.lastedTitleOf(newBook))
                    )
                    // 重新拉取新书信息 + 目录 (对照原版 changeTo 后 onSourceChanged 刷新)
                    screenModel.refresh(
                        newBook, source, errorLoadTocLabel,
                        isSearchBook = isSearchBook,
                    )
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
