@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.help.media

import io.legado.app.platform.kvo.LegadoKeyValueObservingProtocol
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.objcPtr
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.outputVolume
import platform.Foundation.NSKeyValueChangeNewKey
import platform.Foundation.NSKeyValueObservingOptionNew
import platform.Foundation.NSNumber
import platform.Foundation.NSThread
import platform.Foundation.addObserver
import platform.Foundation.removeObserver
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** outputVolume 的可释放 KVO 观察器，回调统一交付主线程。 */
class IosOutputVolumeObserver(
    private val onChanged: (Float) -> Unit,
) : NSObject(), LegadoKeyValueObservingProtocol {

    private var observing = false

    fun start() {
        if (observing) return
        AVAudioSession.sharedInstance().addObserver(
            observer = this,
            forKeyPath = OUTPUT_VOLUME_KEY,
            options = NSKeyValueObservingOptionNew,
            context = null,
        )
        observing = true
    }

    fun stop() {
        if (!observing) return
        observing = false
        AVAudioSession.sharedInstance().removeObserver(this, forKeyPath = OUTPUT_VOLUME_KEY)
    }

    override fun observeValueForKeyPath(
        keyPath: String?,
        ofObject: Any?,
        change: Map<Any?, *>?,
        context: COpaquePointer?,
    ) {
        if (!observing || keyPath != OUTPUT_VOLUME_KEY) return
        val session = AVAudioSession.sharedInstance()
        val sameSession = (ofObject as? AVAudioSession)?.objcPtr() == session.objcPtr()
        if (!sameSession) return
        val rawNew = change?.get(NSKeyValueChangeNewKey)
        val newVolume = when (rawNew) {
            is NSNumber -> rawNew.floatValue
            is Float -> rawNew
            is Double -> rawNew.toFloat()
            else -> session.outputVolume
        }
        if (NSThread.isMainThread) {
            if (observing) onChanged(newVolume)
        } else {
            dispatch_async(dispatch_get_main_queue()) {
                if (observing) onChanged(newVolume)
            }
        }
    }
}

private const val OUTPUT_VOLUME_KEY = "outputVolume"
