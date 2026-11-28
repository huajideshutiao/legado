@file:Suppress("DEPRECATION")

package io.legado.app.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import androidx.annotation.CallSuper
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppLog
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.help.MediaHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.i18n.androidAppString
import io.legado.app.help.media.AudioFocusController
import io.legado.app.help.tts.ReadAloudChapterCoordinator
import io.legado.app.help.media.BecomingNoisyReceiver
import io.legado.app.help.media.MediaPlaybackLock
import io.legado.app.help.media.MediaNotificationHost
import io.legado.app.help.media.MediaPlaybackNotification
import io.legado.app.help.media.PhoneCallPauseHandler
import io.legado.app.help.media.PhoneCallState
import io.legado.app.help.media.SleepTimer
import io.legado.app.lib.permission.Permissions
import io.legado.app.lib.permission.PermissionsCompat
import io.legado.app.data.entities.Book
import io.legado.app.model.ActiveReadAloudHostPorts
import io.legado.app.model.BookCover
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBookShared
import io.legado.app.model.ReadTimeRecorder
import io.legado.app.notificationManager
import io.legado.app.receiver.MediaButtonReceiver
import io.legado.app.telephonyManager
import io.legado.app.ui.book.read.HeadlessReadAloud
import io.legado.app.ui.book.read.page.entities.TextChapterShared
import io.legado.app.ui.book.read.page.entities.getNeedReadAloud
import io.legado.app.ui.book.read.page.entities.isReadablePagedChapter
import io.legado.app.ui.book.read.page.entities.title
import io.legado.app.ui.main.MainActivity
import io.legado.app.utils.LogUtils
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.broadcastPendingIntent
import io.legado.app.utils.observeSharedPreferences
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 朗读服务
 */
abstract class BaseReadAloudService : BaseService() {

    companion object {
        @JvmStatic
        val isRun: Boolean get() = _isRunFlow.value

        @JvmStatic
        var pause = true
            private set

        /** 朗读服务运行态状态流: [isRun] 的唯一来源, 重放当前值, 等待朗读结束的收尾源 */
        private val _isRunFlow = MutableStateFlow(false)

        @JvmStatic
        val isRunFlow: StateFlow<Boolean> = _isRunFlow.asStateFlow()

        @JvmStatic
        val timeMinute: Int
            get() = sleepTimer?.minutes ?: 0

        @JvmStatic
        private var sleepTimer: SleepTimer? = null

        fun isPlay(): Boolean = isRun && !pause

        private const val TAG = "BaseReadAloudService"
    }

    private val playbackLock by lazy {
        MediaPlaybackLock(
            tag = "legado:ReadAloudService",
            enabled = AppConfig.readAloudWakeLock
        )
    }
    private val audioFocus by lazy {
        AudioFocusController(
            isPaused = { pause },
            onPause = { abandon -> pauseReadAloud(abandon) },
            onResume = { resumeReadAloud() }
        )
    }
    private val noisyReceiver = BecomingNoisyReceiver { pauseReadAloud() }
    private val mediaSessionCompat: MediaSessionCompat by lazy {
        MediaSessionCompat(this, "readAloud")
    }
    private val phoneStateListener by lazy {
        ReadAloudPhoneStateListener()
    }

    /** Android 只实现播放端口；业务队列和推进统一复用 shared 控制器。 */
    internal val readAloudController by lazy {
        ReadAloudControllerShared(
            chapterData = androidChapterData,
            chapterNavigation = ActiveReadAloudHostPorts.chapterNavigation,
            playbackPort = object : ReadAloudPlaybackPort {
                override fun onPlay(text: String, paragraphIndex: Int, playbackToken: Long) {
                    currentPlaybackText = text
                    currentPlaybackToken = playbackToken
                    lifecycleScope.launch(Main) { play() }
                }

                override fun onStop() = playStop()
                override fun onPause() = playStop()
                override fun onResume(): Boolean = false
                override fun onSpeechRateChanged(rate: Float) = upSpeechRate(false)
            },
        )
    }

    internal val readBook: ReadBookShared? get() = ActiveReadAloudHostPorts.currentReadBook

    /**
     * 控制器交给本服务的当前段: 文本、令牌、已排版章节。
     *
     * 控制器在调用方线程或引擎回调线程里写 (start/切章), 读侧在 TTS 进度回调的 binder 线程、
     * ExoPlayer 回调与主线程, 三个字段各自当前值即最终值, 只需可见性。
     */
    @Volatile
    internal var currentPlaybackText: String = ""
        private set

    @Volatile
    internal var currentPlaybackToken: Long = 0L
        private set

    @Volatile
    internal var textChapter: TextChapterShared? = null

    /**
     * 来电三态状态机 (日志文案/恢复标记语义与下沉前逐字一致)。
     *
     * 平台监听器的注册/注销仍由本类负责 (系统权限与生命周期是 Android 专属)。
     */
    private val phoneCallHandler = PhoneCallPauseHandler(
        isPaused = { pause },
        onPause = { pauseReadAloud() },
        onResume = { resumeReadAloud() },
    )
    private var registeredPhoneStateListener = false
    private var chapterWatchJob: Job? = null
    private var positionWatchJob: Job? = null

    /** 等章链路与其余端共用同一份协调器: 本服务只提供通知/媒体/生命周期外壳。 */
    private val chapterCoordinator by lazy {
        ReadAloudChapterCoordinator(ActiveReadAloudHostPorts) { readAloudController }
    }
    private var cover: Bitmap = BookCover.notificationDefaultCover

    /** 前台通知宿主 (去重 + 刷新 + 前台启动, 与音频共用同一实现)。 */
    private val notificationHost by lazy {
        MediaNotificationHost(
            context = this,
            notificationId = NotificationId.ReadAloudService,
            async = { block -> execute { block() } },
            build = ::createNotification,
            dedupKey = {
                listOf(
                    pause,
                    sleepTimer?.minutes ?: 0,
                    readBook?.bookValue?.name,
                    readBook?.curTextChapter?.value?.title,
                    cover,
                )
            },
            errorLog = { message, e -> AppLog.put("创建朗读通知出错,$message", e, true) },
            // 前台启动失败必须收场: 服务已 onStartCommand 返回、却未进入前台, 不在此刻停掉会留在
            // "已启动未前台"状态 (对照原版 startForegroundNotification 的 stopSelf)
            onForegroundFailure = { stopSelf() },
        )
    }

    /** 冷启动接手的准备态目标书 (会话挂接前的前台通知/元数据显示源; 挂接完成后清空)。 */
    @Volatile
    private var pendingColdStartBook: Book? = null

    /** 通知封面加载请求槽: 新目标取消旧加载 (复用 [Coroutine.cancel]), 旧目标迟到不发布。 */
    private var coverRequest: Coroutine<Bitmap>? = null

    /** 冷启动接手 owner: 本实例最新 cold token; 旧接手任务取消且各阶段校验。 */
    private var coldStartOwnerToken = -1L
    private var coldStartOwnerJob: Job? = null

    /**
     * 通知/元数据显示的书: 冷启动准备态优先目标书 (已消费的接手书或待接管的分派书,
     * retained 旧会话不得抢先显示旧书), 普通路径用会话书。
     */
    private fun displayBook(): Book? {
        pendingColdStartBook?.let { return it }
        HeadlessReadAloud.peekPendingServiceStart(this::class.java.name)?.let { return it }
        return readBook?.bookValue
    }

    /** 书籍归属变更后的动态刷新 (听书计时/通知封面/媒体元数据/通知); 组件严格单实例不重建。 */
    private fun refreshBookDependentState(book: Book) {
        ReadTimeRecorder.start(ReadTimeRecorder.Source.READ_ALOUD, book.name)
        loadNotificationCoverFor(book)
    }

    /**
     * 按 [displayBook] 身份发布通知封面: 书展示身份变更即先清旧封面 (新书封面未到时显示
     * 默认态, 不保留别书封面) 并刷新 metadata/通知, 新目标取消旧加载 (owner 槽), 回调再按
     * 当前展示源身份校验 —— A→B 交接后任何迟到的 A bitmap 不可覆盖 B 的封面。
     */
    private fun loadNotificationCoverFor(book: Book) {
        coverRequest?.cancel()
        cover = BookCover.notificationDefaultCover
        upMediaMetadata()
        upReadAloudNotification()
        coverRequest = BookCover.loadNotificationCover(this, book.getDisplayCover(), lifecycleScope) {
            if (displayBook()?.bookUrl == book.bookUrl) {
                cover = it
                upMediaMetadata()
                upReadAloudNotification()
            }
        }
    }

    var pageChanged = false
    var readAloudByPage = false
        private set

    private var requestedChapterPosition = 0

    private val planBuilder = ReadAloudPlanBuilder()

    private val androidChapterData = object : ReadAloudChapterDataPort {
        override val chapterCount: Int get() = readBook?.simulatedChapterSize ?: 0

        override fun loadChapterPlan(
            chapterIndex: Int,
            chapterPosition: Int,
            fromLastSpeakable: Boolean,
        ): ReadAloudChapterPlan? {
            // 三章滑窗里取章: 章末要读的下一章在相邻槽, 只看当前槽会让章末续读永远判未就绪
            val chapter = pagedChapterOf(chapterIndex) ?: return null
            textChapter = chapter
            readAloudByPage = AppConfig.readAloudByPage
            // 段落计划与 shared 朗读宿主共用同一构建器 (安卓获得段界 skip 钳制)
            return planBuilder.buildPlan(
                chapter.getNeedReadAloud(0, readAloudByPage, 0),
                chapterPosition,
                fromLastSpeakable,
            )
        }

        override fun isChapterPaged(chapterIndex: Int): Boolean =
            pagedChapterOf(chapterIndex) != null
    }

    /** 三章滑窗 (前/当前/后) 里命中 [chapterIndex] 的已排版章节 (就绪判据与其余端同一扩展)。 */
    private fun pagedChapterOf(chapterIndex: Int): TextChapterShared? {
        val book = readBook ?: return null
        return book.curTextChapter.value?.takeIf { it.isReadablePagedChapter(chapterIndex) }
            ?: book.nextTextChapter.value?.takeIf { it.isReadablePagedChapter(chapterIndex) }
            ?: book.prevTextChapter.value?.takeIf { it.isReadablePagedChapter(chapterIndex) }
    }

    @CallSuper
    override fun onCreate() {
        super.onCreate()
        // 系统杀进程后重启服务 (无启动意图) 时没有任何可朗读实例: 直接退出, 不挂假"正在朗读"通知;
        // 冷启动分派端已登记发给本服务类的待接管项 (仅登记, 尚未挂接会话): 保持存活至接手
        if (readBook == null) {
            if (!HeadlessReadAloud.hasPendingServiceStart(this::class.java.name)) {
                stopSelf()
            }
            return
        }
        initSessionComponents()
    }

    /** 有可朗读实例后的服务启动件初始化标志 (幂等: 冷启动重入不重复建媒体会话/定时器等)。 */
    private var sessionComponentsInitialized = false

    /** 有可朗读实例后的服务启动件 (onCreate 正常路径与冷启动接手共用; 幂等, 冷启动重入不重复)。 */
    private fun initSessionComponents() {
        if (sessionComponentsInitialized) return
        sessionComponentsInitialized = true
        _isRunFlow.value = true
        pause = false
        // 控制器读完末章只置终态, 段末推进不经过本服务: 跟随终态收服务, 通知与运行态一起收束
        // (对照原版 nextChapter 里"没有下一章就 stopSelf")
        lifecycleScope.launch {
            readAloudController.state.collectLatest { state ->
                if (state == ReadAloudControllerShared.ReadAloudState.COMPLETED) stopSelf()
                if (state == ReadAloudControllerShared.ReadAloudState.WAITING) {
                    chapterCoordinator.onWaiting()
                }
            }
        }
        sleepTimer = SleepTimer(
            scope = lifecycleScope,
            postMinute = { ActiveReadAloudHostPorts.positionPublisher.publishTimer(it) },
            isPaused = { pause },
            onTimeout = { ReadAloud.stop(this) },
            onTick = { upReadAloudNotification() }
        )
        observeLiveBus()
        initMediaSession()
        noisyReceiver.register(this)
        initPhoneStateListener()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        if (AppConfig.ttsTimer > 0) {
            sleepTimer?.set(AppConfig.ttsTimer)
            toastOnUi("朗读定时 ${AppConfig.ttsTimer} 分钟")
        }
        // 书籍依赖的动态状态走统一展示源 (retained 旧会话在场时冷启动目标书优先显示)
        displayBook()?.let { refreshBookDependentState(it) }
    }

    private fun observeLiveBus() {
        observeSharedPreferences { _, key ->
            when (key) {
                PreferKey.ignoreAudioFocus,
                PreferKey.pauseReadAloudWhilePhoneCalls -> initPhoneStateListener()
            }
        }
    }

    @CallSuper
    override fun onDestroy() {
        super.onDestroy()
        playbackLock.release()
        _isRunFlow.value = false
        pause = true
        ReadTimeRecorder.endImmediately(ReadTimeRecorder.Source.READ_ALOUD)
        audioFocus.abandon()
        noisyReceiver.unregister(this)
        sleepTimer?.cancel()
        sleepTimer = null
        chapterWatchJob?.cancel()
        chapterWatchJob = null
        readAloudController.stop()
        ActiveReadAloudHostPorts.positionPublisher.publishState(Status.STOP)
        notificationManager.cancel(NotificationId.ReadAloudService)
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_STOPPED)
        mediaSessionCompat.release()
        ActiveReadAloudHostPorts.uploadProgress()
        unregisterPhoneStateListener(phoneStateListener)
        notificationHost.cancelOnDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null && readBook == null) {
            // 系统重启服务: 不批量清理待接管项 (同进程其它分派中的合法请求不能被误删),
            // 残留项由请求 token 精确匹配/进程生命周期自然收场, 本服务按无实例退出
            stopSelf()
            return Service.START_NOT_STICKY
        }
        when (intent?.action) {
            IntentAction.play -> startReadAloud(
                intent.getBooleanExtra("play", true),
                intent.getIntExtra("pageIndex", readBook?.durPageIndexValue ?: 0),
                intent.getIntExtra("startPos", 0)
            )

            IntentAction.pause -> pauseReadAloud()
            IntentAction.resume -> resumeReadAloud()
            IntentAction.upTtsSpeechRate -> upSpeechRate(true)
            IntentAction.prevParagraph -> prevP()
            IntentAction.nextParagraph -> nextP()
            IntentAction.prev -> prevChapter()
            IntentAction.next -> nextChapter()
            IntentAction.addTimer -> sleepTimer?.add()
            IntentAction.setTimer -> sleepTimer?.set(intent.getIntExtra("minute", 0))
            IntentAction.stop -> stopSelf()

            IntentAction.coldStart -> {
                // 冷启动接手: 按 token/目标书地址/服务类精确消费待接管项, 错配/旧请求不接纳;
                // 消费成功先落准备态目标书, super 链随即按官方时限晋升前台 (通知显示目标书),
                // 书籍信息同步装载/会话挂接交服务后台任务, 目录/正文/网络装载在本服务作用域继续
                val token = intent.getLongExtra("token", -1L)
                val book = HeadlessReadAloud.consumeServiceStart(
                    token = token,
                    bookUrl = intent.getStringExtra("bookUrl").orEmpty(),
                    serviceKey = this::class.java.name,
                )
                if (book == null) {
                    stopSelf()
                } else {
                    // 单槽 owner: 本服务实例内最新 cold token 独占接手与装载, 旧任务取消且
                    // 挂接/装载各阶段都校验 owner, 旧目标不能成为最后正在跑的目标
                    coldStartOwnerToken = token
                    coldStartOwnerJob?.cancel()
                    pendingColdStartBook = book
                    var sessionAttached = false
                    coldStartOwnerJob = lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.Default) {
                                sessionAttached = HeadlessReadAloud.attachSession(book)
                                // 接手即按本请求目标书重算服务类与引擎实体缓存: 并发分派可能已
                                // 改写全局缓存, 装载完成后的播放命令必须落在本服务实例
                                if (sessionAttached) ReadAloud.refreshAloudClass()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (coldStartOwnerToken == token) {
                                AppLog.put("冷启动接手失败\n${e.message}", e)
                                pendingColdStartBook = null
                                stopSelf()
                            }
                            return@launch
                        }
                        // 同步挂接/书籍信息装载完成前后都校验 owner: 被新请求取代时本次作废,
                        // 不接管运行态 (会话发布由 HeadlessReadAloud 防旧晚完成覆盖)
                        if (coldStartOwnerToken != token) return@launch
                        // 会话发布被拒 (分派/接手间隙用户已打开阅读页, 注册表归属新实例):
                        // 旧请求按无任务收场, 不接管/不起播
                        if (!sessionAttached) {
                            pendingColdStartBook = null
                            stopSelf()
                            return@launch
                        }
                        pendingColdStartBook = null
                        val wasInitialized = sessionComponentsInitialized
                        initSessionComponents()
                        // 服务已随旧保留会话初始化过 (onCreate 先 init 或复用实例): 幂等跳过后
                        // 让听书计时/通知封面/元数据/通知跟随新目标书 (组件严格单实例, 不重建)
                        if (wasInitialized) {
                            readBook?.bookValue?.let { refreshBookDependentState(it) }
                        }
                        if (!HeadlessReadAloud.startSessionLoad() && coldStartOwnerToken == token) stopSelf()
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun startReadAloud(play: Boolean, pageIndex: Int, startPos: Int) {
        if (chapterWatchJob?.isActive != true) armChapterWatch()
        val chapter = readBook?.curTextChapter?.value
        val chapterIndex = chapter?.chapterIndex ?: readBook?.durChapterIndexValue ?: return
        val startPageIndex = pageIndex.coerceIn(0, chapter?.lastIndex?.coerceAtLeast(0) ?: 0)
        requestedChapterPosition = if (chapter != null) {
            chapter.getReadLength(startPageIndex) + startPos
        } else {
            (readBook?.durChapterPosValue ?: 0) + startPos
        }.coerceAtLeast(0)
        if (play) {
            pageChanged = false
            readAloudController.start(chapterIndex, requestedChapterPosition)
        } else {
            pageChanged = true
        }
    }

    /**
     * 盯活动阅读页的章节进展与装载答复。
     *
     * 换章 / 重排 / 阅读页重建后的续读判定全在共享协调器里, 本服务不再自备一份监听。
     */
    private fun armChapterWatch() {
        chapterWatchJob?.cancel()
        chapterWatchJob = lifecycleScope.launch {
            chapterCoordinator.startWatch()
        }
        armPositionWatch()
        armProgressWatch()
    }

    /**
     * 盯段落与字级进度: 位置合成、进度发布与翻页联动全在共享协调器里, 与其余端宿主同一份;
     * 本服务与引擎回调都不再自算位置。
     */
    private fun armProgressWatch() {
        lifecycleScope.launch {
            readAloudController.paragraphIndex.collect { index ->
                chapterCoordinator.syncParagraphStart(index, planBuilder.snapshot)
            }
        }
        lifecycleScope.launch {
            readAloudController.speakPosition.collect { pos ->
                chapterCoordinator.syncSpeakPosition(pos)
            }
        }
    }

    /**
     * 盯阅读位置: 用户翻页/翻章时跟上, 朗读自己驱动的那几帧不跟。
     *
     * 判定在共享协调器里, 本服务只提供"暂停时暂存的位置"与"当前段区间"。
     */
    private fun armPositionWatch() {
        positionWatchJob?.cancel()
        positionWatchJob = lifecycleScope.launch {
            ActiveReadAloudHostPorts.positionUpdates.collect { position ->
                chapterCoordinator.onPosition(
                    position = position,
                    paragraphRange = ::currentParagraphRange,
                    onFollow = { follow ->
                        readAloudController.seekTo(follow.chapterPosition, follow.chapterIndex)
                    },
                    onPauseMove = { moved ->
                        requestedChapterPosition = moved.chapterPosition
                        pageChanged = true
                    },
                )
            }
        }
    }

    /** 当前朗读段在章内占据的字符区间。 */
    private fun currentParagraphRange(): IntRange =
        chapterCoordinator.paragraphRange(
            paragraphIndex = readAloudController.paragraphIndex.value,
            geometry = planBuilder.snapshot,
        )

    open fun play() {
        playbackLock.acquire()
        _isRunFlow.value = true
        pause = false
        upMediaMetadata()
        upReadAloudNotification()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        ActiveReadAloudHostPorts.positionPublisher.publishState(Status.PLAY)
    }

    abstract fun playStop()

    @CallSuper
    open fun pauseReadAloud(abandonFocus: Boolean = true) {
        readAloudController.pause()
        playbackLock.release()
        pause = readAloudController.state.value != ReadAloudControllerShared.ReadAloudState.PLAYING
        ReadTimeRecorder.end(ReadTimeRecorder.Source.READ_ALOUD)
        if (abandonFocus) audioFocus.abandon()
        upMediaMetadata()
        upReadAloudNotification()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PAUSED)
        ActiveReadAloudHostPorts.positionPublisher.publishState(Status.PAUSE)
        ActiveReadAloudHostPorts.uploadProgress()
    }

    @CallSuper
    open fun resumeReadAloud() {
        if (pageChanged) {
            val chapterIndex = readBook?.durChapterIndexValue ?: return
            pageChanged = false
            readAloudController.start(chapterIndex, requestedChapterPosition)
        } else if (readAloudController.state.value == ReadAloudControllerShared.ReadAloudState.PAUSED) {
            readAloudController.resume()
        }
        if (readAloudController.state.value == ReadAloudControllerShared.ReadAloudState.PLAYING) {
            resumeReadAloudInternal()
        }
    }

    private fun resumeReadAloudInternal() {
        pause = false
        ReadTimeRecorder.start(ReadTimeRecorder.Source.READ_ALOUD, readBook?.bookValue?.name ?: "")
        upReadAloudNotification()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        ActiveReadAloudHostPorts.positionPublisher.publishState(Status.PLAY)
    }

    /** 播放端确认真正恢复后由子类调用；controller 是唯一 pause/resume 状态机。 */
    protected fun onPlaybackResumed() = resumeReadAloudInternal()

    abstract fun upSpeechRate(reset: Boolean = false)

    private fun prevP() = readAloudController.prevParagraph()

    private fun nextP() = readAloudController.nextParagraph()

    /**
     * 请求音频焦点。失败时暂停并 toast。
     */
    fun requestFocus(): Boolean {
        val granted = audioFocus.request()
        if (!granted) {
            // 保持 controller 的 PAUSED/pending 语义，恢复时必须重新走完整 play/prepare。
            pauseReadAloud(false)
            toastOnUi("未获取到音频焦点")
        }
        return granted
    }

    private fun upMediaSessionPlaybackState(state: Int) {
        mediaSessionCompat.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(MediaHelp.MEDIA_SESSION_ACTIONS)
                .setState(state, readAloudController.paragraphIndex.value.toLong(), 1f)
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        "ACTION_ADD_TIMER",
                        androidAppString("set_timer"),
                        R.drawable.ic_time_add_24dp
                    ).build()
                )
                .build()
        )
    }

    /**
     * 会话元数据 (标题/章节/作者/封面)。携令牌的媒体卡片优先读它, 不写则锁屏与车机
     * 只能靠通知文案回落, 内容不稳定 —— 与音频服务同口径 (AudioPlayService.upMediaMetadata)。
     */
    private fun upMediaMetadata() {
        val book = displayBook()
        val builder = MediaMetadataCompat.Builder()
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ART, cover)
            .putText(
                MediaMetadataCompat.METADATA_KEY_TITLE,
                readBook?.curTextChapter?.value?.title ?: book?.name.orEmpty()
            )
            .putText(MediaMetadataCompat.METADATA_KEY_ARTIST, book?.name.orEmpty())
            .putText(MediaMetadataCompat.METADATA_KEY_ALBUM, book?.author.orEmpty())
        mediaSessionCompat.setMetadata(builder.build())
    }

    @SuppressLint("UnspecifiedImmutableFlag")
    private fun initMediaSession() {
        mediaSessionCompat.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() = resumeReadAloud()
            override fun onPause() = pauseReadAloud()
            override fun onSkipToNext() {
                if (AppConfig.mediaButtonPerNext) nextChapter() else nextP()
            }
            override fun onSkipToPrevious() {
                if (AppConfig.mediaButtonPerNext) prevChapter() else prevP()
            }

            override fun onStop() {
                stopSelf()
            }
            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == "ACTION_ADD_TIMER") sleepTimer?.add()
            }
        })
        mediaSessionCompat.setMediaButtonReceiver(
            broadcastPendingIntent<MediaButtonReceiver>(Intent.ACTION_MEDIA_BUTTON)
        )
        mediaSessionCompat.isActive = true
    }

    private fun upReadAloudNotification() {
        notificationHost.refresh()
    }

    private fun createNotification(): NotificationCompat.Builder {
        val current = sleepTimer?.minutes ?: 0
        val title = when {
            pause -> androidAppString("read_aloud_pause")
            current > 0 -> androidAppString("read_aloud_timer", current)
            else -> androidAppString("read_aloud_t")
        } + ": ${displayBook()?.name.orEmpty()}"
        val subtitle = readBook?.curTextChapter?.value?.title?.takeUnless { it.isBlank() }
            ?: androidAppString("read_aloud_s")
        val playPause = if (pause) {
            MediaPlaybackNotification.Action(
                R.drawable.ic_play_24dp,
                androidAppString("resume"),
                aloudServicePendingIntent(IntentAction.resume)
            )
        } else {
            MediaPlaybackNotification.Action(
                R.drawable.ic_pause_24dp,
                androidAppString("pause"),
                aloudServicePendingIntent(IntentAction.pause)
            )
        }
        return MediaPlaybackNotification.build(
            context = this,
            spec = MediaPlaybackNotification.Spec(
                title = title,
                subtitle = subtitle,
                subText = androidAppString("read_aloud"),
                cover = cover,
                // 路由 extra 经 MainActivity → NavigateTo("last_read") 打开最近阅读书籍
                // 用独立 action (IntentAction.activityReadAloud) 区分 PendingIntent 身份,
                // 避免 FLAG_UPDATE_CURRENT 下多个通知坍缩为同一 PendingIntent 互相覆盖 extras
                // (origin 音频/朗读分别指向 AudioPlayActivity/ReadBookActivity 天然隔离)
                contentIntent = activityPendingIntent<MainActivity>(IntentAction.activityReadAloud) {
                    putExtra("route", "last_read")
                },
                // fix #4090: android 14 lock screen 媒体控件需要在 MediaStyle 上挂 session token
                sessionToken = mediaSessionCompat.sessionToken,
                actions = listOf(
                    MediaPlaybackNotification.Action(
                        R.drawable.ic_time_add_24dp,
                        androidAppString("set_timer"),
                        aloudServicePendingIntent(IntentAction.addTimer)
                    ),
                    MediaPlaybackNotification.Action(
                        R.drawable.ic_skip_previous,
                        androidAppString("previous_chapter"),
                        aloudServicePendingIntent(IntentAction.prev)
                    ),
                    playPause,
                    MediaPlaybackNotification.Action(
                        R.drawable.ic_skip_next,
                        androidAppString("next_chapter"),
                        aloudServicePendingIntent(IntentAction.next)
                    ),
                    MediaPlaybackNotification.Action(
                        R.drawable.ic_stop_black_24dp,
                        androidAppString("stop"),
                        aloudServicePendingIntent(IntentAction.stop)
                    ),
                ),
            ),
        )
    }

    override fun startForegroundNotification() {
        if (readBook == null) {
            if (pendingColdStartBook != null) {
                // 冷启动准备态: 立即晋升前台 (官方 startForegroundService 时限),
                // 通知/元数据按目标书显示 (displayBook), 会话挂接完成后再刷为会话态
                notificationHost.startForeground(this)
                return
            }
            // 没有朗读实例就没有可播内容, 不挂"正在朗读"假通知; 非本类的冷启动待接管项不延寿
            // (进程重启后权限授予回调也会走到这里, 不能只在 onCreate/onStartCommand 把关)
            if (!HeadlessReadAloud.hasPendingServiceStart(this::class.java.name)) {
                stopSelf()
            }
            return
        }
        notificationHost.startForeground(this)
    }

    abstract fun aloudServicePendingIntent(actionStr: String): PendingIntent?

    open fun prevChapter() {
        ReadTimeRecorder.flushAll()
        resumeReadAloudInternal()
        readAloudController.prevChapter()
    }

    open fun nextChapter() {
        AppLog.putDebug("${readBook?.curTextChapter?.value?.title} 朗读结束跳转下一章并朗读")
        ReadTimeRecorder.flushAll()
        resumeReadAloudInternal()
        readAloudController.nextChapter()
        if (readAloudController.state.value == ReadAloudControllerShared.ReadAloudState.COMPLETED) stopSelf()
    }

    private fun initPhoneStateListener() {
        val needRegister = AppConfig.ignoreAudioFocus && AppConfig.pauseReadAloudWhilePhoneCalls
        if (needRegister && registeredPhoneStateListener) return
        if (needRegister) registerPhoneStateListener(phoneStateListener)
        else unregisterPhoneStateListener(phoneStateListener)
    }

    private fun unregisterPhoneStateListener(l: PhoneStateListener) {
        if (registeredPhoneStateListener) {
            withReadPhoneStatePermission {
                telephonyManager.listen(l, PhoneStateListener.LISTEN_NONE)
                registeredPhoneStateListener = false
            }
        }
    }

    private fun registerPhoneStateListener(l: PhoneStateListener) {
        withReadPhoneStatePermission {
            telephonyManager.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
            registeredPhoneStateListener = true
        }
    }

    private fun withReadPhoneStatePermission(block: () -> Unit) {
        try {
            block.invoke()
        } catch (_: SecurityException) {
            PermissionsCompat.Builder()
                .addPermissions(Permissions.READ_PHONE_STATE)
                .rationale(androidAppString("read_aloud_read_phone_state_permission_rationale"))
                .onGranted {
                    try {
                        block.invoke()
                    } catch (_: SecurityException) {
                        LogUtils.d(TAG, "Grant read phone state permission fail.")
                    }
                }
                .request()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    inner class ReadAloudPhoneStateListener : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            super.onCallStateChanged(state, phoneNumber)
            phoneCallHandler.onCallStateChanged(
                when (state) {
                    TelephonyManager.CALL_STATE_IDLE -> PhoneCallState.Idle
                    TelephonyManager.CALL_STATE_RINGING -> PhoneCallState.Ringing
                    else -> PhoneCallState.OffHook
                }
            )
        }
    }

}
