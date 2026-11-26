@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.help.media

import io.legado.app.platform.kvo.LegadoKeyValueObservingProtocol
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.objcPtr
import platform.AVKit.AVPictureInPictureController
import platform.Foundation.NSKeyValueObservingOptionInitial
import platform.Foundation.NSKeyValueObservingOptionNew
import platform.Foundation.NSThread
import platform.Foundation.addObserver
import platform.Foundation.removeObserver
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * AVPictureInPictureController.isPictureInPicturePossible (key-value observable)
 * 的可释放 KVO 观察器：start/dispose 在主线程调用，通知也在主线程交付。
 * start 先以 Initial 通知当前值，之后每次变化都回调。
 */
class AvPictureInPicturePossibleObserver(
    private val controller: AVPictureInPictureController,
    private val onChanged: (Boolean) -> Unit,
) : NSObject(), LegadoKeyValueObservingProtocol {

    private var observing = false

    fun start() {
        if (observing) return
        observing = true
        controller.addObserver(
            observer = this,
            forKeyPath = PIP_POSSIBLE_KEY,
            options = NSKeyValueObservingOptionInitial or NSKeyValueObservingOptionNew,
            context = null,
        )
    }

    fun dispose() {
        if (!observing) return
        observing = false
        controller.removeObserver(this, forKeyPath = PIP_POSSIBLE_KEY)
    }

    override fun observeValueForKeyPath(
        keyPath: String?,
        ofObject: Any?,
        change: Map<Any?, *>?,
        context: COpaquePointer?,
    ) {
        // KVO 的对象经过 ObjC -> Kotlin 桥接, 按原生对象地址校验身份。
        val sameController =
            (ofObject as? AVPictureInPictureController)?.objcPtr() == controller.objcPtr()
        if (keyPath != PIP_POSSIBLE_KEY || !sameController) {
            return
        }
        // 与 start/dispose 及 UI 生命周期在主线程串行, 防止迟到回调重复通知。
        if (NSThread.isMainThread) notifyChanged()
        else dispatch_async(dispatch_get_main_queue()) { notifyChanged() }
    }

    private fun notifyChanged() {
        if (!observing) return
        onChanged(controller.pictureInPicturePossible)
    }
}

// K/N 限制: ObjC 子类 (NSObject) 的 companion 不允许字段, const 常量放文件顶层
private const val PIP_POSSIBLE_KEY = "pictureInPicturePossible"
