package io.legado.app.help.toast

import io.legado.app.ui.compose.toast.UiToastHost
import io.legado.app.ui.compose.toast.UiToasts

/**
 * [Toaster] 的 iOS 实现。
 *
 * # 呈现
 * iOS 无系统 toast 组件 (HIG 也没有这类组件), 提示经共享的窗口内 toast 宿主 [UiToastHost] 呈现:
 * 底部居中的深色半透明胶囊 + 白字, 短 2.5s / 长 3.5s 自动消失, 不拦截点击。
 * 与桌面端同一份呈现实现, 本端只负责把消息投进单槽 [UiToasts]。
 *
 * 不用 UIAlertController: 它是模态弹窗, 必须点按钮才消失, 期间整个界面被挡住且后续提示无处可显。
 *
 * # 线程
 * 调用线程不限: 这里只写单槽状态, 主线程切换与重组由 Compose 负责。
 * 宿主尚未挂上时 (启动早期) 消息留在单槽, 首帧后照常显示。
 */
class IosToaster : Toaster {

    override fun toast(message: String) {
        UiToasts.show(message, long = false)
    }

    override fun toastLong(message: String) {
        UiToasts.show(message, long = true)
    }
}

/**
 * iOS 宿主启动早期注册 [Toaster] 的实现。
 *
 * 调用时机: `registerIosProviders` 内, 在任何 commonMain 代码调用 `Toasters.get()` 之前。
 */
fun registerIosToaster() {
    Toasters.register(IosToaster())
}
