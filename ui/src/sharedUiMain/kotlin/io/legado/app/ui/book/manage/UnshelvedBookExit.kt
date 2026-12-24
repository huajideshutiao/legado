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
    onDismissRequest: () -> Unit,
    onAddToShelf: () -> Unit,
    onCancelExit: () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = onDismissRequest,
        title = stringResource(Res.string.add_to_bookshelf),
        message = stringResource(Res.string.check_add_bookshelf, bookName),
        okButton = AlertButton(
            text = stringResource(Res.string.ok),
            dismissOnClick = false,
            onClick = onAddToShelf,
        ),
        cancelButton = AlertButton(
            text = stringResource(Res.string.cancel),
            dismissOnClick = false,
            onClick = onCancelExit,
        ),
    )
}

/** 路由退出: 有上一页正常出栈, 单页根栈交平台返回兜底 (Android 双击退出/退回调用方)。 */
fun exitRoute(navigator: AppNavigator) {
    if (!navigator.pop()) PlatformCapabilityProviders.get().onBackUnconsumed()
}

/** 丢弃未入架临时书 (只清缓存/封面, 不删源文件) 并退出当前路由。 */
fun Book.discardUnshelvedAndExit(navigator: AppNavigator) {
    PlatformCapabilityProviders.get().deleteBookshelfBook(this, deleteOriginal = false) {
        exitRoute(navigator)
    }
}

/** 把未入架书加入书架; 成功回调后才关框/留页, 失败提示并保持弹框。 */
fun Book.addUnshelvedToShelf(
    scope: CoroutineScope,
    chapters: List<BookChapter>? = null,
    onSuccess: () -> Unit,
) {
    scope.launch {
        val result = try {
            withContext(IoDispatcher) { toggleBookshelfCore(inBookshelf = false, chapters = chapters) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            reportBookshelfFailure(this@addUnshelvedToShelf, e, deleting = false)
            return@launch
        }
        if (result == true) onSuccess() else Toasters.get().toast("加入书架失败")
    }
}
