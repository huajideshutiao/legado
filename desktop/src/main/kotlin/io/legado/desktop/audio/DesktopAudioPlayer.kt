package io.legado.desktop.audio

import io.legado.app.constant.AppLog
import io.legado.app.utils.ignoreError
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.audio.AudioEnergyMeter
import io.legado.app.model.audio.AudioPlayController
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.desktop.media.DesktopMediaRuntime
import io.legado.desktop.media.bufferedEndPositionMsOrZero
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.PlaybackEvent
import org.openani.mediamp.PlayerState
import org.openani.mediamp.errorOrNull
import org.openani.mediamp.features.PlaybackSpeed
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.UriMediaData
import kotlin.concurrent.Volatile

/**
 * 桌面端音频播放器 (mediamp-mpv 引擎, mpv 内核 = FFmpeg 全格式)。
 *
 * 对应 app 端 [io.legado.app.service.AudioPlayService] 的 ExoPlayer 部分。
 * 自 mediamp-mpv 迁移后不再用 jlayer (仅 MP3 + 自研进度/结束检测), 改为复用桌面
 * 视频端同一套 open-ani/mediamp + mpv 后端:
 * - 格式: FFmpeg 全格式 (MP3/M4A/AAC/FLAC/WAV/OGG/OPUS 等), 不再局限 MP3
 * - 结束检测: mpv 原生 eof-reached → MediaStatus.Ended (根治 jlayer play()
 *   返回值语义反噬导致的"播完不切下一首")
 * - 时长/进度: mpv time-pos/duration 属性 (精确, 不再墙钟估算)
 * - seek: mpv 原生 seek absolute+exact (无需重新下载跳帧)
 * - 倍速: mpv speed 属性 (保音高, 不再 Sonic PCM 层变速)
 * - 防盗链: UriMediaData headers → mpv user-agent/referrer/http-header-fields
 *
 * # 线程模型
 * - mediamp 播放控制 (play/pause/seekTo/stopPlayback/close) 契约要求主线程 (本端 = AWT EDT),
 *   统一经 [controlScope] (Dispatchers.Main) 串行派发
 * - 状态 (playing/duration/position) 由 StateFlow 采集缓存为 volatile 字段, 任意线程读
 *
 * # 装载所有权 (会话内联)
 * [prepare] 是挂起函数, 在**调用方协程**里 await 装载完成 —— 装载不再挂到播放器自己的
 * 作用域上。这样会话的起播 job 被取消时, 装载随之取消, mediamp 的 setMediaData 取消路径
 * 会把播放器收回 Idle 并释放媒体 (AbstractMediampPlayer.abortSetMediaData), 不会留下
 * "无人认领但仍在出声"的装载。
 *
 * 播放态与生命周期一律直读 mediamp 的 [MediampPlayer.state] (单一真源), 本类不另存
 * prepared/loaded/playing 之类的镜像标志 —— 镜像标志会与引擎真实状态漂移, 而
 * mediamp 的状态机已保证: Idle 上的 play() 是 no-op、stopPlayback() 把状态收回 Idle。
 */
class DesktopAudioPlayer {

    /** 播放事件回调, 由 [DesktopAudioPlayProvider] 注册接收 */
    interface Listener {
        /**
         * 装载完成, 可以开始 play; [durationMs] 为总时长, -1 表示未知 (流式可能后到)。
         * [loadGeneration]/[attemptId] 是本次真实装载的捕获身份, 不由回调点读取当前 round。
         */
        fun onReady(durationMs: Long, loadGeneration: Long, attemptId: Long) {}

        /** 流自然播放完毕 (对应 ExoPlayer STATE_ENDED / mpv eof-reached); [attemptId] 为真实来源。 */
        fun onEndOfMedia(attemptId: Long) {}

        /** 播放出错; [attemptId] 为真实来源装载的身份。 */
        fun onError(message: String?, attemptId: Long) {}
    }

    // ===== 状态字段 (volatile 供跨线程读) =====

    @Volatile private var url: String? = null
    @Volatile private var headers: Map<String, String> = emptyMap()
    @Volatile private var listenerField: Listener? = null

    /** 当前真实装载的媒体对象与逻辑 attempt 同一份发布, 终止事件据此定位来源。 */
    @Volatile private var sourceIdentity: SourceIdentity? = null

    private data class SourceIdentity(val data: MediaData, val attemptId: Long)

    @Volatile private var released: Boolean = false

    /** 播放速率 (resume 时重设; mpv speed 属性跨会话保留, 这里兜底记录) */
    @Volatile
    private var speed: Float = 1f

    /** 总时长 (mpv duration 属性缓存; -1 未知) */
    @Volatile
    private var durationMs: Long = -1L

    /** mpv time-pos 缓存 (供任意线程读) */
    @Volatile
    private var currentPositionMs: Long = 0L

    // ===== 引擎 =====

    /** mediamp 底层播放器 (ServiceLoader 经 mediamp-mpv 解析; 首次 prepare 惰性创建) */
    @Volatile
    private var engine: MediampPlayer? = null

    /** 引擎创建失败原因 (惰性创建失败后不再重试, 直接 onError) */
    @Volatile
    private var engineError: String? = null

    /** 上一次失败是否仅因媒体播放组件未安装 (下载完成后要能重新起播, 不能当粘性错误留着) */
    private var runtimePending = false

    /** 播放器滤镜里没有 astats 时置位: 每个播放器实例只探一次, 避免每章重复失败与日志噪音 */
    @Volatile
    private var energyMeterUnavailable = false

    /** 能量轮询协程是否已启动 (滤镜可用时启动一次, 跨会话复用) */
    private var energyPolling = false

    private val engineLock = Any()

    /** mediamp 播放控制必须走 UI 线程 (mediamp 契约), 统一在此串行派发 */
    private val controlScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** 关闭协程 (独立 scope: release 后 controlScope 已取消, close 需要自己的调度器) */
    private val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ===== 公开属性 =====

    val isPlaying: Boolean
        get() = engine?.state?.value?.isPlaying == true

    /**
     * 播放生命周期状态 (映射 mediamp [MediaStatus], 供 [io.legado.app.model.audio.AudioPlayController.playbackState] 直读)。
     *
     * 单一真源: 本类不另存 prepared/loaded/playing 之类的镜像标志 —— 镜像会与引擎真实状态
     * 漂移 (实测: 已取消的装载会让镜像永久停在 BUFFERING, 而引擎早已回 Idle)。
     */
    val playbackState: Int
        get() = when (val status = engine?.state?.value?.mediaStatus) {
            null,
            MediaStatus.Idle,
            MediaStatus.Released,
            is MediaStatus.Error -> AudioPlayController.STATE_IDLE

            MediaStatus.Opening -> AudioPlayController.STATE_BUFFERING
            MediaStatus.Ready -> AudioPlayController.STATE_READY
            MediaStatus.Ended -> AudioPlayController.STATE_ENDED
        }

    val duration: Long
        get() = durationMs

    val currentPosition: Long
        get() = currentPositionMs

    /**
     * 已缓冲到的时间点 ms (进度条缓冲层用); 取不到给 0。
     *
     * 读 mpv `demuxer-cache-time` = 解复用缓存里最后一帧的时间戳。不用 mediamp 的
     * [org.openani.mediamp.features.Buffering.bufferedPercentage]: 它取自
     * `cache-buffering-state` (起播缓冲进度, 缓冲完成后恒 100), 折算成时长就是一条
     * 永远铺满的假缓冲条。经公开的 [MediampPlayer.impl] 取句柄 (mediamp 的 `handle`
     * 字段是 internal); released 后不取, MPVHandle 已 close, 取指针会抛异常。
     */
    val bufferedPosition: Long
        get() {
            if (released) return 0L
            val mpv = engine?.impl as? MPVHandle ?: return 0L
            return mpv.bufferedEndPositionMsOrZero()
        }

    var listener: Listener?
        get() = listenerField
        set(value) {
            listenerField = value
        }

    // ===== 控制方法 =====

    /**
     * 设置播放源 (URL + headers)。切换源前会清空上一次会话。
     * 不立即拉流, 等待 [prepare] 触发。
     */
    fun setUrl(url: String, headers: Map<String, String>) {
        if (released) return
        this.url = url
        this.headers = headers
        durationMs = -1L
        currentPositionMs = 0L
        val engine = engineOrNull()
        if (engine != null) {
            enqueueCommand { engine.stopPlayback() }
        }
    }

    /** 已下发到 [controlScope] 的最后一个引擎命令 (装载前要等它落定, 见 [prepare])。 */
    @Volatile
    private var lastCommandJob: Job? = null

    /** 把引擎命令排到 [controlScope] (mediamp 要求主线程) 并记账。 */
    private fun enqueueCommand(block: suspend () -> Unit): Job =
        controlScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("音频引擎命令失败: ${e.message}", e, tag = "音频播放")
            }
        }.also { lastCommandJob = it }

    /**
     * 装载播放源 (mediamp setMediaData → Ready), 完成后回调 [Listener.onReady]。
     *
     * 挂起直到装载落定, 且随调用方协程取消 —— 这是"会话终结即终止装载"的唯一入口
     * (mediamp 的取消路径会把播放器收回 Idle 并释放媒体, 见类注释)。
     *
     * 装载前先等已排队的引擎命令落定: 那些命令走 [controlScope] (EDT), 而 setMediaData
     * 可从任意线程调 (mediamp 契约), 不等就会与刚下发的 stopPlayback 竞态 —— 后者晚到会
     * 把本次装载当作"被更新的一次调用顶掉"而中止 (MediaLoadCancellationException),
     * 表现为点播放没反应。
     *
     * [playWhenReady] 与 [startPositionMs] 一并交给 mediamp 的开源契约, 由它在 loadfile
     * 时原生应用 (mediamp spec §3: 起播位置属于"打开"本身, 不是一次 seek); 本类不另存待应用位置。
     */
    suspend fun prepare(
        playWhenReady: Boolean,
        startPositionMs: Long,
        loadGeneration: Long,
        attemptId: Long,
    ) {
        if (released) return
        val theUrl = url ?: run {
            listener?.onError("no url set", attemptId)
            return
        }
        val data = UriMediaData(theUrl, headers)
        val engine = ensureEngine() ?: run {
            listener?.onError(engineError, attemptId)
            return
        }
        lastCommandJob?.join()
        if (released) return
        clearEnergyFilter(engine)
        try {
            engine.setMediaData(
                data = data,
                playWhenReady = playWhenReady,
                startPositionMillis = startPositionMs.coerceAtLeast(0),
            )
        } catch (e: CancellationException) {
            // 装载被取消 (换章/停播/会话终结): 由新流程或终结路径接管, 不报错
            throw e
        } catch (e: Throwable) {
            if (!released) listener?.onError("prepare failed: ${e.message}", attemptId)
            return
        }
        if (released) return
        // 装载成功后才发布新身份: 装载在途时 A 的迟到 Error 仍归 A (mediamp 已使被顶掉的
        // session 失效, 不会产生新的 A Error 状态); B 的打开失败走上面的异常回调, 不冒充 A。
        sourceIdentity = SourceIdentity(data, attemptId)
        currentCoroutineContext().ensureActive()
        attachEnergyMeter(engine)
        // 带回本轮 capture; 旧一轮即使晚到 onReady 也不能冒认新 round。
        listener?.onReady(durationMs, loadGeneration, attemptId)
    }

    /**
     * 下发播放/暂停意图 (Media3 `playWhenReady` 语义)。
     *
     * 与 [play]/[pause] 的区别: 本方法只在引擎已存在时下发, 不创建引擎 —— 意图可能在任何
     * 时候被设 (如会话起播前置真), 而创建引擎会带来"按需下载媒体组件"的副作用。
     * 引擎尚未创建时无需下发: [prepare] 会把当时的意图一并交给 mediamp 的开源契约。
     *
     * 必须真的下发而不能只存字段: mediamp 在 Opening 期收到 pause() 会把本次打开的
     * 起播意图改成 false, 从而"缓冲中按的暂停"在就绪后仍然有效 (只存字段则 mpv 会按
     * 打开时给的意图直接出声, 界面却显示已暂停)。
     */
    fun setPlayIntent(play: Boolean) {
        if (released) return
        val engine = engine ?: return
        enqueueCommand { if (play) engine.play() else engine.pause() }
    }

    /**
     * 开始播放。
     *
     * 直接转发给引擎: mediamp 的 play() 自带完整语义 (Opening 期更新本次打开的起播意图,
     * Ready 期真正起播, Ended 期从头重放, Idle/Error/Released 上是 no-op), 本类不另造
     * "已就绪才允许" 的门 —— 那会堵住"缓冲期按过暂停再恢复" 的路径。
     */
    fun play() {
        if (released) return
        val engine = engineOrNull() ?: return
        enqueueCommand { engine.play() }
    }

    /** 暂停播放。对应 app 端 ExoPlayer.pause()。 */
    fun pause() {
        if (released) return
        val engine = engineOrNull() ?: return
        enqueueCommand { engine.pause() }
    }

    /** 停止播放 (保留 url, 可重新 setUrl+prepare)。对应 app 端 ExoPlayer.stop()。 */
    fun stop() {
        if (released) return
        val engine = engineOrNull() ?: return
        AudioPlayShared.publishLevelOnly(0f)
        // mediamp 的 stopPlayback 会把在途装载一并中止并回到 Idle, 不需要额外的作废标志
        enqueueCommand { engine.stopPlayback() }
    }

    /**
     * 跳转到指定位置 (毫秒)。对应 app 端 ExoPlayer.seekTo()。
     *
     * 不做"未就绪就先存着"的镜像: mediamp 自己在各生命周期上的语义是完备的 ——
     * Opening 期调 seekTo 会改写本次打开的起播位置, Ready/Ended 才真正下发 seek,
     * 其余状态 (Idle/Error/Released) 是 no-op。
     */
    fun seekTo(positionMs: Long) {
        if (released) return
        val engine = engineOrNull() ?: return
        val target = positionMs.coerceAtLeast(0)
        enqueueCommand { engine.seekTo(target) }
    }

    /** 设置播放速率 (mpv speed 属性, 保音高)。对应 app 端 ExoPlayer.setPlaybackParameters。 */
    fun setSpeed(rate: Float) {
        // 对齐 app 端倍速滑杆 (0..30 → 0.0x..3.0x); 下限避免 mpv 异常
        speed = rate.coerceIn(MIN_SPEED, MAX_SPEED)
        val engine = engineOrNull() ?: return
        enqueueCommand { applySpeed(engine) }
    }

    /** 释放所有资源 (mediamp close 必须 UI 线程, 经 closeScope 派发)。幂等。 */
    fun release() {
        sourceIdentity = null
        released = true
        engine?.let { e ->
            closeScope.launch { ignoreError { e.close() } }
        }
        controlScope.cancel()
    }

    // ===== 内部辅助 =====

    /** 惰性创建 mediamp 引擎; 失败一次后不再重试, 返回 null 并置 [engineError] */
    private fun ensureEngine(): MediampPlayer? = synchronized(engineLock) {
        engine?.let { return it }
        // 媒体组件未装不算"引擎失败": 下完还要能直接播, 所以走可清的临时态而不是粘性的 engineError
        if (runtimePending && DesktopMediaRuntime.isReady()) {
            runtimePending = false
            engineError = null
        }
        engineError?.let { return null }
        if (!DesktopMediaRuntime.ensureReady()) {
            runtimePending = true
            engineError = syncGetString("media_runtime_not_installed")
            AppLog.put("音频播放: 媒体播放组件未就绪, 已转按需下载", tag = "媒体组件")
            return null
        }
        return try {
            MediampPlayer(Unit, controlScope.coroutineContext).also {
                engine = it
                startStateCollectors(it)
            }
        } catch (e: Throwable) {
            engineError = "mediamp 初始化失败: ${e.message}"
            null
        }
    }

    private fun engineOrNull(): MediampPlayer? {
        engine?.let { return it }
        if (engineError != null) return null
        return ensureEngine()
    }

    /**
     * 状态采集: state (PlayerState v2)/currentPositionMillis/mediaProperties → 缓存字段。
     *
     * 订阅先于任何命令下发 (构造时即起), 因为 mediamp 的 events 没有重放 (其 KDoc 要求
     * "在发命令前订阅")。
     */
    private fun startStateCollectors(engine: MediampPlayer) {
        controlScope.launch {
            engine.state.collect { onStateChanged(it) }
        }
        controlScope.launch {
            engine.currentPositionMillis.collect { currentPositionMs = it }
        }
        controlScope.launch {
            engine.mediaProperties.collect { p ->
                val duration = p?.durationMillis
                if (duration != null && duration > 0) durationMs = duration
            }
        }
        // 自然播完取 events 的边沿: state 是合并态, 慢收集者可能看不到 Ended 那一帧
        // (mediamp 的 events KDoc 明确要求"推进会话"的反应走 events)
        controlScope.launch {
            engine.events.collect { event ->
                if (event is PlaybackEvent.MediaEnded && !released) {
                    val current = sourceIdentity
                    if (current != null && current.data === event.mediaData) {
                        listener?.onEndOfMedia(current.attemptId)
                    }
                }
            }
        }
    }

    /**
     * v2 状态模型 (PlayerState/MediaStatus, 替代废弃的 PlaybackState):
     * - Ready: 播放态直读引擎 (state.isPlaying), 本类不再镜像 playing 字段
     * - Ended: 自然播完由 events 的 MediaEnded 上报 (见 [startStateCollectors])
     * - Error: 致命错误 (等价旧 ERROR), 原因经 errorOrNull 携带
     */
    private fun onStateChanged(state: PlayerState) {
        if (state.mediaStatus is MediaStatus.Error && !released) {
            // mediamp 的 Error 状态来自当前已成功安装的 session (被 setMediaData 顶掉的旧
            // session 已失效, 其 Fact.Error 不会再提交 Error 状态)。sourceIdentity 只在
            // 装载成功后才换成新的, 所以 A 在 B opening 期间的迟到 Error 仍归 A, 由 controller
            // 的 round 身份丢弃; B 自己的打开失败走 prepare 的异常回调。
            val attemptId = sourceIdentity?.attemptId ?: return
            listener?.onError(state.errorOrNull?.message ?: "play error", attemptId)
        }
    }

    /**
     * 装载前摘掉分析滤镜, 保证带进装载的滤镜列表里没有未经校验的分析滤镜。
     *
     * mpv 的 `af` 命令只在音频链已配置时才能校验滤镜能否创建; 链不存在时命令直接报成功,
     * 滤镜只被写进 `af` 配置 (mpv 手册 input.rst 对该行为的说明: 命令在链配置前执行时
     * 无法执行这项校验, 创建链时会失败)。这样的滤镜会随配置进入下一次装载, 让装载时的链
     * 初始化失败并摘掉整条音轨 (NOTHING_TO_PLAY)。
     */
    private suspend fun clearEnergyFilter(engine: MediampPlayer) {
        withContext(Dispatchers.Main) {
            if (released) return@withContext
            val mpv = engine.impl as? MPVHandle ?: return@withContext
            if (mpv.getPropertyString("af")?.contains(ENERGY_FULL_LABEL) != true) return@withContext
            mpv.command("af", "remove", "@$ENERGY_FULL_LABEL")
        }
    }

    /**
     * 音频能量采集: libmpv 没有 PCM 回调, 只能把 `astats` 滤镜挂进音频链,
     * 再读滤镜发布的逐帧元数据 (mpv 手册的 `af-metadata/<filter-label>` 属性)。
     *
     * 挂载时机受 mpv 约束: `af add` 只有在音频链已配置时才会真正创建滤镜并回报失败
     * (mpv 的 reinit_audio_filters 在无音频链时直接返回成功); 音频链配置前挂上的滤镜只是
     * 写进 `af` 配置, 由装载时的链初始化创建 —— 创建失败会让 mpv 摘掉整条音轨
     * (NOTHING_TO_PLAY), 整次播放报错。本方法只在 [prepare] 装载完成 (音频链已配置) 后调用。
     *
     * 音频链已配置时创建失败是安全的: mpv 丢弃新建的那条链, 旧链原样保留, 命令返回失败。
     * 据此判定滤镜可用性: 不可用即本次会话只试一次, 界面后果只是辉光不随音乐起伏。
     *
     * 只挂一条整带测量: `astats` 只测不改, 对输出逐字节透明。mpv 的音频滤镜是**一条串行链**
     * (`af add` 是往后追加), 链尾输出就是扬声器输入 —— 任何窄带滤波 (如 `lowpass`)
     * 挂上去都会把用户听到的声音一起滤掉, 不得为分频把分析滤镜串进播放链。
     *
     * 固有上限: 引擎只暴露"最近一帧"的统计值, 这里每 [ENERGY_POLL_MS] 轮询一次,
     * 两次采样之间的瞬态会漏掉; 安卓/iOS 逐块连续喂 PCM 不存在这一处丢失。
     */
    private fun attachEnergyMeter(engine: MediampPlayer) {
        if (energyMeterUnavailable) return
        controlScope.launch {
            if (released) return@launch
            val mpv = engine.impl as? MPVHandle ?: return@launch
            val fullAdded = mpv.command(
                "af", "add",
                "@$ENERGY_FULL_LABEL:lavfi=[$ASTATS_FILTER]",
            )
            if (!fullAdded) {
                energyMeterUnavailable = true
                AppLog.put("音频能量: 播放器滤镜不可用, 辉光不随音乐起伏", tag = "音频能量")
                return@launch
            }
            if (energyPolling) return@launch
            energyPolling = true
            val meter = AudioEnergyMeter()
            var lastMs = 0L
            while (isActive) {
                delay(ENERGY_POLL_MS)
                if (engine.state.value.isPlaying) {
                    val nowMs = System.nanoTime() / 1_000_000L
                    val dtMs = if (lastMs == 0L) ENERGY_POLL_MS.toDouble()
                    else (nowMs - lastMs).toDouble()
                    lastMs = nowMs
                    val fullDb = readLevelDb(mpv, ENERGY_FULL_LABEL)
                    val energy = meter.pushLevel(dtMs.coerceIn(1.0, 200.0), fullDb)
                    // 桌面只拿得到峰值电平, 没有频谱: 各段用同一个值 (如实退化, 不伪造频谱)
                    AudioPlayShared.publishLevelOnly(energy)
                } else {
                    lastMs = 0L
                    meter.reset()
                    AudioPlayShared.publishLevelOnly(0f)
                }
            }
        }
    }

    /** 读一条分析链发布的峰值电平 (dBFS); 取不到按静音算 */
    private fun readLevelDb(mpv: MPVHandle, label: String): Double {
        val db = mpv.getPropertyString("af-metadata/$label/$ASTATS_PEAK_KEY")?.toDoubleOrNull()
        if (db == null || !db.isFinite()) return AudioEnergyMeter.linearToDb(0.0)
        return db
    }

    private fun applySpeed(engine: MediampPlayer) {
        try {
            engine.features[PlaybackSpeed.Key]?.set(speed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("设置播放速度失败: $speed", e)
        }
    }

    private companion object {
        /** 分析链标签 (mpv 滤镜标签) */
        private const val ENERGY_FULL_LABEL = "legadoEnergyFull"

        /**
         * astats 配置: 逐帧注入元数据 (reset=1 表示每帧重置统计窗口), 只算整体峰值电平。
         * 取峰值而不是 RMS: 鼓点的冲击用 RMS 会被同一窗口里的其它声音平均掉, 拿不到拍子。
         */
        private const val ASTATS_FILTER =
            "astats=metadata=1:reset=1:measure_perchannel=none:measure_overall=Peak_level"

        /** astats 发布的整体峰值电平元数据键 (dBFS) */
        private const val ASTATS_PEAK_KEY = "lavfi.astats.Overall.Peak_level"

        /** 能量读取间隔 (ms): 音频帧级更新, 40ms 足够且开销可忽略 */
        private const val ENERGY_POLL_MS = 40L

        /** 倍速上下限 (对齐 app 端倍速滑杆 0.0x..3.0x); 下限避免 mpv 变速异常 */
        private const val MIN_SPEED = 0.1f
        private const val MAX_SPEED = 3f
    }
}
