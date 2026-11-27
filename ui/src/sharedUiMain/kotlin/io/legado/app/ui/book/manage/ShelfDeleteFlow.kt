package io.legado.app.ui.book.manage

import androidx.compose.runtime.Composable
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.help.book.canDeleteLocalSourceFile
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.ui.root.PlatformCapabilityProviders

/**
 * 移出书架前的待决确认 (对照原版 BookInfoActivity.deleteBook: 可删源本地书带"删除源文件"勾选)。
 *
 * @param book 待移出的书 (仅 [canDeleteLocalSourceFile] 为 true 时才显示勾选框)
 * @param initialDeleteOriginal 勾选初始值 (删除源文件偏好)
 */
class ShelfDeleteRequest(
    val book: Book,
    val initialDeleteOriginal: Boolean,
)

/**
 * 发起移出书架 (移出记录 + 按勾选删本地书源文件), 确认框与勾选值统一由共享流程处理:
 * - 能力面声明自己弹确认框 (历史钩子, 当前四端均未启用): 直接交 `PlatformCapabilities.deleteBookshelfBook`;
 * - 关掉"移除书籍时确认"偏好: 按记忆的勾选值直接执行;
 * - 其余: 返回待决请求, 由调用方用 [ShelfDeleteConfirmDialog] 渲染确认框, 用户选完把勾选值交
 *   [confirmShelfDelete]。
 *
 * @return 非空 = 调用方还需弹确认框
 */
fun startShelfDelete(book: Book, onComplete: (Boolean?) -> Unit): ShelfDeleteRequest? {
    val platform = PlatformCapabilityProviders.get()
    // 目录书源是整个目录、远端引用书源不在本机: 任何入口都不带“删源文件”意图
    val deleteOriginal = platform.getDeleteBookOriginal() && book.canDeleteLocalSourceFile()
    if (platform.confirmsDeleteBookInCapability()) {
        platform.deleteBookshelfBook(book, deleteOriginal, onComplete)
        return null
    }
    if (!PreferenceProviders.get().getBoolean(PreferKey.bookInfoDeleteAlert, true)) {
        // 没有确认框时不得删源文件: "同时删除源文件"这一步用户从未看到
        confirmShelfDelete(book, false, onComplete)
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
    // 没有可选勾选框的书 (目录书/远端引用书) 不回写偏好: 用户没做过选择
    val canDeleteOriginal = book.canDeleteLocalSourceFile()
    if (canDeleteOriginal) platform.setDeleteBookOriginal(deleteOriginal)
    platform.deleteBookshelfBook(book, deleteOriginal && canDeleteOriginal, onComplete)
}

/** 移出书架确认框 (可删源本地书带"删除源文件"勾选); [request] 为空时不渲染。 */
@Composable
fun ShelfDeleteConfirmDialog(
    request: ShelfDeleteRequest?,
    onConfirm: (Book, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    request?.let { pending ->
        // 目录书/远端引用书都没有可删的本地源文件: 不提供勾选
        val canDeleteOriginal = pending.book.canDeleteLocalSourceFile()
        DeleteConfirmDialog(
            showCheckbox = canDeleteOriginal,
            initialDeleteOriginal = if (canDeleteOriginal) pending.initialDeleteOriginal else false,
            onConfirm = { onConfirm(pending.book, canDeleteOriginal && it) },
            onDismiss = onDismiss,
        )
    }
}
