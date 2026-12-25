package io.legado.app.model.analyzeRule

import kotlinx.atomicfu.locks.SynchronizedObject

data class ConcurrentRecord(
    val isConcurrent: Boolean,
    /** 窗口或上次串行访问的开始时间（毫秒）。 */
    var time: Long,
    /** 次数模式为本窗口已放行次数，间隔模式为当前占用数。 */
    var frequency: Int
) {
    // 限流同步锁; 不参与 data class equals/hashCode/copy
    internal val lock = SynchronizedObject()
}
