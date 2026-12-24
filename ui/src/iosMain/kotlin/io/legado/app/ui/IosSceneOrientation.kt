@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.ui

import io.legado.app.constant.AppLog
import io.legado.app.platform.sceneorientation.lg_request_scene_orientation
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSThread
import platform.UIKit.UIApplication
import platform.UIKit.UIInterfaceOrientationMaskAll
import platform.UIKit.UIInterfaceOrientationMaskAllButUpsideDown
import platform.UIKit.UIInterfaceOrientationMaskLandscape
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UISceneActivationStateForegroundInactive
import platform.UIKit.UIDevice
import platform.UIKit.UIUserInterfaceIdiomPad
import platform.UIKit.UIWindowScene
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

// iOS 方向请求共用件: 视频页锁横屏 (IosVideoPlayPlatformProvider.applySystemFullScreen) 与
// 通用窗口方向 (IosWindowController.setOrientation, 阅读/漫画页及全局窗口策略共用) 共用
// 同一份, 不各写一遍。
//
// 本 helper 的 scene geometry 方向请求只支持 iOS 16+:
// `UIWindowScene.requestGeometryUpdateWithPreferences:errorHandler:` 配
// `UIWindowSceneGeometryPreferencesIOS(interfaceOrientations:)`。本端不走
// `UIDevice.setValue(forKey:"orientation")` 那条路。
//
// 通知与 scene geometry 请求均为 UIKit 主线程契约: 主线程调用时先同步通知 Swift
// AppDelegate 本次 mask, 使 iPhone 在 iOS 16+ 经
// `application(_:supportedInterfaceOrientationsFor:)` 持续采用当前约束; iPad 多任务保留
// UIKit 方向集合, iOS 14/15 宿主忽略通知。通知完成后仍按前台场景下发 scene geometry 请求。
// 后台线程调用时经主线程队列异步执行, 不阻塞调用方。
//
// 平台边界:
// - 本 helper 的 scene geometry 请求只支持 iOS 16+; iOS 14/15 不下发请求 (应用方向选项
//   由能力门禁隐藏)。偏好对象的构造与请求本身由 src/cinterop/sceneorientation.def 编译
//   (Kotlin 里直接构造会让产物留下对 iOS 16 类的强引用, iOS 14/15 启动时符号绑定失败,
//   进程在任何代码执行前就被终止);
// - 请求由系统裁决: 目标方向不在应用/场景允许集合内 (如 iPhone 的倒竖屏, Info.plist 未声明)、
//   或 iPad 处于分屏多任务时会被拒, 拒绝原因由 errorHandler 落日志 (页面观感维持请求前方向)。

/** Swift AppDelegate 应用方向约束的通知名 (与其观察者字面一致)。 */
internal const val IosSupportedInterfaceOrientationsNotification =
    "legado.supportedInterfaceOrientations"

/** 上述通知 userInfo 中携带 UIInterfaceOrientationMask 位掩码的 key。 */
internal const val IosSupportedInterfaceOrientationsKey = "mask"

/** 进全屏锁横屏: 两个横向方向都允许 (对照 Android SENSOR_LANDSCAPE / 鸿蒙 2)。 */
internal fun landscapeMask(): ULong = UIInterfaceOrientationMaskLandscape

/**
 * 恢复/跟随系统的方向集合 = 本应用 Info.plist 声明的全集 (iPhone: 竖屏 + 两横向 = 26,
 * iPad 另含倒竖屏 = 30), 语义同鸿蒙的 0=UNSPECIFIED。
 *
 * 刻意不照搬 Android 退出视频全屏时锁竖屏 (SCREEN_ORIENTATION_PORTRAIT): iOS 只有一个窗口场景,
 * 锁竖屏会溢出到视频页之外的所有页面, 而本应用其余页面本就允许横屏。
 */
internal fun appSupportedOrientationMask(): ULong =
    if (UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPad) {
        UIInterfaceOrientationMaskAll
    } else {
        UIInterfaceOrientationMaskAllButUpsideDown
    }

/**
 * 在主线程通知宿主当前方向 mask, 再请求前台窗口场景切到 [mask] 允许的方向。
 *
 * 主线程调用同步执行 (通知先于几何请求); 后台线程调用经主线程队列异步执行。
 * 无合格 scene 时宿主仍已收到 mask, 几何请求直接返回。
 * @param context 落日志用的场景名 ("视频全屏" / "窗口方向"), 便于区分调用方
 */
internal fun requestSceneOrientation(mask: ULong, context: String) {
    if (!NSThread.isMainThread) {
        dispatch_async(dispatch_get_main_queue()) { requestSceneOrientation(mask, context) }
        return
    }
    NSNotificationCenter.defaultCenter.postNotificationName(
        aName = IosSupportedInterfaceOrientationsNotification,
        `object` = null,
        userInfo = mapOf(
            IosSupportedInterfaceOrientationsKey to NSNumber(unsignedLongLong = mask),
        ),
    )
    val scene = UIApplication.sharedApplication().connectedScenes
        .filterIsInstance<UIWindowScene>()
        .firstOrNull {
            it.activationState == UISceneActivationStateForegroundActive ||
                it.activationState == UISceneActivationStateForegroundInactive
        } ?: return
    // 构造与请求都在 cinterop 包装里, 原因见 src/cinterop/sceneorientation.def
    lg_request_scene_orientation(scene, mask) { error ->
        AppLog.put("iOS $context 方向请求被拒(mask=$mask): ${error?.localizedDescription}")
    }
}
