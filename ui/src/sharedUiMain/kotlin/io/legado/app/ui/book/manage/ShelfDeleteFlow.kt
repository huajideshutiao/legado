package io.legado.app.ui.book.manage

import androidx.compose.runtime.Composable
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isRemoteVideo
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.ui.root.PlatformCapabilityProviders

/**
 * 移出书架前的待决确认 (对照原版 BookInfoActivity.deleteBook: 本地书带"删除源文件"勾选)。
 *
 * @param book 待移出的书 (本地书才显示勾选框)
 * @param initialDeleteOriginal 勾选初始值 (删除源文件偏好)
 */
class ShelfDeleteRequest(
    val book: Book,
    val initialDeleteOriginal: Boolean,
)

/**
 * 发起移出书架 (移出记录 + 按勾选删本地书源文件), 确认框与勾选值按端分工:
 * - 确认框由能力面自己弹的端 (安卓系统 alert): 直接交 `PlatformCapabilities.deleteBookshelfBook`;
 * - 关掉"移除书籍时确认"偏好: 按记忆的勾选值直接执行;
 * - 其余: 返回待决请求, 由调用方用 [ShelfDeleteConfirmDialog] 渲染确认框, 用户选完把勾选值交
 *   [confirmShelfDelete]。
 *
 * @return 非空 = 调用方还需弹确认框
 */
fun startShelfDelete(book: Book, onComplete: (Boolean?) -> Unit): ShelfDeleteRequest? {
    val platform = PlatformCapabilityProviders.get()
    // 视频书的源文件在 WebDav 远端: 移出书架只删记录, 任何入口都不带“删源文件”意图
    val deleteOriginal = platform.getDeleteBookOriginal() && !book.isRemoteVideo
    if (platform.confirmsDeleteBookInCapability()) {
        platform.deleteBookshelfBook(book, deleteOriginal, onComplete)
        return null
    }
    if (!PreferenceProviders.get().getBoolean(PreferKey.bookInfoDeleteAlert, true)) {
        confirmShelfDelete(book, deleteOriginal, onComplete)
        return null
    }
    return ShelfDeleteRequest(book, deleteOriginal)
}

/**
 * 勾选值已定: 只有弹过勾选框的本地书回写"删除源文件"偏好, 移出记录与删源文件交唯一入口
 * `PlatformCapabilities.deleteBookshelfBook` (onComplete: null=移出成功, false=失败)。
 */
fun confirmShelfDelete(book: Book, deleteOriginal: Boolean, onComplete: (Boolean?) -> Unit) {
    val platform = PlatformCapabilityProviders.get()
    // 视频书不写“删除源文件”偏好 (它没有可选勾选框, 用户没做过选择)
    val canDeleteOriginal = book.isLocal && !book.isRemoteVideo
    if (canDeleteOriginal) platform.setDeleteBookOriginal(deleteOriginal)
    platform.deleteBookshelfBook(book, deleteOriginal && !book.isRemoteVideo, onComplete)
}

/** 移出书架确认框 (本地书带"删除源文件"勾选); [request] 为空时不渲染。 */
@Composable
fun ShelfDeleteConfirmDialog(
    request: ShelfDeleteRequest?,
    onConfirm: (Book, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    request?.let { pending ->
        // 视频书的源文件在 WebDav 远端 (不是本地路径): 不提供“删除源文件”勾选,
        // 移出书架只删记录
        val canDeleteOriginal = pending.book.isLocal && !pending.book.isRemoteVideo
        DeleteConfirmDialog(
            showCheckbox = canDeleteOriginal,
            initialDeleteOriginal = if (canDeleteOriginal) pending.initialDeleteOriginal else false,
            onConfirm = { onConfirm(pending.book, canDeleteOriginal && it) },
            onDismiss = onDismiss,
        )
    }
}
