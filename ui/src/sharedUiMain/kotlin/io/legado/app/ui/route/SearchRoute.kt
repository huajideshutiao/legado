package io.legado.app.ui.route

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
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isRss
import io.legado.app.help.book.isVideo
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.search.SearchNavCallbacks
import io.legado.app.ui.book.search.SearchScopeDialog
import io.legado.app.ui.book.search.SearchScreen
import io.legado.app.ui.book.search.SearchViewModel
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.platform.AppBackHandler
import io.legado.app.ui.compose.platform.AppShortcutHandler
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppOverlay
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.BookRef
import androidx.compose.ui.input.key.Key
import io.legado.app.ui.compose.platform.AppShortcut
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.OnRouteLifecycle
import io.legado.app.ui.root.ScreenModelStore
import io.legado.app.ui.root.toRouteRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.draw
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.sure_clear_search_history
import org.jetbrains.compose.resources.stringResource

/**
 * AppRoute.Search shared 路由入口。
 *
 * SearchViewModel 未实现 ScreenModel, 无法走 screenModelStore.getOrCreateTyped,
 * 改用 remember 复用 + DisposableEffect 在离开组合时 close 释放协程;
 * 平台专属回调 (搜索范围/过滤规则/日志/清空历史) 通过 shared 对话框组件实现。
 */
@Composable
fun SearchRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.Search
    val viewModel = remember { SearchViewModel() }
    val scope = rememberCoroutineScope()
    LaunchedEffect(route.key, route.searchScope, route.submit) {
        route.searchScope?.let(viewModel::updateSearchScope)
        val key = route.key
        if (key.isNullOrBlank()) {
            // 对齐原版 SearchActivity.receiptIntent: key 为空才聚焦输入框
            viewModel.requestFocus()
        } else {
            viewModel.setQuery(key, route.submit)
        }
    }
    // 搜索会话生命周期: 对照原版 SearchActivity repeatOnLifecycle(RESUMED) { resume(); finally { pause() } }
    // 可见期 (RESUMED): 压栈 (进书籍详情) 或退后台时 pause 停止后台抓取, 再次可见时 resume 恢复
    OnRouteLifecycle(
        minState = Lifecycle.State.RESUMED,
        onEnter = { viewModel.resume() },
        onLeave = { viewModel.pause() },
    )
    // 在栈期 (STARTED): 出栈离开导航栈时彻底关闭会话 (对照原版 Activity onDestroy)
    OnRouteLifecycle(
        minState = Lifecycle.State.STARTED,
        onLeave = { viewModel.close() },
    )
    // 对话框状态
    var showSearchScope by remember { mutableStateOf(false) }
    var showAppLog by remember { mutableStateOf(false) }
    var showClearHistoryConfirm by remember { mutableStateOf(false) }

    // 搜索框有焦点时返回先收焦点/键盘, 再次返回才出栈
    // (对照 app 端 finish(): searchView.hasFocus() 时 clearFocus() 并 return)
    val focusManager = LocalFocusManager.current
    var fieldFocused by remember { mutableStateOf(false) }
    val backStack by navigator.backStack.collectAsState()
    val isTopEntry = backStack.lastOrNull()?.id == entry.id
    AppBackHandler(enabled = isTopEntry && fieldFocused) { focusManager.clearFocus() }

    // 已在搜索页时 Ctrl/Cmd+F 改为聚焦搜索框 (页面级注册)
    val searchShortcut = remember { AppShortcut(Key.F, command = true) }
    AppShortcutHandler(searchShortcut, enabled = { isTopEntry }) {
        viewModel.requestFocus()
    }

    val navCallbacks = remember(navigator, scope) {
        object : SearchNavCallbacks {
            override fun onBack() {
                navigator.pop()
            }

            // 对照 SearchActivity.onBookClick + showBookInfo:
            // - bookUrl 含 "::" 是探索结果, 按 book.origin 查 BookSource 后跳 ExploreShow
            // - 书架命中用 Stored; 候选按书架查询结果构造 Search
            override fun onBookClick(
                book: Book,
                longClick: Boolean,
                sharedToken: String?,
                fromShelf: Boolean,
            ) {
                navigator.openSearchBook(
                    book = book,
                    longClick = longClick,
                    sharedToken = sharedToken,
                    scope = scope,
                    fromShelf = fromShelf,
                    notShelf = !viewModel.isInBookShelf(book),
                )
            }

            override fun onManageBookSources() {
                navigator.push(AppRoute.BookSourceManage)
            }

            // 按源分类区块标题: 进单源搜索结果页 (发现 show 界面, 数据走搜索 url)
            override fun onSourceSectionClick(
                source: BookSource,
                keyword: String,
                tagValues: List<String?>,
                tagNames: List<String>,
            ) {
                navigator.push(AppRoute.SourceSearchShow(source, keyword, tagValues, tagNames))
            }

            override fun onAlertSearchScope() {
                showSearchScope = true
            }

            // 对照 Activity: 弹 scoped 列表对话框 (非跳转管理页)
            override fun onShowSourceFilterRule() {
                navigator.showOverlay(
                    AppOverlay.Dialog(
                        key = "sourceFilterRuleList",
                        payload = viewModel.searchScope.toString()
                    )
                )
            }

            override fun onShowAppLog() {
                showAppLog = true
            }

            override fun onClearHistory() {
                showClearHistoryConfirm = true
            }
        }
    }

    SearchScreen(
        viewModel = viewModel,
        navCallbacks = navCallbacks,
        modifier = Modifier.onFocusChanged { fieldFocused = it.hasFocus },
    )

    // 搜索范围对话框: 不注入列表, 由对话框自行读库 (筛选走 DAO, 覆盖书源注释)
    if (showSearchScope) {
        SearchScopeDialog(
            onConfirm = { searchScope ->
                viewModel.onSearchScopeOk(searchScope)
                showSearchScope = false
            },
            onDismiss = { showSearchScope = false },
        )
    }

    // 应用日志对话框
    if (showAppLog) {
        AppLogDialog(onDismiss = { showAppLog = false })
    }

    // 清空搜索历史确认对话框
    if (showClearHistoryConfirm) {
        AppAlertDialog(
            onDismissRequest = { showClearHistoryConfirm = false },
            title = stringResource(Res.string.draw),
            message = stringResource(Res.string.sure_clear_search_history),
            okButton = AlertButton(stringResource(Res.string.ok)) {
                viewModel.clearHistory()
            },
            cancelButton = AlertButton(stringResource(Res.string.cancel)),
        )
    }
}

/** 搜索/发现候选书点击分流: "::" 跳子分类探索, 其余按 devFeat 与书籍类型直达或进详情。 */
internal fun AppNavigator.openSearchBook(
    book: Book,
    longClick: Boolean,
    sharedToken: String?,
    scope: CoroutineScope,
    fromShelf: Boolean = false,
    notShelf: Boolean = true,
    allowDirectAudio: Boolean = true,
    exploreSource: BookSource? = null,
    exploreSourceUrl: String? = book.origin,
    onExploreSourceMissing: () -> Unit = {},
) {
    val urlParts = book.bookUrl.split("::", limit = 2)
    if (urlParts.size == 2) {
        if (exploreSource != null) {
            push(AppRoute.ExploreShow(exploreSource, urlParts[0], urlParts[1]))
        } else {
            val sourceUrl = exploreSourceUrl ?: return
            scope.launch {
                val source = withContext(IoDispatcher) {
                    AppDbProviders.get().bookSourceDao.getBookSource(sourceUrl)
                }
                if (source != null) {
                    push(AppRoute.ExploreShow(source, urlParts[0], urlParts[1]))
                } else {
                    onExploreSourceMissing()
                }
            }
        }
        return
    }
    val ref = if (fromShelf) {
        book.copy().toRouteRef()
    } else {
        BookRef.Search(book, notShelf = notShelf)
    }
    val directOpen = !longClick && AppConfigProviders.get().devFeat
    when {
        directOpen && book.isVideo -> push(AppRoute.VideoPlay(ref))
        directOpen && book.isRss -> push(AppRoute.ReadRss(ref))
        allowDirectAudio && directOpen && book.isAudio -> push(
            AppRoute.AudioPlay(ref),
            sharedToken = sharedToken,
        )
        else -> push(AppRoute.BookInfo(ref), sharedToken = sharedToken)
    }
}
