@file:Suppress("DEPRECATION")

package io.legado.app.service

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.i18n.androidAppString
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.audio.AudioLyricOverlay
import io.legado.app.model.audio.LyricOverlayStyle
import io.legado.app.ui.book.audio.AudioLyricOverlayContent
import io.legado.app.ui.book.audio.AudioLyricOverlayStyleActivity
import io.legado.app.ui.book.audio.overlayWindowType
import io.legado.app.utils.FlowBus
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlin.math.roundToInt

/**
 * 桌面歌词悬浮窗宿主 (挂在音频播放服务寿命上, 不新起前台服务)。
 *
 * 窗口显示 = 本次会话开关 && 播放态为 PLAY/PAUSE && 屏幕未关闭/未锁屏:
 * - stopPlay 切章临时 STOP 只收起窗口并清旧行, 会话与播放器照旧; 下章/恢复按同一开关再显示
 * - 熄屏/锁屏收起并卸载组合 (隐藏期间歌词调度不再推进), 亮屏解锁再按开关显示
 * - 会话真正终结由 [release] 释放窗口、广播监听与观察订阅
 *
 * ComposeView 用自建 LifecycleOwner/SavedStateRegistryOwner (服务生命周期只到 CREATED,
 * 不能冒充窗口可见态); 每次显示新建 owner, 收起即销毁并卸载组合。
 */
class AudioLyricOverlayHost(
    private val context: Context,
    private val scope: CoroutineScope,
) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val keyguardManager =
        context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var composeView: ComposeView? = null
    private var owner: OverlayLifecycleOwner? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var receiverRegistered = false
    private var enabled = false
    private var status = AudioPlayShared.status
    private var observeJob: Job? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF,
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> update()

                else -> return
            }
        }
    }

    /** 随服务创建订阅会话态/样式/播放态; 重复调用无副作用。 */
    fun attach() {
        if (observeJob != null) return
        observeJob = scope.launch {
            launch {
                AudioLyricOverlay.enabled.collect { value ->
                    enabled = value
                    updateScreenReceiver(value)
                    update()
                }
            }
            launch {
                AudioLyricOverlay.style.collect { updateWindowWidth() }
            }
            launch {
                FlowBus.withSticky(EventBus.AUDIO_STATE).collect { value ->
                    if (value is Int) {
                        status = value
                        update()
                    }
                }
            }
        }
    }

    /** 会话真正终结/服务销毁: 释放窗口、广播监听与订阅。幂等。 */
    fun release() {
        observeJob?.cancel()
        observeJob = null
        hide()
        updateScreenReceiver(false)
    }

    private fun update() {
        // 系统里撤销悬浮窗权限后保持关 (没有 AppOps 变更广播, 在每次窗口状态变化时核对)
        if (enabled && !Settings.canDrawOverlays(context)) {
            AudioLyricOverlay.setEnabled(false)
            context.toastOnUi(androidAppString("audio_lyric_overlay_permission_toast"))
            return
        }
        val visible = enabled &&
            (status == Status.PLAY || status == Status.PAUSE) &&
            screenAvailable()
        if (visible) show() else hide()
    }

    /** 屏幕可用 = 亮屏且未锁屏; 每次当场查询, 广播只作重算时机。 */
    private fun screenAvailable(): Boolean =
        powerManager.isInteractive && !keyguardManager.isKeyguardLocked

    private fun show() {
        if (composeView != null) return
        val metrics = screenSize()
        val style = AudioLyricOverlay.style.value
        val widthPx = widthPx(style, metrics[0])
        val params = WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val prefs = PreferenceProviders.get()
            x = prefs.getInt(
                PreferKey.audioLyricOverlayX,
                (metrics[0] - widthPx) / 2,
            ).coerceIn(0, (metrics[0] - widthPx).coerceAtLeast(0))
            y = prefs.getInt(
                PreferKey.audioLyricOverlayY,
                metrics[1] * 3 / 4,
            ).coerceIn(0, minVisibleTopY(metrics[1]))
        }
        val viewOwner = OverlayLifecycleOwner()
        val view = ComposeView(context).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setViewTreeLifecycleOwner(viewOwner)
            setViewTreeSavedStateRegistryOwner(viewOwner)
            setContent {
                AudioLyricOverlayContent(
                    onClose = { AudioLyricOverlay.setEnabled(false) },
                    onOpenStyle = { startStyleActivity() },
                    dragModifier = Modifier.dragModifier(),
                )
            }
        }
        composeView = view
        owner = viewOwner
        layoutParams = params
        windowManager.addView(view, params)
        viewOwner.resume()
    }

    private fun startStyleActivity() {
        context.startActivity(
            Intent(context, AudioLyricOverlayStyleActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun hide() {
        val view = composeView ?: return
        composeView = null
        layoutParams = null
        if (view.isAttachedToWindow) windowManager.removeViewImmediate(view)
        view.setViewTreeLifecycleOwner(null)
        view.setViewTreeSavedStateRegistryOwner(null)
        owner?.destroy()
        owner = null
    }

    private fun updateScreenReceiver(register: Boolean) {
        if (register == receiverRegistered) return
        if (register) {
            ContextCompat.registerReceiver(
                context,
                screenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } else {
            context.unregisterReceiver(screenReceiver)
        }
        receiverRegistered = register
    }

    /** 旋转/分屏后按当前屏幕重算宽度并把位置夹回可见区。 */
    fun onConfigurationChanged() {
        val view = composeView ?: return
        val params = layoutParams ?: return
        val metrics = screenSize()
        val widthPx = widthPx(AudioLyricOverlay.style.value, metrics[0])
        params.width = widthPx
        params.x = params.x.coerceIn(0, (metrics[0] - widthPx).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, minVisibleTopY(metrics[1]))
        windowManager.updateViewLayout(view, params)
    }

    private fun updateWindowWidth() {
        onConfigurationChanged()
    }

    private fun Modifier.dragModifier(): Modifier = pointerInput(Unit) {
        detectDragGestures(
            onDrag = { change, dragAmount ->
                change.consume()
                val view = composeView ?: return@detectDragGestures
                val params = layoutParams ?: return@detectDragGestures
                val metrics = screenSize()
                val maxX = (metrics[0] - view.width).coerceAtLeast(0)
                val maxY = (metrics[1] - view.height).coerceAtLeast(0)
                params.x = (params.x + dragAmount.x.roundToInt()).coerceIn(0, maxX)
                params.y = (params.y + dragAmount.y.roundToInt()).coerceIn(0, maxY)
                windowManager.updateViewLayout(view, params)
            },
            onDragEnd = { persistPosition() },
            onDragCancel = { persistPosition() },
        )
    }

    private fun persistPosition() {
        val params = layoutParams ?: return
        val prefs = PreferenceProviders.get()
        prefs.putInt(PreferKey.audioLyricOverlayX, params.x)
        prefs.putInt(PreferKey.audioLyricOverlayY, params.y)
    }

    private fun widthPx(style: LyricOverlayStyle, screenWidth: Int): Int =
        (style.widthDp * context.resources.displayMetrics.density)
            .roundToInt()
            .coerceIn(1, screenWidth)

    private fun minVisibleTopY(screenHeight: Int): Int = (screenHeight -
        MIN_VISIBLE_DP * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(0)

    private fun screenSize(): IntArray {
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return intArrayOf(metrics.widthPixels, metrics.heightPixels)
    }

    private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {

        private val registry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)

        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry

        init {
            savedStateController.performAttach()
            savedStateController.performRestore(null)
            registry.currentState = Lifecycle.State.CREATED
        }

        fun resume() {
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun destroy() {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }

    private companion object {
        /** 位置夹紧时至少留这么高的窗口顶部在屏内。 */
        const val MIN_VISIBLE_DP = 24f
    }
}
