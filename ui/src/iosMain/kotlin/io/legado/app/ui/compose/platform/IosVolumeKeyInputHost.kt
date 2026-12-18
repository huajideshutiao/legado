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
import io.legado.app.platform.volumebuttons.lg_set_wants_volume_button_events
import io.legado.app.ui.root.AppForegroundState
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
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication

private const val VolumeUpButtonDownNotification = "_UIApplicationVolumeUpButtonDownNotification"
private const val VolumeUpButtonUpNotification = "_UIApplicationVolumeUpButtonUpNotification"
private const val VolumeDownButtonDownNotification = "_UIApplicationVolumeDownButtonDownNotification"
private const val VolumeDownButtonUpNotification = "_UIApplicationVolumeDownButtonUpNotification"

private const val VOLUME_KEY_REPEAT_DELAY_MS = 200L

/**
 * iOS 根输入宿主: 在 MainViewController 根 Box 与 LegadoApp 同级挂一份, 经 UIApplication
 * 私有开关把硬件音量键转为四个私有通知并送入共享快捷键栈 (小说菜单守卫/漫画无守卫由当前注册项原样提供)。
 *
 * 仅当窗口可交互 (RESUMED)、应用在前台且快捷键栈存在启用中的音量快捷键时接管;
 * 条件失效 (压栈/菜单禁用/退后台/根销毁) 立即取消连翻、清按住状态并释放私有开关恢复系统音量,
 * 重新生效时等待新的按下, 不沿用上一轮按住状态。
 */
@Composable
internal fun IosVolumeKeyInputHost() {
    val controller = remember { IosVolumeKeyInputController() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(controller) {
        controller.start()
        onDispose { controller.stop() }
    }
    LaunchedEffect(controller, lifecycle) {
        combine(
            AppForegroundState.isForeground,
            lifecycle.currentStateFlow.map { it.isAtLeast(Lifecycle.State.RESUMED) },
            snapshotFlow { hasEnabledVolumeShortcut() },
        ) { foreground, resumed, hasShortcut ->
            foreground && resumed && hasShortcut
        }.collect { controller.setActive(it) }
    }
}

/**
 * 主线程串行: 组合/effect 在主线程, 四个通知观察在 mainQueue, 连翻协程走 Dispatchers.Main,
 * 私有开关与共享快捷键分发均主线程调用; [stop] 注销观察者、释放开关并取消协程。
 */
private class IosVolumeKeyInputController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val observers = mutableListOf<Any>()
    private val repeatJobs = mutableMapOf<Key, Job>()
    private var active = false
    private var intercepting = false
    private var unsupported = false

    fun start() {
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

    fun setActive(shouldIntercept: Boolean) {
        if (active == shouldIntercept) return
        active = shouldIntercept
        if (!active) {
            release()
            return
        }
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

    fun stop() {
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observers.clear()
        active = false
        release()
        scope.cancel()
    }

    private fun release() {
        repeatJobs.forEach { (key, job) ->
            job.cancel()
            AppKeyRouter.dispatchPlatform(KeyEvent(key = key, type = KeyEventType.KeyUp))
        }
        repeatJobs.clear()
        if (intercepting) {
            intercepting = false
            lg_set_wants_volume_button_events(UIApplication.sharedApplication(), false)
        }
    }

    private fun onVolumeButtonEvent(key: Key, pressed: Boolean) {
        if (!active || !intercepting) return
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
