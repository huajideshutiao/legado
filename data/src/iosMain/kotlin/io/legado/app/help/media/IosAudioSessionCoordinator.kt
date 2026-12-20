@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.help.media

import io.legado.app.constant.AppLog
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.setActive
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * 进程唯一音频会话协调器：播控与音量键两方持有者统一仲裁 AVAudioSession，
 * 所有状态读写、类别切换与打断恢复只在主线程串行执行。
 */
object IosAudioSessionCoordinator {

    private var mediaFocusActive = false
    private var mediaFocusExclusive = true
    private var volumeKeyActive = false
    private var appliedActive = false
    private var appliedExclusive = false
    private var registered = false
    private val interruptionEndedListeners = mutableListOf<() -> Unit>()

    fun setMediaFocus(active: Boolean, exclusive: Boolean) {
        onMain {
            ensureRegistered()
            mutateSession {
                mediaFocusActive = active
                mediaFocusExclusive = exclusive
            }
        }
    }

    fun setVolumeKeyActive(active: Boolean) {
        onMain {
            ensureRegistered()
            mutateSession { volumeKeyActive = active }
        }
    }

    fun observeOutputVolume(onChange: (Float) -> Unit): () -> Unit {
        val observer = IosOutputVolumeObserver(onChange)
        onMain {
            ensureRegistered()
            observer.start()
        }
        return { onMain { observer.stop() } }
    }

    fun observeInterruptionEnded(onEnded: () -> Unit): () -> Unit {
        onMain {
            ensureRegistered()
            interruptionEndedListeners += onEnded
        }
        return { onMain { interruptionEndedListeners.remove(onEnded) } }
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (NSThread.isMainThread) block()
        else dispatch_async(dispatch_get_main_queue()) { block() }
    }

    private fun mutateSession(block: () -> Unit) {
        val leavingExclusiveMediaFocus = mediaFocusActive && mediaFocusExclusive
        block()
        val active = hasActiveHolder()
        val exclusive = exclusiveSession()
        if (active == appliedActive && (!active || exclusive == appliedExclusive)) return
        val notifyOthersBeforeMix = leavingExclusiveMediaFocus &&
            !mediaFocusActive &&
            volumeKeyActive &&
            active &&
            !exclusive
        if (applySession(notifyOthersBeforeMix)) {
            appliedActive = active
            appliedExclusive = if (active) exclusive else false
        }
    }

    private fun hasActiveHolder(): Boolean =
        mediaFocusActive || volumeKeyActive

    private fun exclusiveSession(): Boolean =
        mediaFocusActive && mediaFocusExclusive

    private fun ensureRegistered() {
        if (registered) return
        registered = true
        NSNotificationCenter.defaultCenter.addObserverForName(
            AVAudioSessionInterruptionNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { notification ->
            val type = notification?.intValue(AVAudioSessionInterruptionTypeKey)
                ?: return@addObserverForName
            if (type.toULong() != AVAudioSessionInterruptionTypeEnded || !hasActiveHolder()) {
                return@addObserverForName
            }
            appliedActive = false
            appliedExclusive = false
            if (applySession()) {
                appliedActive = true
                appliedExclusive = exclusiveSession()
            }
            interruptionEndedListeners.toList().forEach { it() }
        }
    }

    @OptIn(kotlinx.cinterop.BetaInteropApi::class)
    private fun applySession(notifyOthersBeforeMix: Boolean = false): Boolean {
        val active = hasActiveHolder()
        val exclusive = exclusiveSession()
        val session = AVAudioSession.sharedInstance()
        var applied = false
        memScoped {
            val err = alloc<ObjCObjectVar<NSError?>>()
            if (active) {
                if (notifyOthersBeforeMix && !session.setActive(
                        false,
                        withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation,
                        error = err.ptr,
                    )
                ) {
                    AppLog.put("iOS 音频会话通知其他应用恢复失败: ${err.value?.localizedDescription}")
                }
                if (!session.setCategory(
                        AVAudioSessionCategoryPlayback,
                        withOptions = if (exclusive) {
                            0uL
                        } else {
                            AVAudioSessionCategoryOptionMixWithOthers
                        },
                        error = err.ptr,
                    )
                ) {
                    AppLog.put("iOS 音频会话设置类别失败: ${err.value?.localizedDescription}")
                    return@memScoped
                }
                if (!session.setActive(true, error = err.ptr)) {
                    AppLog.put("iOS 音频会话激活失败: ${err.value?.localizedDescription}")
                    return@memScoped
                }
                applied = true
            } else if (!session.setActive(
                    false,
                    withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation,
                    error = err.ptr,
                )
            ) {
                AppLog.put("iOS 音频会话停用失败: ${err.value?.localizedDescription}")
            } else {
                applied = true
            }
        }
        return applied
    }
}

private fun NSNotification.intValue(key: String?): Int? =
    when (val value = key?.let { userInfo?.get(it) }) {
        is NSNumber -> value.intValue
        is Int -> value
        is Long -> value.toInt()
        else -> null
    }
