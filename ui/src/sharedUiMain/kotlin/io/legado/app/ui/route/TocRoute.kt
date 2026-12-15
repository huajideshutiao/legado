package io.legado.app.ui.route

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.Bookmark
import io.legado.app.help.book.BookHelpShared
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.book.isRss
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.bookmark.BookmarkDialog
import io.legado.app.ui.book.bookmark.BookmarkExporter
import io.legado.app.ui.book.toc.TocScreen
import io.legado.app.ui.book.toc.TocScreenModel
import io.legado.app.ui.book.toc.TocUiActions
import io.legado.app.ui.book.toc.TocUiEvent
import io.legado.app.ui.compose.component.AppBottomSheetDialog
import io.legado.app.ui.compose.component.AppSheetSurface
import io.legado.app.ui.compose.platform.AppBackHandler
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookContentKey
import io.legado.app.ui.root.BookRef
import io.legado.app.ui.root.ChapterSelection
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.OnRouteLifecycle
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.TocSelectionKind
import io.legado.app.ui.root.asBook
import io.legado.app.ui.root.contentKey
import io.legado.app.ui.root.toReadRoute
import io.legado.app.ui.root.toRouteRef
import io.legado.app.model.session.BookSessionStore
import io.legado.app.model.session.sessionCopy
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.FlowBus
import kotlinx.coroutines.launch

/**
 * 目录页 shared 路由入口。
 * 通过 [TocContent] 复用目录屏幕, 本路由只负责导航语义:
 * - resultKey 非空: 调用方 (详情页/阅读页) 期望结果回传, pop payload (对照 TocActivity.setResult+finish)
 * - resultKey 为空: 直接跳阅读页
 */
@Composable
fun TocRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
) {
    val route = entry.route as AppRoute.Toc
    // 栈顶订阅: 目录页搜索拦截只在目录是栈顶时生效 (从搜索结果打开新阅读器后返回键
    // 不被不可见目录页吞掉, 否则第一下返回静默退出搜索, 第二下才退出阅读器)
    val backStack by navigator.backStack.collectAsState()
    // asBook() 每次 copy() 新实例, remember(route) 固定后只在换路由时重启
    val book = remember(route) { route.book.asBook() }
    val resultKey = entry.resultKey
    TocContent(
        book = book,
        bookRef = route.book,
        navigator = navigator,
        onBack = { navigator.pop() },
        isTopEntry = backStack.lastOrNull()?.id == entry.id,
        onOpenChapter = { _, _, _, _, _ -> },
        // 目录内部把点击时的实际书、真实章址和当次目录一并交给宿主; 外层不再摸不可见的模型
        onOpenChapterResolved = { actualBook, _, chapterIndex, chapterPos, _, chapterUrl, selectionKind ->
            val actualChapterUrl = chapterUrl?.takeIf { it.isNotBlank() }
            if (resultKey != null) {
                navigator.pop(
                    payload = RouteResultPayload.Toc(
                        chapterIndex = chapterIndex,
                        chapterPos = chapterPos,
                        selectionKind = selectionKind,
                        chapterUrl = actualChapterUrl,
                        bookKey = BookContentKey(actualBook.bookUrl, actualBook.origin),
                    )
                )
            } else {
                // 直接打开阅读页的旧入口 (无回传宿主): 仍按实际点击书型分流
                val targetRef = actualBook.sessionCopy().toRouteRef()
                if (actualBook.isRss) {
                    navigator.push(
                        targetRef.toReadRoute(
                            tocSelection = actualChapterUrl?.let {
                                ChapterSelection(
                                    bookKey = BookContentKey(actualBook.bookUrl, actualBook.origin),
                                    chapterUrl = it,
                                    position = chapterPos,
                                )
                            },
                        )
                    )
                } else if (selectionKind == TocSelectionKind.Chapter) {
                    if (actualChapterUrl != null) {
                        navigator.push(
                            targetRef.toReadRoute(
                                tocSelection = ChapterSelection(
                                    bookKey = BookContentKey(actualBook.bookUrl, actualBook.origin),
                                    chapterUrl = actualChapterUrl,
                                    position = chapterPos,
                                )
                            )
                        )
                    } else {
                        // 章对象缺地址时退回旧 index+pos 语义, 不能点了不打开
                        navigator.push(
                            targetRef.toReadRoute(
                                chapterIndex = chapterIndex,
                                chapterPos = chapterPos,
                            )
                        )
                    }
                } else {
                    navigator.push(
                        targetRef.toReadRoute(
                            chapterIndex = chapterIndex,
                            chapterPos = chapterPos,
                        )
                    )
                }
            }
        },
        // 目录规则应用由 TocContent 内部完成 (对照原版 TocActivity.upBookAndToc), 路由无额外动作
    )
}

/**
 * 目录弹窗形态 (重写版自创: 原版目录入口为全屏 TocActivity, 无半屏弹窗基准)。
 * 由阅读页"目录"按钮弹起, 选章节经 [onOpenChapter] 回传并关闭。
 *
 * @param onOpenChapter 选中章节 (chapter 为目录内真实 [BookChapter] 对象 —— 弹窗内反转/重排
 *   后 index 会重新编号, 宿主不得只拿 index 去自己的旧快照里查章, 否则反转/更新后选错篇;
 *   书签指向的章已不在当前目录时 chapter 为 null, 宿主按 index 自行回退解析; chapters 为
 *   当次目录快照, 分页源取下一章地址等后续解析与目标解析必须用同一份)
 */
@Composable
fun TocDialogHost(
    book: Book,
    navigator: AppNavigator,
    onOpenChapter: (
        chapter: BookChapter?,
        chapterIndex: Int,
        chapterPos: Int,
        chapters: List<BookChapter>,
    ) -> Unit,
    onTocRegexChanged: (book: Book, tocRegex: String) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
) {
    AppBottomSheetDialog(
        onDismissRequest = onDismiss,
    ) {
        AppTheme {
            AppSheetSurface(
                modifier = Modifier.fillMaxSize(),
            ) {
                TocContent(
                    book = book,
                    navigator = navigator,
                    onBack = onDismiss,
                    // TocContent 回调 5 参 (chapter/index/pos/chapters/来源): 只转发宿主
                    // 所需的章/index/pos/当次快照, 来源策略由宿主自行保留
                    onOpenChapter = { chapter, chapterIndex, chapterPos, chapters, _ ->
                        onOpenChapter(chapter, chapterIndex, chapterPos, chapters)
                    },
                    onTocRegexChanged = onTocRegexChanged,
                )
            }
        }
    }
}

/**
 * 目录屏幕共享正文 (路由/弹窗两形态共用)。
 *
 * 内部自建 [TocScreenModel] + 事件接线, 导航类动作 (返回/选章节/TXT 目录规则) 经回调外抛,
 * 由宿主 (TocRoute 或 [TocDialogHost]) 决定 pop/push 或 dismiss。
 *
 * @param book 当前书籍
 * @param navigator 导航器 (TXT 目录规则对话框的新增/导入/帮助 Overlay 用)
 * @param onBack 返回 (路由=pop, 弹窗=dismiss)
 * @param onOpenChapter 选中章节 (chapter 为目录内真实 [BookChapter] 对象 —— 弹窗内反转/重排
 *   后 index 会重新编号, 宿主不得只拿 index 去自己的旧快照里查章, 否则反转/更新后选错篇;
 *   书签指向的章已不在当前目录时 chapter 为 null, 宿主按 index 自行回退解析; chapters 为
 *   当次目录快照, 分页源取下一章地址等后续解析与目标解析必须用同一份)
 * @param onTocRegexChanged 目录正则规则应用后的宿主通知 (book 已写入 tocUrl, 宿主可额外重载)
 */
@Composable
fun TocContent(
    book: Book,
    navigator: AppNavigator,
    onBack: () -> Unit,
    onOpenChapter: (
        chapter: BookChapter?,
        chapterIndex: Int,
        chapterPos: Int,
        chapters: List<BookChapter>,
        selectionKind: TocSelectionKind,
    ) -> Unit,
    onTocRegexChanged: (book: Book, tocRegex: String) -> Unit = { _, _ -> },
    // 目录页是否栈顶: 非栈顶时搜索返回拦截失效 (防不可见目录页吞掉压栈页面的返回键)
    isTopEntry: Boolean = true,
    // 路由形态传入原 BookRef (保留搜索书身份); 弹窗/直接调用默认按 Book 建快照
    bookRef: BookRef? = null,
    // 目录内部解析出的点击上下文: 实际书 + 真实章址; 供路由结果冻结身份
    onOpenChapterResolved: ((
        book: Book,
        chapter: BookChapter?,
        chapterIndex: Int,
        chapterPos: Int,
        chapters: List<BookChapter>,
        chapterUrl: String?,
        selectionKind: TocSelectionKind,
    ) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val modelBookRef = remember(bookRef, book.bookUrl, book.origin) {
        bookRef ?: book.toRouteRef()
    }
    val screenModel = remember(book.bookUrl, book.origin) {
        TocScreenModel(getChapterFiles = { b ->
            BookStorageProviders.get().getChapterFiles(b).toSet()
        })
    }
    val state by screenModel.state.collectAsState()
    val waitDialogVisible by screenModel.waitDialog.collectAsState()
    // 释放 ScreenModel 的协程与 Session 绑定。路由页在离栈时, 弹窗在组合移除时都要解绑;
    // onCleared 幂等, 两处同时命中只释放一次。
    OnRouteLifecycle(onLeave = { screenModel.onCleared() })
    DisposableEffect(screenModel) {
        onDispose { screenModel.onCleared() }
    }

    // TXT 目录规则对话框显隐 (对照原版 TxtTocRuleDialog: 全高底部弹窗, 基于当前生效规则)
    var showTocRegexDialog by remember { mutableStateOf(false) }

    // 书籍数据只按目标内容身份绑定一次; 弹窗形态下 book 实例随阅读进度变化时,
    // Session 已发布最新已接纳书, 不能按实例重建目录模型 (会重置列表/滚动/折叠)。
    LaunchedEffect(screenModel, modelBookRef.contentKey) {
        screenModel.bind(modelBookRef)
    }

    // 对照 Activity.observeLiveBus: SAVE_CONTENT 事件触发 cacheFileNames 增量更新。
    // 模型按书址来源重建, 监听随模型一起换; 只认已接纳正式书 (在架) 的身份与章址, 拒旧来源/试读。
    LaunchedEffect(screenModel) {
        FlowBus.with(EventBus.SAVE_CONTENT).collect { event ->
            (event as? Pair<*, *>)?.let { (savedBook, chapter) ->
                val bookTyped = savedBook as? Book ?: return@let
                val chapterTyped = chapter as? BookChapter ?: return@let
                val currentState = BookSessionStore.current(screenModel)?.current ?: return@let
                if (!currentState.inBookshelf) return@let
                if (BookContentKey(bookTyped.bookUrl, bookTyped.origin) != currentState.key) return@let
                if (bookTyped.name != currentState.book.name &&
                    BookHelpShared.shouldUpdateCacheFolder(currentState.book, bookTyped)
                ) return@let
                val currentChapter = currentState.chapters.getOrNull(chapterTyped.index) ?: return@let
                if (currentChapter.url != chapterTyped.url) return@let
                screenModel.dispatch(TocUiEvent.AddCacheFile(chapterTyped.getFileName()))
            }
        }
    }

    // 平台对话框状态
    var showLogDialog by remember { mutableStateOf(false) }
    var editingBookmark by remember { mutableStateOf<Bookmark?>(null) }

    val actions = remember(screenModel, scope, onBack, onOpenChapter, onOpenChapterResolved, onTocRegexChanged) {
        object : TocUiActions {
            private fun emitOpenChapter(
                chapter: BookChapter?,
                chapterIndex: Int,
                chapterPos: Int,
                chapters: List<BookChapter>,
                selectionKind: TocSelectionKind,
            ) {
                val resolved = onOpenChapterResolved
                if (resolved != null) {
                    resolved(
                        screenModel.state.value.book ?: book,
                        chapter,
                        chapterIndex,
                        chapterPos,
                        chapters,
                        chapter?.url,
                        selectionKind,
                    )
                } else {
                    onOpenChapter(chapter, chapterIndex, chapterPos, chapters, selectionKind)
                }
            }

            override fun onBack() {
                onBack()
            }

            // 章节点击: 回传真实章对象 + 定位 + 当次目录快照 (弹窗关闭由宿主 onOpenChapter 处理)
            override fun openChapter(chapter: BookChapter) {
                // 回传完整目录: 搜索/模拟追读只裁剪展示, 展示结果不得当作目录发布
                emitOpenChapter(
                    chapter,
                    chapter.index, 0,
                    screenModel.state.value.fullChapters,
                    TocSelectionKind.Chapter,
                )
            }

            override fun setSearchMode(active: Boolean) {
                screenModel.dispatch(TocUiEvent.SetSearchMode(active))
            }

            override fun setQuery(query: String) {
                screenModel.dispatch(TocUiEvent.SetQuery(query))
            }

            override fun toggleVolume(volume: BookChapter) {
                screenModel.dispatch(TocUiEvent.ToggleVolume(volume))
            }

            // 反转章节列表: 解析/重编号/持久化全部交给 Session, 这里只发请求
            override fun reverseChapterList() {
                screenModel.reverseChapterList()
            }

            // 切换净化标题开关: AppConfig 写回与 state 同步由 ScreenModel 内部完成 (对照 Activity)
            override fun toggleUseReplace() {
                screenModel.dispatch(TocUiEvent.ToggleUseReplace)
            }

            // 切换字数显示开关: AppConfig 写回与 state 同步由 ScreenModel 内部完成 (对照 Activity)
            override fun toggleCountWords() {
                screenModel.dispatch(TocUiEvent.ToggleCountWords)
            }

            // 翻转拆分长章节开关: 只发起一次 Session 规则解析, 不在此改书实体
            override fun toggleSplitLongChapter() {
                screenModel.toggleSplitLongChapter()
            }

            // 弹起 TXT 目录规则对话框 (对照原版 TxtTocRuleDialog)
            override fun showTocRegexDialog() {
                showTocRegexDialog = true
            }

            // 导出书签 JSON: 平台文件选择器 + BackupFileOps 写文件 (对照 viewModel.saveBookmark)
            override fun exportBookmark() {
                val curBook = screenModel.state.value.book ?: return
                scope.launch {
                    BookmarkExporter.exportJson(
                        fileName = "bookmark-${curBook.name} ${curBook.author}.json",
                        bookName = curBook.name,
                        bookAuthor = curBook.author,
                    )
                }
            }

            // 导出书签 Markdown (对照 viewModel.saveBookmarkMd)
            override fun exportBookmarkMd() {
                val curBook = screenModel.state.value.book ?: return
                scope.launch {
                    BookmarkExporter.exportMd(
                        fileName = "bookmark-${curBook.name} ${curBook.author}.md",
                        bookName = curBook.name,
                        bookAuthor = curBook.author,
                    )
                }
            }

            override fun showLog() {
                showLogDialog = true
            }

            // 书签点击: 按书签章 index 从当前目录取真实章对象回传 (原 index/pos 语义不变;
            // 章已不在当前目录时传 null, 宿主按 index 自行回退解析, 与原 index 直传行为一致)
            override fun openBookmark(bookmark: Bookmark) {
                val st = screenModel.state.value
                // 只回传完整目录: 展示列表被搜索/模拟追读裁剪过, 当目录发布会把库目录改小。
                // 拿不到完整目录时交空表, 宿主因此不发布目录, 只按序号定位
                val full = st.fullChapters.takeIf { it.isNotEmpty() } ?: emptyList()
                emitOpenChapter(
                    full.firstOrNull { it.index == bookmark.chapterIndex },
                    bookmark.chapterIndex, bookmark.chapterPos,
                    full,
                    TocSelectionKind.Bookmark,
                )
            }

            // 弹出书签编辑对话框 (shared BookmarkDialog)
            override fun editBookmark(bookmark: Bookmark) {
                editingBookmark = bookmark
            }
        }
    }

    // 搜索模式下按键返回退出搜索 (对照 app TocActivity.Content 的 BackHandler);
    // 经 AppBackHandler 注册: 系统返回键 (Android/鸿蒙) 与统一返回链 (桌面 ESC) 共用同一拦截器
    // isTopEntry 门控: 目录压栈后从搜索结果开新阅读器时, 不可见目录页不得拦截返回键
    AppBackHandler(enabled = state.searching && isTopEntry) { actions.setSearchMode(false) }

    // 日志对话框
    if (showLogDialog) {
        AppLogDialog(onDismiss = { showLogDialog = false })
    }

    // 等待对话框 (对照 Activity.waitDialog, 由 ScreenModel.upBookTocRule 控制显隐)
    WaitDialog(visible = waitDialogVisible, onDismissRequest = { })

    // 书签编辑对话框
    editingBookmark?.let { bookmark ->
        BookmarkDialog(
            bookmark = bookmark,
            showDelete = true,
            onConfirm = { updated ->
                scope.launch {
                    AppDbProviders.get().bookmarkDao.update(updated)
                }
                editingBookmark = null
            },
            onDismiss = { editingBookmark = null },
            onDelete = {
                scope.launch {
                    AppDbProviders.get().bookmarkDao.delete(bookmark)
                }
                editingBookmark = null
            },
        )
    }

    // TXT 目录规则对话框 (对照原版 TxtTocRuleDialog: 全高底部弹窗, 预选中当前生效规则)
    if (showTocRegexDialog) {
        val curBook = screenModel.state.value.book ?: book
        TxtTocRuleDialogHost(
            book = curBook,
            navigator = navigator,
            onTocRegexResult = { tocRegex ->
                showTocRegexDialog = false
                // 规则只经 Session 解析一次; 成功后才通知宿主按新目录重排
                val splitLongChapter = curBook.config.splitLongChapter
                scope.launch {
                    val applied = screenModel.applyTocRule(tocRegex, splitLongChapter)
                    if (applied != null) onTocRegexChanged(applied, tocRegex)
                }
            },
            onDismiss = { showTocRegexDialog = false },
        )
    }

    TocScreen(state = state, actions = actions)
}
