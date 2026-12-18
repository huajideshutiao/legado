package io.legado.desktop.audio

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.WString
import io.legado.app.constant.AppLog
import io.legado.app.utils.ignoreError
import kotlinx.coroutines.CancellationException
import io.legado.app.help.media.NowPlayingInfo
import io.legado.app.help.media.NowPlayingSink
import io.legado.app.help.media.RemoteMediaCommand
import io.legado.app.help.media.SystemMediaControl
import io.legado.desktop.audio.DesktopSmtc.init
import io.legado.desktop.help.tts.DesktopReadAloudHost
import io.legado.desktop.ui.tray.DesktopTaskbarMedia
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.Volatile

/**
 * Windows SMTC (SystemMediaTransportControls) 集成 —— native 桥版本。
 *
 * 实现在 desktop/src/main/cpp/smtc/smtc_bridge.c (MinGW 纯 C):
 * 官方 Win32 手动路径 ISystemMediaTransportControlsInterop::GetForWindow (mpv 范式),
 * 专用 STA 工作线程持有全部 WinRT 对象并跑消息泵, timeline 推送节流 ~5s。
 *
 * 会话必须绑主窗口 HWND: 绑到无任务栏按钮的隐藏窗口时, 悬停任务栏会让消费方
 * (Taskbar.View.dll) 抛 stowed exception 拖崩 explorer (A/B 实证)。
 *
 * 本文件只保留: 状态映射 ([NowPlayingInfo] → C 参数) + JNA Library 接口 + 回调命令分发。
 * 线程模型: 单线程 executor (COM 线程亲和), 回调经 C 侧函数指针回到 JVM 后投递 executor。
 *
 * 卡片取值与"谁是媒体主"的判定都在 [SystemMediaControl], 本对象只是它的平台写入端。
 */
internal object DesktopSmtc : NowPlayingSink {

    /** SMTC 总开关。 */
    private const val ENABLE_SMTC = true

    /** JNA Callback: C 桥回传的播放控制命令 (cmd 用系统 Button 枚举直传, seek 用 LG_CMD_SEEK)。 */
    private const val LG_CMD_SEEK = 5
    private const val BUTTON_PLAY = 0
    private const val BUTTON_PAUSE = 1
    private const val BUTTON_STOP = 2
    private const val BUTTON_NEXT = 6
    private const val BUTTON_PREVIOUS = 7

    /** C 桥导出函数 (JNA Library 接口, 严格类型化; 见 smtc_bridge.c)。 */
    private interface LegadoSmtc : Library {
        /** 初始化; 返回 0 = 成功, 非 0 = 失败 (含义见 [INIT_RC_WORKER_UNKNOWN])。
         *  hwnd = 主窗口句柄, 会话归属于它; 传 null 则 C 侧自建兜底隐形窗口。 */
        fun lgsmtc_init(hwnd: Pointer?, cb: CmdCallback): Int

        /** 推送状态/元数据/进度 (timeline 节流在 C 侧)。 */
        fun lgsmtc_update(
            title: WString,
            artist: WString,
            album: WString,
            cover: WString,
            playing: Int,
            paused: Int,
            loading: Int,
            prevNext: Int,
            posMs: Long,
            durMs: Long,
            rate: Double,
        )

        /** 摘除事件 + 释放全部 COM 引用 + 销毁 dummy 窗口。 */
        fun lgsmtc_release()

        /** 诊断: 最近一次失败的真实 HRESULT (如 GetForWindow 的 -5 分支)。 */
        fun lgsmtc_last_hr(): Int

        /** 播放控制命令回调 (C 桥在系统线程触发, 本接口负责投递回 executor)。 */
        interface CmdCallback : Callback {
            fun onCommand(cmd: Int, arg: Long)
        }
    }

    // ==================== 状态 (仅 executor 线程访问) ====================

    /**
     * 原生桥等待就绪超时的返回码: 这条路径没关线程句柄也没重建事件, 工作线程可能还活着并正在写
     * 同一份原生会话对象 (见 smtc_bridge.c 的 lgsmtc_init), 再 init 会与它抢会话, 故不再重试。
     * 其余失败一律可重试 (原生在那条路径上已回收线程与会话).
     */
    private const val INIT_RC_WORKER_UNKNOWN = -12

    @Volatile
    private var initialized = false

    /** 原生报告过 [INIT_RC_WORKER_UNKNOWN]; 本次运行内不再重试。 */
    @Volatile
    private var sessionStateUnknown = false

    private var bridge: LegadoSmtc? = null

    /** 单线程 executor: 所有 C 桥调用固定在此线程 (COM 线程亲和, 与旧实现一致)。 */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "legado-smtc").apply { isDaemon = true }
    }

    /** C 回调对象强引用 (JNA Callback 被 GC 即失效)。 */
    private val cmdCallback = object : LegadoSmtc.CmdCallback {
        override fun onCommand(cmd: Int, arg: Long) {
            // C 桥在系统线程触发: 只读参数后投递回 executor 执行命令 (对照旧实现)
            executor.execute {
                try {
                    dispatchButton(cmd, arg)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.put("SMTC 按钮命令执行失败", e)
                }
            }
        }
    }

    // ==================== 公开 API (幂等, 全 runCatching) ====================

    /** 加载 native 桥并初始化 (幂等; 失败不熔断, 下一次初始化/推送会再试)。 */
    fun init() {
        if (!Platform.isWindows()) return
        if (!ENABLE_SMTC) return
        executor.execute { ensureSession() }
    }

    /**
     * 加载 native 桥并建会话, 返回可用的桥; 失败返回 null (原因已记日志)。只在 [executor] 线程调。
     *
     * 失败不锁死: 系统一时拿不到会话 (如窗口刚显示、shell 未就绪) 会在下一次初始化/推送时自愈;
     * 只有原生明确报告工作线程状态未知 ([INIT_RC_WORKER_UNKNOWN]) 时才不再重试。
     */
    private fun ensureSession(): LegadoSmtc? {
        if (initialized) return bridge
        if (sessionStateUnknown) return null
        // 会话必须绑主窗口: 绑无任务栏按钮的隐藏窗口会让悬停任务栏拖崩 explorer
        // (A/B 实证)。主窗口未就绪时不初始化, 下次 update 再试。
        val hwnd = DesktopTaskbarMedia.mainWindowHandle() ?: return null
        DesktopAppUserModelId.applyToWindow(hwnd)
        val lib = runCatching { bridge ?: loadBridge().also { bridge = it } }
            .onFailure { AppLog.put("SMTC 初始化失败", it) }
            .getOrNull() ?: return null
        val rc = runCatching { lib.lgsmtc_init(hwnd, cmdCallback) }
            .onFailure { AppLog.put("SMTC 初始化失败", it) }
            .getOrNull() ?: return null
        if (rc != 0) {
            val hr = runCatching { lib.lgsmtc_last_hr() }.getOrDefault(0)
            AppLog.put(
                "SMTC 初始化失败 rc=$rc" +
                    if (hr != 0) " hr=0x${Integer.toHexString(hr)}" else ""
            )
            if (rc == INIT_RC_WORKER_UNKNOWN) sessionStateUnknown = true
            return null
        }
        initialized = true
        return lib
    }

    /** 推送播放状态/元数据/进度/封面到系统媒体卡 (会话未建时当场再建一次)。 */
    override fun sync(info: NowPlayingInfo) {
        if (!Platform.isWindows()) return
        if (!ENABLE_SMTC) return
        executor.execute {
            val lib = ensureSession() ?: return@execute
            try {
                // 朗读无时长/倍速概念: C 桥按 dur<=0 不推 timeline、rate<=0 不写 PlaybackRate
                lib.lgsmtc_update(
                    WString(info.title),
                    WString(info.bookName),
                    WString(info.author),
                    WString(info.coverUrl ?: ""),
                    if (info.isPlaying) 1 else 0,
                    if (info.isPaused) 1 else 0,
                    if (info.isLoading) 1 else 0,
                    1,
                    if (info.isAudioBook) info.positionMs else -1L,
                    if (info.isAudioBook) info.durationMs else -1L,
                    if (info.isAudioBook) info.playbackRate.toDouble() else 0.0,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("SMTC 状态更新失败", e)
            }
        }
    }

    /**
     * 音频焦点: Windows 由系统混音, 应用侧不申请也不归还 (app 端 `AudioFocusController`
     * 在桌面端无等价物)。
     */
    override fun setAudioFocus(active: Boolean, exclusive: Boolean) = Unit

    override fun clear() = release()

    /** 摘除事件回调 + 释放 (幂等; 下次 init/sync 会重新初始化)。 */
    fun release() {
        if (!Platform.isWindows()) return
        if (!ENABLE_SMTC) return
        executor.execute {
            try {
                bridge?.lgsmtc_release()
                initialized = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("SMTC 释放失败", e)
            }
        }
    }

    // ==================== native 库加载 (照 quickjs Platform.kt 搜索链) ====================

    private fun loadBridge(): LegadoSmtc {
        val path = findNativeLibrary()
            ?: error("legado_smtc native library not found")
        return Native.load(path, LegadoSmtc::class.java)
    }

    /** 搜索链: 系统属性 → 环境变量 → 构建产物 (工作目录向上递归) → 打包资源目录。 */
    private fun findNativeLibrary(): String? {
        val name = if (Platform.isWindows()) "legado_smtc.dll" else "liblegado_smtc.so"
        System.getProperty("legado.smtc.lib")?.takeIf { File(it).exists() }?.let { return it }
        System.getenv("LEGADO_SMTC_LIB")?.takeIf { File(it).exists() }?.let { return it }
        // 构建产物: 从工作目录向上递归找 build/libs/smtc/native (照 quickjs Platform.kt 候选3)
        ignoreError {
            var dir = File(System.getProperty("user.dir") ?: "")
            while (dir.parentFile != null) {
                val f = File(dir, "build/libs/smtc/native/$name")
                if (f.exists()) return f.absolutePath
                dir = dir.parentFile
            }
        }
        // 打包资源目录 (jpackage app/{packageName}/ 下, Main.kt 注入的 resources.dir)
        ignoreError {
            val resDir = System.getProperty("compose.application.resources.dir")
            if (!resDir.isNullOrBlank()) {
                val f = File(resDir, name)
                if (f.exists()) return f.absolutePath
            }
        }
        return null
    }

    // ==================== 命令分发 ====================

    /** C 桥按钮 → 共享播控指令 (归属判定与优先级见 [SystemMediaControl.onRemoteCommand])。 */
    private fun dispatchButton(button: Int, arg: Long) {
        val command = when (button) {
            BUTTON_PLAY -> RemoteMediaCommand.Play
            BUTTON_PAUSE -> RemoteMediaCommand.Pause
            BUTTON_STOP -> RemoteMediaCommand.Stop
            BUTTON_NEXT -> RemoteMediaCommand.Next
            BUTTON_PREVIOUS -> RemoteMediaCommand.Previous
            LG_CMD_SEEK -> RemoteMediaCommand.Seek
            else -> return
        }
        SystemMediaControl.onRemoteCommand(command, arg)
    }
}

/** 注册桌面端系统媒体控制 (SMTC 卡片写入端 + 朗读宿主)。 */
fun registerDesktopSystemMediaControl() {
    SystemMediaControl.registerSink(DesktopSmtc)
    SystemMediaControl.registerReadAloudHost(DesktopReadAloudHost)
}
