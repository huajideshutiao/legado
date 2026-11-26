package io.legado.app.model

import kotlin.concurrent.Volatile

/**
 * 音频播放 Service 派发抽象 (shared commonMain)。
 *
 * # 背景
 * app 端 [AudioPlayShared] (原 `io.legado.app.model.AudioPlay` object) 通过
 * `appCtx.startService<AudioPlayService>` 派发命令到 Android Service, 依赖
 * `android.content.Context` / `Intent` / `splitties.init.appCtx`, 无法直接下沉。
 *
 * # 设计
 * - 接口方法与 app 端 `AudioPlay.sendAction(...)` 调用一一对应, 语义化命名
 *   (play/stop/pause/resume/...), 而非暴露 `sendAction(action, extras)` 原始形式,
 *   避免 commonMain 泄漏 Intent/extra 概念
 * - `requireRunning` 语义内化: 各方法实现内部判断是否需要 Service 运行
 *   (与 app 端 `sendAction(action, requireRunning = ...)` 行为对齐):
 *   - play/addTimer/loadPlayUrl: Service 未运行也会启动 (requireRunning=false)
 *   - stop/stopPlay/pause/resume/adjustSpeed/adjustProgress/setTimer: 仅 Service 运行时派发
 * - Android 实现见 `app/src/main/java/.../AudioPlayProvidersImpl.kt` 的 `AudioPlayProvidersImpl`,
 *   内部走 `appCtx.startService<AudioPlayService>` + IntentAction + extras, 与原 `sendAction` 完全等价
 * - 桌面端实现可直接 launch 协程执行等价任务 (无 Service 概念)
 *
 * 模式参考 [io.legado.app.help.service.ServiceLauncher]。
 */
interface AudioPlayCommander {

    /** AudioPlayService 是否运行 (对应 app 端 `AudioPlayService.isRun`) */
    val isServiceRunning: Boolean

    /**
     * 播放会话是否存活 (与会话状态机同源: [io.legado.app.model.audio.AudioPlaySession] 终结即 false)。
     *
     * Android 的 [isServiceRunning] 覆盖服务宿主的整个寿命 (会话终结到 onDestroy 之间仍为 true),
     * 浮窗开关归属与权限迟到回执必须按本值判断, 不能把服务宿主寿命当成播放会话寿命。
     */
    val isSessionRunning: Boolean get() = isServiceRunning

    /**
     * Service 未启动时 setTimer 暂存目标分钟数 (对应 app 端 `AudioPlayService.pendingTimerMinute`)。
     *
     * 会话开启时读取此值装入 SleepTimer (见 `AudioPlaySession.ensureRunning`)。
     */
    var pendingTimerMinute: Int

    /**
     * 引擎实时播放位置 (毫秒); 无播放会话时为最后已知位置 ([AudioPlayShared.durChapterPos])。
     *
     * 歌词界面按帧读它求当前高亮行 —— 四端播放引擎与界面同进程, 绘制那一帧直读引擎比推送
     * 派生索引更准, 也不存在陈旧索引可跳。seek 后引擎确认前返回目标位置
     * (见 `AudioPlayManager.positionMs`)。
     */
    val positionMs: Int

    /** 派发 play 命令 (requireRunning=false, Service 未运行时启动) */
    fun play()

    /** 派发 stop 命令 (requireRunning=true, 仅 Service 运行时派发) */
    fun stop()

    /** 派发 stopPlay 命令 (requireRunning=true) */
    fun stopPlay()

    /** 派发 pause 命令 (requireRunning=true) */
    fun pause()

    /** 派发 resume 命令 (requireRunning=true) */
    fun resume()

    /** 派发 adjustSpeed 命令, 携带 Float extra (requireRunning=true) */
    fun adjustSpeed(adjust: Float)

    /** 派发 adjustProgress 命令, 携带 Int extra (requireRunning=true) */
    fun adjustProgress(position: Int)

    /** 派发 setTimer 命令, 携带 Int extra (requireRunning=true) */
    fun setTimer(minute: Int)

    /** 派发 addTimer 命令 (requireRunning=false, Service 未运行时启动) */
    fun addTimer()

    /** 派发 loadPlayUrl 命令 (requireRunning=false, Service 未运行时启动) */
    fun loadPlayUrl()

    /**
     * 按当前辉光开关状态与音频页可见性同步音频 offload 策略。
     *
     * 采样旁路与 offload 互斥, 而旁路只能在播放器构建期决定 —— 所以旁路常挂, 由本方法在
     * 运行时切 offload: 页面不可见时一律开 offload 省电; 可见时只在两个辉光都关时才开,
     * 任一开启则关掉以拿到 PCM。
     * 只有 Android 有 offload 概念, 其余端默认空实现。
     */
    fun syncAudioOffload() = Unit
}

/**
 * [AudioPlayCommander] provider 容器 (与 [io.legado.app.data.AppDbProviders] 同模式)。
 *
 * 宿主启动早期注册一次 (App.onCreate / desktop main), shared 内通过 [get] 获取。
 * 未注册时调用 [get] 抛 [IllegalStateException]。
 *
 * 各端注册入口: `registerAndroidAudioPlayProviders()` (app) /
 * `registerDesktopAudioPlayProviders()` (desktop) / `registerIosAudioPlayCommanders()` (iOS) /
 * `registerOhosAudioPlayCommanders()` (鸿蒙)。
 */
object AudioPlayCommanders {

    @Volatile
    private var impl: AudioPlayCommander? = null

    /** 宿主启动早期注册一次 (任何 AudioPlay 命令派发之前)。 */
    fun register(impl: AudioPlayCommander) {
        this.impl = impl
    }

    /** 获取已注册实现, 未注册抛出 IllegalStateException。 */
    fun get(): AudioPlayCommander =
        impl ?: error("AudioPlayCommanders not registered; call the host entry first (Android: registerAndroidAudioPlayProviders)")

    /**
     * 获取已注册实现, 未注册返回 null。
     *
     * 供启动期就绪的 UI (桌面托盘/任务栏) 只读查询 [AudioPlayCommander.isServiceRunning]:
     * 注册在后台 provider 链末尾, 未注册即"无音频会话"。命令派发仍用 [get] 保持严格语义。
     */
    fun getOrNull(): AudioPlayCommander? = impl
}
