package io.legado.app.help.compat

import com.github.catvod.utils.Task
import io.legado.app.help.coroutine.IoDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CompletableFuture
import java.util.function.Function
import kotlin.coroutines.resume

/** CatVod Java Future ABI 与共享挂起式 presenter 的边界。 */
object CatVodDialogs {
    @JvmStatic
    fun show(
        optionsJson: String,
        callback: Function<String, CompletableFuture<String>>?,
    ): CompletableFuture<String> {
        val request = try {
            CatVodDialogRequests.open(optionsJson, callback?.let { action ->
                { event -> requireNotNull(action.apply(event)) { "CatVod dialog callback returned no future" }.awaitResult() }
            })
        } catch (error: Throwable) {
            return Task.failedFuture(error)
        }
        val completion = CompletableFuture<String>()
        val scope = CoroutineScope(SupervisorJob() + IoDispatcher)
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                completion.complete(request.result.await())
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) completion.cancel(true)
                else completion.completeExceptionally(error)
            } finally {
                scope.cancel()
            }
        }
        completion.whenComplete { _, _ ->
            if (completion.isCancelled) {
                request.cancel()
                job.cancel()
            }
        }
        return completion
    }

    private suspend fun CompletableFuture<String>.awaitResult(): String? =
        suspendCancellableCoroutine { continuation ->
            whenComplete { value, error ->
                if (error == null) continuation.resume(value)
                else continuation.resumeWith(Result.failure(error))
            }
            continuation.invokeOnCancellation { cancel(true) }
        }
}
