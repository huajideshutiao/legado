@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package io.legado.app.ui.compose.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.legado.app.constant.AppLog
import io.legado.app.help.findKeyWindow
import io.legado.app.help.media.IosAudioSessionCoordinator
import io.legado.app.platform.volumebuttons.lg_set_wants_volume_button_events
import io.legado.app.ui.root.AppForegroundState
import kotlin.math.abs
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.outputVolume
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.MediaPlayer.MPVolumeView
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UIKit.UISlider

private const val VolumeUpButtonDownNotification = "_UIApplicationVolumeUpButtonDownNotification"
private const val VolumeUpButtonUpNotification = "_UIApplicationVolumeUpButtonUpNotification"
private const val VolumeDownButtonDownNotification = "_UIApplicationVolumeDownButtonDownNotification"
private const val VolumeDownButtonUpNotification = "_UIApplicationVolumeDownButtonUpNotification"

private const val VOLUME_KEY_REPEAT_DELAY_MS = 200L

/** 安全基准上下限: 0.0625 (1/16) 静音微抬一格保证双向翻页; 0.9375 (15/16) 留出音量+余量。 */
private const val VOLUME_MIN_BASELINE = 0.0625f
private const val VOLUME_MAX_BASELINE = 0.9375f

/** 远小于一级音量步进; 拨回基准值引起的变化与之比较视为无按键。 */
private const val VOLUME_EPSILON = 0.01f

/** iOS 17.2 起 UIKit 不再把硬件音量键交给 [VolumeButtonNotificationSource] 的私有通知通道, 改走 [OutputVolumeSource]。 */
private val usesOutputVolumeSource: Boolean =
    NSProcessInfo.processInfo.operatingSystemVersion.useContents {
        majorVersion > 17 || (majorVersion == 17L && minorVersion >= 2)
    }

/**
 * iOS 根输入宿主: 在 MainViewController 根 Box 与 LegadoApp 同级挂一份, 把硬件音量键送入共享
 * 快捷键栈 (菜单守卫由当前注册项原样提供)。
 *
 * 仅当窗口可交互 (RESUMED)、应用在前台且快捷键栈存在启用中的音量快捷键时接管;
 * 条件失效 (压栈/菜单禁用/退后台/根销毁) 立即释放并恢复系统音量, 重新生效时等待新的按下。
 * 应用失活 (下拉控制中心/通知栏) 时立即释放并恢复原音量, 回活跃且仍需接管时重新登记。
 *
 * 主线程串行: 组合/effect 在主线程, 通知观察在 mainQueue, 连翻协程走 Dispatchers.Main,
 * 私有开关、音频会话与快捷键分发均主线程调用。
 */
@Composable
internal fun IosVolumeKeyInputHost() {
    val source = remember {
        if (usesOutputVolumeSource) OutputVolumeSource() else VolumeButtonNotificationSource()
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(source) {
        source.start()
        source.setHostActive(
            UIApplication.sharedApplication().applicationState ==
                UIApplicationState.UIApplicationStateActive
        )
        val center = NSNotificationCenter.defaultCenter
        val observers = listOf(
            center.addObserverForName(
                UIApplicationWillResignActiveNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ -> source.setHostActive(false) },
            center.addObserverForName(
                UIApplicationDidBecomeActiveNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ -> source.setHostActive(true) },
        )
        onDispose {
            observers.forEach { center.removeObserver(it) }
            source.dispose()
        }
    }
    LaunchedEffect(source, lifecycle) {
        combine(
            AppForegroundState.isForeground,
            lifecycle.currentStateFlow.map { it.isAtLeast(Lifecycle.State.RESUMED) },
            snapshotFlow { hasEnabledVolumeShortcut() },
        ) { foreground, resumed, hasShortcut ->
            foreground && resumed && hasShortcut
        }.collect { source.setActive(it) }
    }
}

/**
 * 硬件音量键输入源: 接管期间每次按键经 [AppKeyRouter.dispatchPlatform] 进入共享快捷键栈,
 * [setActive] 与 [setHostActive] 均幂等。
 */
private abstract class VolumeKeySource {
    private var requested = false
    private var hostActive = true
    private var active = false

    /** 进入组合时调用 (常驻注册), 与 [dispose] 成对。 */
    open fun start() = Unit

    fun setActive(shouldIntercept: Boolean) {
        requested = shouldIntercept
        syncActive()
    }

    fun setHostActive(isActive: Boolean) {
        hostActive = isActive
        syncActive()
    }

    fun dispose() {
        requested = false
        syncActive()
        onStop()
    }

    private fun syncActive() {
        val shouldIntercept = requested && hostActive
        if (active == shouldIntercept) return
        active = shouldIntercept
        if (active) acquire() else release()
    }

    protected val isIntercepting: Boolean get() = active

    /** 开始接管: 之后硬件音量键不再调节系统音量。 */
    protected abstract fun acquire()

    /** 停止接管并恢复系统音量行为。 */
    protected abstract fun release()

    /** 退出组合时释放常驻资源, 此前已 [release]。 */
    protected open fun onStop() = Unit
}

/**
 * iOS 17.2 之前: 经 UIKit 私有开关把硬件音量键转为四个私有通知。
 * 长按期间系统重复发 Down, 本地只保留一个 200ms 连翻定时器。
 */
private class VolumeButtonNotificationSource : VolumeKeySource() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val observers = mutableListOf<Any>()
    private val repeatJobs = mutableMapOf<Key, Job>()
    private var intercepting = false
    private var unsupported = false

    override fun start() {
        val center = NSNotificationCenter.defaultCenter
        fun observe(name: String, key: Key, pressed: Boolean) {
            observers += center.addObserverForName(
                name = name,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ -> onVolumeButtonEvent(key, pressed) }
        }
        observe(VolumeUpButtonDownNotification, Key.VolumeUp, pressed = true)
        observe(VolumeUpButtonUpNotification, Key.VolumeUp, pressed = false)
        observe(VolumeDownButtonDownNotification, Key.VolumeDown, pressed = true)
        observe(VolumeDownButtonUpNotification, Key.VolumeDown, pressed = false)
    }

    override fun acquire() {
        if (unsupported) return
        if (lg_set_wants_volume_button_events(UIApplication.sharedApplication(), true)) {
            intercepting = true
        } else {
            unsupported = true
            AppLog.put(
                "iOS 音量键翻页不可用：UIApplication 缺少 setWantsVolumeButtonEvents: 接口",
                tag = "IosVolumeKeys",
            )
        }
    }

    override fun release() {
        repeatJobs.forEach { (key, job) ->
            job.cancel()
            AppKeyRouter.dispatchPlatform(KeyEvent(key = key, type = KeyEventType.KeyUp))
        }
        repeatJobs.clear()
        if (!intercepting) return
        intercepting = false
        lg_set_wants_volume_button_events(UIApplication.sharedApplication(), false)
    }

    override fun onStop() {
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        scope.cancel()
    }

    private fun onVolumeButtonEvent(key: Key, pressed: Boolean) {
        if (!intercepting) return
        if (pressed) onDown(key) else onUp(key)
    }

    private fun onDown(key: Key) {
        // 按住期间系统重复发的原生 Down 不再开第二个定时器, 也不额外派发, 避免与本地 200ms 连翻叠加
        if (key in repeatJobs) return
        AppKeyRouter.dispatchPlatform(KeyEvent(key = key, type = KeyEventType.KeyDown))
        repeatJobs[key] = scope.launch {
            while (isActive) {
                delay(VOLUME_KEY_REPEAT_DELAY_MS)
                AppKeyRouter.dispatchPlatform(KeyEvent(key = key, type = KeyEventType.KeyDown))
            }
        }
    }

    private fun onUp(key: Key) {
        val job = repeatJobs.remove(key) ?: return
        job.cancel()
        AppKeyRouter.dispatchPlatform(KeyEvent(key = key, type = KeyEventType.KeyUp))
    }
}

/**
 * iOS 17.2 起: 监听播放音量变化, 每次变化合成一次按键并回拨基准值;
 * 挂在窗口可见区域的 1×1 透明 MPVolumeView 压制系统音量条。
 *
 * 音频会话由 [IosAudioSessionCoordinator] 统一仲裁激活/打断恢复, 本类只登记音量键持有态。
 */
private class OutputVolumeSource : VolumeKeySource() {
    private val session = AVAudioSession.sharedInstance()
    private val volumeView = MPVolumeView(CGRectMake(0.0, 0.0, 1.0, 1.0)).apply {
        alpha = 0.01
        userInteractionEnabled = false
        clipsToBounds = true
    }
    private var volumeSlider: UISlider? = null
    private var baseline = 0f
    private var originalVolume = 0f
    private var stopObservingVolume: (() -> Unit)? = null
    private var stopObservingInterruption: (() -> Unit)? = null

    override fun acquire() {
        IosAudioSessionCoordinator.setVolumeKeyActive(true)
        originalVolume = session.outputVolume
        baseline = baselineFor(originalVolume)
        findKeyWindow()?.addSubview(volumeView)
        volumeView.layoutIfNeeded()
        stopObservingVolume =
            IosAudioSessionCoordinator.observeOutputVolume(::onOutputVolumeChanged)
        stopObservingInterruption = IosAudioSessionCoordinator.observeInterruptionEnded {
            if (isIntercepting) onInterruptionEnded()
        }
        if (originalVolume != baseline) setSystemVolume(baseline)
    }

    override fun release() {
        stopObservingVolume?.invoke()
        stopObservingVolume = null
        stopObservingInterruption?.invoke()
        stopObservingInterruption = null
        if (abs(originalVolume - baseline) >= VOLUME_EPSILON) {
            setSystemVolume(originalVolume)
        }
        volumeView.removeFromSuperview()
        volumeSlider = null
        IosAudioSessionCoordinator.setVolumeKeyActive(false)
    }

    private fun onOutputVolumeChanged(newVolume: Float) {
        val delta = newVolume - baseline
        if (abs(delta) < VOLUME_EPSILON) return
        val key = if (delta > 0f) Key.VolumeUp else Key.VolumeDown
        AppKeyRouter.dispatchPlatform(KeyEvent(key = key, type = KeyEventType.KeyDown))
        AppKeyRouter.dispatchPlatform(KeyEvent(key = key, type = KeyEventType.KeyUp))
        setSystemVolume(baseline)
    }

    private fun onInterruptionEnded() {
        val current = session.outputVolume
        originalVolume = current
        baseline = baselineFor(current)
        if (current != baseline) setSystemVolume(baseline)
    }

    private fun setSystemVolume(value: Float) {
        findVolumeSlider()?.value = value
    }

    private fun findVolumeSlider(): UISlider? {
        volumeSlider?.let { return it }
        val slider = volumeView.subviews.filterIsInstance<UISlider>().firstOrNull()
        if (slider != null) volumeSlider = slider
        return slider
    }
}

/** 基准限制在 0.0625..0.9375 (1/16..15/16): 静音微抬一格保证双向翻页不爆音, 满格下移一格留余量。 */
private fun baselineFor(initialVolume: Float): Float =
    initialVolume.coerceIn(VOLUME_MIN_BASELINE, VOLUME_MAX_BASELINE)
