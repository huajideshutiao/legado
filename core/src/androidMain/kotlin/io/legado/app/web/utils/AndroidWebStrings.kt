package io.legado.app.web.utils

import io.legado.app.web.utils.WebStrings
import io.legado.app.web.utils.WebStringsProviders

/**
 * [WebStrings] 的 Android actual 实现。
 *
 * strings.xml 删除后没有 R.string.cannot_empty 可注入 resId, 改为 app 端注入取值函数
 * (app 端经 androidAppString("cannot_empty") 取 shared composeResources 文案, 避免 shared
 * androidMain 反向依赖 app 模块的 R 资源); 首次访问才求值, 启动期不在主线程
 * 初始化整套资源表。
 */
class AndroidWebStrings(
    cannotEmpty: () -> String,
) : WebStrings {
    override val cannotEmpty: String by lazy(cannotEmpty)
}

/**
 * 安卓宿主启动早期注册 [WebStrings] 的 actual 实现。
 *
 * @param cannotEmpty 取「不能为空」本地化文案的函数 (由 app 端 App.kt 传入)
 *
 * 模式参考 `registerAndroidServiceLauncher`。
 */
fun registerAndroidWebStrings(cannotEmpty: () -> String) {
    WebStringsProviders.register(AndroidWebStrings(cannotEmpty))
}
