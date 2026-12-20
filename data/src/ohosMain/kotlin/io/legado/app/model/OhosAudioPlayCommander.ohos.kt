package io.legado.app.model

import io.legado.app.constant.AppLog
import io.legado.app.constant.DirUsage
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.file.OhosDirAuthorizations
import io.legado.app.help.coroutine.SingleJobSlot
import io.legado.app.help.http.KmpRequestBuilder
import io.legado.app.help.http.OkHttpClientProviders
import io.legado.app.help.media.NowPlayingLyricSink
import io.legado.app.help.media.SystemMediaControl
import io.legado.app.help.storage.DataStorageProviders
import io.legado.app.help.writeBytesAtomically
import io.legado.app.model.analyzeRule.AnalyzeRuleCore
import io.legado.app.model.analyzeRule.AnalyzeRuleFactories
import io.legado.app.model.analyzeRule.AnalyzeUrlFactories
import io.legado.app.model.audio.AudioPlayAnalyzeRuleFactory
import io.legado.app.model.audio.AudioPlayController
import io.legado.app.model.audio.AudioPlayControllerListener
import io.legado.app.model.audio.AudioPlayRequest
import io.legado.app.model.audio.AudioEnergyMeter
import io.legado.app.model.audio.AudioPlaySession
import io.legado.app.model.audio.LyricPublisher
import io.legado.app.model.audio.NowPlayingSessionHost
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.utils.File
import io.legado.app.utils.ignoreError
import io.legado.app.utils.KS_JSON
import io.legado.app.utils.canonicalizeUri
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/**
 * 鸿蒙端 AudioPlay 宿主 (对标 app 端 AudioPlayService 的平台部分)。
 *
 * 会话状态机在 commonMain [AudioPlaySession] (四端共用), 播控卡片同步在
 * [NowPlayingSessionHost] (三端共用), 本类只做 napi Media 桥接入与流播/预下载取舍。
 * 播放原语经 MediaBridgeHandler.ets 的 AVPlayer 执行, 固定 playerId "audioBook" 独占一个实例,
 * 与网络朗读 (OhosHttpTtsPlayer, "httpTts") 可同时播放。
 * 网络直链默认走桥侧 setSourceUrl 流播 (MediaSource 可带请求头); 桥侧不支持该 action 时
 * 自动退回 Ktor 整段下载到缓存再播。桥未就绪时抛错让会话落 STOP, 不做静默假播放。
 */
class OhosAudioPlayCommander : NowPlayingSessionHost() {

    // 命令统一经 Main scope 串行派发 (等价 Service 主线程 onStartCommand)
    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val avController = OhosAvAudioPlayController()

    override val controller: AudioPlayController get() = avController

    override val analyzeRuleFactory: AudioPlayAnalyzeRuleFactory
        get() = OhosAudioPlayAnalyzeRuleFactory

    override var pendingTimerMinute: Int = 0

    /** 本轮起播位置 (流播失败回退预下载时复用) */
    @Volatile private var startPosMs = 0L

    /** 当前章节的下载缓存文件, 换章/销毁时删除 */
    @Volatile private var cacheFile: File? = null

    /** 本次播放已解析出的直链与请求头 (流播失败回退预下载时复用, 免重复解析) */
    @Volatile private var resolvedUrl: String? = null

    @Volatile private var resolvedHeaders: Map<String, String> = emptyMap()

    /** 当前是否处于流播尝试中 (onReady 前出错或超时则回退预下载) */
    @Volatile private var streaming = false

    /** 当前流播源对应的逻辑 attempt; 回退预下载复用同一 attempt, 但桥侧 sourceSeq 换代。 */
    @Volatile private var streamAttemptId = 0L

    /**
     * 逻辑 attempt 的登记/退休锁: 在 URL 解析前登记, 退休后任何桥侧安装都必须被拒绝。
     * 只保护 attempt 归属与流播槽, 不覆盖 URL 解析、下载或 prepare。
     */
    private val attemptLock = SynchronizedObject()

    /** 本章节是否已回退过预下载 (只退一次, 避免死循环) */
    @Volatile private var streamingFellBack = false

    /**
     * 流播 prepare 看门狗槽: 桥侧不认识 setSourceUrl 时不会有任何事件, 靠超时回退。
     */
    private val streamWatchdog = SingleJobSlot(scope)

    /**
     * 流播回退预下载槽: 换章或销毁时必须显式取消, 避免完成时将旧音频塞给新会话或已结束会话。
     *
     * 取消与重建分属不同线程 (会话命令线程 / 桥事件线程), 两次写的先后颠倒会留下无人能取消的
     * 下载协程 —— 它照样把旧音频塞给新会话。
     */
    private val downloadJob = SingleJobSlot(scope)

    /** 直链解析 → 优先流播, 桥侧无响应/出错时回退整段预下载 (见 [fallbackToDownload])。 */
    override suspend fun startPlayback(request: AudioPlayRequest) {
        // 逻辑 attempt 必须在 URL 解析前登记: 解析期间 stop/替换也必须先使本次安装失效。
        synchronized(attemptLock) {
            clearStreamingState()
            streamAttemptId = request.id
            avController.beginAttempt(request.id)
        }
        startPosMs = request.positionMs.toLong()
        // 桥未就绪就抛, 交会话的起播异常收尾统一处理 (落 STOP + 提示), 不假播放
        if (!OhosNativeBridge.isMediaBridgeReady()) {
            throw IllegalStateException("napi media 桥未就绪, 无法播放音频")
        }
        val (mediaUrl, headers) = withContext(IoDispatcher) {
            AnalyzeUrlFactories.create(
                rawUrl = request.url,
                source = request.bookSource,
                ruleData = request.book,
                chapter = request.chapter,
                coroutineContext = currentCoroutineContext(),
            ).resolveMedia()
        }
        currentCoroutineContext().ensureActive()
        resolvedUrl = mediaUrl
        resolvedHeaders = headers
        // 本地音频: 桥侧只认本地 fd 源, 先激活目录授权并把 file:// 还原为路径; 不走网络流播
        if (mediaUrl.startsWith("/") || mediaUrl.startsWith("file://", ignoreCase = true)) {
            val path = if (mediaUrl.startsWith("file://", ignoreCase = true)) {
                mediaUrl.substring("file://".length)
            } else {
                mediaUrl
            }
            val authorizedPath = withContext(IoDispatcher) {
                OhosDirAuthorizations.ensureActivatedFor(path, DirUsage.BookTree)
            }
            currentCoroutineContext().ensureActive()
            val installed = synchronized(attemptLock) {
                if (streamAttemptId != request.id) {
                    false
                } else {
                    streaming = false
                    avController.setSource(authorizedPath, startPosMs, request.id)
                }
            }
            if (!installed) return
            avController.prepare()
            return
        }
        startStreaming(mediaUrl, headers, request.id)
    }

    /** 流播阶段出错先退回预下载; 只接受当前流播 attempt, 旧 attempt 不得动新回退。 */
    override fun onPlayerErrorIntercept(error: Throwable, attemptId: Long): Boolean {
        val canIntercept = synchronized(attemptLock) {
            streaming && attemptId == streamAttemptId
        }
        if (!canIntercept) return false
        fallbackToDownload(error.message ?: "流播失败", attemptId)
        return true
    }

    override fun onRetirePlayback(attemptId: Long) {
        if (attemptId == 0L) return
        synchronized(attemptLock) {
            val wasCurrent = streamAttemptId == attemptId
            // 先让旧 source seq/attempt 失效, 再取消回退资源; 迟到完成无法先看到旧槽。
            avController.retire(attemptId)
            if (wasCurrent) clearStreamingState()
        }
    }

    /** 流播已就绪, 撤看门狗。 */
    override fun onPlaybackReady() {
        streaming = false
        streamWatchdog.cancel()
    }

    // ===== 流播 / 预下载回退 =====

    /**
     * 流播: 直链 + 请求头交桥侧 MediaSource, 免整段预下载。
     *
     * 挂起直到装载落定 —— 与桌面端同语义: 装载的所有权在调用方 (会话的起播 job) 上,
     * 会话终结/换章取消 job 时 await 随之作废, 不会留下"没人认领但仍会出声"的装载。
     */
    private suspend fun startStreaming(
        mediaUrl: String,
        headers: Map<String, String>,
        attemptId: Long,
    ) {
        val installed = synchronized(attemptLock) {
            if (streamAttemptId != attemptId) {
                false
            } else if (!avController.setStreamSource(mediaUrl, headers, startPosMs, attemptId)) {
                false
            } else {
                streaming = true
                // 旧版桥不认识 setSourceUrl 时既无 onReady 也无 onError, 靠超时回退
                streamWatchdog.restart {
                    delay(STREAM_PREPARE_TIMEOUT_MS)
                    if (streaming) fallbackToDownload("流播准备超时", attemptId)
                }
                true
            }
        }
        if (!installed) return
        avController.prepare()
    }

    /** 清理流播相关状态 (换章/销毁时调用) */
    private fun clearStreamingState() {
        streaming = false
        streamAttemptId = 0L
        streamingFellBack = false
        streamWatchdog.cancel()
        downloadJob.cancel()
        resolvedUrl = null
        resolvedHeaders = emptyMap()
    }

    /** 回退整段预下载后本地起播 (对应旧实现的唯一路径)。 */
    private fun fallbackToDownload(reason: String, attemptId: Long) {
        synchronized(attemptLock) {
            if (attemptId != streamAttemptId || !streaming || streamingFellBack) return
            val mediaUrl = resolvedUrl ?: return
            streamingFellBack = true
            streaming = false
            streamWatchdog.cancel()
            // 流播 source 立即失效: 旧 seq 的迟到事件不能落到回退 source 的槽上
            avController.invalidateSource(attemptId)
            AppLog.put("音频流播回退预下载: $reason")
            val headers = resolvedHeaders
            downloadJob.restart {
                try {
                    if (!avController.ownsAttempt(attemptId)) return@restart
                    // 旧流源 stop 已由 invalidateSource 在同一 sourceLock 内按旧 seq 下发;
                    // 这里不再走无 attempt 的 stop, 避免之间装入 B 时误停 B。
                    val file = downloadToCache(mediaUrl, headers)
                    if (!avController.ownsAttempt(attemptId)) return@restart
                    swapCacheFile(file)
                    if (!avController.ownsAttempt(attemptId)) return@restart
                    // 缓冲期按过暂停则回退后不自动起播
                    avController.playWhenReady = !session.isPaused
                    if (!avController.setSource(file.path, startPosMs, attemptId)) return@restart
                    if (!avController.ownsAttempt(attemptId)) return@restart
                    avController.prepare()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.put("播放出错\n${e.message}", e)
                    toast("$mediaUrl ${e.message}")
                    session.abortPlayback(attemptId)
                }
            }
        }
    }

    // ===== 会话收尾 =====

    override fun onSessionEnd() = endSessionResources(null)

    override fun onSessionEndForAttempt(attemptId: Long) = endSessionResources(attemptId)

    /** 旧无 attempt 路径保留 [OhosAvAudioPlayController.release]; 新路径只按已退休 attempt 捕获的旧 seq。 */
    private fun endSessionResources(retiredAttemptId: Long?) {
        downloadJob.cancel()
        if (retiredAttemptId == null) {
            avController.release()
        } else {
            avController.releaseForAttempt(retiredAttemptId)
        }
        deleteCacheFile()
        clearStreamingState()
        SystemMediaControl.releaseAudio()
    }

    /** 起播失败: 释放这次起播占用的系统音频会话; 鸿蒙没有可停的宿主 (缓存等会话级资源不在此撤)。 */
    override fun onHostStopRequest() {
        SystemMediaControl.releaseAudio()
    }

    // ===== 下载缓存 (桥仅支持本地 fd 源, 整份落盘契约同 OhosHttpTtsPlayer) =====

    /**
     * 整段下载音频并返回**完整**的缓存文件。
     *
     * 落盘走 [writeBytesAtomically] 的整份写入契约: 先写目标同目录的随机名临时件, 整份写完再改名
     * 到 `<hash>.audio`, 之后才把路径交给播放器。半截文件字节数非空, 按"路径存在即可播"交给
     * AVPlayer 会直接播到一半就断, 故最终名上不允许出现写了一半的内容。
     *
     * 最终名用不声称格式的 `.audio`: 直链音频的容器格式不定 (mp3/m4a/flac 皆有), 而桥侧按 fd
     * 装源 (`MediaBridgeHandler.ets`: `player.url = 'fd://' + fd`), 不靠扩展名判格式。
     *
     * 内存口径: 这一端拿不到流 —— 响应体到 Kotlin 时已整份驻留, byteStream() 只是它的包装;
     * 故落盘即整份写, 不为内存另加缓冲层。
     *
     * 写不进/改名失败抛异常, 由 [fallbackToDownload] 的既有失败路径收尾; 临时件由契约在写失败与
     * 改名失败两条退出路径上删掉, 进程被强杀留下的那份随 [AUDIO_CACHE_DIR] 整目录回收。
     */
    private suspend fun downloadToCache(url: String, headers: Map<String, String>): File =
        withContext(IoDispatcher) {
            val request = KmpRequestBuilder()
                .url(url)
                .get()
                .apply {
                    headers.forEach { (name, value) -> addHeader(name, value) }
                }
                .build()
            val response = OkHttpClientProviders.get().okHttpClient.newCall(request).execute()
            try {
                if (!response.isSuccessful) {
                    throw IllegalStateException("HTTP ${response.code}: $url")
                }
                val cacheDir = File("${DataStorageProviders.get().chapterCacheDir}/$AUDIO_CACHE_DIR")
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val cacheFile = File(cacheDir, "${url.hashCode() and 0x7FFFFFFF}$AUDIO_CACHE_SUFFIX")
                check(writeBytesAtomically(cacheFile.path, response.body.bytes())) {
                    "音频缓存写入失败: ${cacheFile.path}"
                }
                cacheFile
            } finally {
                response.close()
            }
        }

    /** 换章后删除上一章缓存, 避免磁盘累积 */
    private fun swapCacheFile(file: File) {
        val old = cacheFile
        if (old != null && old.path != file.path) {
            ignoreError { if (old.exists()) old.delete() }
        }
        cacheFile = file
    }

    private fun deleteCacheFile() {
        cacheFile?.let { file ->
            ignoreError { if (file.exists()) file.delete() }
            cacheFile = null
        }
    }

    private companion object {
        /**
         * 音频缓存子目录 (位于 NativeBookStorage.defaultRootPath 下)。
         *
         * 目录名不在书架缓存目录集合里, 每日启动清理
         * ([io.legado.app.help.book.BookHelpShared.clearInvalidBookFolders]) 整目录删除, 强杀残留的
         * 整份写入临时件随之回收 —— 不需要另写按时间清理的清理器。
         */
        private const val AUDIO_CACHE_DIR = "audio_play_cache"

        /** 缓存文件后缀: 直链音频格式不定, 用不声称格式的后缀 (桥按 fd 装源, 不按扩展名判格式) */
        private const val AUDIO_CACHE_SUFFIX = ".audio"

        /** 流播 prepare 看门狗超时: 超时未 onReady/onError 视为桥不支持 setSourceUrl, 回退预下载 */
        private const val STREAM_PREPARE_TIMEOUT_MS = 15_000L
    }
}

/**
 * [AudioPlayController] 的鸿蒙实现: 命令经 napi 桥 (tsfn) 发给 MediaBridgeHandler.ets 的
 * AVPlayer, 状态由 @CName legado_media_event 事件回推并缓存 (同 OhosHttpTtsPlayer 模式)。
 *
 * 命令/事件均带固定 playerId "audioBook", 桥侧按 id 独占 AVPlayer 实例,
 * 与 OhosHttpTtsPlayer ("httpTts") 可同时播放。
 * 源支持两种: [setStreamSource] 网络流播 (setSourceUrl) / [setSource] 本地缓存 (setSource)。
 */
private class OhosAvAudioPlayController : AudioPlayController, OhosNativeBridge.MediaEventListener {

    override var listener: AudioPlayControllerListener? = null

    /** 由 onPlaying/onPaused 事件维护 */
    @Volatile private var playing = false

    @Volatile private var state = AudioPlayController.STATE_IDLE

    /** ArkTS onDuration 事件缓存 (未知 0, 与 controller contract 一致) */
    @Volatile private var cachedDuration = 0L

    /** ArkTS onPosition (timeUpdate) 事件缓存; seek 时乐观更新 */
    @Volatile private var cachedPosition = 0L

    /** ArkTS onBufferingUpdate 事件缓存的缓冲百分比 (起播缓冲进度, 只用于加载态判定) */
    @Volatile private var bufferedPercent = 0

    /** 已缓存时长 ms (ArkTS onCachedDuration 推送 = AVPlayer CACHED_DURATION 档) */
    @Volatile private var cachedBufferedMs = 0L

    /**
     * 音频能量: AVPlayer 定时上报的整体最大电平 (鸿蒙没有分频, 两段取同一值),
     * 归一到 0~1 驱动值后供歌词辉光呼吸。电平是比值运算, 上报值的整体缩放不影响结果。
     */
    private val energyMeter = AudioEnergyMeter()
    private var energyMark: TimeMark? = null

    @Volatile private var speed = 1f

    /** prepare 就绪后再应用的起播位置 (对应 app 端 setMediaItem 后的 seekTo(position)) */
    @Volatile private var pendingSeekMs = 0L

    /**
     * 安装/退休原子锁: 源字段、sourceSeq、逻辑 attempt 与事件身份同一时刻发布。
     * 事件只读取这一份 [SourceIdentity] 快照, 不在 seq 校验后再读可变 attempt。
     */
    private val sourceLock = SynchronizedObject()

    /** 当前桥侧装源的实际 sourceSeq; 每次换源(含流播回退)递增, 事件只认当前 seq。 */
    @Volatile private var sourceSeq = 0L

    /** 当前桥侧逻辑 attempt; 安装前登记, retire 后新安装一律拒绝。 */
    @Volatile private var activeAttemptId = 0L

    /** 当前 sourceSeq 所属的逻辑媒体 attempt; 流播/回退两个 source 共用同一 attempt。 */
    @Volatile private var sourceIdentity: SourceIdentity? = null

    private data class SourceIdentity(val seq: Long, val attemptId: Long)

    /** retire/invalidateSource 时冻结的 release 身份; releaseForAttempt 只认这个旧 attempt, 不读当前源。 */
    private data class RetiredRelease(val attemptId: Long, val seq: Long)

    @Volatile private var retiredRelease: RetiredRelease? = null

    private data class PreparedSource(
        val identity: SourceIdentity,
        val url: String?,
        val path: String?,
        val headers: Map<String, String>,
    )

    /** 待 prepare 的本地缓存文件路径 (与 [sourceUrl] 互斥) */
    @Volatile private var sourcePath: String? = null

    /** 待 prepare 的网络流地址 (与 [sourcePath] 互斥) */
    @Volatile private var sourceUrl: String? = null

    /** 流播请求头 (setSourceUrl 时随命令下发) */
    @Volatile private var sourceHeaders: Map<String, String> = emptyMap()

    @Volatile private var listenerRegistered = false

    /**
     * 本次装载的就绪信号: [prepare] await 它, 由 onReady/onError 事件唤醒。
     *
     * 调用方协程被取消时 await 随之取消 ([readySignal] 置空), 引擎由调用方
     * ([AudioPlaySession] 会话终结/换章) 显式 stop —— 与桌面端同语义。
     */
    @Volatile private var readySignal: CompletableDeferred<Unit>? = null

    override var playWhenReady = false

    override val isPlaying: Boolean get() = playing

    override val duration: Long get() = cachedDuration

    override val currentPosition: Long get() = cachedPosition

    /**
     * 已缓冲到的时间点 (进度条缓冲层用)。
     *
     * AVPlayer 的 CACHED_DURATION 档给的是"已缓存时长", 从当前播放位置往后算, 换成绝对
     * 时间点才能画进度条; 不用 [bufferedPercent] —— 那是起播缓冲进度, 缓冲完成后恒 100,
     * 折算成时长就是一条永远铺满的假缓冲条 (与视频端 OhosVideoPlayerController 同实现)。
     */
    override val bufferedPosition: Long
        get() {
            if (cachedBufferedMs <= 0L) return 0L
            val end = cachedPosition + cachedBufferedMs
            return if (cachedDuration > 0L) end.coerceAtMost(cachedDuration) else end
        }

    override val playbackState: Int get() = state

    /**
     * 在 URL 解析前登记逻辑 attempt: 旧 source 立即失效, 退休后本 attempt 的任何安装被拒绝。
     */
    fun beginAttempt(attemptId: Long) {
        synchronized(sourceLock) {
            activeAttemptId = attemptId
            sourceSeq++
            sourceIdentity = null
        }
    }

    /** 设置本地缓存源, startPosMs/attemptId 就绪后生效; attempt 已退休时返回 false。 */
    fun setSource(localPath: String, startPosMs: Long, attemptId: Long): Boolean {
        ensureListener()
        synchronized(sourceLock) {
            if (activeAttemptId != attemptId) return false
            sourcePath = localPath
            sourceUrl = null
            sourceHeaders = emptyMap()
            sourceSeq++
            sourceIdentity = SourceIdentity(sourceSeq, attemptId)
            resetPlaybackCache(startPosMs)
            return true
        }
    }

    fun ownsAttempt(attemptId: Long): Boolean = synchronized(sourceLock) {
        activeAttemptId == attemptId
    }

    /** 流播回退下载: 只让当前源 seq 失效, 保留逻辑 attempt 供回退 setSource 再安装。 */
    fun invalidateSource(attemptId: Long) {
        synchronized(sourceLock) {
            if (activeAttemptId != attemptId) return
            sourceIdentity?.let {
                // 同一 sourceLock 内捕获并下发旧 seq stop, 先于后续文件源新 seq;
                // 同时冻结 release 身份, 回退未装文件源就结束会话时仍按该旧 seq 释放。
                sendCommand(MediaCommand(action = "stop", seq = it.seq))
                retiredRelease = RetiredRelease(attemptId, it.seq)
            }
            sourceSeq++
            sourceIdentity = null
            sourcePath = null
            sourceUrl = null
            sourceHeaders = emptyMap()
            pendingSeekMs = 0L
            playing = false
            state = AudioPlayController.STATE_IDLE
        }
    }

    /** stop/替换/终结: 让旧来源 seq/attempt 失效, 迟到回退/事件不能再写当前槽。 */
    fun retire(attemptId: Long) {
        var signal: CompletableDeferred<Unit>? = null
        synchronized(sourceLock) {
            if (activeAttemptId != attemptId) return
            sourceIdentity?.let {
                // retire 与按本 attempt 捕获的旧 seq stop 在同一锁内完成; 调用方随后
                // stopForAttempt/releaseForAttempt 不再读取可能已换成 B 的当前 sourceIdentity。
                sendCommand(MediaCommand(action = "stop", seq = it.seq))
                retiredRelease = RetiredRelease(attemptId, it.seq)
            }
            activeAttemptId = 0L
            sourceSeq++
            sourceIdentity = null
            signal = readySignal
            readySignal = null
            sourcePath = null
            sourceUrl = null
            sourceHeaders = emptyMap()
            pendingSeekMs = 0L
            playing = false
            state = AudioPlayController.STATE_IDLE
        }
        signal?.complete(Unit)
    }

    /** 设置网络流播源 (直链 + 请求头), startPosMs/attemptId 就绪后生效; 已退休时返回 false。 */
    fun setStreamSource(
        url: String,
        headers: Map<String, String>,
        startPosMs: Long,
        attemptId: Long,
    ): Boolean {
        ensureListener()
        synchronized(sourceLock) {
            if (activeAttemptId != attemptId) return false
            sourceUrl = url
            sourceHeaders = headers
            sourcePath = null
            sourceSeq++
            sourceIdentity = SourceIdentity(sourceSeq, attemptId)
            resetPlaybackCache(startPosMs)
            return true
        }
    }

    private fun ensureListener() {
        if (!listenerRegistered) {
            OhosNativeBridge.setMediaEventListener(OhosNativeBridge.PLAYER_ID_AUDIO_BOOK, this)
            listenerRegistered = true
        }
    }

    private fun resetPlaybackCache(startPosMs: Long) {
        pendingSeekMs = startPosMs
        playing = false
        cachedDuration = 0L
        cachedPosition = 0L
        bufferedPercent = 0
        cachedBufferedMs = 0L
        state = AudioPlayController.STATE_IDLE
    }

    /**
     * 装载媒体并挂起至就绪; 完成后由 onPlaybackStateChanged 通知。
     *
     * 挂起至装载落定 (onReady/onError), 随调用方协程取消 —— 装载的所有权归会话的起播 job,
     * 会话终结/换章时在途装载一并作废 (与桌面端 DesktopAudioPlayer.prepare 同语义)。
     * 就绪信号带超时兑底: 桥既不回 onReady 也不回 onError 时不能永久挂住会话 job。
     */
    override suspend fun prepare() {
        // ets 侧 setSource/setSourceUrl 内部完成 设源 + 创建 AVPlayer + prepare, 就绪回推 onReady。
        // 身份与命令在同一 sourceLock 内发布: 退休要么发生在命令之前 (此处返回),
        // 要么发生在命令之后 (退休会紧接 stop, 旧 seq 事件被身份校验丢弃)。
        val signal = CompletableDeferred<Unit>()
        val source = synchronized(sourceLock) {
            val identity = sourceIdentity
            val url = sourceUrl
            val path = sourcePath
            if (identity != null && (url != null || path != null)) {
                state = AudioPlayController.STATE_BUFFERING
                readySignal = signal
                PreparedSource(identity, url, path, sourceHeaders)
            } else {
                null
            }
        } ?: return
        try {
            synchronized(sourceLock) {
                if (sourceIdentity !== source.identity) return
                if (source.url != null) {
                    sendCommand(
                        MediaCommand(
                            action = "setSourceUrl",
                            url = source.url.canonicalizeUri(),
                            headers = source.headers.takeIf { it.isNotEmpty() },
                            seq = source.identity.seq,
                        )
                    )
                } else {
                    sendCommand(
                        MediaCommand(
                            action = "setSource",
                            path = source.path!!,
                            seq = source.identity.seq,
                        )
                    )
                }
            }
            // 超时后照旧返回: 就绪与否由事件驱动 (与未挂起前一致), 只是不再永久占住会话 job
            withTimeoutOrNull(PREPARE_TIMEOUT_MS) { signal.await() }
        } finally {
            // 流播超时回退预下载时会并发发起下一轮 prepare, 不得清掉它新设的信号
            if (readySignal === signal) readySignal = null
        }
    }

    override fun play() {
        sendCommand(MediaCommand(action = "play"))
        if (speed != 1f) sendCommand(MediaCommand(action = "setSpeed", speed = speed))
    }

    override fun pause() {
        sendCommand(MediaCommand(action = "pause"))
    }

    override fun stop() {
        val stopSeq = synchronized(sourceLock) { sourceIdentity?.seq }
        if (stopSeq != null) {
            sendCommand(MediaCommand(action = "stop", seq = stopSeq))
        }
        playing = false
        state = AudioPlayController.STATE_IDLE
    }

    /**
     * retire 已在同一 sourceLock 内按旧 attempt 的 seq 下发 stop; 这里不能再从
     * “当前” sourceIdentity 取 seq, 否则 retire 与 stop 之间装入 B 会误停 B。
     */
    override fun stopForAttempt(attemptId: Long) = Unit

    override fun releaseForAttempt(attemptId: Long) {
        val releaseSeq = synchronized(sourceLock) {
            val retired = retiredRelease
            if (retired != null && retired.attemptId == attemptId) {
                retiredRelease = null
                retired.seq
            } else {
                null
            }
        }
        if (releaseSeq != null) {
            sendCommand(MediaCommand(action = "release", seq = releaseSeq))
        }
    }

    override fun seekTo(position: Long) {
        cachedBufferedMs = 0L
        if (state == AudioPlayController.STATE_READY || state == AudioPlayController.STATE_ENDED) {
            sendCommand(MediaCommand(action = "seekTo", position = position))
            // 乐观更新, 否则 1s 进度循环在 timeUpdate 事件到达前读到旧值
            cachedPosition = position
        } else {
            // 未就绪时暂存, 就绪后统一应用
            pendingSeekMs = position
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        this.speed = speed
        sendCommand(MediaCommand(action = "setSpeed", speed = speed))
    }

    override fun release() {
        sendCommand(MediaCommand(action = "release"))
        if (listenerRegistered) {
            OhosNativeBridge.setMediaEventListener(OhosNativeBridge.PLAYER_ID_AUDIO_BOOK, null)
            listenerRegistered = false
        }
        synchronized(sourceLock) {
            activeAttemptId = 0L
            sourceSeq++
            sourceIdentity = null
            sourcePath = null
            sourceUrl = null
            sourceHeaders = emptyMap()
        }
        pendingSeekMs = 0L
        playing = false
        cachedDuration = 0L
        cachedPosition = 0L
        bufferedPercent = 0
        cachedBufferedMs = 0L
        energyMark = null
        energyMeter.reset()
        AudioPlayShared.publishLevelOnly(0f)
        state = AudioPlayController.STATE_IDLE
    }

    // ===== OhosNativeBridge.MediaEventListener =====

    override fun onMediaEvent(eventJson: String) {
        val event = runCatching {
            KS_JSON.decodeFromString(MediaEvent.serializer(), eventJson)
        }.getOrNull() ?: return
        // ETS 槽事件都回带实际装源 slot 的 seq; 旧源(尤其流播失败回退后的旧流)事件
        // 不得再唤醒当前 prepare / 冒充回退成功。仅 onAmplitude 是全局电平事件, 不带 seq。
        // 事件与 attempt 取自同一份 SourceIdentity 快照, 不在 seq 校验后读可变 attempt。
        val identity = synchronized(sourceLock) {
            val current = sourceIdentity
            if (event.event == "onAmplitude" || current == null ||
                event.seq == null || event.seq != current.seq
            ) {
                null
            } else {
                current
            }
        }
        if (event.event != "onAmplitude" && identity == null) return
        val eventAttempt = identity?.attemptId ?: 0L

        when (event.event) {
            "onReady" -> {
                if (pendingSeekMs > 0) {
                    sendCommand(MediaCommand(action = "seekTo", position = pendingSeekMs))
                    cachedPosition = pendingSeekMs
                    pendingSeekMs = 0L
                }
                state = AudioPlayController.STATE_READY
                if (playWhenReady) play()
                readySignal?.complete(Unit)
                listener?.onPlaybackStateChanged(AudioPlayController.STATE_READY)
                listener?.onPlaybackReady(eventAttempt)
            }

            "onEndOfMedia" -> {
                playing = false
                state = AudioPlayController.STATE_ENDED
                listener?.onPlaybackStateChanged(AudioPlayController.STATE_ENDED)
                listener?.onPlaybackEnded(eventAttempt)
            }

            "onError" -> {
                playing = false
                // 唤醒装载 await (正常完成: 错误照旧经 listener 上报, 不走异常路径以免改变重试/回退语义)
                readySignal?.complete(Unit)
                listener?.onPlaybackError(
                    eventAttempt,
                    RuntimeException(event.message ?: "AVPlayer error"),
                )
            }

            "onDuration" -> event.duration?.let { cachedDuration = it }

            "onPosition" -> event.position?.let { cachedPosition = it }

            "onBufferingUpdate" -> event.percent?.let { bufferedPercent = it }

            "onCachedDuration" -> event.cachedDuration?.let { cachedBufferedMs = it }

            "onAmplitude" -> event.amplitude?.let { onAmplitude(it) }

            "onPlaying" -> {
                playing = true
            }

            "onPaused" -> {
                playing = false
            }
        }
    }

    /** 统一盖上固定 playerId 后经 tsfn 下发 (集中处理, 各命令构造处无需重复传) */
    private fun sendCommand(cmd: MediaCommand) {
        val stamped = cmd.copy(playerId = OhosNativeBridge.PLAYER_ID_AUDIO_BOOK)
        OhosNativeBridge.sendMediaCommand(KS_JSON.encodeToString(MediaCommand.serializer(), stamped))
    }

    /**
     * media 命令 (Kotlin → ArkTS, 与 MediaBridgeHandler.ets 协议对齐)。
     * playerId 默认空串仅为构造便利, [sendCommand] 必改写为 PLAYER_ID_AUDIO_BOOK
     * (非默认值, 不受 KS_JSON encodeDefaults=false 影响, 必然编码)。
     */
    @Serializable
    private data class MediaCommand(
        val action: String,
        val playerId: String = "",
        val path: String? = null,
        val url: String? = null,
        val headers: Map<String, String>? = null,
        val position: Long? = null,
        val speed: Float? = null,
        val seq: Long? = null,
    )

    /** media 事件 (ArkTS → Kotlin, 与 MediaBridgeHandler.ets 协议对齐) */
    @Serializable
    private data class MediaEvent(
        val event: String,
        val message: String? = null,
        val percent: Int? = null,
        val duration: Long? = null,
        val cachedDuration: Long? = null,
        val position: Long? = null,
        /** 装源 slot 的 seq; 旧源事件据此丢弃。 */
        val seq: Long? = null,
        /** 仅 onAmplitude: AVPlayer 上报的各声道最大电平值 */
        val amplitude: List<Double>? = null,
    )

    /**
     * 推送一次能量: 取最大声道电平推进自归一化驱动。
     * 上报间隔由系统决定, 时间差按上报时刻实际间隔算 (与派发节奏解耦)。
     */
    private fun onAmplitude(values: List<Double>) {
        val level = values.maxOrNull() ?: return
        val dtMs = energyMark?.elapsedNow()?.inWholeMilliseconds?.toDouble()
            ?: AMPLITUDE_DEFAULT_DT_MS
        energyMark = TimeSource.Monotonic.markNow()
        // 鸿蒙只给整体电平（线性幅度, 量纲待实机确认）: 换算成分贝后进统一响度模型
        val linear = level.coerceAtLeast(0.0)
        val energy = energyMeter.pushLevel(
            dtMs.coerceIn(1.0, AMPLITUDE_MAX_DT_MS),
            AudioEnergyMeter.linearToDb(linear),
        )
        AudioPlayShared.publishLevelOnly(energy)
    }

    private companion object {
        /** 装载 await 兑底超时: 桥既不回 onReady 也不回 onError 时不能永久占住会话的起播 job */
        private const val PREPARE_TIMEOUT_MS = 30_000L

        /** 首个能量上报的时间间隔 (ms): 没有上一次上报时刻时按它估 */
        private const val AMPLITUDE_DEFAULT_DT_MS = 100.0

        /** 能量上报的最大时间间隔 (ms): 上报稀疏时不让平滑系数算出异常值 */
        private const val AMPLITUDE_MAX_DT_MS = 500.0
    }
}

/** [AudioPlayAnalyzeRuleFactory] 的鸿蒙实现: 经 [AnalyzeRuleFactories] 创建 (同 desktop) */
private object OhosAudioPlayAnalyzeRuleFactory : AudioPlayAnalyzeRuleFactory {

    override fun create(
        book: Book,
        bookSource: BookSource,
        chapter: BookChapter,
        coroutineContext: CoroutineContext,
    ): AnalyzeRuleCore {
        return AnalyzeRuleFactories.create(book, bookSource).apply {
            this.coroutineContext = coroutineContext
            setBaseUrl(chapter.url)
            this.chapter = chapter
        }
    }
}

/**
 * 鸿蒙宿主启动早期注册 AudioPlay 平台 provider (对标 registerDesktopAudioPlayProviders)。
 * 须在 AppDbProviders / JsEngines / 网络 provider 注册之后调用。
 * Media 桥已按 playerId 多实例, 与 OhosHttpTtsPlayer (网络朗读) 可同时播放。
 */
fun registerOhosAudioPlayCommanders() {
    AudioPlayCommanders.register(OhosAudioPlayCommander().session)
    LyricPublisher.register(NowPlayingLyricSink)
}
