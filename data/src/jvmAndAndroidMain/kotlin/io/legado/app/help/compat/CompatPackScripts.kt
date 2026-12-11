package io.legado.app.help.compat

import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/** Python/Node 的 js.eval 使用独立上下文与引擎中断; 不改变书源 QuickJS-NG 的执行语义。 */
object CompatPackScripts {
    @JvmStatic
    fun evaluate(source: String, optionsJson: String): CompletableFuture<String> {
        CompatPacks.require(CompatModule.QUICKJS)
        val owner = AtomicReference<Thread>()
        val result = object : CompletableFuture<String>() {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                val canceled = super.cancel(mayInterruptIfRunning)
                if (canceled && mayInterruptIfRunning) owner.get()?.interrupt()
                return canceled
            }
        }
        val thread = Thread({
            try {
                val type = CompatPacks.classLoader(CompatModule.QUICKJS)
                    .loadClass("io.legado.compat.quickjs.TimedScripts")
                val value = type.getMethod("evaluate", String::class.java, String::class.java)
                    .invoke(null, source, optionsJson) as String
                result.complete(value)
            } catch (error: Throwable) {
                val cause = if (error is InvocationTargetException) error.targetException else error
                result.completeExceptionally(cause)
            }
        }, "CatVod-js-eval").apply { isDaemon = true }
        owner.set(thread)
        thread.start()
        return result
    }
}
