package io.legado.app.ui.root

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * AppNavigator 全局访问点 (供非 Composable 代码取 navigator)。
 * 各端入口在 LegadoApp 组合时注册。
 */
object AppNavigatorProviders {
    private val _navigator = MutableStateFlow<AppNavigator?>(null)

    val navigatorFlow: StateFlow<AppNavigator?> = _navigator.asStateFlow()

    fun register(navigator: AppNavigator) {
        _navigator.value = navigator
    }

    fun get(): AppNavigator = _navigator.value
        ?: error("AppNavigator must be registered by the system entry")

    fun getOrNull(): AppNavigator? = _navigator.value

    /**
     * 挂起等待系统入口完成 navigator 注册。
     * 适用于启动阶段与首帧组合并发执行的异步任务 (如启动静默检查更新)。
     */
    suspend fun awaitNavigator(): AppNavigator =
        _navigator.filterNotNull().first()

    /**
     * 导航调度宿主: navigator 与界面主线程 scope 成对绑定; scope 即 LegadoApp 的组合作用域,
     * 组合离开即取消。
     */
    class Host(val navigator: AppNavigator, val scope: CoroutineScope)

    @Volatile
    private var host: Host? = null

    /** 宿主根绑定 (LegadoApp 组合期注册一次; 同拍更新 navigator 暴露)。 */
    fun registerHost(host: Host) {
        this.host = host
        register(host.navigator)
    }

    /**
     * 按实例注销: 同一宿主注销时连同其 navigator 暴露一并清掉 (已销毁宿主不再暴露);
     * 非当前宿主 (旧宿主迟到注销) 不清新宿主已注册的绑定。
     */
    fun unregisterHost(host: Host) {
        if (this.host === host) {
            this.host = null
            if (_navigator.value === host.navigator) _navigator.value = null
        }
    }

    /**
     * 后台线程导航动作的统一入口: 动作在当前宿主主线程 scope 执行。
     * 无宿主静默返回 (无日志/异常/等待/排队); 动作抛出的异常不吞, 随作用域按协程常规路径上报。
     */
    fun dispatch(action: AppNavigator.() -> Unit) {
        dispatchOn(host ?: return, action)
    }

    /**
     * 绑定指定宿主派发: 仅该宿主仍是当前注册宿主时执行 (入队与主线程执行两次校验),
     * 宿主被替换/注销后旧调用静默丢弃, 不转投新宿主、不写旧栈。
     */
    fun dispatchOn(host: Host, action: AppNavigator.() -> Unit) {
        if (this.host !== host) return
        host.scope.launch {
            if (this@AppNavigatorProviders.host === host) host.navigator.action()
        }
    }
}
