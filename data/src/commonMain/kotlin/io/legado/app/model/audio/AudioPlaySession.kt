package io.legado.app.model.audio

import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.Status
import io.legado.app.help.coroutine.SingleJobSlot
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.media.SleepTimer
import io.legado.app.help.media.SystemMediaControl
import io.legado.app.help.toast.Toasters
import io.legado.app.model.AudioPlayCommander
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.utils.postEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * 音频播放会话的平台接入面 (四端各一份)。
 *
 * 只放非平台不可的三类东西: 引擎接入 ([controller] / [startPlayback])、宿主生命周期
 * ([onSessionStart] / [onSessionEnd])、平台外观 ([onSessionSync] / [onCoverUrl] / [toast])。
 * 会话状态机本身在 [AudioPlaySession], 四端共用一份。
 */
interface AudioPlaySessionHost {

    /** 底层播放器 (app ExoPlayer / 桌面 mpv / iOS AVPlayer / 鸿蒙 napi AVPlayer)。 */
    val controller: AudioPlayController

    /** 会话作用域 (app 端 Service lifecycleScope, 其余端宿主自建)。 */
    val scope: CoroutineScope

    /** AnalyzeRule 工厂 (封面/歌词规则求值要平台 JS 扩展面)。 */
    val analyzeRuleFactory: AudioPlayAnalyzeRuleFactory

    /** 会话未启动时暂存的定时分钟数 (Android 放 companion, 要跨 Service 寿命)。 */
    var pendingTimerMinute: Int

    /**
     * 解析直链并交给引擎起播; 调用前 [AudioPlaySession] 已置 LOADING 与 playWhenReady。
     *
     * 直链必须经 AnalyzeUrl (拆 `url,{options}` 后缀并取 UA/Referer/Cookie), 之后各端引擎
     * 接法不同: app setMediaItem, 桌面/iOS setSource, 鸿蒙优先流播。
     */
    suspend fun startPlayback(request: AudioPlayRequest)

    /** 起播前放行 (app 申请音频焦点; 其余端恒 true)。 */
    fun onBeforeStart(): Boolean = true

    /** 引擎错误先给平台过一遍, 返回 true 表示已消化 (鸿蒙流播失败回退预下载)。 */
    fun onPlayerErrorIntercept(error: Throwable, attemptId: Long): Boolean = false

    /** attempt 被 stop/替换/终结时退休平台源与回退资源; 默认无平台资源可退休。 */
    fun onRetirePlayback(attemptId: Long) {}

    /** 报错文案 (app 补 PlaybackException 的 errorCode)。 */
    fun playerErrorMessage(error: Throwable): String = "音频播放出错\n${error.message}"

    /** 会话开始 (app 建 MediaSession/注册耳机拔出/载通知封面; 桌面激活 SMTC)。 */
    fun onSessionStart() {}

    /**
     * 会话终结时的平台收尾: 停掉平台侧播放、落播控态、释放音频会话等会话级资源。
     *
     * 宿主级资源 (引擎 / 媒体会话 / 通知) 的释放时机按各端宿主寿命决定: Android 的服务实例
     * 可被平台复用 (寿命长于会话), 释放延后到宿主销毁; 其余三端的会话就是最长寿命边界,
     * 在本回调内释放。
     */
    fun onSessionEnd() {}

    /** 会话终结时按已退休 attempt 释放平台资源; 默认保持 [onSessionEnd] 原路径。 */
    fun onSessionEndForAttempt(attemptId: Long) = onSessionEnd()

    /**
     * 起播失败时的宿主侧收尾: 释放"这次起播"拿到的独占资源 (唤醒锁、音频焦点、音频会话)
     * 并请求宿主退出, 不撤会话级资源。
     *
     * 不撤会话级资源的原因: 起播失败时会话仍存活 (宿主可能因平台取消停止而复用同一实例),
     * 撤了资源就没有补挂点。Android 的服务据此 stopSelf; 其余端没有可停的宿主, 只释放独占资源。
     */
    fun onHostStopRequest() {}

    /** 引擎就绪 (鸿蒙据此撤流播看门狗)。 */
    fun onPlaybackReady() {}

    /** 刷一次平台外观 (app 通知 + MediaSession 播放态; 其余端系统播控卡片)。 */
    fun onSessionSync(positionMs: Long? = null) {}

    /** 当前章节封面 URL 就绪 (app 载通知位图; 其余端刷卡片封面)。 */
    fun onCoverUrl(url: String?) {}

    /** 切章时丢弃封面去重缓存, 强制重载。 */
    fun onResetCoverCache() {}

    fun toast(message: String)
}

/**
 * 音频播放会话状态机 (四端共用一份)。
 *
 * 原先 app 端 `AudioPlayService` / 桌面 `DesktopAudioPlayProvider` /
 * `IosAudioPlayCommander` / `OhosAudioPlayCommander` 各写一份, 字段 (running/pause/
 * playSpeed/url/position/sleepTimer/hasRefreshedOnPlayError) 与命令实现
 * (play/pause/resume/stopPlay/adjustSpeed/adjustProgress/triggerPlay/引擎状态回调)
 * 四份平行, 平台差异只在引擎接法与外观刷新 —— 那两件事收进 [AudioPlaySessionHost]。
 *
 * # 会话寿命
 * 非 Android 端由首个命令惰性开启 ([ensureRunning]), stop 命令终结 ([endSession])。
 * Android 的寿命归 OS: Service.onCreate 调 [ensureRunning], onDestroy 调 [endSession],
 * stop 命令走 `AudioPlayProvidersImpl` → IntentAction.stop → stopSelf, 不经本类。
 *
 * # 章节资源
 * 加载播放直链/封面/歌词与进度上报在 [manager], 本类只负责"拿到直链之后怎么放"。
 */
class AudioPlaySession(private val host: AudioPlaySessionHost) :
    AudioPlayCommander, AudioPlayControllerListener {

    /** 章节资源加载 + 进度上报 (与本会话同寿命)。 */
    private val manager =
        AudioPlayManager(host.controller, host.scope, host.analyzeRuleFactory, this)

    /** 会话是否存活 (对应 app 端 `AudioPlayService.isRun`)。 */
    @Volatile
    var isRunning = false
        private set

    /** 是否暂停 (对应 app 端 `AudioPlayService.pause`)。 */
    @Volatile
    var isPaused = true
        private set

    /**
     * 播放倍速 (对应 app 端 `AudioPlayService.playSpeed`)。
     *
     * 真源在 [AudioPlayShared.playSpeed]: 它跨会话存活 (Android 的会话随 Service 重建),
     * 且歌词发布器要按倍速把"到下一行还有多少歌曲时间"换算成墙上时间。
     */
    val playSpeed: Float get() = AudioPlayShared.playSpeed

    /** 当前交给引擎的直链 (对应 app 端 `AudioPlayService.url`)。 */
    @Volatile
    private var url = ""

    /** 起播/暂停位置, 毫秒 (对应 app 端 `AudioPlayService.position`)。 */
    @Volatile
    private var position = 0

    /**
     * 当前起播任务槽: 新请求抢占旧请求, 停止/终结从同一处取消。
     *
     * 起播可被多个线程发起 (播控中心 / 托盘 / 阅读页 / 引擎回调里的自动续章), 裸 Job 的
     * "取消旧的 + 落新的"是两次写 —— 先后顺序颠倒就会留下无人能取消的活协程, 它照样把
     * 音放出来。
     */
    private val playSlot = SingleJobSlot(host.scope)

    private var sleepTimer: SleepTimer? = null

    /** 剩余定时分钟 (通知标题要显示)。 */
    val timerMinute: Int get() = sleepTimer?.minutes ?: 0

    /**
     * 起播环节领到的加载令牌: 引擎就绪 / 报错时凭它收位。
     *
     * 被更晚的起播取代时凭旧令牌收位落空, 新起播的转圈归它自己收。
     */
    @Volatile
    private var playLoadingToken = 0L

    /** 当前真正交给平台装源的冻结请求; READY 只有 id 相符才可改进度/会话归属。 */
    @Volatile
    private var currentRequest: AudioPlayRequest? = null

    /** 最近一次已退休的 attempt; currentRequest 已空时 endSession 仍按它释放平台旧源。 */
    @Volatile
    private var lastRetiredRequestId = 0L

    /** 播放出错后先静默重试一次再报错; 就绪即复位, 即"每播成功一次给一次机会"。 */
    private var hasRefreshedOnPlayError = false

    init {
        host.controller.listener = this
    }

    // region AudioPlayCommander (命令面, 非 Android 端本类即注册的 commander)

    override val isServiceRunning: Boolean get() = isRunning

    override var pendingTimerMinute: Int
        get() = host.pendingTimerMinute
        set(value) {
            host.pendingTimerMinute = value
        }

    override val positionMs: Int get() = manager.positionMs

    override fun play() {
        host.scope.launch(mainDispatcher) { start() }
    }

    override fun stop() = endSession()

    override fun stopPlay() {
        host.scope.launch(mainDispatcher) { stopPlayInternal() }
    }

    private fun stopPlayInternal() {
        if (!isRunning) return
        playSlot.cancel()
        val retiredId = retireRequest()
        host.onRetirePlayback(retiredId)
        host.controller.stopForAttempt(retiredId)
        manager.cancelProgressJob()
        manager.cancelChapterLoad()
        manager.clearPendingSeek()
        AudioPlayShared.status = Status.STOP
        AudioPlayShared.savePlaybackVariables()
        postEvent(EventBus.AUDIO_STATE, Status.STOP)
        manager.clearLoading()
        // 会话还活着 (切章也走这里), 只更新播放态不撤会话。
        // 刻意不动 isPaused 与听书计时: stopPlay 同时服务同书切章/重载, 计时结算由暂停、终止及
        // 换书/直投路径负责; isPaused 置真则通知会在拉链接那几秒显示"已暂停"
        host.onSessionSync()
    }

    override fun pause() {
        host.scope.launch(mainDispatcher) {
            if (!isRunning) return@launch
            // 引擎暂停调用失败不改会话状态: 暂停意图已落 (isPaused / playWhenReady / 状态事件),
            // 失败只记日志, 不把失败升级成会话终结
            runCatching {
                isPaused = true
                ReadTimeRecorder.end(ReadTimeRecorder.Source.AUDIO)
                manager.cancelProgressJob()
                // 作废在途正文装载: 正文到手即触发起播, 不作废则用户按下暂停后音频会自己放出来
                manager.cancelContentLoad()
                // 在途的起播环节与本环一起收位: 只作废不收位就会一直转圈
                manager.clearLoading()
                position = manager.positionMs
                currentRequest?.let { AudioPlayShared.playPositionChanged(it, position) }
                // 缓冲中按的暂停: 光调 pause() 不落 playWhenReady, 引擎缓冲完会自己起播
                host.controller.playWhenReady = false
                if (host.controller.isPlaying) host.controller.pause()
                AudioPlayShared.status = Status.PAUSE
                postEvent(EventBus.AUDIO_STATE, Status.PAUSE)
                host.onSessionSync()
            }.onFailure {
                AppLog.put("暂停出错\n${it.message}", it)
            }
        }
    }

    override fun resume() {
        host.scope.launch(mainDispatcher) {
            if (!isRunning) return@launch
            val request = currentRequest
            // 恢复失败沿既有宿主停止路径收尾，保留会话。
            runCatching {
                // 先落播放意图再判直链 (顺序对照 app 原版 resume): 暂停作废了在途装载时直链为空,
                // 这条补资源的早退路径经重新装载，待 READY 为在播态后再开始计时
                isPaused = false
                // 直链还没解析过 (会话刚起 / 播完停在末章 / 暂停作废了在途装载): 先补齐资源再起播
                if (request == null || url.isEmpty() || AudioPlayShared.durPlayUrl.isEmpty()) {
                    AudioPlayShared.loadOrUpPlayUrl()
                    return@launch
                }
                if (!AudioPlayShared.isCurrentMedia(request)) return@launch
                host.controller.playWhenReady = true
                if (host.controller.playbackState != AudioPlayController.STATE_READY ||
                    !AudioPlayShared.isReadyMedia(request)
                ) {
                    AudioPlayShared.status = Status.LOADING
                    postEvent(EventBus.AUDIO_STATE, Status.LOADING)
                    host.onSessionSync()
                    return@launch
                }
                if (!host.controller.isPlaying) host.controller.play()
                manager.upPlayProgress(request)
                AudioPlayShared.status = Status.PLAY
                postEvent(EventBus.AUDIO_STATE, Status.PLAY)
                startAudioTiming(request)
                host.onSessionSync()
            }.onFailure {
                AppLog.put("恢复播放出错\n${it.message}", it)
                request?.let { failed -> abortPlayback(failed) }
            }
        }
    }

    override fun adjustSpeed(adjust: Float) {
        host.scope.launch(mainDispatcher) {
            if (!isRunning) return@launch
            // 引擎变速调用失败不改会话状态: 倍速已落共享值, 失败只记日志
            runCatching {
                // 写入处会夹到可设区间, 之后一律回读真源 —— 引擎拿不到无效倍速
                AudioPlayShared.playSpeed = adjust
                host.controller.setPlaybackSpeed(playSpeed)
                postEvent(EventBus.AUDIO_SPEED, playSpeed)
                host.onSessionSync()
            }.onFailure {
                AppLog.put("调整倍速出错\n${it.message}", it)
            }
        }
    }

    override fun adjustProgress(position: Int) {
        host.scope.launch(mainDispatcher) {
            AudioPlayShared.cancelProgressSync()
            if (!isRunning || currentRequest?.let(AudioPlayShared::isCurrentMedia) != true) return@launch
            this@AudioPlaySession.position = position
            host.controller.seekTo(position.toLong())
            postEvent(EventBus.AUDIO_PROGRESS, position)
            // 引擎 seek 是异步的, 告知位置真源目标值: 确认前歌词与进度都按新位置算
            manager.onSeekTo(position)
            host.onSessionSync(positionMs = position.toLong())
        }
    }

    override fun setTimer(minute: Int) {
        host.scope.launch(mainDispatcher) {
            if (!isRunning) return@launch
            sleepTimer?.set(minute)
        }
    }

    override fun addTimer() {
        host.scope.launch(mainDispatcher) {
            ensureRunning()
            sleepTimer?.add()
        }
    }

    override fun loadPlayUrl() {
        host.scope.launch(mainDispatcher) {
            ensureRunning()
            if (AudioPlayShared.takePlayback(this@AudioPlaySession)) {
                manager.loadPlayUrl()
            } else {
                // 起播异常释放绑定并清掉直链后, 显式重播先按当前目标接回绑定再装载
                playSlot.restart { runTriggerPlay(null) }
            }
        }
    }

    // endregion

    // region 会话寿命

    /**
     * 会话开始 (对应 app 端 `AudioPlayService.onCreate`)。幂等。
     *
     * Android 由 Service.onCreate 显式调用, 其余端由首个命令惰性触发。
     */
    fun ensureRunning() {
        if (isRunning) return
        isRunning = true
        isPaused = true
        hasRefreshedOnPlayError = false
        // 对外歌词发布 (车载/状态栏) 与会话同寿命。绑在这里而不是 manager 构造里: 非 Android 端
        // manager 只造一次, 停播 detach 后就再也不会重绑
        LyricPublisher.attach(host.scope) { manager.positionMs }
        sleepTimer = SleepTimer(
            scope = host.scope,
            postMinute = { postEvent(EventBus.AUDIO_DS, it) },
            isPaused = { isPaused },
            onTimeout = { AudioPlayShared.stop() },
            onTick = { host.onSessionSync() },
        )
        host.onSessionStart()
        val pending = host.pendingTimerMinute
        if (pending > 0) {
            host.pendingTimerMinute = 0
            sleepTimer?.set(pending)
        } else {
            postEvent(EventBus.AUDIO_DS, 0)
            host.onSessionSync()
        }
    }

    /**
     * 会话终结 (对应 app 端 `AudioPlayService.onDestroy`)。幂等。
     *
     * [isRunning] 先落: 会话寿命的消费方 (桌面托盘显隐 / thumbbar / 播控卡片归属) 都在
     * AUDIO_STATE 事件里回读它, 迟置会有窗口读成"还活着"。引擎位置也必须在
     * [AudioPlaySessionHost.onSessionEnd] 释放引擎之前读完, 否则落库进度不准。
     */
    fun endSession() {
        if (host.scope.isActive) {
            host.scope.launch(mainDispatcher) { endSessionInternal() }
        } else {
            // Android onDestroy 在 super.onDestroy() 后才调本函数: lifecycleScope 已取消,
            // 此处发生在主线程, 同步执行会话收尾。
            endSessionInternal()
        }
    }

    private fun endSessionInternal() {
        if (!isRunning) return
        isRunning = false
        playSlot.cancel()
        val request = currentRequest
        if (request != null) AudioPlayShared.saveFinalPosition(request, manager.positionMs)
        val retiredId = retireRequest().takeIf { it != 0L } ?: lastRetiredRequestId
        host.onRetirePlayback(retiredId)
        sleepTimer?.cancel()
        sleepTimer = null
        ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.AUDIO)
        AudioPlayShared.releasePlayback(this)
        manager.cancelProgressJob()
        manager.cancelChapterLoad()
        manager.clearPendingSeek()
        LyricPublisher.detach()
        // 会话真正终结: 浮窗开关回到默认关 (切章/暂停走 stopPlay/pause, 不到这里)
        AudioLyricOverlay.resetSession()
        url = ""
        isPaused = true
        if (retiredId == 0L) {
            host.onSessionEnd()
        } else {
            host.onSessionEndForAttempt(retiredId)
        }
        AudioPlayShared.status = Status.STOP
        postEvent(EventBus.AUDIO_STATE, Status.STOP)
        manager.clearLoading()
    }

    // endregion

    // region 起播

    /** 以完整请求中的书启动听书计时; 直投请求无书不记录。 */
    private fun startAudioTiming(request: AudioPlayRequest) {
        request.book?.let { ReadTimeRecorder.start(ReadTimeRecorder.Source.AUDIO, it.name) }
    }

    private fun start(request: AudioPlayRequest? = null) {
        if (request == null) {
            ensureRunning()
            val idle = host.controller.playbackState == AudioPlayController.STATE_IDLE
            val repeated = !idle && run {
                val current = currentRequest ?: return@run false
                val targetUrl = AudioPlayShared.durPlayUrl
                targetUrl.isNotEmpty() && current.url == targetUrl &&
                    AudioPlayShared.isCurrentMedia(current) &&
                    AudioPlayShared.status != Status.STOP
            }
            // 同目标重复播放判断在抢占任务槽前完成; 显式切章/重播 (含重播同章) 不受影响
            if (repeated) return
        } else if (!isRunning || !AudioPlayShared.isCurrentMedia(request)) return
        playSlot.restart { runTriggerPlay(request) }
    }

    internal fun stopFailedPlayback(valid: () -> Boolean): Boolean {
        if (!isRunning || !valid()) return false
        isPaused = true
        ReadTimeRecorder.end(ReadTimeRecorder.Source.AUDIO)
        AudioPlayShared.savePlaybackVariables()
        val retiredId = retireRequest()
        manager.clearPendingSeek()
        manager.clearLoading()
        AudioPlayShared.status = Status.STOP
        postEvent(EventBus.AUDIO_STATE, Status.STOP)
        playSlot.cancel()
        manager.detachFailedPlayback()
        if (retiredId != 0L) {
            host.onRetirePlayback(retiredId)
            host.controller.stopForAttempt(retiredId)
        }
        host.onSessionSync()
        return true
    }

    /** 清掉当前请求失败起播的直链并请求宿主停止；过期失败不修改现行播放。 */
    internal fun abortPlayback(request: AudioPlayRequest) {
        if (!isRunning || currentRequest !== request || !AudioPlayShared.isCurrentMedia(request)) return
        url = ""
        hasRefreshedOnPlayError = false
        isPaused = true
        ReadTimeRecorder.end(ReadTimeRecorder.Source.AUDIO)
        AudioPlayShared.savePlaybackVariables()
        val retiredId = retireRequest()
        manager.clearPendingSeek()
        manager.clearLoading()
        AudioPlayShared.status = Status.STOP
        postEvent(EventBus.AUDIO_STATE, Status.STOP)
        AudioPlayShared.releasePlayback(this)
        host.onSessionSync()
        host.onHostStopRequest()
        playSlot.cancel()
        manager.detachFailedPlayback()
        if (retiredId != 0L) {
            host.onRetirePlayback(retiredId)
            host.controller.stopForAttempt(retiredId)
        }
    }

    /** 鸿蒙回退下载沿用原 attempt，先解析为相应请求再走同一失败入口。 */
    internal fun abortPlayback(attemptId: Long) {
        val request = currentRequest?.takeIf { it.id == attemptId } ?: return
        abortPlayback(request)
    }

    private fun retireRequest(): Long {
        val request = currentRequest ?: return 0L
        currentRequest = null
        lastRetiredRequestId = request.id
        AudioPlayShared.retireMedia(request)
        return request.id
    }

    /**
     * [triggerPlay] 的异常收尾。
     *
     * 直链解析要走书源 `<js>` 求值与网络, 必抛; 对照 app 原版 `play().onError → stopSelf()`,
     * 起播链路失败只停播放并请求宿主停止, 会话不终结。
     */
    private suspend fun runTriggerPlay(request: AudioPlayRequest?) {
        var selected: AudioPlayRequest? = null
        runCatching { triggerPlay(request) { selected = it } }.onFailure {
            if (it is CancellationException) throw it
            AppLog.put("播放出错\n${it.message}", it)
            host.toast("$url ${it.message}")
            selected?.let { failed -> abortPlayback(failed) }
        }
    }

    private suspend fun triggerPlay(resolved: AudioPlayRequest?, onSelected: (AudioPlayRequest) -> Unit) {
        if (resolved == null && !AudioPlayShared.ensurePlaybackBinding()) return
        if (!isRunning || !AudioPlayShared.takePlayback(this)) return
        val input = resolved ?: AudioPlayShared.playRequest()
        if (!isRunning || !AudioPlayShared.isCurrentMedia(input)) return
        if (input.url != AudioPlayShared.durPlayUrl) return
        val request = input
        onSelected(request)
        if (request.url.isEmpty()) {
            manager.loadPlayUrl()
            return
        }
        val retiredId = retireRequest()
        host.onRetirePlayback(retiredId)
        host.controller.stopForAttempt(retiredId)
        manager.cancelProgressJob()
        if (!isRunning || !AudioPlayShared.isCurrentMedia(request) ||
            request.url != AudioPlayShared.durPlayUrl || !AudioPlayShared.takePlayback(this)
        ) return
        currentRequest = request
        isPaused = false
        position = request.positionMs
        url = request.url
        AudioPlayShared.status = Status.LOADING
        host.onCoverUrl(AudioPlayShared.durCoverUrl)
        postEvent(EventBus.AUDIO_STATE, Status.LOADING)
        // 本起播环节领走加载态: 被更晚的起播取代时旧令牌收位落空 (见 playLoadingToken)
        val loading = manager.beginLoading()
        playLoadingToken = loading
        host.controller.playWhenReady = true
        if (!host.onBeforeStart()) {
            // 焦点拒绝发生在完整 prepare 前；保留 URL/位置，resume 必须重新走 triggerPlay。
            retireRequest()
            host.onRetirePlayback(request.id)
            host.controller.playWhenReady = false
            host.controller.stopForAttempt(request.id)
            url = ""
            isPaused = true
            AudioPlayShared.status = Status.PAUSE
            postEvent(EventBus.AUDIO_STATE, Status.PAUSE)
            manager.endLoading(loading)
            host.onSessionSync(positionMs = position.toLong())
            return
        }
        // 起播位置也是一次 seek: 非 Android 端引擎要等 prepare 就绪才应用它, 先告知位置真源目标值,
        // 并传给外观同步, 避免首次播控同步读到旧进度
        manager.onSeekTo(position)
        host.onSessionSync(positionMs = position.toLong())
        // await 装载完成: 装载的所有权在本起播 job 上, 会话终结/换章时随之取消,
        // 引擎不会留下"无人认领但仍在出声"的装载 (见 DesktopAudioPlayController.prepare 注释)
        host.startPlayback(request)
    }

    // endregion

    // region AudioPlayControllerListener (引擎状态回调)

    /**
     * 会话已终结时丢弃引擎回调。
     *
     * 引擎回调可能晚于 [endSession] 到达 (引擎自己的线程/队列上还排着回调)。这种回调若放行,
     * 轻则把共享播放状态写成 PLAY 让界面以为还在播 (界面据此跳过重新起播, 表现为"控制不了"),
     * 重则经 [AudioPlayManager.refreshChapter] / `next()` 重新拉流, 把已经终结的会话复活并
     * 再次出声。故终结后一律不再处理。
     */
    private fun handleEngineCallback(block: () -> Unit) {
        if (!isRunning) return
        block()
    }

    override fun onPlaybackEnded(attemptId: Long) {
        host.scope.launch(mainDispatcher) {
            handleEngineCallback {
                val request = currentRequest ?: return@handleEngineCallback
                if (request.id != attemptId) return@handleEngineCallback
                manager.cancelProgressJob()
                manager.clearPendingSeek()
                if (!AudioPlayShared.playPositionChanged(request, host.controller.duration.toInt())) return@handleEngineCallback
                if (!AudioPlayShared.next(request)) {
                    // 目录末尾播完: 位置归零 = 重播本章。留着末位会让下次起播 seek 到末尾后
                    // 立刻结束 (表现为按播放没反应、多闪一次加载态)
                    position = 0
                    if (!AudioPlayShared.playPositionChanged(request, 0)) return@handleEngineCallback
                    AudioPlayShared.saveFinalPosition(request, 0)
                    isPaused = true
                    ReadTimeRecorder.end(ReadTimeRecorder.Source.AUDIO)
                    stopPlayInternal()
                }
            }
        }
    }

    /**
     * 平台当前装源真实就绪: 只有仍在有效 attempt 时才接纳/解除 detach/推进进度。
     * 超时/即时返回都不退休 currentRequest, 所以正确迟到的 READY 仍会走到这里。
     */
    override fun onPlaybackReady(attemptId: Long) {
        host.scope.launch(mainDispatcher) {
            handleEngineCallback {
                val request = currentRequest ?: return@handleEngineCallback
                if (request.id != attemptId) return@handleEngineCallback
                val position = manager.positionMs
                val duration = host.controller.duration
                val state = if (host.controller.playWhenReady) Status.PLAY else Status.PAUSE
                if (!AudioPlayShared.onSessionReady(request, position, duration, state) { currentRequest === request }) {
                    return@handleEngineCallback
                }
                hasRefreshedOnPlayError = false
                host.onPlaybackReady()
                manager.endLoading(playLoadingToken)
                // 倍速重设: AVPlayer 的 play() 会把 rate 打回 1, mpv 换引擎实例后也回 1x
                host.controller.setPlaybackSpeed(playSpeed)
                postEvent(EventBus.AUDIO_SPEED, playSpeed)
                postEvent(EventBus.AUDIO_STATE, state)
                manager.upPlayProgress(request)
                host.onSessionSync()
            }
        }
    }

    override fun onPlaybackError(attemptId: Long, error: Throwable) {
        host.scope.launch(mainDispatcher) {
            handleEngineCallback {
                val request = currentRequest ?: return@handleEngineCallback
                if (request.id != attemptId || !AudioPlayShared.isCurrentMedia(request)) return@handleEngineCallback
                if (host.onPlayerErrorIntercept(error, attemptId)) return@handleEngineCallback
                if (!hasRefreshedOnPlayError && AudioPlayShared.directUrl == null) {
                    // 首错静默: 直链多半过期了, 清掉 resourceUrl 重新解析一次
                    // (直投没有章节可重新解析, 不吞首错, 直接走下面的真实报错)
                    hasRefreshedOnPlayError = true
                    manager.cancelProgressJob()
                    manager.refreshChapter(request)
                    return@handleEngineCallback
                }
                if (!stopFailedPlayback { currentRequest === request && AudioPlayShared.isCurrentMedia(request) }) {
                    return@handleEngineCallback
                }
                val message = host.playerErrorMessage(error)
                AppLog.put(message, error)
                host.toast(message)
            }
        }
    }

    // endregion

    // region AudioPlayManager 回调 (章节资源加载的会话侧动作)

    /** 起播沿用资源提交时的书、章和实际直链。 */
    internal fun onTriggerPlay(request: AudioPlayRequest) = start(request)

    internal fun onLoadCover(url: String?) = host.onCoverUrl(url)

    internal fun onResetCoverCache() = host.onResetCoverCache()

    // endregion
}

/**
 * 走系统播控卡片的宿主基类 (iOS / 鸿蒙 / 桌面共用)。
 *
 * 这三端都只有一张卡片, "刷平台外观"就是刷卡片, 三份实现原本逐字相同。Android 不用本类:
 * 它有独立的 MediaSession + 前台通知, 外观刷新语义不同。
 *
 * [session] 惰性创建: 宿主的引擎/作用域字段要先初始化完, 会话构造时才读得到。
 */
abstract class NowPlayingSessionHost : AudioPlaySessionHost {

    /** 注册进 [io.legado.app.model.AudioPlayCommanders] 的命令面。 */
    val session by lazy { AudioPlaySession(this) }

    override fun onSessionSync(positionMs: Long?) =
        SystemMediaControl.syncAudio(positionMs, session.playSpeed)

    /** 书源 musicCover 规则算出的当前章节封面, 刷进播控卡片。 */
    override fun onCoverUrl(url: String?) =
        SystemMediaControl.syncAudio(playbackRate = session.playSpeed, coverUrl = url)

    override fun toast(message: String) {
        // 卸载/未注册提示通道时不能把异常抛回引擎回调; 提示发不出去也要落日志
        runCatching { Toasters.get().toast(message) }
            .onFailure { AppLog.put("音频播放提示失败\n${it.message}", it) }
    }
}
