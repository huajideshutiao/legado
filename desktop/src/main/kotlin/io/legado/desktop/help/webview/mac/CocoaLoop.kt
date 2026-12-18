package io.legado.desktop.help.webview.mac

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import kotlin.coroutines.resumeWithException

/**
 * Cocoa 主线程投递: AWT 应用的 EDT 即 AppKit 主线程 (AWT 启动时初始化 NSApplication),
 * 所有 WKWebView/NSWindow 操作必须经这里投递到 EDT, 与 Compose/AWT 零冲突。
 *
 * 每个任务外包 @autoreleasepool (JNA 调用无系统 pool, autoreleased 对象会累积泄漏)。
 */
internal object CocoaLoop {

    /** 投递任务到主线程 (任意线程可调)。 */
    fun post(block: () -> Unit) {
        SwingUtilities.invokeLater {
            ObjC.withAutoreleasePool {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.put("Cocoa 主线程任务异常", e)
                }
            }
        }
    }

    /** 在主线程执行 [block] 并取回结果 (suspend 版)。 */
    suspend fun <T> await(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return ObjC.withAutoreleasePool { block() }
        val future = CompletableFuture<T>()
        SwingUtilities.invokeLater {
            ObjC.withAutoreleasePool {
                try {
                    future.complete(block())
                } catch (t: Throwable) {
                    future.completeExceptionally(t)
                }
            }
        }
        return withTimeout(AppConst.timeLimit) { future.await() }
    }

    /** 创建结果未交给调用方时，在主线程释放资源。 */
    suspend fun <T : Any> awaitCancellable(block: () -> T?, release: (T) -> Unit): T? =
        suspendCancellableCoroutine { cont ->
            SwingUtilities.invokeLater {
                ObjC.withAutoreleasePool {
                    if (cont.isActive) {
                        val value = try {
                            block()
                        } catch (error: Throwable) {
                            cont.resumeWithException(error)
                            return@withAutoreleasePool
                        }
                        cont.resume(value) { _, resource, _ -> resource?.let(release) }
                    }
                }
            }
        }
}
