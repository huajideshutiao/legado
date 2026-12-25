package io.legado.app.ui.book.manage

import androidx.compose.runtime.Composable
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.toggleBookshelfCore
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.PlatformCapabilityProviders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.add_to_bookshelf
import legado.ui.generated.resources.cancel
import legado.ui.generated.resources.check_add_bookshelf
import legado.ui.generated.resources.ok
import org.jetbrains.compose.resources.stringResource

/** 未入架书退出确认 (原 BaseReadActivity.finish 弹窗): 确定=入架留页, 取消=丢弃并退出。 */
@Composable
fun UnshelvedBookExitDialog(
    bookName: String,
    busy: Boolean = false,
    onDismissRequest: () -> Unit,
    onAddToShelf: () -> Unit,
    onCancelExit: () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = { if (!busy) onDismissRequest() },
        title = stringResource(Res.string.add_to_bookshelf),
        message = stringResource(Res.string.check_add_bookshelf, bookName),
        okButton = AlertButton(
            text = stringResource(Res.string.ok),
            dismissOnClick = false,
            onClick = { if (!busy) onAddToShelf() },
        ),
        cancelButton = AlertButton(
            text = stringResource(Res.string.cancel),
            dismissOnClick = false,
            onClick = { if (!busy) onCancelExit() },
        ),
    )
}

/** 路由退出: 有上一页正常出栈, 非主页单页根栈直接结束当前宿主 (Android finish 退回调用方)。 */
fun exitRoute(navigator: AppNavigator) {
    if (!navigator.pop()) PlatformCapabilityProviders.get().finishCurrentHost()
}

/**
 * 丢弃未入架临时书 (只清缓存/封面与本应用暂存副本, 不删用户源文件) 并退出当前路由。
 * 仅删除成功 (onComplete 返回 null) 时退出；失败留在当前页并回调 [onFinished](false)。
 */
fun Book.discardUnshelvedAndExit(
    navigator: AppNavigator,
    onBeforeExit: () -> Unit = {},
    onFinished: (Boolean) -> Unit = {},
) {
    PlatformCapabilityProviders.get().deleteBookshelfBook(this, deleteOriginal = false) { result ->
        if (result == null) {
            onBeforeExit()
            onFinished(true)
            exitRoute(navigator)
        } else {
            onFinished(false)
        }
    }
}

/** 把未入架书加入书架; 无论成功/失败均经 [onFinished] 回报以释放防重入状态, 成功才关框/留页。 */
fun Book.addUnshelvedToShelf(
    scope: CoroutineScope,
    chapters: List<BookChapter>? = null,
    onFinished: (Boolean) -> Unit,
) {
    scope.launch {
        val result = try {
            withContext(IoDispatcher) { toggleBookshelfCore(inBookshelf = false, chapters = chapters) }
        } catch (e: CancellationException) {
            onFinished(false)
            throw e
        } catch (e: Throwable) {
            reportBookshelfFailure(this@addUnshelvedToShelf, e, deleting = false)
            onFinished(false)
            return@launch
        }
        if (result == true) {
            onFinished(true)
        } else {
            Toasters.get().toast("加入书架失败")
            onFinished(false)
        }
    }
}
