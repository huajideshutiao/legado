package io.legado.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.sun.jna.Platform
import io.legado.app.api.controller.ImageControllerProviders
import io.legado.app.constant.AppLog
import io.legado.app.utils.ignoreError
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.LocalReadConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.ReadConfigProviders
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.coroutine.registerJvmDebugState
import io.legado.app.help.file.desktopResolveStoredRef
import io.legado.app.help.extension.MangaExtensionHostProviders
import io.legado.app.help.extension.MangaExtensionManager
import io.legado.app.help.file.desktopAppRootDir
import io.legado.app.help.file.desktopResolveStoredRef
import io.legado.app.help.image.SharedBitmapProvider
import io.legado.app.help.image.decodeBytesSampled
import io.legado.app.help.image.registerJvmBookImageLoader
import io.legado.app.help.image.registerReaderImageResolver
import io.legado.app.help.storage.BackupShared
import io.legado.app.help.ui.OpenUrlProvider
import io.legado.app.help.ui.OpenUrlProviders
import io.legado.app.help.toast.DesktopTrayNotifier
import io.legado.app.help.tvbox.TvBoxSniffPlatforms
import io.legado.app.help.tts.TtsEngineProvider
import io.legado.app.model.ActiveReadBookRegistry
import io.legado.app.utils.OkHttpUrlCanonicalizer
import io.legado.app.utils.UrlCanonicalProviders
import io.legado.app.model.AudioPlayCommanders
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.fileBook.BitmapProviders
import io.legado.app.ui.FileAssociationDispatch
import io.legado.app.ui.association.DeepLinkImportHost
import io.legado.app.ui.association.LegadoDeepLink
import io.legado.app.ui.association.LegadoDeepLinkHandler
import io.legado.app.ui.book.audio.AudioPlayPlatformProviders
import io.legado.app.ui.book.audio.SharedAudioPlayPlatformProvider
import io.legado.app.ui.book.info.LocalBlurCoverBgSlot
import io.legado.app.ui.book.info.SharedBlurCoverBg
import io.legado.app.ui.book.manga.MangaReaderScreenModel
import io.legado.app.ui.book.read.ReaderPlatformProviders
import io.legado.app.ui.book.read.page.provider.registerSkiaTextMeasurer
import io.legado.app.ui.book.source.SourceUiEventBridgeHost
import io.legado.app.ui.book.video.VideoPlayPlatformProviders
import io.legado.app.ui.browser.LocalWebViewSlot
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.LocalDialogAnchorSize
import io.legado.app.ui.compose.platform.AppKeyRouter
import io.legado.app.ui.compose.platform.DesktopAppConfigProvider
import io.legado.app.ui.compose.platform.DesktopThemeStoreProvider
import io.legado.app.ui.compose.platform.LocalAppConfigProvider
import io.legado.app.ui.compose.platform.LocalEventBusProvider
import io.legado.app.ui.compose.platform.LocalOverlayTopInset
import io.legado.app.ui.compose.platform.LocalThemeStoreProvider
import io.legado.app.ui.compose.platform.SharedEventBusProvider
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.ui.compose.platform.rememberString
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.toast.UiToastHost
import io.legado.app.ui.compose.toast.UiToasts
import io.legado.app.ui.reader.ReaderDictWord
import io.legado.app.ui.reader.ReaderImageActionMenu
import io.legado.app.ui.about.preferenceUpVersionStore
import io.legado.app.ui.about.notifyAppCrash
import io.legado.app.ui.about.upVersion
import io.legado.app.ui.root.AppFontScaleScope
import io.legado.app.ui.root.ImportStageDialog
import io.legado.app.ui.root.ImportStageOwner
import io.legado.app.ui.root.AppForegroundState
import io.legado.app.ui.root.AppNavigator
import io.legado.app.ui.root.AppRoute
import io.legado.app.ui.root.LegadoApp
import io.legado.app.ui.root.PlatformCapabilityProviders
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.confirmUnknownFile
import io.legado.app.ui.root.ScreenModelStore
import io.legado.desktop.audio.DesktopAppUserModelId
import io.legado.desktop.audio.registerDesktopAudioPlayProviders
import io.legado.desktop.audio.registerDesktopSystemMediaControl
import io.legado.desktop.config.probeSystemNightMode
import io.legado.desktop.config.registerDesktopSystemNightModeDetector
import io.legado.app.help.crash.CrashMarkerProviders
import io.legado.desktop.cli.isServerMode
import io.legado.desktop.cli.resolveExplicitDataDir
import io.legado.desktop.help.DataRootLock
import io.legado.desktop.help.DesktopCrashLogDirs
import io.legado.desktop.help.DesktopCrashHandler
import io.legado.desktop.help.DesktopKeepAwake
import io.legado.desktop.help.DesktopUrlProtocol
import io.legado.desktop.help.SingleInstanceGuard
import io.legado.desktop.help.http.DesktopWebViewChallengeEngine
import io.legado.desktop.help.http.registerDesktopBackstageWebView
import io.legado.desktop.http.DesktopChallengeEngines
import io.legado.desktop.help.registerDesktopArchiveProvider
import io.legado.desktop.constant.DesktopAppInfo
import io.legado.desktop.help.registerDesktopScreenInfoProvider
import io.legado.desktop.help.source.registerDesktopVerificationUiProvider
import io.legado.desktop.help.tvbox.DesktopTvBoxSniffer
import io.legado.desktop.help.tts.DesktopReadAloudHost
import io.legado.desktop.help.ui.DesktopOpenUrlProviderImpl
import io.legado.desktop.extension.DesktopMangaExtensionHost
import io.legado.desktop.model.fileBook.DesktopPdfRenderPort
import io.legado.app.model.fileBook.PdfFileShared
import io.legado.app.model.fileBook.PdfRenderProviders
import io.legado.desktop.model.fileBook.registerDesktopFileBookAccessor
import io.legado.desktop.model.webBook.DesktopImageControllerProvider
import io.legado.desktop.tts.DesktopSystemTtsEngine
import io.legado.desktop.ui.ChromeStripSpacer
import io.legado.desktop.ui.DesktopDialogHost
import io.legado.desktop.ui.DesktopLyricOverlayWindow
import io.legado.desktop.ui.DesktopNativeChromeHost
import io.legado.desktop.ui.DesktopPlatformCapabilities
import io.legado.desktop.ui.DesktopPlatformServices
import io.legado.desktop.ui.DesktopTitleBar
import io.legado.desktop.ui.DesktopMediaRuntimeHost
import io.legado.desktop.ui.DesktopWindowChrome
import io.legado.desktop.ui.DesktopWindowChromeNative
import io.legado.desktop.ui.DesktopWindowHandle
import io.legado.desktop.ui.applyDialogPreviewRoot
import io.legado.desktop.ui.installDialogPreviewLauncher
import io.legado.desktop.ui.isDialogPreviewLaunch
import io.legado.desktop.ui.installSystemThemeWatcher
import io.legado.desktop.ui.FileDropHintOverlay
import io.legado.desktop.ui.browser.DesktopWebViewSlot
import io.legado.desktop.ui.onFilesDroppedToWindow
import io.legado.desktop.ui.platform.DesktopMangaReaderPlatform
import io.legado.desktop.ui.platform.DesktopReaderPlatformProvider
import io.legado.desktop.ui.platform.MediampVideoPlayPlatformProvider
import io.legado.desktop.ui.tray.DesktopMediaTray
import io.legado.desktop.ui.tray.DesktopTaskbarMedia
import io.legado.desktop.ui.tray.DesktopTrayTaskNotifications
import io.legado.desktop.ui.tray.ReadAloudTrayBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.openani.mediamp.mpv.MPVHandle
import java.awt.Desktop
import java.io.File
import javax.swing.SwingUtilities

private const val TAG = "legado-desktop"

/**
 * 桌面端入口 (desktop/jvm 走 CMP 桌面官方 JVM)。
 *
 * 目的: 证明 KMP shared 模块下沉的纯 Kotlin 业务逻辑可在任意 JVM (Win/Linux/macOS) 直接运行,
 * 无 Android 依赖。Compose Multiplatform 桌面窗口展示 shared jvm target 暴露的 API 调用结果,
 * 演示四大能力:
 *
 * 1. MD5 摘要 (commonMain 纯 Kotlin 实现, 无 java.security 依赖)
 * 2. AES/HMAC/摘要 (jvmAndAndroidMain hutool 实现, 桌面端白捡 JVM 兼容)
 * 3. 简繁转换 (jvmAndAndroidMain quick-transfer 实现, 桌面端白捡)
 * 4. Room KMP 数据库 (BundledSQLiteDriver 跨平台 SQLite, 桌面端可跑数据库)
 *
 * 跑法: .\gradlew :desktop:run
 *
 * # 启动性能优化 (三阶段注册)
 * 阶段1: 首屏必需 provider 同步注册 (窗口显示前) — 只注册 BookshelfScreen 渲染依赖的 provider
 * 阶段2: 显示窗口 — 让用户尽快看到界面
 * 阶段3: 后台异步注册非首屏 provider (LaunchedEffect + Dispatchers.Default) — 不阻塞首屏渲染
 */
/**
 * 进程启动参数说明: [startupArgs] 顶层声明在 DesktopCore.kt (供
 * DesktopAppRestart 复用), 本文件直接以同包名引用。
 */

/** 重启等待标记前缀: 新进程凭它等到旧进程退出后再抢单实例锁。 */
private const val RESTART_WAIT_PREFIX = "--legado-restart-wait="

fun main(args: Array<String>) {
    // 打栈开关: 对齐 Android BuildConfig.DEBUG 语义, 仅 debug 打栈。
    // build.gradle.kts 的 run 任务注入 -Dlegado.debug=true, 打包产物不注入 = 静默。
    registerJvmDebugState(System.getProperty("legado.debug")?.toBoolean() == true)
    // JCA 补齐 provider (国密/PKCS7Padding): 关 hutool 点名 BC + BC 追加到 provider 链末尾,
    // SunJCE 认识的算法行为不变 (weapi 分段加密教训见 DesktopCryptoProvider 注释)。必须最先注册。
    DesktopCryptoProvider.install()
    // 视频渲染: open-ani/mediamp (mediamp-mpv) 后端。Windows 走 Skiko Direct3D 默认渲染
    // (mpv D3D11 → 共享纹理 → Skia D3D12), macOS 默认 Metal, Linux 默认 OpenGL —— 均
    // 为各自平台默认值, 无需 (也不应) 强制 skiko.renderApi。
    // KP6: 便携模式检测 + native 库加载。必须最先执行 (早于 SingleInstanceGuard):
    // 它设置的 legado.portable.root 决定 desktopAppRootDir() 的解析结果, 而后者进程内 lazy
    // 只解析一次 —— 单实例守卫要在数据目录写 instance.lock, 提前读会把便携模式的根目录定位歪。
    // 弹窗预览的调试数据根同样是“进程内只解析一次”的根目录, 必须在它之前落到系统属性上
    // (否则预览进程会落在正式数据根, 预览里的改动直接写进正式数据)
    // 纯命令行模式 (--server): 只做与 GUI 相同的前置 (加密 provider / 运行时环境 / 崩溃处理),
    // 之后的 mpv 日志接入、单实例守卫、AWT 预热、Compose 全部不执行 (见 ServerMode.kt)
    val serverMode = isServerMode(args)
    if (!serverMode) applyDialogPreviewRoot(args)
    initDesktopRuntimeEnvironment(if (serverMode) resolveExplicitDataDir(args) else null)
    // URL 合法化统一入口: 桌面用 OkHttp 的宽松解析 (与 Android 同一实现)
    UrlCanonicalProviders.register(OkHttpUrlCanonicalizer)
    // 全局崩溃日志 (对照 app 端 CrashHandler): 必须紧跟 initDesktopRuntimeEnvironment ——
    // 落盘目录依赖它设的 legado.portable.root, 提前装会把便携模式的日志写到系统缓存目录去。
    DesktopCrashHandler.install()
    if (serverMode) {
        runServerMode(args)
        return
    }
    // mpv 日志接入 AppLog: 播放失败时 mediamp 只给出 mpv_error 码 (如 -13
    // MPV_ERROR_LOADING_FAILED), 拿不到 mpv 自己那行原因 (HTTP 状态 / Failed to recognize
    // file format / 解码器缺失)。sink 汇总 mpv 事件、JNI 层与 mediamp Kotlin 三处日志,
    // 只收 error 级 (mpv 的级数越小越严重), 免得把 verbose 灌进日志界面。
    try {
        MPVHandle.setLogHandler { msg ->
            if (msg.isError) AppLog.put("mpv: $msg")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        AppLog.put("mpv 日志接入失败: ${e.message}", e)
    }
    // 重启场景: 先等旧进程退出 (旧进程退出时 shutdown hook 才释放单实例锁),
    // 避免新进程把启动参数转发给正在退出的旧进程后自杀 (表现为“应用直接消失”)
    val effectiveArgs = waitForOldProcessIfRestart(args)
    startupArgs = effectiveArgs
    // 单实例守卫: 已有实例存活时把 args 转发过去 + 前置其窗口, 那个线程 exitProcess(0) 不返回
    // (对照 app 端 AssociationActivity singleTask)。本函数不再同步等完整套探活+bind+写 lock
    // (实测 110~166ms), 而是交给守卫线程, 主线程继续做与数据无关的初始化;
    // 判定收口点在 runDesktopApp 的 application 块开头 (awaitPrimaryDecision) ——
    // 它必须在任何配置/数据库初始化之前, 否则二次启动进程会先碰同一个 SQLite 库再退出。
    SingleInstanceGuard.startAsync(effectiveArgs)
    // 启动期原生依赖预热 (与 AWT/Swing 初始化赛跑, 两者都不写配置值也不碰数据库, 故可以抢在
    // 单实例判定之前):
    //   1) JNA —— 阶段0 构 DesktopAppConfigAccessor 时 isNightTheme 会走 JNA 读注册表,
    //      实测那一段 81~86ms, 而只加载类不真调用是没用的 (得真跑一次 probeSystemNightMode);
    //   2) AWT 字体环境 —— 首次枚举系统字体只在主线程发生时会压在闪屏构造与首帧排版前面。
    DesktopCore.warmUpNativeDependencies()
    Thread({
        try {
            probeSystemNightMode()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("系统深色模式预热失败 (不影响功能, 阶段0 会再读一次)", e)
        }
    }, "jna-warm").apply {
        isDaemon = true
        start()
    }
    // legado:// deep link 与文件关联的启动参数**不在这里消费**: 本进程可能是二次实例,
    // 守卫线程会把同一份 args 转发给首实例, 而两边都会各自入队 —— 早于单实例判定消费会让
    // 同一次双击被导入两次 (旧代码就摆在判定之前)。两者现在跟在 runDesktopApp 的
    // SingleInstanceGuard.awaitPrimaryDecision() 之后 (那里才是"本进程就是首实例"的确切点)。
    // macOS: legado:// 经 Apple Event (OpenURIHandler) 送达而非 argv, 注册 handler 承接;
    // Windows/Linux 的 Desktop.Action.APP_OPEN_URI isSupported=false, 静默跳过
    ignoreError {
        if (Desktop.isDesktopSupported() &&
            Desktop.getDesktop().isSupported(Desktop.Action.APP_OPEN_URI)
        ) {
            Desktop.getDesktop().setOpenURIHandler { event ->
                LegadoDeepLinkHandler.handle(event.uri.toString())
            }
        }
    }
    // macOS: 关联文件同样经 Apple Event (OpenFilesHandler) 送达; Windows/Linux 走 argv,
    // APP_OPEN_FILE isSupported=false 静默跳过
    ignoreError {
        if (Desktop.isDesktopSupported() &&
            Desktop.getDesktop().isSupported(Desktop.Action.APP_OPEN_FILE)
        ) {
            Desktop.getDesktop().setOpenFileHandler { event ->
                offerAssociationFiles(event.files.map { it.absolutePath })
            }
        }
    }
    runDesktopApp()
}

/**
 * 重启场景: 新进程启动参数里带 `--legado-restart-wait=<pid>` 时, 等到旧进程退出再继续。
 *
 * 旧进程 [io.legado.desktop.help.DesktopRegexErrorHandler.restartApp] 会先拉起本进程再
 * `exitProcess(0)`; 单实例锁 (instance.lock) 由旧进程的 shutdown hook 在退出时释放, 故新进程
 * 必须先等旧进程死掉, 否则 [SingleInstanceGuard.startAsync] 的探活会把参数转发给正在退出的
 * 旧进程后自杀。最多等 [RESTART_WAIT_TIMEOUT_MS], 超时后继续 (残留进程按陈旧 lock 接管)。
 */
private fun waitForOldProcessIfRestart(args: Array<String>): Array<String> {
    val waitArg = args.firstOrNull { it.startsWith(RESTART_WAIT_PREFIX) } ?: return args
    val rest = args.filterNot { it.startsWith(RESTART_WAIT_PREFIX) }.toTypedArray()
    val pid = waitArg.substringAfter('=').toLongOrNull() ?: return rest
    val old = runCatching { ProcessHandle.of(pid) }.getOrNull()?.orElse(null) ?: return rest
    if (old.isAlive) {
        val deadline = System.currentTimeMillis() + RESTART_WAIT_TIMEOUT_MS
        while (old.isAlive && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
    }
    return rest
}

private const val RESTART_WAIT_TIMEOUT_MS = 30_000L

/**
 * 解析启动参数中的 legado://`/`yuedu:// deep link, 经 [LegadoDeepLinkHandler] 记录,
 * 待 [DeepLinkImportHost] 在窗口内消费弹导入对话框。
 *
 * # 各 OS 系统级 URL protocol 注册 (让浏览器点 `legado://` 链接能唤起本应用)
 *
 * - **Windows**: 运行时注册 `HKCU\Software\Classes\<scheme>` (空字符串值 `URL Protocol` +
 *   `shell\open\command` 默认值 `"<exe>" "%1"`), 见 [DesktopUrlProtocol];
 *   jpackage MSI / 便携 zip 产物启动时自动完成, per-user 无需管理员权限。
 * - **Linux**: 运行时写 `~/.local/share/applications/legado.desktop`
 *   (`MimeType=x-scheme-handler/legado;x-scheme-handler/yuedu;` + `Exec="<launcher>" %u`)
 *   并 `xdg-mime default` 设为默认 handler, 见 [DesktopUrlProtocol]。
 * - **macOS**: 打包期把 `CFBundleURLTypes` (CFBundleURLSchemes=[legado,yuedu]) 注入
 *   app bundle Info.plist (desktop/build.gradle.kts nativeDistributions.macOS.infoPlist);
 *   运行时回调走 Apple Event, 由 main() 里的 Desktop.setOpenURIHandler 承接 (非 argv)。
 */
private fun handleDeepLinkArgs(args: Array<String>) {
    // 一次启动/转发可能携带多个 legado:// (LegadoDeepLinkHandler 内部有队列), 旧实现只取首个
    args.filter { LegadoDeepLink.isDeepLink(it) }.forEach { url ->
        if (!LegadoDeepLinkHandler.handle(url)) {
            // 文案不写死"缺 src 参数": parse 对未知 host/路径同样返回 null
            AppLog.put("deep link 解析失败 (缺 src 参数或 scheme/路径非法): $url", tag = TAG)
        }
    }
}

/**
 * 文件关联待分发队列 (对照 [LegadoDeepLinkHandler.pending] 的投递语义)。
 *
 * 三个投递方都可能早于首帧: argv 冷启动、macOS Apple Event、单实例转发;
 * [FileAssociationDispatch] 打开书籍要 navigator, 而它到首帧组合才注册, 故一律先入队,
 * 由窗口内 LaunchedEffect 订阅后分发。
 */
internal val pendingAssociationFiles = MutableStateFlow<List<String>>(emptyList())

/** 投递关联文件路径 (空列表直接忽略); 线程安全, 各投递方可在任意线程调用。 */
internal fun offerAssociationFiles(paths: List<String>) {
    if (paths.isEmpty()) return
    pendingAssociationFiles.update { it + paths }
}

/**
 * 投递"从启动参数里挑出来的关联文件地址" (argv 冷启动与单实例转发两条链共用本判据)。
 *
 * 上一版两个调用点 (冷启动 argv 与单实例转发) 各自内联 `File(it).isFile`, 于是 Linux 的
 * .desktop `Exec="%u"` 与部分文件管理器交来的 `file:///…` URI 被整条滤掉 (裸路径判存在,
 * URI 形态永远不存在), 表现为"双击视频选 legado 后什么也不会发生"。
 */
internal fun offerAssociationArgs(args: List<String>) {
    offerAssociationFiles(args.filter { isAssociationArg(it) })
}

/**
 * 外部文件拖放进主窗口的投递入口 (见 ui/DesktopFileDrop.kt)。
 *
 * 不新写一条分发链: 拖放载荷 (Compose 给的是 `file:///…` URI 串) 走与 argv 冷启动 / 单实例
 * 转发 / macOS Apple Event 完全相同的两个口 —— 入口筛子 [isAssociationArg] + 队列
 * [offerAssociationFiles], 最终由同一个 LaunchedEffect 交给 [FileAssociationDispatch] 分发,
 * 所以"拖进来"与"双击打开"对视频/书/JSON/不支持的分流一模一样。
 *
 * 被筛子滤掉的 (拖的是目录 / 文件已不在) 必须出声: 静默丢弃的表现就是"拖进去什么也没发生"。
 * 多个文件全部投递 (一次拖 N 个 = 按顺序分发 N 次, 同双击 N 次)。
 */
internal fun offerDroppedFiles(files: List<String>) {
    if (files.isEmpty()) return
    val accepted = files.filter { isAssociationArg(it) }
    offerAssociationFiles(accepted)
    val rejected = if (accepted.size == files.size) return else files - accepted.toSet()
    val name = rejected.first().trimEnd('/', '\\')
        .substringAfterLast('/').substringAfterLast('\\')
    UiToasts.show(
        if (rejected.size == 1) "不支持的文件: $name" else "不支持的文件 (${rejected.size} 项)",
        true
    )
    AppLog.put("拖放入口筛掉 ${rejected.size} 项: $rejected", tag = TAG)
}

/**
 * 参数是否能交给 [FileAssociationDispatch] 处理: 排除 deep link, 其余按两种形态判存在性 ——
 * 裸绝对路径 (Windows 双击 / macOS Apple Event) 与 file URI。
 * URI → 本地文件复用 shared 的 [desktopResolveStoredRef] (自带百分号解码与 Windows 盘符
 * 前导斜杠处理), 不在桌面端再写一份解析; 解析异常时按形态放行, 由分发链自行报错。
 * 真正的"是不是视频 / 是不是书"判定在分发链里做 (shared 已定稿), 这里只做入口筛子。
 */
private fun isAssociationArg(arg: String): Boolean {
    if (LegadoDeepLink.isDeepLink(arg)) return false
    if (!arg.startsWith("file:", ignoreCase = true)) return File(arg).isFile
    return runCatching { desktopResolveStoredRef(arg).isFile }.getOrDefault(true)
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
private fun runDesktopApp() = application {
    // ==================== 阶段1: 首屏必需 provider 同步注册 (窗口显示前) ====================
    // 目标: 只注册首屏 (BookshelfScreen) 渲染依赖的 provider, 让窗口尽快显示。
    // 其余 provider 延迟到窗口显示后异步注册 (见阶段3 registerDesktopSecondaryProviders)。

    // KP6: 便携模式检测 + native 库加载已提前到 main() 首行执行 (单实例守卫要先读数据目录),
    // 此处不再重复调用; 其结果 (legado.portable.root / legado.quickjs.lib 系统属性) 对
    // 下方所有 provider 注册依然有效。
    //
    // 阶段1 核心子集 (无 UI 依赖的 provider 注册) 在
    // DesktopCore.registerEarlyProviders + registerRestProviders —— 纯命令行模式走同一
    // 注册序列, 保证两种入口的数据/配置环境等价。包含: AppLog/AppString/AndroidId/Toaster/NotificationProgress/
    // UpdateBookCallback/config+语言/AppUpdate/AppFilesDir/HTTP+jsoup/
    // DataStorage+BookImageStorage/HttpTTS 播放器工厂/JS 引擎/DefaultDataResource/数据库/
    // BookStorage/AppDb/BookHelp/ReadBookPlatform/CoverStorage。
    // remember: 只在首组合执行一次 (原实现非 remember 的注册函数本就幂等, 收敛后行为等价);
    // 阶段1 返回的 ReadBookConfigShared 已注册到 ReadBookConfigProviders, 阶段2 经
    // ReadConfigProviders() 取回同一实例注入 Compose。
    // 闪屏必须在「偏好+主题可读」的第一时间弹出, 所以它的构造提到阶段1 拆分之前。
    // 实测拆分前 show() 落在 +0.96s (同 runtime 起一个纯 AWT 窗口只 298ms), 那之前屏幕
    // 无任何反馈, 用户报的“启动卡顿/双击没反应”很大程度是这段空白。
    val splashScreen = remember { DesktopSplashScreen(DesktopThemeStoreProvider()) }
    // 返回值: 闪屏计划驻留时长 (ReadBookConfig 实例已经全局注册, 不再经返回值传递)
    val splashDuration = remember {
        registerDesktopSystemNightModeDetector()
        // 单实例判定收口点 (见 SingleInstanceGuard.startAsync): 主线程已经把 AWT/Swing 初始化
        // 吃完, 守卫那 110~166ms 在其期间并行跑完了, 所以这个等待实测接近 0;
        // 再往下就是 java.util.prefs 与 Room 数据库, 必须知道"本进程是不是首实例"。
        SingleInstanceGuard.awaitPrimaryDecision()
        // 数据目录互斥 (GUI ↔ 纯命令行模式): 两个入口共用同一个 SQLite 库与 Web 端口,
        // 单实例守卫只管 GUI 与 GUI; 拿不到锁说明已有命令行实例在跑, 直接退出不动数据。
        if (!DataRootLock.tryAcquire()) {
            AppLog.put("数据目录已被命令行实例占用, 本进程退出: ${desktopAppRootDir()}")
            javax.swing.JOptionPane.showMessageDialog(
                null,
                "已有以命令行模式运行的实例占用同一数据目录，请先关闭它。",
                "阅读",
                javax.swing.JOptionPane.ERROR_MESSAGE,
            )
            exitApplication()
        }
        // 启动参数 (deep link / 关联文件) 必须在单实例判定之后消费: 本进程若是二次实例,
        // 守卫线程已把同一份 args 转发给首实例, 两边都入队就会重复导入同一次双击
        handleDeepLinkArgs(startupArgs)
        offerAssociationArgs(startupArgs.toList())
        // 系统级 URL protocol 注册 (Windows 写 HKCU\Software\Classes\<scheme> / Linux 写 xdg-mime,
        // macOS 靠打包期 Info.plist): 异步且不阻塞启动; 放到判定之后是为了不让二次启动去做这个写入
        DesktopUrlProtocol.ensureRegisteredAsync()
        // 阶段0 (日志/字符串/AndroidId/Toast/进度/更新回调/config+语言): 闪屏所需最小集
        DesktopCore.registerEarlyProviders()
        // CF 挑战求解引擎 (书源栈 DesktopHttpProvider.okHttpClient 首次访问时按本注册与否
        // 决定是否挂 DesktopCloudflareInterceptor, 故必须早于阶段1 的任何 HTTP 访问)
        DesktopChallengeEngines.register(DesktopWebViewChallengeEngine())
        // TVBox parse=1 网页嗅探 (对照 app 端 App.kt 的 TvBoxSniffPlatforms.register
        // (AndroidTvBoxSniffer)): DesktopTvBoxSniffer 走 DesktopWebViewEngines (JNA, 只在
        // :desktop), 引擎全不可用的机器在嗅探时如实报错, 直链与 json 解析不受影响
        TvBoxSniffPlatforms.register(DesktopTvBoxSniffer)
        val duration = splashScreen.show()
        // 预热 CMP 字符串资源表: 首次取串要走 runBlocking + 资源表初始化, 实测 178~289ms。
        // 放后台线程而不是主线程: 同步预热虽然落在"闪屏可见期", 但占的是主线程, 直接拖后首帧。
        // 无主线程回跳风险已查依赖源码确认: JvmResourceReader.read() 仅 classloader 流读取,
        // getString 路径里没有 withContext(Main), 不会构成"后台持 lazy 锁等 EDT + EDT 等锁"。
        // 起在 applyDesktopLanguagePref (阶段0 已跑完) 之后: 预热与最终语言一致, 不会白跑一份错 locale。
        Thread({
            try {
                syncGetString("app_name")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.put("预热 app_name 失败", e)
            }
        }, "string-res-warm").apply {
            isDaemon = true
            start()
        }
        // 阶段1 余下重注册 (HTTP/JS/Room/存储/封面)
        DesktopCore.registerRestProviders()
        return@remember duration
    }
    // ===== 以下为阶段1 的 UI 绑定注册 (依赖 AWT/Compose/JNA, 留在 :desktop) =====
    // Windows: 设置进程级 AppUserModelID + 保证开始菜单快捷方式身份注册 (SMTC 媒体卡
    // 应用名来源; :desktop:run/java -jar 无安装注册时按官方文档自建快捷方式)。
    // 须在 AppString provider 注册之后 (快捷方式文件名取 app_name 显示名),
    // 且须在首个有任务栏按钮的窗口 (Compose 主窗口) 创建前设置;
    // 闪屏是无任务栏按钮的 JWindow, 不受此约束。
    DesktopAppUserModelId.ensureProcessAppId()
    // Toaster 链路 (登录对话框"没有请求头！"等) 统一收口到主窗口 UI toast
    // (UiToasts → UiToastHost), 不再只依赖托盘气泡 (Windows 通知设置
    // 会静默拦截 TrayIcon.displayMessage, 曾表现为 toast 无反应)
    // (Toaster/NotificationProgress provider 本体注册在上方 DesktopCore.registerCoreProviders)
    DesktopTrayNotifier.uiSender = { msg, isLong ->
        UiToasts.show(msg, isLong)
        true
    }
    // 弹窗预览入口 (共享预览页在 :ui, 进入前要切数据根并重启, 故由本端注入)
    installDialogPreviewLauncher()
    // 系统深浅色变化来源: 主窗口收到的系统设置变更消息 (Windows 才有效)
    installSystemThemeWatcher()
    // provider 图: 与纯命令行模式共用同一份注册序列 (窗口对象只由下方 DisposableEffect 注入,
    // 命令行模式里 windowHandle.window 恒为 null)
    val windowHandle = remember { DesktopWindowHandle() }
    val desktopReaderProvider = registerDesktopProviderGraph(windowHandle)
    // 偏好读取提前到此处: 关闭窗口行为与窗口尺寸恢复共用同一份实例
    val prefProvider = PreferenceProviders.get()
    // 朗读引擎 (Windows SAPI / Linux espeak / macOS say): 实现依赖 JNA,
    // 已随上方 registerDesktopProviderGraph 注册 (命令行模式共用); HttpTTS 播放器工厂
    // (DesktopHttpTtsPlayer, 纯 JVM) 已随 DesktopCore.registerRestProviders 注册
    //
    // 退出程序 (托盘菜单"退出" / 用户已选择关闭即退出): 先结束后台任务并等当前位置写回库,
    // 再结束进程。音频会话结束才把引擎当前位置落库 (与托盘菜单"停止"同一动作), 不等落库
    // 直接结束进程会丢掉当前收听位置。
    //
    // 重入保护: Windows 上隐藏/销毁窗口会被 AWT 合成一次关闭请求回调回来
    // (WWindowPeer.hide 主动调 windowClosing), 进程结束过程中的窗口销毁会再次走到这里。
    val exitRequested = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val exitProgram: () -> Unit = {
        if (exitRequested.compareAndSet(false, true)) {
            Coroutine.async {
                // 结束应用必定走到: 重入闸门已置位, 这里任一步抛错都会让进程再也退不掉
                // (之后关闭按钮与托盘"退出"全成空操作, 只能靠任务管理器杀), 故用 finally 兜底
                try {
                    ignoreError { DesktopReadAloudHost.stop() }
                    // 只在会话真在跑时才停: 未注册实现时 get() 会直接报错, 不能靠异常当分支
                    if (AudioPlayCommanders.getOrNull()?.isServiceRunning == true) {
                        AudioPlayShared.stop()
                    }
                    // 托盘先停止、随后退出时，也要等同一笔最终保存。
                    AudioPlayShared.saveReadAwait()
                    try {
                        ActiveReadBookRegistry.current?.saveReadAwait()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLog.put("退出前保存阅读进度失败", e)
                    }
                    // 缓存下载 / 书源校验 / 导出先停再退: 进程在导出写到一半时结束会留下半截文件
                    ignoreError { DesktopPlatformCapabilities.stopBackgroundTasksAwait() }
                    // 屏幕常亮由常驻子进程压住系统息屏 (macOS caffeinate / Linux systemd-inhibit):
                    // 进程退出不会带走它, 必须在这里显式撤下
                    ignoreError { DesktopKeepAwake.setWindowVisible(false) }
                    // 备份要等它落完盘: 发起即返回会被退出截断成半成品
                    try {
                        BackupShared.autoBackAwait()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLog.put("退出前自动备份失败", e)
                    }
                } finally {
                    // 结束应用改到 EDT: 原先这个动作可能在托盘菜单的协程线程上跑
                    SwingUtilities.invokeLater { exitApplication() }
                }
            }
        }
    }
    // 关闭主窗口的行为 (用户拍板 2026-10-11): 首次关闭弹一次询问, 选择被记住;
    // 选"缩小到托盘"则窗口隐藏、界面状态与后台任务继续 (对齐原版 Android 退出主界面但
    // 服务与通知继续); 选"退出程序"则与托盘菜单"退出"同路。
    var closePromptVisible by remember { mutableStateOf(false) }
    // 隐藏到托盘: 先落盘窗口位置尺寸 (隐藏期间不再有窗口组合销毁时机, onDispose 只在进程
    // 退出时跑, 期间被任务管理器结束进程就会丢尺寸); 托盘图标上不了屏则改走退出
    val hideToTray: () -> Boolean = {
        persistWindowBounds(windowHandle.window as? java.awt.Frame)
        DesktopMediaTray.hideWindow()
    }
    val closeWindow: () -> Unit = {
        // 退出过程中的窗口销毁会被 AWT 合成一次关闭请求回调回来 (WWindowPeer.hide 主动调
        // windowClosing), 此时不能再做隐藏/询问动作; 隐藏窗口同样会重入本回调, 但读同一份
        // 偏好得出同样的处置, 幂等无副作用
        if (!exitRequested.get()) {
            when {
                // 键不存在 = 未选择过: 先问。托盘不可用时没有恢复入口, 不询问也不隐藏
                // (设置页开关拨过即已选择, 与询问框共用同一个键)
                !prefProvider.contains(PreferKey.closeToTray) ->
                    if (DesktopMediaTray.traySupported()) closePromptVisible = true else exitProgram()

                prefProvider.getBoolean(PreferKey.closeToTray, false) ->
                    if (!hideToTray()) exitProgram()

                else -> exitProgram()
            }
        }
    }
    // 共享层的"再按一次退出程序"(主界面双击返回): 对照原版 Android 双击返回的分流 ——
    // 有正在播放的内容时退到后台 (界面藏起来但不打断, 原版 moveTaskToBack), 否则关闭界面
    // (原版 finish; 桌面端等价物 = 与关闭按钮同路, 走用户的关闭窗口策略)。
    //
    // 判据比原版多一项音频: 原版 finish() 只销毁界面、后台服务照旧, 音乐不会被打断;
    // 桌面端的"关闭界面"在策略为退出时会走完整退出链 (含停音频), 只判朗读会把在放的
    // 音乐一并停掉 —— 故音频会话在跑也算作内容在播。
    DisposableEffect(Unit) {
        DesktopWindowChrome.interfaceExitRequest = {
            val playing = !DesktopReadAloudHost.isPause ||
                AudioPlayCommanders.getOrNull()?.isServiceRunning == true
            if (playing && DesktopMediaTray.traySupported() && hideToTray()) {
                // 已收起到托盘, 不退出
            } else if (playing) {
                exitProgram()
            } else {
                closeWindow()
            }
        }
        onDispose { DesktopWindowChrome.interfaceExitRequest = null }
    }
    // 系统托盘: 音频/朗读活跃时给播放控制菜单 (最小化后仍可控), 同时承载 toast/进度气泡
    // (provider 本体与 4 个媒体 PlatformProvider 已随上方 registerDesktopProviderGraph 注册,
    // 命令行模式共用同一份)
    DisposableEffect(Unit) {
        DesktopMediaTray.install(
            windowProvider = { windowHandle.window },
            exitAction = exitProgram,
        )
        // 朗读控制器绑定: 托盘按 controller.state 增删朗读菜单项, 空闲时自动隐藏
        DesktopMediaTray.readAloud = ReadAloudTrayBinding(
            controller = DesktopReadAloudHost.controller,
            bookName = { DesktopReadAloudHost.bookName },
            chapterTitle = { DesktopReadAloudHost.chapterTitle },
            timeMinute = { DesktopReadAloudHost.timeMinute },
        )
        onDispose {
            DesktopMediaTray.readAloud = null
            DesktopMediaTray.uninstall()
        }
    }

    // ==================== 阶段2: 显示窗口 ====================
    // 启动闪屏已在阶段0 后、阶段1 重注册前显示 (见上方 splashScreen / 阶段1 块):
    // 目的是把“第一次有反馈”的时间从实测 +0.96s 提前到偏好就绪即弹出。
    val appName = rememberString("app_name")
    // 窗口状态记忆: 读"上次是否最大化" + 普通状态下的位置尺寸 (恢复规则用户拍板 2026-08-18):
    // - 上次最大化 → 完全不读 W/H/XY, 以 CMP 默认 800x600 创建再最大化, 于是"向下还原"
    //   回到默认小窗口, 而不是回到一个看起来满屏的坐标;
    // - 否则有记录按记录恢复, 无记录用 CMP 默认。
    val savedMaximized = prefProvider.getBoolean(PreferKey.windowMaximized, false)
    val restoreBounds = !savedMaximized && prefProvider.contains(PreferKey.windowWidth)
    // 尺寸/位置恢复无跳变: CMP 的 update 块在窗口显示前就 setSizeSafely/setPositionSafely
    // (pack + setSize/setLocation), isVisible=true 由 AwtWindow 另一个效果排到后续 EDT 任务,
    // 所以窗口第一次出现即目标尺寸位置。AWT 坐标在 Windows 缩放下是逻辑单位, 与 dp 同尺
    // (CMP 自己也是 width.dp 直转), 两侧都不乘 density。
    //
    // 初值只在首次组合读一次 (remember 而非每次重组重算): 关闭窗口会把最大化标志与
    // 位置尺寸写进这批偏好, 每次重组重读会让上面的判断在"用记忆尺寸"与"用默认尺寸"
    // 两条分支间翻转 —— 两条分支各占一个 remember 槽, 切换即重建窗口状态, 表现为
    // "最大化后关闭再恢复, 窗口不再最大化且位置回默认" (首次一次, 此后分支已稳定不再重现)。
    val savedWindowSize = remember {
        if (restoreBounds) {
            val savedW = prefProvider.getInt(PreferKey.windowWidth, 800)
            val savedH = prefProvider.getInt(PreferKey.windowHeight, 600)
            // 屏幕边界修正: 显示器分辨率/布局变化后旧坐标可能越界, 保证窗口至少有部分留在屏幕内
            // 便于拖回 (不强制完整可见, 多屏场景留有余地)
            val screenSize = java.awt.Toolkit.getDefaultToolkit().screenSize
            val minVisible = 80
            val savedX = prefProvider.getInt(PreferKey.windowX, 0)
                .coerceIn(-savedW + minVisible, screenSize.width - minVisible)
            val savedY = prefProvider.getInt(PreferKey.windowY, 0)
                .coerceIn(-savedH + minVisible, screenSize.height - minVisible)
            WindowPosition.Absolute(savedX.dp, savedY.dp) to DpSize(savedW.dp, savedH.dp)
        } else {
            WindowPosition.PlatformDefault to DpSize(800.dp, 600.dp)
        }
    }
    val windowState = rememberWindowState(
        position = savedWindowSize.first,
        size = savedWindowSize.second,
    )
    // 窗口可见性: 先以 visible=false 创建, 尺寸/最大化都在显示前应用完再置 true,
    // 窗口第一次出现即最终状态 (见下方 DisposableEffect)
    val windowVisible = DesktopWindowChrome.windowVisible
    // 本窗口前台标志: 桌面只在收起托盘/最小化时置 false (失焦不动它, 见 DesktopTitleBar.onIconifiedChanged)
    val frameForeground by AppForegroundState.isForeground.collectAsState()
    // classpath 资源加载: 手动 Skia 解码 + BitmapPainter
    val iconPainter = remember {
        runCatching {
            // 本 composable 在 EDT 上执行, 线程 contextClassLoader 不可靠, 统一走应用类加载器
            desktopAppClassLoader
                .getResourceAsStream("icon.png")?.use { decodeBytesSampled(it.readBytes(), 0) }
                ?.let { BitmapPainter(it) }
        }.onFailure { AppLog.put("任务栏图标加载失败", it) }.getOrNull()
    }
    // AppNavigator: 零薄壳导航唯一状态源 (替代旧 DesktopApp 的 20+ 并行状态字段)
    // 弹窗预览启动参数: 以调试数据根启动时直接落在预览页 (见 DialogPreviewLauncher)
    val navigator = remember {
        AppNavigator(if (isDialogPreviewLaunch()) AppRoute.DialogPreview else AppRoute.Main())
    }
    val screenModelStore = remember { ScreenModelStore() }
    // Compose 未捕获异常兜底: CMP 默认工厂 (DefaultWindowExceptionHandlerFactory) 弹的是
    // 模态 JOptionPane —— 模态窗口会禁用主窗口输入却不影响重绘, 又常被置顶的 Dialog 图层
    // 或全屏窗口遮住, 表现就是"窗口还能 resize 重排, 键鼠全部失灵"。改为只记日志不弹窗。
    // EDT 上的异常不经 Thread.setDefaultUncaughtExceptionHandler, 必须在这里单独落盘,
    // 否则"关于 → 崩溃日志"看不到任何界面侧崩溃。
    CompositionLocalProvider(
        LocalWindowExceptionHandlerFactory provides WindowExceptionHandlerFactory {
            WindowExceptionHandler { DesktopCrashHandler.handleCrash(it, "Compose 未捕获异常") }
        }
    ) {
    // 桌面歌词浮窗: 同级独立窗口 (不进主窗口内容, 不继承窗口控制条); 只在 GUI 根建窗,
    // --server 模式不经过本组合, 不会触发 AWT
    DesktopLyricOverlayWindow()
    Window(
        onCloseRequest = closeWindow,
        visible = windowVisible,
        // 按键由 shared AppKeyRouter 统一分发 (全屏 Esc 退全屏 → 统一返回链 → F5 刷新 →
        // 快捷键栈捕获/冒泡两阶段), desktop Window 不再做任何业务判断。
        //
        // 两个钩子必须分开接, 语义见 AppKeyRouter 的 KDoc (与 BackKeyHandler 的 Modifier 一致):
        //  - onPreviewKeyEvent = 捕获阶段: 抢占式快捷键 (媒体键/带修饰组合) **先于 Compose 焦点链**,
        //    否则聚焦的按钮会先吃掉空格 —— 表现为"空格触发按钮而不是播放/暂停" (用户实测)。
        //  - onKeyEvent = 冒泡阶段: 非抢占快捷键 (无修饰方向键/翻页键) 让聚焦输入框先消费,
        //    这样搜索框里打空格不会被当成播放/暂停。
        // 曾经两阶段都塞在 onKeyEvent 里 (dispatchPlatform), 于是捕获阶段实际发生在焦点之后, 抢占失效。
        onPreviewKeyEvent = { event -> AppKeyRouter.dispatchCapture(event) },
        onKeyEvent = { event -> AppKeyRouter.dispatchBubble(event) },
        title = appName,
        icon = iconPainter,
        state = windowState,
        // 控制栏方案 (用户拍板 2026-08 终版):
        // - Windows: 保持系统装饰 (decorated) + JBR CustomTitleBar —— 客户区顶到窗口顶端,
        //   标题栏整条 Compose 绘制 (深浅色/⋯菜单保留), 系统三键由 JBR 原生画在右上角
        //   (controls.dark 跟随), 拖拽/双击最大化/贴靠/Snap Layouts 全部原生。
        //   (探针实证: 纯 Win32 拦截无法实现同效果, JBR 原生机制是唯一可行路径,
        //   对照 JetBrains IDE/jewel/ab-download-manager 同款方案)
        // - Linux: undecorated 自绘控制栏 (保持原有实现不动)
        // - macOS: 原生红绿灯标题栏 (SystemDefault)
        // 真全屏 (无边框) 由 DesktopFullscreenController 在 Win32 层临时去 WS_CAPTION,
        // 与窗口是否装饰无关, 退出全屏自动还原; Windows 下同步解除/恢复 JBR 自定义标题栏
        // (见下方 LaunchedEffect)。
        // 置顶开关 (控制栏菜单切换, DesktopWindowChrome 单一状态源); SwingWindow
        // updater 同步 AWT setAlwaysOnTop
        decoration = if (Platform.isLinux()) {
            WindowDecoration.Undecorated()
        } else {
            WindowDecoration.SystemDefault
        },
        alwaysOnTop = DesktopWindowChrome.alwaysOnTop,
    ) {
        // 计数打点: 上一版文案叫“首次组合”但它在组合体内, 每次重组都触发, 会把重组误读成首帧
        // (实测启动期共 4 次进入, 其中一次本段 1068ms, 比首帧本身还贵)。改成带序号, 能分清第几次。
        val composeRound = remember { java.util.concurrent.atomic.AtomicInteger() }
        // 单实例守卫绑定主窗口: 二次启动转发到达时前置本窗口 (取消最小化 + toFront + 请求焦点);
        // DisposableEffect 保证窗口销毁后解绑, 不让守卫持有已 dispose 的 AWT Window
        // 同步注入 AWT 窗口句柄到 DesktopWindowHandle, 供 DesktopWindowController 切换全屏;
        // 同时注入任务栏媒体 (缩略图按钮/进度条) 的 HWND (窗口重建时自动重挂)
        DisposableEffect(window) {
            // 主窗口最小尺寸 (用户拍板 2026-08-13): 极窄窗口曾致 JBR 客户区布局锁死
            // (拉窄再拉宽后内容区不复原), 直接限制最小宽 300dp/高 600dp 从根上规避。
            // AWT 尺寸在 Windows 缩放下是逻辑单位, 与 dp 同尺 (CMP 自己也是 width.dp 直转),
            // 不乘 density —— 乘了会把最小尺寸抬成 375x750dp
            window.minimumSize = java.awt.Dimension(300, 600)
            // 最大化恢复: 显示前直连 setExtendedState (native WS_MAXIMIZE 样式在窗口首次显示
            // 时才应用, 所以窗口一出现就是最大化, 无"先小窗口再最大化"的过程)。
            // 必须排到下一个 EDT 任务: 本效果跑在 CMP update 块的 setSizeSafely → pack() 里
            // (窗口内容组合推迟到组件 attach), 而同一次 update 随后的 placement 分支会执行
            // window.placement = Floating → extendedState and MAXIMIZED_BOTH.inv(), 当场设会
            // 被它抹掉; 而 isVisible=true 要经"快照通知→重组→apply→launch"至少 3 个任务才排队,
            // 所以本任务夹在两者之间。
            if (savedMaximized) {
                SwingUtilities.invokeLater {
                    window.extendedState =
                        window.extendedState or javax.swing.JFrame.MAXIMIZED_BOTH
                }
            }
            // 闪屏 ↔ 主窗口交接 (对照原版 app WelcomeActivity: 闪屏期间屏幕上不存在主界面,
            // 到点 finish 才 startMainActivity)。两条规则:
            // 1) 不早退: 主窗口未就绪时闪屏一直顶着 (旧版按定时器到点就关, 中间是一片无反馈空白)。
            //    设定时长比主窗口就绪耗时时, 闪屏就多驻留一会儿 —— 这是刻意的。
            // 2) 不同框: 撤闪屏与放行主窗口排在同一次交接里, 且先撤后显。旧版是
            //    "windowVisible=true → 等 componentShown → 才关闪屏", 中间那一帧主界面会从
            //    半屏置顶闪屏的四周先露出来, 就是用户报的"启动界面没消失主界面就出来了"。
            // 窗口本体、内容组合与首帧绘制在闪屏期间已照常完成 (CMP 1.11.1: pack 使窗口
            // displayable 时已 renderImmediately 画过首帧), 所以晚点放行不会多等一次渲染。
            val revealDelay = if (splashDuration > 0) {
                (splashDuration - splashScreen.elapsedSinceShow()).coerceAtLeast(0L)
            } else {
                0L
            }
            val reveal: () -> Unit = {
                if (splashDuration > 0) splashScreen.close()
                DesktopWindowChrome.restoreWindow()
            }
            if (revealDelay > 0L) {
                Coroutine.async {
                    kotlinx.coroutines.delay(revealDelay)
                    SwingUtilities.invokeLater(reveal)
                }
            } else {
                // reveal 内含 splashScreen.close(), 该函数合同要求必须在 EDT 调用
                // (同段其它 AWT 调用都显式 invokeLater); 幂等所以重复调度无害
                SwingUtilities.invokeLater(reveal)
            }
            windowHandle.window = window
            SingleInstanceGuard.bindWindow(window)
            DesktopTaskbarMedia.attach(window)
            // 最小化 = 窗口离开屏幕, 前后台随之翻转 (收进托盘那条在 [DesktopWindowChrome] 里同步;
            // 焦点得失不改变前后台, 见 [DesktopWindowChrome.onIconifiedChanged])。阅读/漫画/视频页经
            // 本页 Lifecycle 消费, 各页不再自挂 AWTEventListener
            val foregroundListener = object : java.awt.event.WindowAdapter() {
                override fun windowIconified(e: java.awt.event.WindowEvent) =
                    DesktopWindowChrome.onIconifiedChanged(true)

                override fun windowDeiconified(e: java.awt.event.WindowEvent) =
                    DesktopWindowChrome.onIconifiedChanged(false)
            }
            window.addWindowListener(foregroundListener)
            // Windows 原生控制条 (legado_wndchrome) 的挂载在 DesktopNativeChromeHost 里做 ——
            // 组合期窗口还没 realize (isDisplayable=false), 必须等 realize 后再挂;
            // 这里只保留 onDispose 的显式 detach 兜底 (native 侧收 WM_NCDESTROY 也会自解挂, 幂等)。
            // 全屏 Esc 退全屏策略注册进 shared AppKeyRouter (消费返回 true, 优先于统一返回链);
            // 路由的 dispatchCapture 在全屏 Esc 分支最先询问本策略, 与旧 Window 层判断等价
            AppKeyRouter.registerFullscreenEsc {
                if (DesktopWindowChrome.fullscreen) {
                    PlatformServiceProviders.get().window.setFullscreen(false)
                    true
                } else {
                    false
                }
            }
            onDispose {
                // 窗口状态记忆落盘: 最大化标志直读 AWT 真值 (Frame.state 是普通字段, dispose
                // 不会改; 不依赖 CMP placement 回写, 后者经 wndchrome 最大化时可能漏报)
                persistWindowBounds(window)
                DesktopWindowChromeNative.detach()
                window.removeWindowListener(foregroundListener)
                windowHandle.window = null
                SingleInstanceGuard.bindWindow(null)
                AppKeyRouter.registerFullscreenEsc(null)
            }
        }
        // ==================== 阶段3: 后台异步注册非首屏 provider ====================
        // 用 LaunchedEffect 在窗口显示后立即启动协程注册, 不阻塞首屏渲染
        // 用 withContext(Dispatchers.Default) 在后台线程执行, 避免阻塞 UI 线程
        LaunchedEffect(Unit) {
            registerDesktopSecondaryProviders(DesktopOpenUrlProviderImpl)
            // 缓存书籍/书源校验两条后台任务的托盘呈现 (对照 app 端 CacheBookService /
            // CheckSourceService 的常驻通知); 本调用把已注册的缓存启动器包一层服务态镜像,
            // 故必须排在上面 (启动器在本函数内注册)
            DesktopTrayTaskNotifications.install()
        }
        // 升级更新日志 (对照原版 MainActivity.upVersion): 首启弹帮助, 升级弹更新日志;
        // debug 判定与 registerJvmDebugState 同源 (run 任务注入 -Dlegado.debug=true)
        LaunchedEffect(Unit) {
            upVersion(
                DesktopAppInfo.versionCode,
                System.getProperty("legado.debug")?.toBoolean() == true,
                preferenceUpVersionStore(),
            )
            // JVM 致命错误现场 (进程直接终止, 各异常处理器都跑不到): 认领属于本应用的
            // hs_err 文件搬进崩溃目录, 收到即说明上次是崩着退出的, 据此置"异常退出"标记
            if (DesktopCrashLogDirs.collectJvmFatalErrorLogs()) {
                CrashMarkerProviders.get().mark()
            }
            // 崩溃后重启提示 (对照原版 MainActivity.notifyAppCrash): 排在版本更新之后,
            // 与 app 端同一位置; 标记由 DesktopCrashHandler 落盘时置位
            notifyAppCrash(System.getProperty("legado.debug")?.toBoolean() == true)
        }
        // 文件关联分发: 队列在 main() 就可能有值 (argv 冷启动), 这里等首帧组合完成
        // (navigator 已注册) 再消费; 解压/读文件是阻塞 IO, 切 IO 线程;
        // 本 LaunchedEffect 在主窗口组合内 —— 分发任务随窗口存亡 (窗口操作寿命)
        // 本窗口持有的用户选择阶段: 队列任务用它等真回执 (不建全局 owner 表)
        val associationStages = remember { ImportStageOwner() }
        // 窗口是否真正在屏幕上: Window(visible=) 只反映托盘显隐, 最小化不改它
        // (DesktopTitleBar.onIconifiedChanged 只翻 AppForegroundState); 两者并起来,
        // 判据仍是"窗口在屏幕上", 不含焦点。
        val windowOnScreen = windowVisible && frameForeground
        // 呈现放在下方 AppTheme 内 (主题/窗口锚点齐备后再画); 这里只持有阶段与消费队列,
        // 呈现迁移不重启持有者与队列
        LaunchedEffect(associationStages) {
            pendingAssociationFiles.collect { queued ->
                if (queued.isEmpty()) return@collect
                val files = pendingAssociationFiles.getAndUpdate { emptyList() }
                withContext(Dispatchers.IO) {
                    FileAssociationDispatch.dispatchAll(
                        files,
                        onUnknownFile = { name ->
                            associationStages.confirmUnknownFile(
                                title = syncGetString("draw"),
                                message = "无法识别的文件: $name\n是否按书籍文件尝试导入？",
                                okText = syncGetString("ok"),
                            )
                        },
                    )
                }
            }
        }
        // 注入 4 个 DesktopXxxProvider, 供 commonMain AppTheme 通过 LocalXxx 取依赖
        val themeStoreProvider = remember { DesktopThemeStoreProvider() }
        val appConfigProvider = remember { DesktopAppConfigProvider() }
        val eventBusProvider = remember { SharedEventBusProvider() }
        // 阅读器注入: ReaderRoute/ReaderDrawStyle/PageViewComposable 消费, 缺省值是 error()
        // —— 未注入时打开阅读器即抛异常, 被 DesktopCoroutineExceptionHandler 吞掉后表现为输入冻结;
        // 注入实例取全局注册的同一份 (registerDesktopConfig 已注册), 与设置弹窗读写同一份配置
        val readConfigProviders = remember { ReadConfigProviders() }
        // 对话框尺寸锚点: 主窗口尺寸 (场景根处读取, 非对话框层; 随 resize 自动重组刷新)
        val dialogAnchor = LocalWindowInfo.current.containerSize
        // 覆盖物 (菜单/划词条/补全条) 的顶部安全区 = 窗口控制条高度: Windows 的控制条在
        // z-order 恒高于 Compose 画布的 native 子窗口里, Linux 自绘条也不该被菜单压住;
        // macOS 原生标题栏不占客户区, 真全屏时控制条隐藏 ⇒ 均为 0
        val overlayTopInset = if (Platform.isMac() || DesktopWindowChrome.fullscreen) {
            0.dp
        } else {
            AppTheme.DesignTokens.viewHeightLarge
        }
        CompositionLocalProvider(
            LocalDialogAnchorSize provides
                (if (dialogAnchor.width > 0) IntSize(
                    dialogAnchor.width,
                    dialogAnchor.height
                ) else null),
            LocalOverlayTopInset provides overlayTopInset,
            LocalThemeStoreProvider provides themeStoreProvider,
            LocalAppConfigProvider provides appConfigProvider,
            LocalEventBusProvider provides eventBusProvider,
            LocalReadConfigProviders provides readConfigProviders,
            LocalWebViewSlot provides { config, modifier, callbacks ->
                DesktopWebViewSlot(config, modifier, callbacks)
            },
            // 注入 Coil3 模糊封面背景到 shared 详情页路由, 覆盖 LocalBlurCoverBgSlot 兜底
            LocalBlurCoverBgSlot provides { book, coverTick, inBookshelf, isEInkMode, modifier, land ->
                SharedBlurCoverBg(book, coverTick, inBookshelf, isEInkMode, modifier, land)
            },
        ) {
            // 字体缩放: 把"界面设置→字体大小"档位接到 LocalDensity (安卓由 AppContextWrapper.wrap
            // 写进 Configuration.fontScale 生效, 不需要这一层)。未设档位时不覆写, 保留平台自身
            // fontScale (iOS 跟系统 Dynamic Type, 桌面/鸿蒙恒 1) —— 语义对照原版 getFontScale
            AppFontScaleScope {
                AppTheme {
                    // 外部文件拖放接收入口: 整个客户区都是拖放热区 (实现与选型依据见 ui/DesktopFileDrop.kt)
                    // fileDropHint = 拖放高亮的瞬时 UI 态: 只被 onFilesDroppedToWindow 写、
                    // FileDropHintOverlay 读, 不进业务状态 (ScreenModel/UiState 一律不碰)。
                    val fileDropHint = remember { mutableStateOf(false) }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .onFilesDroppedToWindow(fileDropHint)
                    ) {
                        // 文件关联的用户选择阶段 (未知文件确认): 归本窗口, 按窗口真实可见性呈现。
                        // 隐藏到托盘/最小化 → 停呈现; 仅失焦不算不可见 (对话框自身夺焦点, 用焦点判会自激)
                        ImportStageDialog(
                            owner = associationStages,
                            visible = windowOnScreen,
                        )
                        // 书源 JS 弹窗事件桥宿主: 订阅 FlowBus(SOURCE_UI_REQUEST) 弹 Compose Dialog
                        // (四端同一份, 实现见 shared/sharedUiMain 的 SourceUiEventBridgeHost)
                        SourceUiEventBridgeHost()
                        // 桌面端命令式对话框宿主: PlatformCapabilities 的同步方法经 DesktopDialogs 推请求
                        DesktopDialogHost()
                        // 首次关闭窗口的询问: 选择即记住 (写入 closeToTray), 之后不再询问
                        if (closePromptVisible) {
                            AppAlertDialog(
                                onDismissRequest = { closePromptVisible = false },
                                title = DesktopMediaTray.str("close_window", "关闭窗口"),
                                message = DesktopMediaTray.str(
                                    "close_to_tray_prompt",
                                    "是否缩小到托盘？缩小后程序与后台任务继续运行，可从托盘图标重新打开。",
                                ),
                                // 取消靠 neutral 槽 (AppAlertDialog 的 neutral 在最左)
                                neutralButton = AlertButton(DesktopMediaTray.str("cancel", "取消")) {
                                    closePromptVisible = false
                                },
                                cancelButton = AlertButton(DesktopMediaTray.str("exit", "退出程序")) {
                                    closePromptVisible = false
                                    // 定案为“退出程序”: 选过就不再询问
                                    prefProvider.putBoolean(PreferKey.closeToTray, false)
                                    exitProgram()
                                },
                                okButton = AlertButton(DesktopMediaTray.str("close_to_tray", "缩小到托盘")) {
                                    closePromptVisible = false
                                    // 先定案再隐藏: 隐藏会让 Windows 合成一次"关闭请求"重入本回调
                                    // (WWindowPeer.hide 主动回调 windowClosing), 那时读到未选择会再次弹框
                                    prefProvider.putBoolean(PreferKey.closeToTray, true)
                                    // 图标真正上屏才隐藏: 否则界面既不在屏幕上也没有恢复入口
                                    if (!hideToTray()) exitProgram()
                                },
                            )
                        }
                        // legado:// deep link 导入对话框宿主: 消费 main(args)/OpenURIHandler 经
                        // LegadoDeepLinkHandler 记录的待导入请求 (对照 app 端 AssociationActivity 分发)
                        DeepLinkImportHost()
                        // 窗口控制栏三分支: macOS 原生红绿灯 / Windows 自研 native 控制条
                        // (legado_wndchrome, 客户区顶到窗口顶 + 鼠标穿透 layered 子窗口自绘整条,
                        //  拖拽/双击最大化/贴靠/Snap Layouts 由 WM_NCHITTEST 返回值换取) /
                        // Linux 自绘全功能控制栏 (DesktopTitleBar)。
                        // 全屏时 Esc 优先退出全屏 (用户拍板 2026-08): 由 shared AppKeyRouter 的
                        // fullscreenEsc 策略 (上方 DisposableEffect(window) 注册) 在统一返回链前处理
                        if (Platform.isMac()) {
                            // macOS: 纯系统标题栏 (原生红绿灯), 深浅色/设置走设置页 (原版观感)
                            Box(Modifier.fillMaxSize()) {
                                LegadoApp(
                                    navigator = navigator,
                                    screenModelStore = screenModelStore,
                                )
                                desktopReaderProvider.TextSelectionHost()
                                ReaderImageActionMenu.Host()
                                ReaderDictWord.Host()
                            }
                        } else {
                            // Windows: 控制条整条由 native (legado_wndchrome) 画在鼠标穿透的 layered
                            //   子窗口里, 命中测试全在 native WndProc —— Compose 侧只留等高空位 +
                            //   DesktopNativeChromeHost 推主题色/标题/图标并承接按键回调。
                            // Linux: 保持自绘全功能控制栏 (DesktopTitleBar) 不动。
                            if (Platform.isWindows()) {
                                DesktopNativeChromeHost(
                                    appName = appName,
                                    window = window,
                                    themeStore = themeStoreProvider,
                                    navigator = navigator,
                                )
                            }
                            Column(Modifier.fillMaxSize()) {
                                if (!DesktopWindowChrome.fullscreen) {
                                    if (Platform.isWindows()) {
                                        // native 控制条的占位: 必须显式涂同色底, 见 ChromeStripSpacer
                                        ChromeStripSpacer()
                                    } else {
                                        DesktopTitleBar(
                                            appName = appName,
                                            icon = iconPainter,
                                            window = window,
                                            windowState = windowState,
                                            themeStore = themeStoreProvider,
                                            navigator = navigator,
                                            onCloseRequest = closeWindow,
                                        )
                                    }
                                }
                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                    LegadoApp(
                                        navigator = navigator,
                                        screenModelStore = screenModelStore,
                                    )
                                    // 阅读页浮动菜单宿主放与页面同一可用区, 坐标系与页面完全对齐, 无需手动补偿控制条高度
                                    desktopReaderProvider.TextSelectionHost()
                                    ReaderImageActionMenu.Host()
                                    ReaderDictWord.Host()
                                }
                            }
                        }
                        // 拖放反馈遮罩: 文件被拖进窗口期间盖在页面之上的一层 (落下/拖出即撤销);
                        // 放 Toast 宿主之前 = 高亮不会压住 Toast 文案 (如"不支持的文件")
                        FileDropHintOverlay(fileDropHint)
                        // 窗口内 Toast 宿主: 顶层 Overlay 渲染 (居底 48dp, 独立层不被页面覆盖, 天然穿透点击)
                        UiToastHost()
                        // 媒体播放组件按需下载弹框宿主 (视频页与桌面音频共用一套 mpv natives, 两处都由
                        // DesktopMediaRuntime 推同一个状态; 挂最后 = Z 序高于 Toast, 进度不会被气泡遮住)
                        DesktopMediaRuntimeHost()
                    }
                }
            }
        }
    }
    }
}

/**
 * 落盘窗口位置尺寸 (最大化/真全屏时保留上次记录不覆盖)。
 *
 * 退出与关闭到托盘两个路径都要: 隐藏期间窗口不销毁, 进程被强杀时靠这份记录回到原位。
 */
private fun persistWindowBounds(window: java.awt.Frame?) {
    if (window == null) return
    val p = PreferenceProviders.get()
    val maximized = (window.extendedState and javax.swing.JFrame.MAXIMIZED_BOTH) != 0
    p.putBoolean(PreferKey.windowMaximized, maximized)
    if (!maximized && !DesktopWindowChrome.fullscreen) {
        p.putInt(PreferKey.windowWidth, window.width)
        p.putInt(PreferKey.windowHeight, window.height)
        p.putInt(PreferKey.windowX, window.x)
        p.putInt(PreferKey.windowY, window.y)
    }
}

/**
 * 阶段1 的 UI 绑定 provider 图 (依赖 AWT/Compose/JNA/skia/mediamp)。
 *
 * GUI 与纯命令行模式共用本函数: 两边的差异只在窗口相关动作 (闪屏/托盘/任务栏/窗口监听),
 * 能力注册必须一致 —— 否则命令行模式会缺阅读、漫画、视频、朗读、图片加载等链路。
 *
 * @param windowHandle 窗口句柄持有者; 命令行模式传未注入窗口的实例 (window 恒为 null)
 * @return 阅读页平台 provider (GUI 需要它在窗口内挂浮动菜单宿主)
 */
internal fun registerDesktopProviderGraph(windowHandle: DesktopWindowHandle): DesktopReaderPlatformProvider {
    // Compose UI 类型的 JVM 图片加载器 (SingletonImageLoader + BookImageLoaders, 依赖 ImageBitmap)
    registerJvmBookImageLoader()
    // 注册桌面端 ScreenInfoProvider (Toolkit.getDefaultToolkit().screenSize),
    // 供 shared commonMain 经 ScreenInfoProviders.get() 读屏幕尺寸; 读取在首次消费时
    registerDesktopScreenInfoProvider()
    // 注册桌面端 PlatformCapabilities (供 shared 经 PlatformCapabilityProviders.get() 取能力)
    PlatformCapabilityProviders.register(DesktopPlatformCapabilities)
    // 注册桌面端 PlatformServices (必须早于首批业务调用: shared 侧一律 PlatformServiceProviders.get(),
    // 未注册即 error, 不再有静默回退分支)
    // windowHandle 在 Window 组装后由 DisposableEffect 注入 AWT 窗口, 供全屏切换
    PlatformServiceProviders.register(
        DesktopPlatformServices(
            DesktopPlatformCapabilities,
            windowHandle
        )
    )
    // 朗读引擎 (Windows SAPI / Linux espeak / macOS say): 依赖 JNA, 引擎实例惰性创建
    // (HttpTTS 播放器工厂无 UI 依赖, 已随 DesktopCore.registerRestProviders 注册)
    TtsEngineProvider.register(DesktopSystemTtsEngine())
    // 4 个媒体 PlatformProvider (避免 Reader/Audio/Manga/Video Route 报 "platform unavailable"):
    // - Reader: DesktopReadMenuController 功能性菜单 (导航/章节/夜间模式)
    // - Audio: 复用 shared AudioPlayScreenContent + 桌面端 slots (封面/模糊背景/歌词/对话框)
    // - Manga: Coil3 AsyncImage 渲染 + ColorMatrix 灰度/颜色滤镜
    // - Video: MPV 播放器 (SwingPanel + nativeHwnd 桥接, Windows 用 WComponentPeer getHwnd)
    val desktopReaderProvider = DesktopReaderPlatformProvider()
    ReaderPlatformProviders.register(desktopReaderProvider)
    // 阅读排版度量: 注册 Skia 真实字形度量, 取代 SimpleTextMeasurer 等宽近似
    // (字形来源与 PageContentCanvas 的 loadReaderFontFamily / FontFamily.Default 同源)
    registerSkiaTextMeasurer()
    // 阅读页内嵌图片 (PDF 单图页 / EPUB 插图): 排版取尺寸 + 绘制取位图
    registerReaderImageResolver()
    AudioPlayPlatformProviders.register(SharedAudioPlayPlatformProvider)
    MangaReaderScreenModel.Providers.register(DesktopMangaReaderPlatform)
    VideoPlayPlatformProviders.register(MediampVideoPlayPlatformProvider(windowHandle))
    // 漫画插件宿主 (扩展目录扫描 + dex2jar 装载; 兼容层 Injekt 绑定/取数委派/图片获取/
    // 管理页服务已随 DesktopCore.registerRestProviders 同步注册)
    MangaExtensionHostProviders.register(DesktopMangaExtensionHost())
    // 启动即装载扩展注册表 (后台异步): 虚拟行同步/登录标记/取数委派依赖注册表内存态,
    // 不能等首次进插件管理页才装载 (Android/桌面同语义)
    MangaExtensionManager.init()
    return desktopReaderProvider
}

/**
 * 后台异步注册非首屏必需的 provider (启动性能优化), GUI 与纯命令行模式共用。
 *
 * 首屏 (BookshelfScreen) 只依赖 AppDbProviders + BookHelpProviders + BookStorageProviders
 * (已在阶段1同步注册), 其余 provider 在窗口显示后用 [LaunchedEffect] + [withContext]
 * 在后台线程顺序注册, 保持原依赖关系:
 * - registerDesktopAudioPlayProviders 依赖 SourceHelpAccessors + WebBookProviders + JsEngines + OkHttpClientProviders
 *   (必须在它们之后注册)
 *
 * 无 UI 核心子集在 DesktopCore.registerSecondaryCoreProviders()
 * (原 0/0.5/1/4/5(zip)/7/8/9/10/10b(正则)/11/11b(UserAgent)/13b 步, 顺序保持; 8b 的
 * Web 服务 provider 已提到阶段1 同步注册, 见 DesktopCore.registerRestProviders),
 * 本函数只保留 UI 绑定子集 + 尾部启动任务调度。
 *
 * @param openUrlProvider 书源 openUrl 的实现: GUI 弹确认框, 命令行模式一律拒绝
 */
internal suspend fun registerDesktopSecondaryProviders(openUrlProvider: OpenUrlProvider) {
    withContext(Dispatchers.Default) {
        // ===== 核心子集 (无 UI 依赖): 见 DesktopCore.registerSecondaryCoreProviders 注释 =====
        DesktopCore.registerSecondaryCoreProviders()
        // ===== UI 绑定子集 (依赖 Compose/AWT/JNA/skia/mediamp, 留在 :desktop) =====
        // 原 3. BackstageWebView (内嵌浏览器引擎: Windows 走系统自带 WebView2 Runtime;
        //    引擎缺失时 create 仍抛 UnsupportedOperationException 由调用方 runCatching 回退 HTTP)
        registerDesktopBackstageWebView()
        // 原 5. CbzFile 位图 provider (SharedBitmapProvider; ZipFileWrapperFactory 已在核心子集注册)
        BitmapProviders.register(SharedBitmapProvider)
        // EPUB/ZIP 使用共享读取实现，PDF 渲染后端由桌面端注入。
        PdfRenderProviders.register(DesktopPdfRenderPort)
        registerDesktopFileBookAccessor(PdfFileShared)
        // 原 11. Web 服务封面/插图 provider (字节流实现见 DesktopImageControllerProvider);
        //    未注册时 BookController.getCover/getImg 抛 IllegalStateException
        ImageControllerProviders.register(DesktopImageControllerProvider())
        // 原 11b. OpenUrl provider: 由调用方选择实现 (GUI 确认框 / 命令行一律拒绝)
        OpenUrlProviders.register(openUrlProvider)
        // 原 11c. 书源验证 UI provider (图片验证码走 Swing 输入框, 网页验证给明确报错)
        //      依赖 OkHttpClientProviders (阶段1, 拉验证码图片) + Toasters (已注册);
        //      未注册时 JS 触发验证会 IllegalStateException 裸抛
        registerDesktopVerificationUiProvider()
        // 原 13. AudioPlay (依赖 AppDbProviders + BookHelpProviders + SourceHelpAccessors + WebBookProviders
        //     + JsEngines + OkHttpClientProviders, 必须最后注册)
        registerDesktopAudioPlayProviders()
        // 原 13a. 系统媒体控制 (SMTC 卡片写入端 + 朗读宿主, 判定见 shared SystemMediaControl)
        registerDesktopSystemMediaControl()
        // 注: TTS 引擎 + HttpTTS 播放器工厂已提前到阶段1同步注册 (无依赖, 消除开窗即朗读的竞态)
        // ZIP 解压 provider
        registerDesktopArchiveProvider()
        // 系统 TTS 引擎后台预热 (推迟至阶段3窗口显示后, 避免首屏前唤醒 COM/子进程)
        (TtsEngineProvider.get() as? DesktopSystemTtsEngine)?.warmUpAsync()

        // ===== 尾部启动任务 (原 15/16 步, 逐行等价逻辑在 DesktopCore.startupBackgroundTasks) =====
        DesktopCore.startupBackgroundTasks()
        // 注: 原先这里还有一发 `MpvMediampPlayer.prepareLibraries()` 预解包 (上一轮从 main() 推迟过来的)。
        // 已删除: 用户拍板把 mpv 运行时从发布 classpath 摘掉、改"视频与本地音频首次播放时按需下载",
        // 摘掉后无参 prepareLibraries() 会因找不到清单资源报 IllegalStateException, 启动期只会多出噪声日志。
        // 媒体运行时的准备改由播放平台层 (MediampVideoPlayPlatformProvider / DesktopAudioPlayer) 触发。
    }
}

/**
 * KP6 桌面端运行时环境初始化 (便携模式 + native 库加载)。
 *
 * 核心逻辑 (系统属性设置 + native 库定位) 在
 * [DesktopCore.initRuntimeEnvironment]; 本函数只负责 :desktop 特有的定位输入:
 * - 便携模式: 经 `compose.application.resources.dir` 定位 exe 所在目录, 数据存其同级 data/
 *   (编译期 InstallType 控制行为, InstallType 是 desktop/build.gradle.kts 生成类)
 * - 显式数据根 (命令行模式 --data-dir / -Dlegado.data.dir) 优先于安装类型推导
 * - quickjs native: 从 resourcesDir (打包后 = app/{packageName}/, 含 copyQuickjsNativeToResources
 *   task 纳入的 legado_quickjs.dll) 直接定位; 开发期目录无 dll → 不设属性,
 *   Platform.kt 候选3 从当前目录向上递归找 modules/quickjs 构建产物
 *
 * 开发期默认 dev (build.gradle.kts 默认值), 保护项目源码树不被污染。
 */
internal fun initDesktopRuntimeEnvironment(explicitDataDir: File? = null) {
    // 打包布局缺失 (开发期直起 / 手工 java -cp) 时 resDirFile 为 null,
    // 但 explicitDataDir 仍要落下去, 否则 --data-dir 在开发期静默失效
    val resDirFile = System.getProperty("compose.application.resources.dir")
        ?.takeIf { it.isNotEmpty() }
        ?.let(::File)
        ?.takeIf { it.isDirectory }

    // 便携模式: resDirFile 指向 app/<packageName>/ (jar + 资源所在目录),
    // 其 parentFile = jpackage package root (exe 所在目录的同级)。
    // portable 模式数据存 exe 同级 dataDir; installed/dev 模式传 null (走 portable.txt 标记
    // 检测 / 系统数据目录), 仅日志记录安装模式。
    // explicitDataDir 非空 (命令行模式 --data-dir / -Dlegado.data.dir) 时优先于安装类型推导。
    val dataDir = when {
        explicitDataDir != null -> explicitDataDir
        !InstallType.IS_PORTABLE -> null
        resDirFile == null -> null
        else -> {
            val exeDir = resDirFile.parentFile?.parentFile ?: resDirFile.parentFile
            File(exeDir, "data")
        }
    }
    if (resDirFile != null && explicitDataDir == null && !InstallType.IS_PORTABLE) {
        // 刻意不调 syncGetString: 本函数在 main() 第一行路径上, 取一次 CMP 字符串会把整套资源系统
        // 同步初始化 —— 实测 (-Xlog:class+load) MainKt 类在 0.075s, 而 DesktopCore 要到 0.536s
        // 才首次出现, 中间 461ms 全耗在这一句日志上; 而 CI 打便携包不传 -Plegado.installType
        // (_desktop.yml 只传 -PappVersion), 等于每个便携用户白付 0.46 秒换一条提示。
        // 日志改 ASCII 字面量, 不进资源系统; 真正需要字符串的地方 (闪屏之后) 再预热。
        AppLog.put(
            "install mode = ${InstallType.TYPE} (not portable); " +
                "data root falls back to portable.txt detection or system location",
            tag = TAG,
        )
    }

    val osName = System.getProperty("os.name").lowercase()
    val libName = when {
        osName.contains("windows") -> "legado_quickjs.dll"
        osName.contains("mac") || osName.contains("darwin") -> "liblegado_quickjs.dylib"
        else -> "liblegado_quickjs.so"
    }
    val libFile = resDirFile?.let { File(it, libName).takeIf { file -> file.isFile } }
    DesktopCore.initRuntimeEnvironment(dataDir, libFile)
}
