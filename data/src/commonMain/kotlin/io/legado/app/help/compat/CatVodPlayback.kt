package io.legado.app.help.compat

import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 当前 TVBox 视频播放的真实宿主快照；position/duration 为毫秒，无真实媒体输入时返回 null。 */
data class CatVodPlaybackSnapshot(
    val title: String,
    val episodeName: String,
    val url: String,
    /** 媒体身份为 activeChapterUrl 或 Direct.url，区别于 FongMi PlayerSpec 的播放器缓存 key。 */
    val key: String,
    val position: Long,
    val duration: Long,
)

fun interface CatVodPlaybackProvider {
    fun snapshot(): CatVodPlaybackSnapshot?
}

/** TVBox 播放快照单槽；注册者以 owner 身份隔离，旧 owner 不得注销新 owner。 */
object CatVodPlaybackProviders {

    private data class Registration(
        val owner: Any,
        val provider: CatVodPlaybackProvider,
    )

    private val lock = SynchronizedObject()

    @Volatile
    private var registration: Registration? = null

    fun register(owner: Any, provider: CatVodPlaybackProvider) {
        synchronized(lock) {
            registration = Registration(owner, provider)
        }
    }

    fun unregister(owner: Any) {
        synchronized(lock) {
            if (registration?.owner === owner) registration = null
        }
    }

    /** provider 仅在 Main 现取；调用时不持有注册锁。 */
    suspend fun snapshot(): CatVodPlaybackSnapshot? = withContext(Dispatchers.Main.immediate) {
        val provider = synchronized(lock) { registration?.provider }
        provider?.snapshot()
    }
}
