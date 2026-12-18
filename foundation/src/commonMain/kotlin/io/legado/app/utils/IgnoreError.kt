package io.legado.app.utils

import kotlinx.coroutines.CancellationException

/**
 * 仅用于真正的“尽力而为”清理/收尾边界（关闭句柄、释放原生资源、UI 焦点/提示收尾等），
 * 忽略非取消异常并显式传播 [CancellationException]，返回 [Unit]。
 *
 * 禁止用于业务写入或需要上报错误的路径：此类路径须沿既有错误通道传播或明确记录/提示。
 */
inline fun ignoreError(block: () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
    }
}
