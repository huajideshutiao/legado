package io.legado.app.help.media

import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.mainDispatcher
import io.legado.app.help.media.SystemMediaControl.owner
import io.legado.app.help.media.SystemMediaControl.syncAudio
import io.legado.app.help.media.SystemMediaControl.syncReadAloud
import io.legado.app.help.media.SystemMediaControl.togglePlayPause
import io.legado.app.model.ActiveReadBookRegistry
import io.legado.app.model.AudioPlayCommanders
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.audio.LyricSink
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 系统播控卡片要展示的一帧快照。 */
data class NowPlayingInfo(
    val title: String,
    val bookName: String,
    val author: String,
    val coverUrl: String?,
    val isPlaying: Boolean,
    val isPaused: Boolean,
    val isLoading: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val playbackRate: Float,
    /** true = 有声书, false = 朗读 (朗读没有时长与倍速概念, 平台据此决定是否写进度/倍速)。 */
    val isAudioBook: Boolean,
)

/**
 * 平台播控卡片写入端 (iOS NowPlayingInfoCenter / 鸿蒙 AVSession)。
 *
 * 只负责"把这一帧画出去", 归属判定与取值都在 [SystemMediaControl]。
 */
interface NowPlayingSink {

    /** 刷新卡片。 */
    fun sync(info: NowPlayingInfo)

    /** 撤掉卡片并释放会话。 */
    fun clear()

    /**
     * 音频焦点: [active] 为 true 时独占播放 (打断其他 App), false 时归还。
     *
     * @param exclusive false 表示用户开了 `ignoreAudioFocus`, 与其他 App 混音
     */
    fun setAudioFocus(active: Boolean, exclusive: Boolean)
}

/** 系统播控指令 (锁屏 / 播控中心 / 耳机线控 / 车机)。 */
enum class RemoteMediaCommand { Play, Pause, TogglePlayPause, Next, Previous, Stop, Seek }

/**
 * 朗读宿主的播控抽象 (iOS `IosReadAloudHost` / 鸿蒙 `OhosReadAloudHost` 各注册一份)。
 */
interface ReadAloudRemoteHost {
    val isRun: Boolean
    val isPause: Boolean
    fun pause()
    fun resume()
    fun stop()
    fun prevParagraph()
    fun nextParagraph()
    fun prevChapter()
    fun nextChapter()
}

/**
 * 系统媒体控制的跨平台中枢: 播控卡片取值 + 远程指令归属判定。
 *
 * Android 端有声书与朗读各持一个 MediaSession, 卡片互不干扰; iOS 的 NowPlaying 与鸿蒙的
 * AVSession 都是每 App 一份, 只有一张卡片, 因此要判定"当前谁是媒体主"([owner])。
 */
object SystemMediaControl {

    private val controlScope = CoroutineScope(SupervisorJob() + mainDispatcher)

    private fun runOnMain(block: () -> Unit) {
        controlScope.launch { block() }
    }

    /** 当前占着播控卡片的一方。 */
    private enum class Owner { None, Audio, ReadAloud }

    /**
     * 媒体主。
     *
     * 不能从 [AudioPlayShared.status] 反推: `skipTo` / `prev` / `next` 切章都先走 `stopPlay`,
     * status 会眨眼变 STOP, 那一瞬间的按键会被误路由到朗读。也不能只看 commander 的
     * `isServiceRunning` (`stopPlay` 不清它), 否则停播后的有声书会一直截走朗读的指令。
     * 用"谁最后同步了卡片"作判据: [syncAudio] / [syncReadAloud] 就是"我要占卡片"的声明。
     */
    @Volatile
    private var owner = Owner.None

    @Volatile
    private var sink: NowPlayingSink? = null

    @Volatile
    private var readAloudHost: ReadAloudRemoteHost? = null

    /** 最近一次有声书倍速 (朗读退场后把卡片交还有声书时补上)。 */
    @Volatile
    private var lastAudioRate: Float = 1f

    /** 对外发布中的歌词行 (null = 标题用章节名); 由 [NowPlayingLyricSink] 经 [setPublishedLyric] 写入。 */
    @Volatile
    private var publishedLyric: String? = null

    internal fun setPublishedLyric(line: String?) = runOnMain {
        if (publishedLyric == line) return@runOnMain
        publishedLyric = line
        // 只在有声书占着卡片时刷, 否则会把朗读的卡片抢过来
        if (owner == Owner.Audio) syncAudioInternal(playbackRate = lastAudioRate)
    }

    /** 宿主启动早期注册平台卡片实现。 */
    fun registerSink(sink: NowPlayingSink) {
        this.sink = sink
    }

    // ===== 音频焦点与拔耳机 (iOS / 鸿蒙 事件源 → 本中枢) =====

    /**
     * 音频焦点状态机 (iOS 的 AVAudioSession 中断 / 鸿蒙 AVPlayer 的音频打断事件灌进这里)。
     *
     * Android 不走这条: 它自己持 `AudioFocusController` (app 端壳 + 同一份状态机),
     * 且 `ignoreAudioFocus` 时连系统焦点都不申请。
     */
    private val audioFocusHandler = AudioFocusHandler(
        isPaused = { !isPlaying },
        // abandonFocus=true (永久丢失) 时顺带归还平台焦点/停音频会话, 对照 Android 的
        // `pauseSession(abandonFocus = true)`; 短暂丢失保留焦点以便 gain 后自动续播
        onPause = { abandonFocus ->
            if (abandonFocus) sink?.setAudioFocus(active = false, exclusive = !ignoreAudioFocus)
            pauseSounding()
        },
        onResume = { resumePausedSessions() },
    )

    /** 焦点事件源就绪时重置"待恢复"标记 (对照 app 端 `AudioFocusController.request()`)。 */
    fun onAudioFocusRequested() = runOnMain {
        audioFocusHandler.onRequest()
    }

    /** 派发一次音频焦点变更 (平台事件源翻译成 [AudioFocusChange] 后调用)。 */
    fun onAudioFocusChange(change: AudioFocusChange) = runOnMain {
        audioFocusHandler.onFocusChange(change)
    }

    /**
     * 拔耳机 / 蓝牙音频设备断开: 暂停当前出声的一方 (对照 app 端 `BecomingNoisyReceiver`)。
     *
     * 与 Android 同语义: 直接暂停并归还焦点, 不记"待恢复"标记 (不会自动续播)。
     */
    fun onAudioBecomingNoisy() = runOnMain {
        AppLog.put("音频输出设备断开,暂停")
        if (!isPlaying) return@runOnMain
        sink?.setAudioFocus(active = false, exclusive = !ignoreAudioFocus)
        pauseSounding()
    }

    /** 暂停当前出声的一方 (朗读优先, 与 [togglePlayPause] 同口径; 有声书在播则连带暂停)。 */
    private fun pauseSounding() {
        val host = readAloudHost
        if (host?.isRun == true && !host.isPause) host.pause()
        if (audioRunning && AudioPlayShared.status == Status.PLAY) AudioPlayShared.pause()
    }

    /** 恢复当前暂停中的一方 (焦点 regain 后的自动续播; 未在跑的一方不拉起来)。 */
    private fun resumePausedSessions() {
        val host = readAloudHost
        if (host?.isRun == true && host.isPause) host.resume()
        if (audioRunning && AudioPlayShared.status == Status.PAUSE) AudioPlayShared.resume()
    }

    /** 宿主启动早期注册朗读宿主。 */
    fun registerReadAloudHost(host: ReadAloudRemoteHost) {
        this.readAloudHost = host
    }

    /** 有声书是否在出声 (含拉流窗口), 决定朗读能否抢走卡片。 */
    private val audioSounding: Boolean
        get() = AudioPlayShared.status == Status.PLAY || AudioPlayShared.status == Status.LOADING

    // ===== 播控卡片 =====

    /**
     * 同步有声书卡片 (含 `stopPlay` 后的停止态: 服务还活着, 对照原版只更新 playbackState 不撤会话)。
     *
     * @param positionMs 拖动进度时传目标位置 (引擎 seek 异步, 当前位置还没跟上)
     * @param coverUrl   `onLoadCover` 拿到的封面 (书源 musicCover 规则结果), 缺省回退 durCoverUrl
     */
    fun syncAudio(positionMs: Long? = null, playbackRate: Float = 1f, coverUrl: String? = null) =
        runOnMain {
            syncAudioInternal(positionMs, playbackRate, coverUrl)
        }

    private fun syncAudioInternal(
        positionMs: Long? = null,
        playbackRate: Float = 1f,
        coverUrl: String? = null,
    ) {
        lastAudioRate = playbackRate
        owner = Owner.Audio
        val status = AudioPlayShared.status
        val isPlaying = status == Status.PLAY
        val book = AudioPlayShared.book
        val lyric = publishedLyric
        val chapterTitle = AudioPlayShared.durChapter?.title ?: AudioPlayShared.directTitle.orEmpty()
        sink?.sync(
            NowPlayingInfo(
                // 开了车载歌词时标题就是当前歌词行 (车机/锁屏只有这一个文本通道),
                // 章节名顺次提到书名位
                title = lyric ?: chapterTitle,
                bookName = if (lyric != null) chapterTitle else book?.name ?: "",
                author = book?.author ?: "",
                coverUrl = coverUrl ?: AudioPlayShared.durCoverUrl ?: book?.getDisplayCover(),
                isPlaying = isPlaying,
                isPaused = status == Status.PAUSE,
                isLoading = status == Status.LOADING,
                positionMs = positionMs ?: AudioPlayShared.durChapterPos.toLong(),
                durationMs = AudioPlayShared.durAudioSize.toLong(),
                playbackRate = playbackRate,
                isAudioBook = true,
            )
        )
        // 对照 app 端 AudioFocusController 的调用点: 只有 play 申请、pause 归还;
        // LOADING (拉流) 与 STOP (stopPlay / 切章) 保持当前焦点不动
        when (status) {
            Status.PLAY -> {
                audioFocusHandler.onRequest()
                sink?.setAudioFocus(true, exclusive = !ignoreAudioFocus)
            }

            Status.PAUSE -> sink?.setAudioFocus(false, exclusive = !ignoreAudioFocus)
            else -> Unit
        }
    }

    /** 同步朗读卡片 (有声书正在出声时不抢卡片, 对照原版的音频优先)。 */
    fun syncReadAloud(isPlaying: Boolean) = runOnMain {
        syncReadAloudInternal(isPlaying)
    }

    private fun syncReadAloudInternal(isPlaying: Boolean) {
        if (owner == Owner.Audio && audioSounding) return
        owner = Owner.ReadAloud
        val readBook = ActiveReadBookRegistry.current
        val book = readBook?.bookValue
        sink?.sync(
            NowPlayingInfo(
                title = readBook?.chapterListValue
                    ?.getOrNull(readBook.durChapterIndexValue)?.title ?: "",
                bookName = book?.name ?: "",
                author = book?.author ?: "",
                coverUrl = book?.getDisplayCover(),
                isPlaying = isPlaying,
                isPaused = !isPlaying,
                isLoading = false,
                positionMs = 0L,
                durationMs = 0L,
                playbackRate = 1f,
                isAudioBook = false,
            )
        )
        if (isPlaying) audioFocusHandler.onRequest()
        sink?.setAudioFocus(isPlaying, exclusive = !ignoreAudioFocus)
    }

    /**
     * 有声书退场 (对照原版 `onDestroy` 的 `mediaSessionCompat.release()`)。
     *
     * 朗读还在播就把卡片交还给它: 只有一张卡片, 否则会留着有声书的标题。
     */
    fun releaseAudio() = runOnMain {
        releaseAudioInternal()
    }

    private fun releaseAudioInternal() {
        if (owner != Owner.Audio) return
        val host = readAloudHost
        if (host?.isRun == true) {
            owner = Owner.ReadAloud
            syncReadAloudInternal(isPlaying = !host.isPause)
            return
        }
        detach()
    }

    /** 朗读退场; 有声书服务还活着就把卡片交还给它。 */
    fun releaseReadAloud() = runOnMain {
        releaseReadAloudInternal()
    }

    private fun releaseReadAloudInternal() {
        if (owner != Owner.ReadAloud) return
        if (AudioPlayCommanders.getOrNull()?.isServiceRunning == true) {
            owner = Owner.Audio
            syncAudioInternal(playbackRate = lastAudioRate)
            return
        }
        detach()
    }

    private fun detach() {
        owner = Owner.None
        sink?.setAudioFocus(active = false, exclusive = !ignoreAudioFocus)
        sink?.clear()
    }

    // ===== 远程指令 =====

    /**
     * 派发系统播控指令。
     *
     * @param positionMs [RemoteMediaCommand.Seek] 的目标位置
     */
    fun onRemoteCommand(command: RemoteMediaCommand, positionMs: Long = 0L) = runOnMain {
        handleRemoteCommand(command, positionMs)
    }

    private fun handleRemoteCommand(command: RemoteMediaCommand, positionMs: Long) {
        if (owner == Owner.Audio && AudioPlayShared.status == Status.LOADING) {
            when (command) {
                RemoteMediaCommand.Play -> return
                RemoteMediaCommand.Pause, RemoteMediaCommand.TogglePlayPause -> {
                    AudioPlayShared.pause()
                    return
                }
                else -> Unit
            }
        }
        when (command) {
            RemoteMediaCommand.Play -> if (!isPlaying) togglePlayPause()
            RemoteMediaCommand.Pause -> if (isPlaying) togglePlayPause()
            RemoteMediaCommand.TogglePlayPause -> togglePlayPause()

            // 卡片是谁的按键就给谁, 对应原版 KEYCODE_MEDIA_NEXT / PREVIOUS / STOP 的有声书优先
            RemoteMediaCommand.Next -> when (owner) {
                Owner.Audio -> AudioPlayShared.next()
                Owner.ReadAloud -> readAloudHost?.let {
                    if (mediaButtonPerNext) it.nextChapter() else it.nextParagraph()
                }

                Owner.None -> Unit
            }

            RemoteMediaCommand.Previous -> when (owner) {
                Owner.Audio -> AudioPlayShared.prev()
                Owner.ReadAloud -> readAloudHost?.let {
                    if (mediaButtonPerNext) it.prevChapter() else it.prevParagraph()
                }

                Owner.None -> Unit
            }

            RemoteMediaCommand.Stop -> when (owner) {
                Owner.Audio -> AudioPlayShared.stop()
                Owner.ReadAloud -> readAloudHost?.stop()
                Owner.None -> Unit
            }

            RemoteMediaCommand.Seek -> if (owner == Owner.Audio) {
                AudioPlayShared.adjustProgress(positionMs.toInt())
            }
        }
    }

    /**
     * 播放/暂停切换, 对照原版 `MediaButtonReceiver.readAloud`: 朗读优先, 且连带切换有声书。
     *
     * 原版还有"两者都没在播 → 打开上次读的书开始朗读"的分支; iOS / 鸿蒙没有播控卡片就收不到
     * 系统指令, 该分支不可达, 故不下沉。
     */
    private fun togglePlayPause() {
        val host = readAloudHost
        when {
            host?.isRun == true -> if (host.isPause) {
                host.resume()
                if (audioRunning) AudioPlayShared.resume()
            } else {
                host.pause()
                if (audioRunning) AudioPlayShared.pause()
            }

            owner == Owner.Audio -> when (AudioPlayShared.status) {
                Status.PLAY, Status.LOADING -> AudioPlayShared.pause()
                Status.PAUSE -> AudioPlayShared.resume()
                // 停止态 (stopPlay / 切章): 对照原版通知 action 的 else 分支重新拉流
                else -> AudioPlayShared.loadOrUpPlayUrl()
            }

            else -> Unit
        }
    }

    /** 当前是否有声音在放 (朗读优先, 与 [togglePlayPause] 同口径)。 */
    private val isPlaying: Boolean
        get() = readAloudHost?.takeIf { it.isRun }?.let { !it.isPause }
            ?: (AudioPlayShared.status == Status.PLAY)

    /** 有声书 commander 是否还活着 (连带播控用, 停播状态下调用也安全)。 */
    private val audioRunning: Boolean
        get() = AudioPlayCommanders.getOrNull()?.isServiceRunning == true

    private val mediaButtonPerNext: Boolean
        get() = readPref("mediaButtonPerNext")

    /** 开启后不抢音频焦点 (对照 app 端 `AudioFocusController` 的 `ignoreAudioFocus` 短路)。 */
    private val ignoreAudioFocus: Boolean
        get() = readPref(PreferKey.ignoreAudioFocus)

    private fun readPref(key: String): Boolean =
        PreferenceProviders.get().getBoolean(key, false)
}

/**
 * 车载/锁屏歌词 sink (iOS / 鸿蒙 / 桌面共用这一份)。
 *
 * 三端的 now-playing 通道 (MPNowPlayingInfoCenter / 鸿蒙 AVSession AVMetadata / Windows SMTC)
 * 都只有标题这一个文本位, 车机与蓝牙 AVRCP 读到的也是它 —— 所以"车载歌词"就是让歌词占用标题。
 * Android 不走这条: 它自己持 MediaSessionCompat, 见 app 端 `MediaMetadataLyricSink`。
 */
object NowPlayingLyricSink : LyricSink {

    override fun publish(line: String) = SystemMediaControl.setPublishedLyric(line)

    override fun clear() = SystemMediaControl.setPublishedLyric(null)
}
