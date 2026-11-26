package io.legado.app.help.config

import io.legado.app.api.controller.registerNativeBookControllerProviders
import io.legado.app.constant.registerNativeAndroidId
import io.legado.app.data.registerIosAppDbAccessor
import io.legado.app.data.registerIosDatabaseDriver
import io.legado.app.help.archive.registerNativeArchiveProvider
import io.legado.app.help.book.registerNativeBookHelpAccessor
import io.legado.app.help.book.registerNativeBookImageStorage
import io.legado.app.help.book.registerNativeBookStorage
import io.legado.app.help.storage.registerNativeDataStorage
import io.legado.app.help.book.registerIosLocalBookLocator
import io.legado.app.help.book.registerNativeContentProcessorAccessor
import io.legado.app.help.crash.CrashMarkerProviders
import io.legado.app.help.crash.IosCrashHandler
import io.legado.app.help.crash.LocalConfigCrashMarkerProvider
import io.legado.app.help.crash.NativeCrashLogWriter
import io.legado.app.help.file.registerIosAppFilesDir
import io.legado.app.help.file.registerNativeFileDownloader
import io.legado.app.help.http.registerIosBackstageWebView
import io.legado.app.help.http.registerIosChallengeSolver
import io.legado.app.help.image.IosImageOps
import io.legado.app.help.image.NativeBitmapProvider
import io.legado.app.help.image.registerIosBookImageLoader
import io.legado.app.help.image.registerReaderImageResolver
import io.legado.app.help.log.registerNativeAppLogHost
import io.legado.app.help.regex.registerNativeRegexErrorHandler
import io.legado.app.help.http.registerDefaultIosCookieStoreProvider
import io.legado.app.help.http.registerNativeHttpProvider
import io.legado.app.help.http.registerSharedCookieJarBridge
import io.legado.app.help.media.registerIosMediaNotificationController
import io.legado.app.help.notification.registerIosNotificationProgress
import io.legado.app.help.registerComposeDefaultDataResourceProvider
import io.legado.app.ui.association.registerUiRuleSubAutoUpdateHook
import io.legado.app.ui.compose.platform.registerComposeStringProviders
import io.legado.app.help.registerNativeDirectLinkUploadProviders
import io.legado.app.help.registerNativeExploreKindsCacheProvider
import io.legado.app.help.registerNativeFileCacheProvider
import io.legado.app.help.registerNativeSourceCacheProvider
import io.legado.app.help.service.registerIosBackgroundTasks
import io.legado.app.help.service.registerIosCacheBookServiceNotifications
import io.legado.app.help.service.registerIosServiceLauncher
import io.legado.app.help.service.registerNativeUpdateBookCallback
import io.legado.app.help.source.registerNativeSourceHelpAccessor
import io.legado.app.help.source.registerNativeSourceProviders
import io.legado.app.help.source.registerNativeVerificationUiProvider
import io.legado.app.help.storage.registerNativeBackupRestoreHook
import io.legado.app.help.toast.registerIosToaster
import io.legado.app.help.tts.IosHttpTtsPlayer
import io.legado.app.help.tts.TtsEngineProvider
import io.legado.app.help.tts.registerIosSystemTtsEngine
import io.legado.app.help.ui.registerIosOpenUrlProvider
import io.legado.app.help.ui.registerNativeUserAgentProvider
import io.legado.app.model.fileBook.BitmapProviders
import io.legado.app.model.fileBook.IosPdfRenderPort
import io.legado.app.model.fileBook.PdfRenderProviders
import io.legado.app.model.fileBook.registerIosFileBookAccessor
import io.legado.app.model.registerIosAudioPlayCommanders
import io.legado.app.model.registerIosReadBookPlatform
import io.legado.app.model.registerNativeCacheBookCallback
import io.legado.app.model.script.registerNativeJsEngines
import io.legado.app.model.webBook.registerNativeWebBookProviders
import io.legado.app.ui.IosNotificationPublisher
import io.legado.app.ui.IosShareInbox
import io.legado.app.ui.book.changesource.registerNativeChangeBookSourcePlatform
import io.legado.app.ui.book.manage.registerNativeBookshelfManagePlatform
import io.legado.app.ui.book.read.page.provider.registerSkiaTextMeasurer
import io.legado.app.utils.IosRuleRegex
import io.legado.app.utils.RuleRegexes
import io.legado.app.utils.ScreenInfoProviders
import io.legado.app.utils.registerIosScreenInfoProvider
import io.legado.app.utils.registerRuleRegexForJsonPath
import platform.UIKit.UIDevice
import platform.UIKit.UIScreen
import kotlin.concurrent.Volatile

@Volatile
private var providersRegistered = false

/**
 * iOS 宿主启动早期的统一 provider 注册入口。
 *
 * 调用方: iOS 宿主 `application(_:didFinishLaunchingWithOptions:)` (见 iosApp/iOSApp.swift 的
 * AppDelegate; BGTaskScheduler 注册也挂在本函数末尾, 同一条启动链)。
 * 只认第一次调用: 重复注册会换掉 prefs/AppConfig/Room 实例, 旧实例的 pref 与系统深色监听
 * 留在全局表里不摘 (见 NativeSystemTheme.listeners / PreferenceChangeNotifier)。
 *
 * 注册顺序约束 (与 desktop Main.kt / registerOhosProviders 对齐):
 * 1. registerIosAppFilesDir 最先 (其他 provider 持久化目录依赖 AppFilesDirs)
 * 1.05 字符串通道须排在 Toaster 之前, Toaster 须在 registerNativeAppLogHost 之前
 *    (AppLog 的 toast 出口走 Toasters, 晚于 host 注册则初始化期 `AppLog.put(toast = true)`
 *    直接抛 (Toasters 未注册); IosToaster 只依赖 UIKit, 按钮文案经 syncGetString 查
 *    composeResources, 故字符串通道须排在 Toaster 之前)
 * 2. registerIosPreferenceProvider 在 registerNativeAppLogHost 之前 (log host 的 recordLog 门直读
 *    PreferenceProviders), 也在 AppConfigAccessor 之前 (委托 PreferenceProvider)
 * 3. registerNativeHttpProvider 在数据库/书籍缓存之前
 * 4. registerIosDatabaseDriver / BookStorage / BookImageStorage / LocalBookLocator 在文件目录之后
 *    (路径从 AppFilesDirs 派生)
 * 5. AppDbAccessor / BookHelpAccessor / SourceHelpAccessor / SourceCacheProvider /
 *    FileCacheProvider 在数据库之后; SourceCache 未注册时 JS cache.get/put 失败被
 *    runCatching 吞掉 (书源变量缓存失效), FileCache 未注册时文件层抛 IllegalStateException
 * 6. registerNativeJsEngines 在任何 JS eval / JsBindings 构造之前 (未注册会 checkNotNull 失败)
 * 7. registerIosSystemTtsEngine 在 JsEngines 之后; UpdateBookCallback 须在 Toaster +
 *    NotificationProgress 之后、ServiceLauncher 之前
 *
 * 各 provider 均为真实实现: Preference (NSUserDefaults) / Database (Room KMP +
 * NativeSQLiteDriver) / HTTP (Ktor CIO 包装 KmpHttpClient) / 缓存 (NSFileManager) /
 * JS 引擎 (quickjs cinterop, 与 Android/Desktop 统一) + ImageOps (UIKit 真实像素) /
 * TTS (AVSpeechSynthesizer) / Toaster / NotificationProgress / ServiceLauncher
 * (NativeUpdateBookCallback 桥接 NotificationProgresses + Toasters, 与 desktop 同步)。
 */
fun registerIosProviders() {
    if (providersRegistered) return
    providersRegistered = true

    // 0. 崩溃捕获 (未捕获异常钩子 + 原生信号标记) 必须在最前: 本函数内任一 provider 注册抛异常
    // 都会中断整条链, 而后面未注册的 provider (如 ScreenInfoProviders) 后续会硬崩 ——
    // 捕获装在链首才能留下现场
    IosCrashHandler.install()
    // 0.1 异常退出标记的读取通道: 原生信号处理器只写标记文件, 这里让启动期提示能消费它
    // (偏好通道覆盖未捕获异常路径; 两条都查、都清)
    CrashMarkerProviders.register(
        LocalConfigCrashMarkerProvider { NativeCrashLogWriter.crashCandidateDirs() }
    )

    // 1. 文件系统目录 (其他 provider 持久化依赖)
    registerIosAppFilesDir()

    // 1.05 字符串 provider (syncGetString 与 appString 两条同步通道: model/help 层异常、
    // 翻页边界提示、Toaster 按钮文案等; 未注册时两条通道均返回 key 名, 运行期可见为
    // "no_prev_page" 之类原始 key。零平台依赖顺序无关, 只须在任何取值调用之前)
    registerComposeStringProviders()
    // 规则订阅每日自动更新的导入实现 (复用 :ui 的导入链, 见 RuleSubAutoUpdateHook)
    registerUiRuleSubAutoUpdateHook()

    // 1.06 Toaster (须在 AppLog 宿主之前: AppLog.put(toast = true) 的 toast 出口走 Toasters,
    // 晚注册则初始化期的提示直接抛; IosToaster 只依赖 UIKit, 拿不到 vc 时 NSLog 兜底。
    // 按钮文案走 syncGetString("ok"), 故须在字符串通道注册之后)
    registerIosToaster()

    // 1.07 Preference provider (须在 AppLog 宿主之前: 宿主的 recordLog 门直读 PreferenceProviders,
    // 晚注册则这中间的 AppLog.put 全按 recordLog=false 走, 不落盘)
    registerIosPreferenceProvider()

    // 1.1 AppLog 宿主 (日志落盘到 {filesDir}/logs, 供 CrashLogProvider 收集;
    // 须在 AppFilesDirs 之后 (日志目录从 filesDir 派生)、任何 AppLog.put 之前)
    registerNativeAppLogHost()

    // 1.15 正则替换超时处理器 (超时提示走 Toasters, 崩溃落盘走 NativeCrashLogWriter;
    // 须在 Toaster/AppLog/AppFilesDirs 之后、registerNativeWebBookProviders() 之前)
    registerNativeRegexErrorHandler()

    // 1.16 规则正则引擎 (书源/替换/目录规则的 `##匹配##替换`、`:regex`、正文去重标题、
    // JSONPath 的 match() 均经它执行):
    // K/N stdlib 的 kotlin.text.Regex 匹配按迭代次数递归 (GroupQuantifierSet 每消费一次分组体
    // 递归一层), 复杂书源规则实测递归 2969 帧后写穿线程栈保护页直接闪退, 且无中断检查点 ——
    // 超时后线程会持续占满一核。换成系统 NSRegularExpression (ICU: 回溯状态在堆上, 栈用量
    // 不随模式复杂度增长), 时间上限经 NSMatchingReportProgress 回调实现。
    // 须在 1.15 之后 (超时副作用走 RegexErrorHandlers)、任何规则解析之前
    RuleRegexes.register(IosRuleRegex)
    registerRuleRegexForJsonPath()

    // 2. 配置 provider (AppConfigAccessor 委托 1.07 已注册的 PreferenceProvider)
    registerNativeAppConfigAccessor()

    // 2.3 设备标识注入 (identifierForVendor, 取不到回退落盘 UUID; BaseSource 登录信息加密依赖 ≥16 字符)
    registerNativeAndroidId(UIDevice.currentDevice.identifierForVendor?.UUIDString)

    // 2.4 备份密码 provider (读 PreferenceProviders "password", 与 app 端 LocalConfig.password 同 key)
    registerNativePasswordProvider()

    // 2.5 主题配置 provider (文件持久化 themeConfig.json, 与 app 端 ThemeConfig 同格式; 替换原内存版)
    ThemeConfigProviders.register(FileThemeConfigProvider())
    // 2.5.1 系统深色初值 + 启动期无条件按当前日/夜重算一次主题色 (之后的变化走 NativeSystemTheme.update)
    NativeSystemTheme.init()

    // 2.5.1 阅读配置 provider (readConfig.json / shareReadConfig.json, 供 BackupShared 备份/恢复)
    ReadBookConfigProviders.register(ReadBookConfigShared(PreferenceProviders.get()))

    // 2.6 默认数据 provider (composeResources files/defaultData, 供 DefaultDataShared 装载默认规则)
    registerComposeDefaultDataResourceProvider()

    // 2.7 直链上传配置 provider (Store 落 {filesDir}/directLinkUploadRule.json + Defaults 读默认数据,
    // 须在 AppFilesDirs + DefaultDataResourceProvider 之后; 供备份/恢复与直链上传配置用)
    registerNativeDirectLinkUploadProviders()

    // 3. HTTP provider (Ktor CIO 包装, 注册到 OkHttpClientProviders + OkHttpProxyClientProviders)
    // 必须在数据库/书籍缓存之前: BookImageStorage/FileDownloader/IosBookCover 取 OkHttpClient,
    // AnalyzeUrlCore 取 OkHttpProxyClient; 未注册时这些调用抛 IllegalStateException
    registerNativeHttpProvider()
    // 注册业务层 CookieStoreProvider (commonMain SharedCookieStore, Room cookieDao 持久化)
    // 与 desktop registerDefaultJvmCookieStoreProvider / app registerAndroidCookieStoreProvider 对齐
    registerDefaultIosCookieStoreProvider()
    // 注册 CookieJarBridge (commonMain SharedCookieJarBridge, 1:1 复刻 app CookieManager)
    // 须在 CookieStoreProvider 之后 (bridge 通过 CookieStoreProviders.get() 间接访问存储)
    registerSharedCookieJarBridge()

    // 3.5 Coil3 图片加载 (BookImageLoaders + SingletonImageLoader, 对齐 app 端 App.onCreate 的
    // registerAndroidBookImageLoader + setSafe): 网络后端复用 NativeHttpProvider 的 Ktor client,
    // 磁盘缓存 {cacheDir}/image_cache; ImageLoader lazy 构建, 注册本身不触发网络栈/文件系统读取
    registerIosBookImageLoader()

    // 4. 数据库 provider (AppDatabaseProviders, 依赖 AppFilesDirs)
    registerIosDatabaseDriver()

    // 5. 书籍缓存 provider (BookStorage / BookImageStorage / LocalBookLocator, 依赖 AppFilesDirs)
    // DataStorage 须最先: BookStorage 的 rootPath 取自 chapterCacheDir
    registerNativeDataStorage()
    registerNativeBookStorage()
    registerNativeBookImageStorage()
    // iOS: 路径解析复用 nativeMain 实现, 文件动作 (最后修改时间/删除) 走 security-scoped 授权
    registerIosLocalBookLocator()

    // 6. 数据访问 provider (依赖 AppDatabaseProviders / BookStorageProviders)
    // AppDbAccessor: 委托 AppDatabaseProviders 取全部 17 个 DAO (供 WebBook/SourceHelp 等编排层用)
    // BookHelpAccessor: 委托 BookStorageProviders.saveText 落盘章节正文 (供 BookContent 用)
    // ContentProcessorAccessor: 复用 commonMain 的 ContentProcessorShared 提供完整正文处理
    // (替换规则 / 简繁 / 段落重排 / 去重标题, 依赖 AppDbProviders 已就绪)
    // SourceHelpAccessor: nativeMain NativeSourceHelpAccessor (删源后 SourceConfig.removeSource +
    // AppCacheManager.clearSourceVariables; ReadBook/AudioPlay 内存缓存快捷路径无对应单例故返回 null,
    // 由调用方回退 bookSourceDao 查询)
    registerIosAppDbAccessor()
    registerNativeBookHelpAccessor()
    registerNativeContentProcessorAccessor()
    registerNativeSourceHelpAccessor()

    // 6.5 缓存 provider (SourceCacheProvider + FileCacheProvider, 依赖 AppFilesDirs, 必须在 JS 引擎之前)
    // - SourceCacheProvider: 替代 app 端 CacheManager 的 cacheDao + LruCache 双层缓存 (iOS 端用
    //   kotlin.io.File 持久化 + in-memory HashMap 内存层); 让 BaseSource.getLoginHeader/setVariable
    //   等持久层调用可用, 以及 JS bindings["cache"] 绑定不为 null
    // - FileCacheProvider: CacheManager 文件/二进制层 (getFile/putFile/getByteArray/put(ByteArray)/
    //   delete 文件部分) 委托 FileCacheProviders; 未注册时抛 IllegalStateException;
    //   亦经 @JsApi 暴露给 JS, 须在 JS 引擎之前注册
    registerNativeSourceCacheProvider()
    registerNativeFileCacheProvider()
    // 发现规则缓存 (对应 app 端 ACache.get("explore"), 让 @js: 发现规则解析结果落盘复用)
    registerNativeExploreKindsCacheProvider()

    // 6.6 source 扩展 provider (SourceDebugLoggers/RuleBigData/help.UserAgent/SourceNetwork cookie 桥)
    // 依赖 AppFilesDirs + PreferenceProviders + CookieStoreProviders 已就绪, 须在 JS eval 之前
    registerNativeSourceProviders()

    // 6.7 压缩包 provider (zip/cbz, NativeZipCodec + RemoteZipCore; rar/7z 明确抛异常)
    registerNativeArchiveProvider()

    // 7. JS 引擎 provider (IosJsEngine + IosImageOps + SharedJsScope + JsCryptoProviders), 必须在任何 JS eval 之前
    // (解除 KP3 P0 阻塞: iOS 端 JS 引擎缺失导致书源规则解析全失效)
    registerNativeJsEngines(IosImageOps)

    // 7.2 webBook 编排 provider (BookInfoRefresher/IntentData/RegexReplacer), 须在 JsEngines 之后
    // (NativeRegexReplacer 的 @js: 分支依赖已注册的 JsEngines)
    registerNativeWebBookProviders()

    // 7.3 后台 WebView (隐藏 WKWebView 异步桥; sourceRegex 资源嗅探无等价能力仍抛
    // UnsupportedOperationException 让调用方 runCatching 回退 HTTP; 须在任何 webView 规则解析之前)
    registerIosBackstageWebView()

    // 7.4 Cloudflare 挑战求解通道 (离屏 WKWebView 轮询引擎 cookie; 未注册时挑战响应交回调用方,
    // 须在任何书源请求之前)
    registerIosChallengeSolver()

    // 7.5 BitmapProvider (CbzFile/EpubFile 封面提取用, 委托 IosImageOps 的 UIImage 解码/编码)
    // 必须在任何封面提取调用之前 (BitmapProviders 未注册时 get() 抛 IllegalStateException)
    BitmapProviders.register(NativeBitmapProvider(IosImageOps))

    // 7.6 本地书 accessor + cbz 容器工厂 (FileBookProviders: epub 走 nativeMain EpubFile,
    // cbz 走 commonMain CbzFile + NativeZipFileWrapperFactory, pdf 走 commonMain PdfFileShared,
    // 其渲染后端经 PDF 渲染后端注册, 见下方屏幕尺寸 provider 之后的那条)
    // iOS 额外包一层 security-scoped 授权装饰器 (外部目录书籍文件需授权才能读)
    // 须在 BookStorage/LocalBookLocator/BitmapProviders 之后, 任何 FileBook 调用之前
    registerIosFileBookAccessor()

    // 8. TTS 引擎 provider (AVSpeechSynthesizer), 供 ReadAloudControllerShared 用
    // (对齐 desktop Main.kt 中 TtsEngineProvider.register 在 registerDesktopJsEngines 之后)
    registerIosSystemTtsEngine()
    // 8b. HttpTTS 播放器工厂 (三端朗读 HttpTTS 路径, AVPlayer actual)
    TtsEngineProvider.registerHttpTtsPlayerFactory { IosHttpTtsPlayer() }

    // 9. 其余业务 provider (顺序无关)
    registerNativeFileDownloader()
    // 屏幕尺寸 provider (UIScreen.nativeBounds): sharedUiMain AppDialogSizes 在容器尺寸未知时
    // 取 ScreenInfoProviders.get() 兜底, 未注册会 error 导致所有对话框崩溃
    registerIosScreenInfoProvider()

    // 9b. PDF 渲染后端 (PdfFileShared 编排骨架经 PdfRenderProviders 取实现, 未注册时任何
    // PDF 书解析直接 error)。注册在任何 PDF 书解析之前; 渲染宽在注册主线程读一次随端口
    // 缓存 (UIScreen 是 @MainActor, 渲染线程是后台), 屏幕尺寸 provider 已在其上方注册。
    PdfRenderProviders.register(
        IosPdfRenderPort(initialScreenWidthPx = ScreenInfoProviders.get().screenWidthPx),
    )
    // 阅读编排平台钩子 (朗读桥接 IosReadAloudHost, 缓存服务运行态取 IosBackgroundTasks)
    registerIosReadBookPlatform()
    // 备份/恢复钩子 (lastBackup 时间戳 + 恢复完成提示; zip 复制/解压走 BackupFileOps 默认实现)
    registerNativeBackupRestoreHook()
    registerIosNotificationProgress()
    // 通知分类 (带自定义动作的通知必须先注册分类再发送, 否则通知上不出现动作按钮):
    // 发送侧在 IosNotificationPublisher, 动作处理在 IosNotificationDelegate
    IosNotificationPublisher.installCategories()
    // UI provider (Toast/OpenUrl/UserAgent), 供 JsExtensionsCommon 调用, 顺序无关, 须在任何 JS eval 之前
    registerIosOpenUrlProvider()
    registerNativeUserAgentProvider()
    // 源验证 UI provider (最小实现: 不支持路径明确报错+Toast, 纯打开链接走 OpenUrlProviders;
    // 未注册时 JS 验证入口裸抛 IllegalStateException)
    registerNativeVerificationUiProvider()
    // UpdateBook callback 须在 Toaster + NotificationProgress 之后 (本 callback 委托这两个 provider);
    // 消费方在懒构造更新引擎时取 UpdateBookCallbacks.getDefault, 故须先于其创建
    registerNativeUpdateBookCallback()
    // CacheBook callback 须在 ServiceLauncher 之前 (缓存流程未注册时 CacheBookCallbacks.get() 直接 error)
    registerNativeCacheBookCallback()
    registerIosServiceLauncher()
    // 缓存书籍服务通知镜像须紧跟在启动器注册之后 (本函数把已注册的启动器包一层通知态;
    // 对照 app 端通知随 CacheBookService 生死, iOS 无 Service 故镜像在启停入口上)
    registerIosCacheBookServiceNotifications()
    // 音频播控 Commander (IosAudioPlayCommander, 与 ServiceLauncher 同级的播放编排入口)
    registerIosAudioPlayCommanders()
    // 系统媒体控制 (NowPlaying / RemoteCommandCenter / 锁屏控制卡片)
    registerIosMediaNotificationController()
    // 换源平台 provider (commonMain ChangeBookSourceViewModelShared 调用, 须在 WebBookProviders 之后)
    registerNativeChangeBookSourcePlatform()
    // 书架管理平台 provider (commonMain BookshelfManageViewModelShared 调用, 须在 WebBookProviders 之后)
    registerNativeBookshelfManagePlatform()

    // 9.5 阅读排版真实字形度量器 (Skia Font 度量, 取代 SimpleTextMeasurer 等宽近似;
    // 须在任何章节排版之前, 依赖 skiko 随 compose ui 已就绪)
    registerSkiaTextMeasurer()

    // 9.6 阅读页内嵌图片解析器 (EPUB 插图/PDF 单图页: 排版取尺寸 + 绘制取位图,
    // 对照 Android MainActivity / desktop Main.kt; 未注册时 ImageResolverProviders.createOrNull
    // 返回 null, 排版静默跳过图片 —— 此前两端漏注册, 图片全部不显示)
    registerReaderImageResolver()

    // 10. WebApi 用的 BookController provider (ImageController + ReadBookState; /cover /image
    // 直出缓存字节, /deleteBook /saveBookProgress 经 ActiveReadBookStateProvider 桥接阅读页
    // 挂接的 ReadBookShared)。iOS 不提供 Web 服务 (无后台常驻能力, 详见 WebServerPlatform 注释),
    // 但 ReadBookStateProviders 还被 Book.delete 消费 (删除正在阅读的书时清理阅读状态),
    // 故本注册保留
    registerNativeBookControllerProviders()

    // 缓存书籍后台续跑 (退后台收尾窗口 + BGProcessingTask 链式续约, 实现见 core iosMain
    // help/service/IosBackgroundTasks.kt)。BGTaskScheduler 的 registerForTaskWithIdentifier
    // 必须在 didFinishLaunching 返回前调用 (Apple 硬约束), 本函数由 iOS 宿主在该钩子内调用,
    // 置于全部 provider 注册之后。
    registerIosBackgroundTasks()

    // 分享扩展取件扫描 (分享面板 → App Group 共享容器 → 本启动路径取件 → 既有导入分发)。
    // 入口类写件见 iosApp/ShareExtension/ShareViewController.swift。
    // 取件本身在 IO 线程上跑 (见 IosShareInbox); 通道未生效时 (未签名产物拿不到
    // App Group entitlement, 容器取不到) 不抛不崩, 并在应用进入活动态后把原因与替代导入路径
    // 明确提示给用户一次 (见 IosShareInbox.notifyEntryUnavailable)。
    IosShareInbox.deliverPending()
}
