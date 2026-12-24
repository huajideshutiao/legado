//
//  iOSApp.swift
//  iosApp
//
//  legado KMP iOS 宿主入口 (标准 UIKit UIScene 生命周期)。
//  本文件 + ContentView.swift + Info.plist 构成最小 Xcode 工程骨架,
//  在 macOS 上用 Xcode 打开 iosApp.xcodeproj 即可编译运行。
//
//  ## 工程结构
//
//  ```
//  iosApp/
//  ├── iOSApp.swift           <- 本文件: @main AppDelegate 与 LegadoSceneDelegate
//  ├── ContentView.swift      <- 窗口根控制器: LegadoRootViewController 承载 MainViewController
//  ├── Info.plist             <- iOS App 配置 (权限/方向/启动屏/UISceneConfigurations)
//  ├── project.yml            <- XcodeGen 配置 (生成 .xcodeproj, 避免二进制冲突)
//  └── README.md              <- 在 macOS 上的构建说明
//  ```
//
//  ## 与 shared 模块的关系
//
//  - shared 模块 (Kotlin Multiplatform) 编译产出 `shared.framework`,
//    路径: `ui/build/bin/iosArm64/debugFramework/shared.framework`
//    (或 `iosSimulatorArm64` for 模拟器)
//  - iosApp 通过 CocoaPods / Framework 依赖引用 shared.framework
//  - `MainViewController()` 是 shared 模块导出的 Kotlin 函数,
//    在 Swift 端调用 `MainViewControllerKt.MainViewController()` 取 UIViewController
//
//  ## macOS 构建命令 (Windows 无法编译 iOS target)
//
//  ```bash
//  # 1. 编译 shared framework (在项目根目录)
//  ./gradlew :ui:linkDebugFrameworkIosArm64
//  ./gradlew :ui:linkDebugFrameworkIosSimulatorArm64
//
//  # 2. 用 XcodeGen 生成 .xcodeproj (如使用 project.yml)
//  brew install xcodegen
//  cd iosApp
//  xcodegen generate
//
//  # 3. 用 Xcode 打开并运行
//  open iosApp.xcodeproj
//  ```
//
//  ## Windows 开发说明
//
//  Windows 上无法编译 iOS target (需要 macOS + Xcode + Kotlin/Native iOS 工具链)。
//  Windows 开发者仅做 jvm/android/desktop target 时, 建议用
//  `-PenableIosTarget=false` 关闭 iOS target 以加速 gradle 配置阶段:
//
//  ```powershell
//  .\gradlew :app:assembleGithubDebug -PenableIosTarget=false
//  ```
//

import UIKit
import shared  // Kotlin Multiplatform shared framework (Kotlin 侧入口与 provider 注册)

/// iPhone + iOS 16+ 屏幕方向策略单一真值源, 供 [AppDelegate]、[LegadoSceneDelegate]
/// 与 [LegadoRootViewController] 共用。
@MainActor
enum OrientationPolicyStore {
    /// iPhone + iOS 16+ 当前约束 mask; nil 表示尚未下发策略 (回落 .allButUpsideDown)。
    /// iPad 多任务与 iOS 15 不保存/不应用动态 mask。
    private(set) static var orientationMask: UIInterfaceOrientationMask?

    /// 返回指定 idiom 下当前允许的界面方向集合 (`.unspecified` 回退设备 idiom)。
    static func supportedMask(for idiom: UIUserInterfaceIdiom) -> UIInterfaceOrientationMask {
        let resolved = idiom == .unspecified ? UIDevice.current.userInterfaceIdiom : idiom
        if resolved == .pad {
            return .all
        }
        if #available(iOS 16.0, *), let mask = orientationMask {
            return mask
        }
        return .allButUpsideDown
    }

    /// 更新方向 mask (与 Info.plist iPhone 声明集合 .allButUpsideDown 取交集)。
    /// 交集为空时 (例如 iPhone 选择了 Info.plist 未声明的倒竖屏) 回落 .allButUpsideDown,
    /// 确保既有竖向/横向方向锁与 `prefersInterfaceOrientationLocked` 会被正确解除。
    /// 返回本次生效的有效 mask; iPad / iOS 15 时返回 nil。
    @discardableResult
    static func update(rawMask: UInt) -> UIInterfaceOrientationMask? {
        guard #available(iOS 16.0, *) else { return nil }
        guard UIDevice.current.userInterfaceIdiom != .pad else { return nil }
        let next = UIInterfaceOrientationMask(rawValue: rawMask)
        // 与 Info.plist 中 iPhone 声明集合取交集, 保证 supportedInterfaceOrientations 交集非空;
        // 交集为空时回落默认三向, 避免残留此前设定的方向锁。
        let intersection = next.intersection(.allButUpsideDown)
        let effective = intersection.isEmpty ? .allButUpsideDown : intersection
        orientationMask = effective
        return effective
    }

    /// 单方向锁定 (例如竖向 .portrait): 仅在目标 mask 仅包含单一方向且当前界面方向已就位时
    /// 请求 iOS 26+ prefersInterfaceOrientationLocked = true。
    ///
    /// 为什么要求"已就位": prefersInterfaceOrientationLocked 锁定的是当前方向,
    /// 若处于横屏时提前返回 true 会反锁在横屏、阻止切回竖屏; 等几何更新回调确认已落入
    /// 目标方向后再上锁。
    /// 为什么限定单方向 (nonzeroBitCount == 1): "横向"(.landscape = 左横|右横) 允许双横向
    /// 互转, 仅靠 supportedInterfaceOrientations 排除竖屏即可, 不应把用户锁死在单侧横屏。
    static func prefersLocked(
        idiom: UIUserInterfaceIdiom,
        currentOrientation: UIInterfaceOrientation
    ) -> Bool {
        let resolved = idiom == .unspecified ? UIDevice.current.userInterfaceIdiom : idiom
        guard resolved != .pad else { return false }
        guard let mask = orientationMask else { return false }
        guard mask.rawValue.nonzeroBitCount == 1 else { return false }
        return matches(orientation: currentOrientation, mask: mask)
    }

    static func matches(
        orientation: UIInterfaceOrientation,
        mask: UIInterfaceOrientationMask
    ) -> Bool {
        switch orientation {
        case .portrait:
            return mask.contains(.portrait)
        case .portraitUpsideDown:
            return mask.contains(.portraitUpsideDown)
        case .landscapeLeft:
            return mask.contains(.landscapeLeft)
        case .landscapeRight:
            return mask.contains(.landscapeRight)
        case .unknown:
            return false
        @unknown default:
            return false
        }
    }

    /// 通知所有已连接场景下的窗口控制器刷新方向支持与锁定偏好。
    /// 不做 "mask 相同即早退" 的短路, 确保窗口重建或系统模态页关闭后再次下发同一策略时
    /// 仍能驱动 UIKit 重新评估根控制器与场景委托。
    static func notifyAllWindows() {
        guard #available(iOS 16.0, *) else { return }
        for case let windowScene as UIWindowScene in UIApplication.shared.connectedScenes {
            notifyScene(windowScene)
        }
    }

    /// 刷新单个场景内全部窗口的根控制器及其模态链。
    @available(iOS 16.0, *)
    static func notifyScene(_ windowScene: UIWindowScene) {
        for window in windowScene.windows {
            notifyControllerHierarchy(from: window.rootViewController)
        }
    }

    /// 刷新根控制器与模态控制器链的方向偏好。
    /// 先刷新 prefersInterfaceOrientationLocked (防止旧锁挡住方向切换), 再刷新
    /// supportedInterfaceOrientations。
    @available(iOS 16.0, *)
    static func notifyControllerHierarchy(from root: UIViewController?) {
        var current = root
        while let vc = current {
            if #available(iOS 26.0, *) {
                vc.setNeedsUpdateOfPrefersInterfaceOrientationLocked()
            }
            vc.setNeedsUpdateOfSupportedInterfaceOrientations()
            current = vc.presentedViewController
        }
    }
}

/// shared 侧外部请求约定 (Swift 侧入口共用一份字面量, 避免拼错):
/// `IosLaunchRequests` 只把 `route:` 前缀的 uri 当路由, 而快捷项 userInfo 里存的是
/// 裸 routeName (与 app 端 intent extra `route` 同名), 前缀在 Swift 侧补。
private let legadoRouteUriPrefix = "route:"
/// 快捷项 userInfo 里承载裸 routeName 的键 (与 app 端 intent extra 同名)。
/// 通知那条链的 userInfo 键由 Kotlin `IosNotificationRouteKey` 独占, Swift 不再参与。
private let legadoRouteUserInfoKey = "route"

/// 外部 URI 投递闸门 (deep link / 文档打开 的全部系统投递入口都汇到 `handle`)。
///
/// # 投递入口 (标准 UIKit UIScene 生命周期)
/// - 冷启动: `LegadoSceneDelegate.scene(_:willConnectTo:options:)` 的 `connectionOptions.urlContexts`
/// - 热运行: `LegadoSceneDelegate.scene(_:openURLContexts:)`
///
/// `AppDelegate.application(_:open:options:)` 已废弃 (Deprecated iOS 9.0-26.0), 本壳不接它。
/// 同载荷去重由共享层确定性承接 (LegadoDeepLinkHandler enqueue 合并 / LegadoApp.pushIfNeeded
/// 比对栈顶路由), 不做时间窗抑制。
///
/// # security-scoped 授权的配对释放
///
/// 外部打开文件 (`LSSupportsOpeningDocumentsInPlace=false` 时由系统拷入沙盒 Inbox; 若系统仍
/// 交付沙盒外 security-scoped URL 则由授权层兜底): 授权生命周期归 Kotlin 共享层管:
/// 本闸门把系统交付的**同一 NSURL** 交 `ingestIosSecurityScopedFile`, 它在有效授权窗口内
/// 对该 URL 建 bookmark 并入既有授权表 (IosSecurityScopedStorage) 后随即配对 stop;
/// 之后该文件的 JSON 读取、解压、书籍复制与播放访问一律走既有租约机制
/// (`acquireLease` 解析 bookmark, 每次访问起停配对, 导入完成/取消即释放),
/// 长期引用 (视频播放) 也由同一张 bookmark 表延续, 不另持进程寿命的 URL 表。
/// 在这里 start 完就 stop 不会断授权: 授权已由 bookmark 延续。
///
/// 所有入口 (`willConnectTo` / `scene(_:openURLContexts:)`) 都在主线程,
/// 所以本闸门无需加锁。
private enum ExternalUriIngress {

    /// 取证用: 上一次投递的键与时刻 (只打日志, 不参与判定)。
    private static var lastKey: String?
    private static var lastAt: TimeInterval = 0

    /// 系统投递一条外部 URI (冷启动 `connectionOptions.urlContexts` / 热运行 `openURLContexts`)。
    static func handle(_ url: Foundation.URL) {
        let now = ProcessInfo.processInfo.systemUptime
        let key = dedupeKey(url)
        let gap: TimeInterval = key == lastKey ? now - lastAt : -1
        lastKey = key
        lastAt = now
        if gap >= 0 {
            NSLog("[Legado] external URI arrived again after %.3fs: %@", gap, key)
        }
        route(url, uri: url.absoluteString)
    }

    /// 去重键: file URL 取标准化路径 —— 同一个文件在不同投递路径下可能给出
    /// percent-encoding 大小写不同的写法, 用 absoluteString 比会漏认成两条。
    private static func dedupeKey(_ url: Foundation.URL) -> String {
        url.isFileURL ? "file:" + url.standardizedFileURL.path : "uri:" + url.absoluteString
    }

    /// 按 scheme 分流到 shared 的两个入口。
    private static func route(_ url: Foundation.URL, uri: String) {
        let scheme = url.scheme?.lowercased() ?? ""
        if scheme == "legado" || scheme == "yuedu" {
            // 既有深链导入链 (commonMain LegadoDeepLinkHandler), 行为零变更
            _ = LegadoDeepLinkIosKt.handleLegadoDeepLink(url: uri)
            return
        }
        if url.isFileURL {
            // 系统给的文件地址先交授权层: 容器外文件在此登记可延续的授权并配对释放 scope,
            // 容器内文件无需授权。回传的是归一化后的 POSIX 路径, 下游按它取授权与读取;
            // 授权建不起来时把投递的 URL 交下去, 由同一个下游入口按"没有访问权限"报给用户 (不静默丢弃)
            // 交已导出的 iOS 窄门面 (授权登记 + 下游分发), 不直接调用未导出的 foundation 顶层函数
            _ = IosPlatformServicesKt.handleIosIncomingFile(url: url)
            return
        }
        // content|app → LaunchRequest.ImportFile → shared 自动嗅探视频并改推播放页;
        // route: → NavigateTo; 其余 → DeepLink (见 IosPlatformServices.kt IosLaunchRequests.parse)
        _ = IosPlatformServicesKt.handleIosLaunchRequest(uri: uri)
    }
}

/// 主屏快捷项 (`UIApplicationShortcutItems`) 投递闸门。
///
/// 场景化生命周期下快捷项经 [LegadoSceneDelegate] 到达:
/// - 应用冷启动: `scene(_:willConnectTo:options:)` 的 `connectionOptions.shortcutItem`
///   (以及兜底的 `application(_:configurationForConnecting:options:)`);
/// - 应用热运行: `windowScene(_:performActionFor:completionHandler:)`。
private enum ShortcutIngress {

    /// 冷启动相位已投递过的快捷项 (type + route 结构相等即视为同一枚)。
    /// 冷启动时同一枚快捷项可能同时经 `configurationForConnecting` 与
    /// `scene(_:willConnectTo:options:)` 到达 (Apple 未保证只走一条)。
    /// 用载荷结构比较去重, **不做时间窗** —— 时间窗会把"退出后立刻再点同一个快捷项"
    /// 一起吞掉 (与 [ExternalUriIngress] 删时间窗同一理由)。
    private static var lastColdStartPayload: String?

    /// 快捷项 → 既有 `route:` 投递口 (与深链/文件关联同一个 Swift→Kotlin 入口)。
    ///
    /// 无 `route` 的项 (书架) 就是"打开 App"本身, 与 app 端书架快捷项
    /// (`ShortCuts.buildBookShelfShortCutInfo` 不带任何 extra) 语义一致, 直接算已处理。
    @discardableResult
    static func handle(_ shortcutItem: UIApplicationShortcutItem, coldStart: Bool) -> Bool {
        let route = routeOf(shortcutItem)
        if coldStart {
            let payload = shortcutItem.type + "|" + (route ?? "")
            if payload == lastColdStartPayload {
                NSLog("[Legado] cold-start shortcut arrived again, dropped: %@", payload)
                return true
            }
            lastColdStartPayload = payload
        }
        guard let route, !route.isEmpty else {
            // 书架项: 打开 App 即完成, 不需要导航
            return true
        }
        _ = IosPlatformServicesKt.handleIosLaunchRequest(uri: legadoRouteUriPrefix + route)
        return true
    }

    /// 快捷项里携带的路由串: 静态项取 `UIApplicationShortcutItemUserInfo` 的
    /// route 键 (与 app 端 intent extra 同名)。
    private static func routeOf(_ shortcutItem: UIApplicationShortcutItem) -> String? {
        shortcutItem.userInfo?[legadoRouteUserInfoKey] as? String
    }
}

/// 标准 UIWindowSceneDelegate: 负责创建主 UIWindow 并挂载 [LegadoRootViewController]、
/// 接管主屏快捷项与场景 URL 投递, 以及在 iOS 27+ 直接响应 `supportedInterfaceOrientations(for:)`。
/// 由 `Info.plist` 的 `UIApplicationSceneManifest` 静态绑定 (并由
/// `AppDelegate.application(_:configurationForConnecting:options:)` 兜底),
/// 不再经由 SwiftUI 私有代理转发。
final class LegadoSceneDelegate: UIResponder, UIWindowSceneDelegate {

    var window: UIWindow?

    /// 新场景连接 (冷启动): 创建主窗口并挂载 Compose 根容器, 随后投递冷启动快捷项与外部 URL。
    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = LegadoRootViewController(
            content: MainViewControllerKt.MainViewController()
        )
        self.window = window
        window.makeKeyAndVisible()

        if let shortcutItem = connectionOptions.shortcutItem {
            ShortcutIngress.handle(shortcutItem, coldStart: true)
        }
        for context in connectionOptions.urlContexts {
            ExternalUriIngress.handle(context.url)
        }
    }

    /// 应用已在运行时点快捷项。
    func windowScene(
        _ windowScene: UIWindowScene,
        performActionFor shortcutItem: UIApplicationShortcutItem,
        completionHandler: @escaping (Bool) -> Void
    ) {
        completionHandler(ShortcutIngress.handle(shortcutItem, coldStart: false))
    }

    /// 热运行场景 URL 投递点 (legado:// / yuedu:// 深链与文件关联打开的唯一热投递口)。
    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        for context in URLContexts {
            ExternalUriIngress.handle(context.url)
        }
    }

    /// iOS 26+ 几何变更回调: 方向落入目标约束集合后刷新 `prefersInterfaceOrientationLocked`,
    /// 使横屏切入竖向锁定等场景在旋转完成后自动合上方向锁。
    @available(iOS 26.0, *)
    @objc(windowScene:didUpdateEffectiveGeometry:)
    func windowScene(
        _ windowScene: UIWindowScene,
        didUpdateEffectiveGeometry previousEffectiveGeometry: UIWindowScene.Geometry
    ) {
        let currentOrientation = windowScene.effectiveGeometry.interfaceOrientation
        if currentOrientation != previousEffectiveGeometry.interfaceOrientation {
            NSLog(
                "[Legado][Orientation] effectiveGeometry orientation: %ld -> %ld, locked=%@",
                previousEffectiveGeometry.interfaceOrientation.rawValue,
                currentOrientation.rawValue,
                windowScene.effectiveGeometry.isInterfaceOrientationLocked ? "true" : "false"
            )
            OrientationPolicyStore.notifyScene(windowScene)
        }
    }

    /// iOS 27+ 场景方向集合: iPad 与 Info.plist 一致返回全方向; iPhone 读取
    /// [OrientationPolicyStore] 的动态 mask, 未收到策略前回落默认 iPhone 方向。
    @available(iOS 27.0, *)
    @objc(supportedInterfaceOrientationsForWindowScene:)
    func supportedInterfaceOrientations(
        for windowScene: UIWindowScene
    ) -> UIInterfaceOrientationMask {
        OrientationPolicyStore.supportedMask(for: windowScene.traitCollection.userInterfaceIdiom)
    }
}

/// 标准 UIKit `@main` 应用入口。
///
/// - `BGTaskScheduler.registerForTaskWithIdentifier` 必须在 `didFinishLaunching` 返回前调用,
///   因此进程级 provider 与后台任务注册保持在 `didFinishLaunchingWithOptions` 中执行。
/// - 本类**不**实现 `UNUserNotificationCenterDelegate`: 通知点击回调完整归 Kotlin
///   (`IosNotificationDelegate`), Swift 侧只负责在启动早期把它装上。
/// - 屏幕方向控制由 [OrientationPolicyStore] 统一驱动: iOS 16–26 走
///   `application(_:supportedInterfaceOrientationsFor:)` + [LegadoRootViewController],
///   iOS 27+ 走 [LegadoSceneDelegate.supportedInterfaceOrientations(for:)] +
///   [LegadoRootViewController] (含 iOS 26+ `prefersInterfaceOrientationLocked`)。
@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    private static let supportedOrientationsNotification =
        Notification.Name("legado.supportedInterfaceOrientations")
    private static let orientationMaskKey = "mask"

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        // 观察者随 AppDelegate 存活, 须早于窗口与 Compose 内容创建; 通知由 Kotlin 保证在
        // 主线程发出 (后台调用切主线程), selector 观察者同步执行, mask 更新先于几何请求。
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(applySupportedInterfaceOrientations(_:)),
            name: Self.supportedOrientationsNotification,
            object: nil
        )
        // commonMain 业务 provider 注册 (数据库/prefs/HTTP/JS 引擎等) + 缓存书籍后台续跑
        // 注册 (退后台收尾窗口 + BGProcessingTask 链式续约, 见 core iosMain
        // help/service/IosBackgroundTasks.kt), 进程级一次。对照 Android App.onCreate /
        // desktop main; 必须先于 Compose 场景创建 (BG 冷启动唤起也经本方法, 故后台路径
        // 同样拿到 provider)。BGTaskScheduler 的注册必须在 didFinishLaunching 返回前完成,
        // 故后台任务注册收在 registerIosProviders 内部而非 Swift 侧另起一行。
        IosProviderRegistryKt.registerIosProviders()
        // 通知中心 delegate 必须在 didFinishLaunching 返回前装好 (Apple 硬要求: 任何可能与
        // delegate 交互的操作之前就要赋好; 进程被回收后用户点通知的冷启动那一次投递最容易
        // 丢)。逻辑全在 Kotlin, 这里只把 Kotlin 的 delegate 提前装上;
        // MainViewController() 里那次同槽位重复赋值是保底, 无副作用。
        IosPlatformServicesKt.installIosNotificationDelegate()
        return true
    }

    /// 应用级方向集合 (iOS 16–26 主路径, iOS 27 起由 LegadoSceneDelegate 接管):
    /// iPhone + iOS 16+ 返回 Kotlin 下发的当前约束; iPad 多任务返回全方向, iOS 15 返回默认方向。
    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        let idiom = window?.traitCollection.userInterfaceIdiom ?? .unspecified
        return OrientationPolicyStore.supportedMask(for: idiom)
    }

    /// 兜底关联 [LegadoSceneDelegate]: 与 `Info.plist` 中 `Default Configuration` 保持一致,
    /// 确保新连接场景始终绑定 `LegadoSceneDelegate`。
    func application(
        _ application: UIApplication,
        configurationForConnecting connectingSceneSession: UISceneSession,
        options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(
            name: "Default Configuration",
            sessionRole: connectingSceneSession.role
        )
        if connectingSceneSession.role == .windowApplication {
            configuration.delegateClass = LegadoSceneDelegate.self
        }
        // 冷启动走快捷项时这里也能拿到同一枚项 (与 scene(_:willConnectTo:options:) 二取一,
        // 两处都接、由 ShortcutIngress 按载荷抹掉重复)
        if let shortcutItem = options.shortcutItem {
            ShortcutIngress.handle(shortcutItem, coldStart: true)
        }
        return configuration
    }

    /// Kotlin 方向通知 (主线程同步到达): 仅 iPhone + iOS 16+ 更新 mask 并刷新全部已连接场景
    /// 的根控制器及其模态链; iPad 多任务不保存动态 mask, iOS 15 直接忽略。
    @objc private func applySupportedInterfaceOrientations(_ note: Notification) {
        guard let number = note.userInfo?[Self.orientationMaskKey] as? NSNumber else {
            return
        }
        let rawMask = number.uintValue
        guard let effective = OrientationPolicyStore.update(rawMask: rawMask) else {
            NSLog(
                "[Legado][Orientation] ignored mask=%lu (idiom=%ld)",
                rawMask,
                UIDevice.current.userInterfaceIdiom.rawValue
            )
            return
        }
        NSLog(
            "[Legado][Orientation] apply raw=%lu effective=%lu scenes=%ld",
            rawMask,
            effective.rawValue,
            UIApplication.shared.connectedScenes.count
        )
        OrientationPolicyStore.notifyAllWindows()
    }
}
