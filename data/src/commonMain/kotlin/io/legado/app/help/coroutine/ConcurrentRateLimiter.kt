@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.legado.app.help.coroutine

import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.ConcurrentException
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.model.analyzeRule.ConcurrentRecord
import io.legado.app.utils.concurrent.newConcurrentMap
import io.legado.app.utils.platformSleep
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.delay
import kotlin.time.Clock

/** 按源限流：纯数字为串行访问的最小起始间隔，次数/毫秒为每个窗口的访问上限。 */
class ConcurrentRateLimiter(val source: BaseSource?) {

    companion object {
        // 并发 map: 首读在锁外 (下方 fetchStart 先无锁 get), 裸 HashMap 与锁内 put
        // 并发会结构性损坏 (native 端真多线程更危险)
        private val concurrentRecordMap = newConcurrentMap<String, ConcurrentRecord>()
        // 修复 Native 端 synchronized 传入非 SynchronizedObject 问题 (atomicfu 要求)
        private val mapLock = SynchronizedObject()
    }

    /**
     * 开始访问,并发判断
     */
    @Throws(ConcurrentException::class)
    private fun fetchStart(): ConcurrentRecord? {
        source ?: return null
        val sourceRate = source.concurrentRate
        val concurrentRate =
            if (source is BookSource && (sourceRate.isNullOrEmpty() || sourceRate == "0")) {
                PreferenceProviders.get().getStringOrNull(PreferKey.defaultConcurrentRate)
            } else {
                sourceRate
            }
        if (concurrentRate.isNullOrEmpty() || concurrentRate == "0") {
            return null
        }
        val rateIndex = concurrentRate.indexOf("/")
        val isConcurrent = rateIndex > 0
        val key = source.getKey()
        var fetchRecord = concurrentRecordMap[key]
        if (fetchRecord?.isConcurrent != isConcurrent) {
            synchronized(mapLock) {
                fetchRecord = concurrentRecordMap[key]
                if (fetchRecord?.isConcurrent != isConcurrent) {
                    fetchRecord = ConcurrentRecord(isConcurrent, Clock.System.now().toEpochMilliseconds(), 1)
                    concurrentRecordMap[key] = fetchRecord
                    return fetchRecord
                }
            }
        }
        val waitTime = synchronized(fetchRecord!!.lock) {
            val interval = if (isConcurrent) concurrentRate.substring(rateIndex + 1) else concurrentRate
            val millis = interval.toIntOrNull() ?: return@synchronized 0
            if (!isConcurrent && fetchRecord.frequency > 0) return@synchronized millis

            val now = Clock.System.now().toEpochMilliseconds()
            val remaining = fetchRecord.time + millis - now
            if (remaining <= 0) {
                fetchRecord.time = now
                fetchRecord.frequency = 1
                return@synchronized 0
            }
            if (!isConcurrent) return@synchronized remaining.toInt()
            val limit = concurrentRate.take(rateIndex).toIntOrNull() ?: return@synchronized 0
            if (fetchRecord.frequency >= limit) return@synchronized remaining.toInt()
            fetchRecord.frequency++
            0
        }
        if (waitTime > 0) {
            throw ConcurrentException(
                "根据并发率还需等待${waitTime}毫秒才可以访问",
                waitTime = waitTime
            )
        }
        return fetchRecord
    }

    /**
     * 访问结束
     */
    fun fetchEnd(concurrentRecord: ConcurrentRecord?) {
        if (concurrentRecord != null && !concurrentRecord.isConcurrent) {
            synchronized(concurrentRecord.lock) {
                concurrentRecord.frequency -= 1
            }
        }
    }

    /**
     * 获取并发记录，若处于并发限制状态下则会等待
     */
    suspend fun getConcurrentRecord(): ConcurrentRecord? {
        while (true) {
            try {
                return fetchStart()
            } catch (e: ConcurrentException) {
                delay(e.waitTime.toLong())
            }
        }
    }

    fun getConcurrentRecordBlocking(): ConcurrentRecord? {
        while (true) {
            try {
                return fetchStart()
            } catch (e: ConcurrentException) {
                // 由非 suspend 的 JsExtensions.get/head/post 调用, 无 suspend 语境, 保留阻塞语义
                // JVM/Android actual 委托 Thread.sleep
                platformSleep(e.waitTime.toLong())
            }
        }
    }

    suspend inline fun <T> withLimit(block: () -> T): T {
        val concurrentRecord = getConcurrentRecord()
        try {
            return block()
        } finally {
            fetchEnd(concurrentRecord)
        }
    }

    inline fun <T> withLimitBlocking(block: () -> T): T {
        val concurrentRecord = getConcurrentRecordBlocking()
        try {
            return block()
        } finally {
            fetchEnd(concurrentRecord)
        }
    }

}
