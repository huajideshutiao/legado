package io.legado.app.help.http

import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** 书源操作级截止时刻: 一次书源操作从入口起共用同一剩余预算, 到点取消; 仅书源请求链安装, 随协程上下文传递。 */
internal class SourceRequestDeadline(
    val deadline: TimeSource.Monotonic.ValueTimeMark
) : AbstractCoroutineContextElement(SourceRequestDeadline) {
    companion object Key : CoroutineContext.Key<SourceRequestDeadline>
}

/** 以 [timeoutMillis] 毫秒剩余预算运行 [block] (须为正); 同源截止只取更早不重置, 已过期立即超时。 */
internal suspend fun <T> withSourceRequestTimeout(
    timeoutMillis: Long,
    block: suspend () -> T
): T {
    val deadline = TimeSource.Monotonic.markNow() + timeoutMillis.milliseconds
    val existing = coroutineContext[SourceRequestDeadline]?.deadline
    val effective = if (existing != null && existing <= deadline) existing else deadline
    return withTimeout(effective - TimeSource.Monotonic.markNow()) {
        withContext(SourceRequestDeadline(effective)) { block() }
    }
}

/** 应用剩余 [timeoutMillis] 毫秒 (须为正) 为 [call] 整体超时与绝对截止, 须在执行前调用, 不得扩大已配置值。 */
internal expect fun KmpCall.limitCallTimeout(timeoutMillis: Long)
