package io.legado.app.ui.route

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.book.changecover.CoverStorageServiceProviders
import io.legado.app.ui.book.info.edit.BookInfoEditScreen
import io.legado.app.ui.book.info.edit.BookInfoEditScreenModel
import io.legado.app.ui.book.info.edit.BookInfoEditUiActions
import io.legado.app.ui.book.info.edit.BookInfoEditUiEvent
import io.legado.app.ui.bookshelf.CoverSlotRatio
import io.legado.app.ui.bookshelf.LocalBookCoverSlot
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppOverlay
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.FileFilter
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.RouteEntry
import io.legado.app.ui.root.RouteResultPayload
import io.legado.app.ui.root.RouteResults
import io.legado.app.ui.root.ScreenModelStore
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书籍信息编辑页 shared 路由入口。
 * 通过 [ScreenModelStore] 复用 [BookInfoEditScreenModel], 渲染 [BookInfoEditScreen]。
 *
 * 选图走 [PlatformServiceProviders] 文件选择器; 换封面源弹窗走共享 change_cover overlay,
 * 本页订阅 [AppNavigator.overlayResults] 接收结果; 封面渲染走 [LocalBookCoverSlot]
 * (默认 SharedBookCover, 各端统一)。
 */
@Composable
fun BookInfoEditRoute(
    entry: RouteEntry,
    navigator: AppNavigator,
    screenModelStore: ScreenModelStore,
) {
    val route = entry.route as AppRoute.BookInfoEdit
    val bookUrl = route.book.bookUrl
    val scope = rememberCoroutineScope()

    val screenModel = screenModelStore.getOrCreateTyped(entry) {
        BookInfoEditScreenModel(
            updateCacheFolder = { oldBook, newBook ->
                BookStorageProviders.get().updateCacheFolder(oldBook, newBook)
            },
        )
    }

    LaunchedEffect(bookUrl) {
        // 传路由的 BookRef: 页面绑定自己的 Session, 编辑落在 Session 当前实体的隔离草稿上
        screenModel.loadBook(route.book)
    }

    val state by screenModel.state.collectAsState()

    // 换封面源结果: 本页在栈期间只订阅一次全局 overlayResults, 仅在当前栈顶为本页时
    // 将键与负载类型匹配的新封面写回本页隔离草稿; 取消关闭不发结果, 离页随组合自然撤销
    LaunchedEffect(entry.id) {
        navigator.overlayResults
            .filter { it.key == RouteResults.OVERLAY_CHANGE_COVER }
            .collect { result ->
                if (navigator.currentEntry.id != entry.id) return@collect
                val coverUrl = (result.payload as? RouteResultPayload.ChangeCover)?.coverUrl
                    ?: return@collect
                screenModel.dispatch(BookInfoEditUiEvent.CoverChangeTo(coverUrl))
            }
    }

    val actions = object : BookInfoEditUiActions {
        override fun onBack() {
            navigator.pop()
        }

        override fun onSave() {
            screenModel.dispatch(BookInfoEditUiEvent.Save {
                // 对齐原版 saveData 末尾 IntentData.book = book; finish(): 回传提交后的实体
                // (Session.editBook 合并结果), 详情页只替换内存对象驱动 UI, 不网络重拉不写 DB
                // (避免顶掉 customCoverUrl)
                screenModel.book?.let { navigator.pop(RouteResultPayload.BookEdited(it)) }
            })
        }

        // 本地选图: 平台文件选择器 (对照 app 端 HandleFileContract)
        // 选择器实现是阻塞式的 (Android 端 runBlocking 等 SAF 回调), 必须切到 IO 再调
        // 选中后经封面图集持久化, 存图集内部相对引用 (跨机/跨端恢复后仍有效);
        // 持久化失败如实提示并保持原封面, 不把选图临时副本写进封面键
        override fun onSelectCover() {
            scope.launch {
                val picked = withContext(IoDispatcher) {
                    PlatformServiceProviders.get().files.pickFile(FileFilter.Images)
                } ?: return@launch
                val ref = withContext(IoDispatcher) {
                    CoverStorageServiceProviders.get().persistCover(
                        picked,
                        picked.substringAfterLast('/').substringAfterLast('\\'),
                    )
                }
                if (ref == null) {
                    Toasters.get().toast("保存封面失败")
                    return@launch
                }
                screenModel.dispatch(BookInfoEditUiEvent.CoverChangeTo(ref))
            }
        }

        // 换封面源弹窗 (对照 app 端 ChangeCoverDialog)
        override fun onChangeCoverSource() {
            screenModel.book?.let { book ->
                navigator.showOverlay(
                    AppOverlay.Dialog(
                        key = RouteResults.OVERLAY_CHANGE_COVER,
                        payload = "${book.name}\n${book.author}",
                    )
                )
            }
        }

        override fun onRefreshCover() {
            screenModel.dispatch(BookInfoEditUiEvent.RefreshCover)
        }

        override fun onNameChange(value: String) =
            screenModel.dispatch(BookInfoEditUiEvent.NameChange(value))

        override fun onAuthorChange(value: String) =
            screenModel.dispatch(BookInfoEditUiEvent.AuthorChange(value))

        override fun onTypeChange(index: Int) =
            screenModel.dispatch(BookInfoEditUiEvent.TypeChange(index))

        override fun onCoverUrlChange(value: String) =
            screenModel.dispatch(BookInfoEditUiEvent.CoverUrlChange(value))

        override fun onIntroChange(value: String) =
            screenModel.dispatch(BookInfoEditUiEvent.IntroChange(value))

        override fun onBookUrlChange(value: String) =
            screenModel.dispatch(BookInfoEditUiEvent.BookUrlChange(value))
    }

    val bookCoverSlot = LocalBookCoverSlot.current

    BookInfoEditScreen(
        state = state,
        actions = actions,
        coverSlot = { book, modifier ->
            // coverTick 递增 (选图/刷新) 时驱动封面组件重载 (SharedBookCover tick)
            book?.let { bookCoverSlot(it, modifier, CoverSlotRatio.NOVEL, state.coverTick) }
        },
    )
}
