package io.legado.app.help.config

import io.legado.app.api.controller.registerNativeBookControllerProviders
import io.legado.app.constant.AppLog
import io.legado.app.constant.registerNativeAndroidId
import io.legado.app.data.OhosDatabaseDriver
import io.legado.app.data.registerNativeAppDb
import io.legado.app.help.archive.registerNativeArchiveProvider
import io.legado.app.help.book.registerNativeBookHelpAccessor
import io.legado.app.help.book.registerNativeBookStorage
import io.legado.app.help.openURL
import io.legado.app.help.storage.registerNativeBackupRestoreHook
import io.legado.app.help.storage.registerOhosDataStorage
import io.legado.app.help.book.registerNativeBookImageStorage
import io.legado.app.help.book.registerNativeContentProcessorAccessor
import io.legado.app.help.book.registerOhosLocalBookLocator
import io.legado.app.help.crash.OhosCrashHandler
import io.legado.app.help.file.registerOhosAppFilesDir
import io.legado.app.help.log.registerNativeAppLogHost
import io.legado.app.help.regex.registerNativeRegexErrorHandler
import io.legado.app.help.file.registerNativeFileDownloader
import io.legado.app.help.image.NativeBitmapProvider
import io.legado.app.help.image.OhosImageOps
import io.legado.app.help.image.registerOhosBookImageLoader
import io.legado.app.help.http.registerDefaultOhosCookieStoreProvider
import io.legado.app.help.http.registerOhosNativeChallengeSolver
import io.legado.app.help.http.registerOhosBackstageWebView
import io.legado.app.help.http.registerNativeHttpProvider
import io.legado.app.help.http.registerSharedCookieJarBridge
import io.legado.app.help.image.registerReaderImageResolver
import io.legado.app.help.media.registerOhosMediaNotificationController
import io.legado.app.ui.book.audio.OhosAudioLyricOverlayHost
import io.legado.app.help.notification.registerOhosNotificationProgress
import io.legado.app.help.registerNativeDirectLinkUploadProviders
import io.legado.app.help.registerNativeExploreKindsCacheProvider
import io.legado.app.help.registerNativeFileCacheProvider
import io.legado.app.help.registerNativeSourceCacheProvider
import io.legado.app.help.registerOhosMainThread
import io.legado.app.help.service.registerNativeUpdateBookCallback
import io.legado.app.help.service.registerOhosCacheBookServiceNotifications
import io.legado.app.help.service.registerOhosServiceLauncher
import io.legado.app.help.service.registerOhosWebServiceNotifications
import io.legado.app.help.source.registerNativeSourceHelpAccessor
import io.legado.app.help.source.registerNativeSourceProviders
import io.legado.app.help.source.registerNativeVerificationUiProvider
import io.legado.app.help.toast.registerOhosToaster
import io.legado.app.help.tts.OhosHttpTtsPlayer
import io.legado.app.help.tts.TtsEngineProvider
import io.legado.app.help.tts.registerOhosSystemTtsEngine
import io.legado.app.ui.association.registerUiRuleSubAutoUpdateHook
import io.legado.app.ui.compose.platform.registerComposeStringProviders
import io.legado.app.help.ui.registerOhosOpenUrlProvider
import io.legado.app.help.ui.registerNativeUserAgentProvider
import io.legado.app.model.fileBook.BitmapProviders
import io.legado.app.model.fileBook.OhosPdfRenderPort
import io.legado.app.model.fileBook.PdfRenderProviders
import io.legado.app.model.fileBook.registerOhosFileBookAccessor
import io.legado.app.model.registerNativeCacheBookCallback
import io.legado.app.model.registerOhosAudioPlayCommanders
import io.legado.app.model.registerOhosReadBookPlatform
import io.legado.app.model.script.registerNativeJsEngines
import io.legado.app.model.webBook.registerNativeWebBookProviders
import io.legado.app.napi.OhosNativeBridge
import io.legado.app.napi.registerOhosNativeBridge
import io.legado.app.ui.book.changesource.registerNativeChangeBookSourcePlatform
import io.legado.app.utils.KS_JSON
import io.legado.app.utils.RuleRegexes
import io.legado.app.utils.registerOhosScreenInfoProvider
import io.legado.app.utils.registerRuleRegexForJsonPath
import kotlinx.serialization.decodeFromString
import io.legado.app.ui.book.manage.registerNativeBookshelfManagePlatform
import io.legado.app.ui.book.read.page.provider.registerSkiaTextMeasurer
import io.legado.app.web.registerNativeWebServerPlatform
import io.legado.app.web.utils.registerComposeWebAssetSource
import io.legado.app.web.utils.registerNativeWebStrings
import kotlin.concurrent.Volatile

@Volatile
private var providersRegistered = false

/**
 * 鸿蒙宿主启动早期的统一 provider 注册入口。
 *
 * 鸿蒙 app (ArkTS) 在 EntryAbility.onCreate 早期通过 napi 调用本函数,
 * 一次性完成所有 commonMain provider 注入, 之后即可调用 shared 业务代码。
 *
 * 只认第一次调用: napi 入口与 Compose 入口 (MainOhos) 各调一次, 而重复注册会换掉
 * prefs/AppConfig/Room 实例, 旧实例的 pref 与系统深色监听留在全局表里不摘。
 *
 * 注册顺序约束 (与 desktop `Main.kt` 一致, 详见 [registerIosProviders] 对齐说明):
 * 1. [registerOhosAppFilesDir] 必须最先 (其他 provider 持久化目录依赖 [AppFilesDirs])
 * 1.05 [registerOhosNativeBridge] + [registerOhosToaster] 须在 [registerNativeAppLogHost] 之前
 *    (AppLog 的 toast 出口走 [io.legado.app.help.toast.Toasters], 晚于 host 注册则初始化期
 *    `AppLog.put(toast = true)` 直接抛; OhosToaster 只依赖 [OhosNativeBridge], 不依赖
 *    被它跳过的任何 provider)
 * 2. [registerOhosPreferenceProvider] 须在 [registerNativeAppLogHost] 之前 (log host 的 recordLog
 *    门直读 PreferenceProviders), 也在 [registerNativeAppConfigAccessor] 之前
 *    (OhosAppConfigAccessor 委托 PreferenceProvider)
 * 3. [registerNativeAppDb] (Database + AppDatabase + AppDb) 在文件目录之后
 *    (OhosDatabaseDriver 默认 dbPath 从 AppFilesDirs.filesDir 派生)
 * 4. [registerNativeBookStorage] + [registerNativeBookHelpAccessor] 在文件目录之后
 *    (OhosBookStorage rootPath 从 AppFilesDirs.filesDir 派生)
 * 5. [registerNativeSourceHelpAccessor] 在 AppDb 之后 (SourceHelp.deleteBookSource* 依赖 AppDb)
 * 5.5 [registerNativeSourceCacheProvider] 在 AppFilesDirs 之后、JS 引擎之前 (持久化目录从
 *    AppFilesDirs.filesDir 派生; JS eval 时 bindings["cache"] = SourceCacheProviders.impl?.asBinding(),
 *    未注册时 bindings["cache"] 为 null, JS 调用 cache.get/put 会失败被 runCatching 吞掉,
 *    表现为书源变量缓存失效)
 * 6. [registerNativeJsEngines] (JS 引擎 + OhosImageOps 真实像素操作) 在任何 JS eval / JsBindings 构造之前
 *    (JsBindings 构造时访问 JsBindingInjector.image, 未注册会 checkNotNull 失败;
 *     JsEngines.get() 未注册 provider 会抛 IllegalStateException)
 * 6.5 [BitmapProviders.register]([NativeBitmapProvider]) 在任何 CbzFile/EpubFile 封面提取调用之前
 *    (委托 OhosImageOps; 未注册时 BitmapProviders.get() 抛 IllegalStateException)
 * 7. [registerOhosSystemTtsEngine] 在 JsEngines 之后
 *    (与 desktop Main.kt 中 TtsEngineProvider.register 位置一致)
 * 8. 其余 provider ([registerNativeFileDownloader] / [registerOhosNotificationProgress] /
 *    [registerOhosServiceLauncher]) 顺序无关
 * 8.5 [registerOhosNativeBridge] (napi 桥接基础设施) 必须在 [registerOhosToaster] /
 *    [registerOhosNotificationProgress] 之前 (当前为空操作占位, 真实 tsfn 由 EntryAbility 注入);
 *    因 toaster 已前置到 1.05, 本步随之一并前移
 *
 * 各 provider 均为真实实现 (Database / BookStorage / Preference / HTTP / ImageOps / JsEngine /
 * FileDownloader); SystemTtsEngine 走 napi 桥接 @ohos.textToSpeech (tsfn 未注入时 speak 上报 error);
 * Toaster / NotificationProgress 走 [io.legado.app.napi.OhosNativeBridge] napi 桥接
 *   (未注入 tsfn 时丢弃命令; 真实 tsfn 由 EntryAbility.onCreate 调 legado.registerToastCallback /
 *   registerNotificationCallback 注入, 详见 docs/ohos-napi-bridge.md);
 * ServiceLauncher 为 nativeMain [NativeServiceLauncher] (接 CacheBookShared / UpdateBookShared /
 *   FileDownloaders, 与 iOS 端共用)。
 *
 * JS 引擎 provider: OhosJsEngine (基于 quickjs cinterop 编译 C 源码, 与 Android/Desktop/iOS 端
 * quickjs 引擎统一, KP6 替代原 JSVM-API dlopen/dlsym stub, 解除鸿蒙端 JS 引擎缺失阻塞)
 * + OhosImageOps (KP8+ 真实化: 基于 @ohos.multimedia.image PixelMap napi 桥接, decode/encode/
 *   split/stitch/crop/size 全部可用; 桥接未就绪时降级为字节持有, 不抛异常让 JS 调用链不崩)
 *
 * HTTP 层: 鸿蒙端基于 napi 桥接 @ohos.net.http 实现 KmpHttpClient/KmpHttpClientBuilder,
 * 通过 [registerNativeHttpProvider] 注册到 OkHttpClientProviders + OkHttpProxyClientProviders,
 * 与 desktop 端 OkHttp + OkHttpClientProviders 模式一致 (与 iOS 端共用 nativeMain NativeHttpProvider)。
 *
 * 模式参考 Android 端 `App.onCreate` / iOS 端 `registerIosProviders` /
 * desktop 端 `Main.kt` 中的 provider 注册序列。
 */
fun registerOhosProviders() {
    if (providersRegistered) return
    providersRegistered = true

    // 0. 主线程 id 捕获 (任何 JS eval / webView 调用之前, EntryAbility.onCreate 在主线程执行本函数)
    registerOhosMainThread()

    // 0.1 崩溃捕获 (未捕获异常钩子) 必须在最前: 本函数内任一 provider 注册抛异常
    // 都会中断整条链, 而后面未注册的 provider 后续会硬崩 —— 捕获装在链首才能留下现场
    OhosCrashHandler.install()

    // 0.5 屏幕尺寸 provider (sharedUiMain AppDialogSizes 兜底取 ScreenInfoProviders.get(),
    // 未注册时 error 导致所有对话框崩溃; 数据由 EntryAbility.onWindowStageCreate 经
    // legado.registerScreenSize 注入, 未注入时回退默认尺寸)
    registerOhosScreenInfoProvider()

    // 1. 文件系统目录 (其他 provider 持久化依赖)
    registerOhosAppFilesDir()

    // 1.05 napi 桥 + Toaster (须在 AppLog 宿主之前: AppLog.put(toast = true) 的 toast 出口走
    // Toasters, 晚注册则初始化期的提示直接抛; OhosToaster 仅依赖 OhosNativeBridge)
    registerOhosNativeBridge()
    registerOhosToaster()

    // 1.05.5 字符串通道 (syncGetString 与 appString 同源同一份实现: model/help 层异常、
    // 翻页边界提示、Toaster 按钮文案等; 未注册时两条通道均返回 key 名, 运行期可见为
    // "no_prev_page" 之类原始 key。实现依赖 composeResources (legado.ui.generated.resources.Res),
    // 由 :ui 侧提供, 故注册点写在本函数内而不在 :ui 的 Compose 组合期 —— 外部启动请求
    // (EntryAbility 的 want.uri) 在本函数返回后即可能取串, 等首帧组合才注册会落到 key 名兜底。
    // 排在 1.06 Preference 之前与平台无关, 只须在任何取值调用之前)
    registerComposeStringProviders()
    // 规则订阅每日自动更新的导入实现 (复用 :ui 的导入链, 见 RuleSubAutoUpdateHook)
    registerUiRuleSubAutoUpdateHook()

    // 1.06 Preference provider (须在 AppLog 宿主之前: 宿主的 recordLog 门直读 PreferenceProviders,
    // 晚注册则这中间的 AppLog.put 全按 recordLog=false 走, 不落盘)
    registerOhosPreferenceProvider()

    // 1.1 AppLog 宿主 (崩溃日志落盘到 {filesDir}/logs, 供 CrashLogProvider 收集;
    // 须在 AppFilesDirs 之后 (日志目录从 filesDir 派生)、任何 AppLog.put 之前)
    registerNativeAppLogHost()

    // 1.15 正则替换超时处理器 (超时提示走 Toasters, 崩溃落盘走 NativeCrashLogWriter;
    // 须在 Toaster/AppLog/AppFilesDirs 之后、registerNativeWebBookProviders() 之前)
    registerNativeRegexErrorHandler()

    // 1.16 规则正则引擎: 鸿蒙暂无等价能力 (K/N stdlib 的 kotlin.text.Regex 在两端相同,
    // 匹配按迭代次数递归会写穿线程栈, 且无中断检查点), 此处显式回退默认实现 ——
    // 与 iOS 的 ICU 引擎不同, 该端仍存在爆栈风险, 待后续方案落地后在此换成新实现。
    // 本行存在的意义: 把"本端未换引擎"变成可搜索的显式事实, 不靠"没写就是默认"推断。
    RuleRegexes.register(null)
    registerRuleRegexForJsonPath()

    // 2. 配置 provider (AppConfigAccessor 委托 1.06 已注册的 PreferenceProvider)
    registerNativeAppConfigAccessor()

    // 2.1 设备标识注入 (鸿蒙无现成设备 id 桥, 用首启生成后经 PreferenceProviders 落盘的 UUID;
    // BaseSource 登录信息加密依赖 ≥16 字符, 默认 "null" 必越界)
    registerNativeAndroidId()

    // 2.2 备份密码 provider (读 PreferenceProviders "password", 与 app 端 LocalConfig.password 同 key)
    registerNativePasswordProvider()

    // 2.3 主题配置 provider (文件持久化 themeConfig.json, 与 app 端 ThemeConfig 同格式; 替换原内存版)
    ThemeConfigProviders.register(FileThemeConfigProvider())
    // 2.3.05 启动期按当前日/夜无条件重算一次主题色 (鸿蒙同步探测返回 null, 此时按日间算;
    // 真实深浅由宿主推送, 走 NativeSystemTheme.update)
    NativeSystemTheme.init()

    // 2.3.1 阅读配置 provider (readConfig.json / shareReadConfig.json, 供 BackupShared 备份/恢复)
    ReadBookConfigProviders.register(ReadBookConfigShared(PreferenceProviders.get()))

    // 2.4 默认数据 provider 由 :ui 侧在 registerOhosProviders() 之前注册
    // (见 ui MainOhos.kt; core 序列里的 directLinkUpload 依赖它已就绪)
    // 2.4.5 直链上传配置 provider (Store 落 {filesDir}/directLinkUploadRule.json + Defaults 读默认数据,
    // 须在 AppFilesDirs + DefaultDataResourceProvider 之后; 供备份/恢复与直链上传配置用)
    registerNativeDirectLinkUploadProviders()

    // 2.5 HTTP provider (napi 桥接 @ohos.net.http, 注册到 OkHttpClientProviders + OkHttpProxyClientProviders)
    // 必须在数据库/书籍缓存之前: BookImageStorage/FileDownloader 取 OkHttpClient,
    // AnalyzeUrlCore 取 OkHttpProxyClient; 未注册时这些调用抛 IllegalStateException
    // (与 iOS 端位置对齐: 文件目录 → 配置 → HTTP provider → 数据库)
    registerNativeHttpProvider()

    // 3. 数据库 provider (AppDatabase + AppDb, 依赖 AppFilesDirs)
    // 与 desktop Main.kt 中 `AppDatabaseProviders.register + AppDbProviders.register` 两步对齐
    // registerNativeAppDb 一次性注册 NativeAppDatabaseProvider + NativeAppDbAccessor (两端共用, 替代原 ohosMain 专属实现)
    registerNativeAppDb(OhosDatabaseDriver())

    // 4. 书籍缓存 provider (BookStorage + BookHelp, 依赖 AppFilesDirs)
    // 与 desktop Main.kt 中 `BookStorageProviders.register + BookHelpProviders.register` 顺序对齐
    // DataStorage 须最先: BookStorage 的 rootPath 取自 chapterCacheDir
    registerOhosDataStorage()
    registerNativeBookStorage()
    registerNativeBookImageStorage()
    registerOhosLocalBookLocator()
    registerNativeBookHelpAccessor()

    // 4.5 ContentProcessor provider (复用 commonMain 的 ContentProcessorShared, 依赖 AppDb 已就绪)
    // 与 desktop registerDesktopWebBookProviders / iOS registerNativeContentProcessorAccessor 顺序对齐
    registerNativeContentProcessorAccessor()

    // 5. SourceHelp provider (依赖 AppDb, 顺序紧跟 AppDbAccessor 便于维护)
    // 与 desktop Main.kt 中 `SourceHelpAccessors.register(DesktopSourceHelpAccessor())` 顺序对齐
    registerNativeSourceHelpAccessor()

    // 5.5 缓存 provider (SourceCacheProvider, 依赖 AppFilesDirs, 必须在 JS 引擎之前)
    // 替代 app 端 CacheManager 的 cacheDao + LruCache 双层缓存 (鸿蒙端用 kotlin.io.File 文件持久化 +
    // in-memory HashMap 内存层); 让 BaseSource.getLoginHeader/setVariable 等持久层调用可用,
    // 以及 JS bindings["cache"] 绑定不为 null
    registerNativeSourceCacheProvider()
    registerNativeFileCacheProvider()
    // 发现规则缓存 (对应 app 端 ACache.get("explore"), 让 @js: 发现规则解析结果落盘复用)
    registerNativeExploreKindsCacheProvider()

    // 5.6 source 扩展 provider (SourceDebugLoggers/RuleBigData/help.UserAgent/SourceNetwork cookie 桥)
    // 依赖 AppFilesDirs + PreferenceProviders 已就绪 (cookie 桥运行期才取 CookieStoreProviders), 须在 JS eval 之前
    registerNativeSourceProviders()

    // 5.7 压缩包 provider (zip/cbz, NativeZipCodec + RemoteZipCore; rar/7z 明确抛异常)
    registerNativeArchiveProvider()

    // 6. JS 引擎 provider (OhosJsEngine + OhosImageOps + SharedJsScope + JsCryptoProviders), 必须在任何 JS eval 之前
    // (解除 KP4 P0 阻塞: 鸿蒙端 JS 引擎缺失导致书源规则解析全失效)
    registerNativeJsEngines(OhosImageOps)

    // 6.2 webBook 编排 provider (BookInfoRefresher/IntentData/RegexReplacer), 须在 JsEngines 之后
    // (NativeRegexReplacer 的 @js: 分支依赖已注册的 JsEngines)
    registerNativeWebBookProviders()

    // 6.3 后台 WebView (隐藏 Web 组件 napi 桥; 桥未就绪时抛明确失败信息让规则层 runCatching;
    // 须在任何 webView 规则解析之前)
    registerOhosBackstageWebView()

    // 6.3.5 CF 挑战求解通道 (复用 webView 桥, action="solveChallenge"; 与后台 WebView 同一
    // 隐藏 Web 组件队列互斥串行; 桥未就绪时 isAvailable false, 挑战响应交回调用方)
    registerOhosNativeChallengeSolver()

    // 6.5 BitmapProvider (CbzFile/EpubFile 封面提取用, 委托 OhosImageOps 的 PixelMap 解码/编码)
    // 必须在任何封面提取调用之前 (BitmapProviders 未注册时 get() 抛 IllegalStateException)
    BitmapProviders.register(NativeBitmapProvider(OhosImageOps))

    // 6.5b 封面图片加载器 (OhosBookImageLoader: 复用 ImageBitmapLoader 图像管线;
    // 须在 AppDbProviders/OkHttpClientProviders 注册之后, 任何封面加载之前;
    // 音频页封面/模糊背景/书架封面此前因未注册恒占位)
    registerOhosBookImageLoader()

    // 6.55 PDF 渲染后端 (官方 PDFKit 经 PdfBridgeHandler 桥接, shared PdfFileShared 编排骨架调用)
    // 须在任何 FileBook 调用之前 (PdfRenderProviders.get() 未注册时 PDF 书 getHandler 抛
    // IllegalStateException); 渲染口径与 app PdfRenderer / 桌面 PDFBox 两端一致 (屏宽/白底/JPEG 90)
    PdfRenderProviders.register(OhosPdfRenderPort)

    // 6.6 本地书 accessor + cbz 容器工厂 (FileBookProviders: epub 走 nativeMain EpubFile,
    // cbz 走 commonMain CbzFile + NativeZipFileWrapperFactory, pdf 走 commonMain PdfFileShared +
    // 本端 PDFKit 渲染端口)
    // 须在 BookStorage/LocalBookLocator/BitmapProviders 之后, 任何 FileBook 调用之前;
    // 鸿蒙注册目录授权装饰器 (外部授权目录的读取/属性/删原文件先激活再委托 native 实现)
    registerOhosFileBookAccessor()

    // 7. TTS 引擎 provider (OhosSystemTtsEngine, napi 桥接 @ohos.textToSpeech), 在 JsEngines 之后
    // (与 desktop Main.kt 中 `TtsEngineProvider.register(DesktopSystemTtsEngine())` 位置一致)
    registerOhosSystemTtsEngine()
    // 7b. HttpTTS 播放器工厂 (三端朗读 HttpTTS 路径, 鸿蒙 AVPlayer napi 桥接 actual)
    TtsEngineProvider.registerHttpTtsPlayerFactory { OhosHttpTtsPlayer() }

    // 8. 其余业务 provider (顺序无关)
    registerNativeFileDownloader()
    // 8.5 通知进度 (走 1.05 已注册的 napi 桥; Toaster 与桥本身同因已前置到 1.05)
    registerOhosNotificationProgress()
    // 8.6 UpdateBook callback 须在 Toaster + NotificationProgress 之后 (本 callback 委托这两个 provider);
    // 消费方在懒构造更新引擎时取 UpdateBookCallbacks.getDefault, 故须先于其创建
    // KP8+: 已下沉到 nativeMain (NativeUpdateBookCallback 真实化, 桥接 NotificationProgresses + Toasters)
    registerNativeUpdateBookCallback()
    // CacheBook callback 须在 ServiceLauncher 之前 (缓存流程未注册时 CacheBookCallbacks.get() 直接 error)
    registerNativeCacheBookCallback()
    registerOhosServiceLauncher()
    // 8.6b 缓存书籍 / Web 服务的通知: 各自的通知态由既有信号驱动 (缓存: 启动器 + EventBus.UP_DOWNLOAD;
    // Web 服务: EventBus.WEB_SERVICE), 不新造调度。缓存那个要包一层已注册的 ServiceLauncher,
    // 故必须在其之后; Web 服务那个须早于任何一次服务启停 (用户操作触发)。
    registerOhosCacheBookServiceNotifications()
    registerOhosWebServiceNotifications()
    // 注册业务层 CookieStoreProvider (commonMain SharedCookieStore, Room cookieDao 持久化)
    // 与 desktop registerDefaultJvmCookieStoreProvider / app registerAndroidCookieStoreProvider
    // / iOS registerDefaultIosCookieStoreProvider 对齐
    registerDefaultOhosCookieStoreProvider()
    // 注册 CookieJarBridge (commonMain SharedCookieJarBridge, 1:1 复刻 app CookieManager)
    // 须在 CookieStoreProvider 之后 (bridge 通过 CookieStoreProviders.get() 间接访问存储)
    registerSharedCookieJarBridge()

    // 8.7 UI provider (Toast / OpenUrl / UserAgent, JsExtensionsCommon 在 JS eval 时回调)
    // 必须在任何 JS 执行之前 (JS eval 在本函数返回后由业务代码触发)。
    // OpenUrl 走 tsfn 桥 context.startAbility (真实); UserAgent 仍为硬编码 UA 常量 (待 tsfn 取 webview 默认 UA)
    registerOhosOpenUrlProvider()
    registerNativeUserAgentProvider()
    // 8.7b Markdown 查看器事件监听 (viewer 页面链接点击 → 系统浏览器打开, 决策: 一律系统浏览器)。
    // 事件由 ArkTS MarkdownBridgeHandler 经 legado.markdownEvent 回推 (tsfn 桥在
    // EntryAbility.onCreate 注册), 此处注册 Kotlin 侧监听; 未注册时链接点击静默忽略。
    OhosNativeBridge.setMarkdownEventListener { eventJson ->
        runCatching {
            val event = KS_JSON.decodeFromString(
                OhosNativeBridge.MarkdownEventPayload.serializer(),
                eventJson
            )
            if (event.action == "openLink") {
                val url = event.url
                if (!url.isNullOrEmpty()) openURL(url)
            }
        }.onFailure {
            AppLog.put("markdown 事件解析失败: $eventJson", it, tag = "ohos-markdown")
        }
    }
    // 源验证 UI provider (最小实现: 不支持路径明确报错+Toast, 纯打开链接走 OpenUrlProviders;
    // 未注册时 JS 验证入口裸抛 IllegalStateException)
    registerNativeVerificationUiProvider()
    // 音频播控 Commander (OhosAudioPlayCommander, 与 ServiceLauncher 同级的播放编排入口)
    registerOhosAudioPlayCommanders()
    // 系统媒体控制 (AVSession / 播控中心 / 锁屏控制卡片)
    registerOhosMediaNotificationController()
    // 歌词组件能力查询与系统桌面歌词下发; 不支持时入口由 capability 隐藏
    OhosAudioLyricOverlayHost.attach()
    // 换源平台 provider (commonMain ChangeBookSourceViewModelShared 调用, 须在 WebBookProviders 之后)
    registerNativeChangeBookSourcePlatform()
    // 书架管理平台 provider (commonMain BookshelfManageViewModelShared 调用, 须在 WebBookProviders 之后)
    registerNativeBookshelfManagePlatform()
    // 阅读编排平台钩子 (朗读接 OhosReadAloudHost, 缓存运行态取 CacheBookShared.isRun;
    // 对照 iOS registerIosReadBookPlatform, 未注册时 ReadBookPlatforms.get 直接抛)
    registerOhosReadBookPlatform()
    // 备份/恢复钩子 (lastBackup 时间戳 + 恢复完成提示; zip 复制/解压走 BackupFileOps 默认实现,
    // 与 iOS 端共用 nativeMain NativeBackupRestoreHook; 未注册时默认空实现静默丢这些副作用)
    registerNativeBackupRestoreHook()

    // 8.8 阅读排版真实字形度量器 (Skia Font 度量, 取代 SimpleTextMeasurer 等宽近似;
    // 须在任何章节排版之前, 依赖 skiko 随 compose ui 已就绪)
    registerSkiaTextMeasurer()

    // 8.9 阅读页内嵌图片解析器 (EPUB 插图/PDF 单图页: 排版取尺寸 + 绘制取位图,
    // 对照 Android MainActivity / desktop Main.kt; 未注册时 ImageResolverProviders.createOrNull
    // 返回 null, 排版静默跳过图片 —— 此前两端漏注册, 图片全部不显示)
    registerReaderImageResolver()

    // 9. Web 服务 provider (WebAssetSource + WebStrings + WebServerPlatform, iOS/鸿蒙共用 Ktor server 壳)
    // 仅注册平台实现, 不启动服务 (WebServerManager.start 由用户操作触发)
    registerComposeWebAssetSource()
    registerNativeWebStrings()
    // BookController 图片/阅读状态 provider (/cover /image 直出缓存字节, /deleteBook /saveBookProgress
    // 经 NativeReadBookStateProvider 桥接阅读页挂接的 ReadBookShared)
    registerNativeBookControllerProviders()
    registerNativeWebServerPlatform()
}
