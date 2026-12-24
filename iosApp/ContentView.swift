//
//  ContentView.swift
//  iosApp
//
//  legado KMP iOS 根视图控制器: 作为 UIWindow.rootViewController 直接承载 shared 模块的
//  `MainViewController()` (Compose Multiplatform ComposeUIViewController)。
//
//  ## 调用链
//
//  ```
//  AppDelegate (@main, UIKit Scene 生命周期)
//    └── LegadoSceneDelegate (UIWindowSceneDelegate: 方向集合 / 快捷项 / 外部 URL / 窗口创建)
//          └── UIWindow
//                └── LegadoRootViewController (本文件: 窗口根控制器, 统筹状态栏与屏幕方向)
//                      └── MainViewControllerKt.MainViewController() (Kotlin, shared framework)
//                            └── ComposeUIViewController
//                                  └── AppTheme { LegadoApp(navigator, screenModelStore) }
//                                        └── shared RouteContent 按 AppRoute 分发全部路由
//  ```
//
//  ## 为什么直接作 UIWindow.rootViewController (而不包在 SwiftUI UIHostingController 下)
//
//  - UIKit 决定窗口允许方向时取「场景/应用级集合 ∩ window.rootViewController.supportedInterfaceOrientations」,
//    状态栏显隐与图标明暗也由根控制器决定。
//  - SwiftUI 宿主会在最外层包一层内部 `UIHostingController` 与私有 SceneDelegate 代理,
//    既拦截 `prefersStatusBarHidden` / `supportedInterfaceOrientations`, 又在 iOS 27 下无法保证
//    把新增的 `UIWindowSceneDelegate.supportedInterfaceOrientations(for:)` 转发给自定义 delegate。
//  - 直接由 `LegadoSceneDelegate` 创建 `UIWindow` 并把本类设为 `rootViewController` 后,
//    方向约束、iOS 26+ 方向锁、状态栏显隐与明暗均由本类以 UIKit 原生契约直接生效,
//    且 `content.view` 铺满窗口边界, edge-to-edge 安全区回避仍由 Compose 内部 WindowInsets 承担。
//

import UIKit
import shared  // Kotlin Multiplatform shared framework

/// Compose 根容器 (直接作为 `UIWindow.rootViewController`):
/// 统一持有状态栏显隐/图标明暗与屏幕方向支持/锁定的根控制器决定权。
final class LegadoRootViewController: UIViewController {

    /// 状态栏显隐通道 (Kotlin → Swift): 与状态栏样式、屏幕方向同一套通知桥。
    /// Kotlin 常量: IosStatusBarHiddenNotification = "legado.statusBarHidden",
    /// userInfo key "hidden" = Bool。
    private static let hiddenNotification = Notification.Name("legado.statusBarHidden")
    private static let hiddenKey = "hidden"

    /// 状态栏样式通道 (Kotlin → Swift):
    /// Kotlin 常量: IosStatusBarStyleNotification = "legado.statusBarStyle",
    /// userInfo key "style" = Int (0=跟随界面风格 / 1=浅色图标 / 2=深色图标)。
    private static let styleNotification = Notification.Name("legado.statusBarStyle")
    private static let styleKey = "style"

    private let content: UIViewController
    private var statusBarHidden = false
    private var statusBarStyle: UIStatusBarStyle = .default

    init(content: UIViewController) {
        self.content = content
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        fatalError("LegadoRootViewController 只支持代码创建")
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
    }

    private var effectiveUserInterfaceIdiom: UIUserInterfaceIdiom {
        let idiom = traitCollection.userInterfaceIdiom
        return idiom == .unspecified ? UIDevice.current.userInterfaceIdiom : idiom
    }

    override var prefersStatusBarHidden: Bool { statusBarHidden }

    override var preferredStatusBarStyle: UIStatusBarStyle { statusBarStyle }

    override var preferredStatusBarUpdateAnimation: UIStatusBarAnimation { .fade }

    override var childForStatusBarHidden: UIViewController? { nil }

    override var childForStatusBarStyle: UIViewController? { nil }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        OrientationPolicyStore.supportedMask(for: effectiveUserInterfaceIdiom)
    }

    /// iOS 26+ 界面方向锁偏好: 仅在 iPhone 设定单方向锁定 (如竖向) 且当前场景已处于目标方向时
    /// 返回 true, 阻止设备旋转触发界面转向; 其余场景返回 false (允许旋转或切换至目标方向)。
    @available(iOS 26.0, *)
    override var prefersInterfaceOrientationLocked: Bool {
        let currentOrientation = viewIfLoaded?.window?.windowScene?
            .effectiveGeometry.interfaceOrientation ?? .unknown
        return OrientationPolicyStore.prefersLocked(
            idiom: effectiveUserInterfaceIdiom,
            currentOrientation: currentOrientation
        )
    }

    override func viewDidLoad() {
        super.viewDidLoad()

        // 先注册通知观察者再挂载 Compose 子控制器, 确保首帧下发的状态栏/方向通知不丢失。
        let center = NotificationCenter.default
        center.addObserver(
            self,
            selector: #selector(applyStatusBarHidden(_:)),
            name: Self.hiddenNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(applyStatusBarStyle(_:)),
            name: Self.styleNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(handleWindowDidBecomeKey(_:)),
            name: UIWindow.didBecomeKeyNotification,
            object: nil
        )

        addChild(content)
        content.view.frame = view.bounds
        content.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(content.view)
        content.didMove(toParent: self)
    }

    @objc private func applyStatusBarHidden(_ note: Notification) {
        let next = note.userInfo?[Self.hiddenKey] as? Bool ?? false
        if next == statusBarHidden { return }
        statusBarHidden = next
        setNeedsStatusBarAppearanceUpdate()
    }

    @objc private func applyStatusBarStyle(_ note: Notification) {
        let raw = note.userInfo?[Self.styleKey] as? Int ?? 0
        let next: UIStatusBarStyle
        switch raw {
        case 1: next = .lightContent
        case 2: next = .darkContent
        default: next = .default
        }
        if next == statusBarStyle { return }
        statusBarStyle = next
        setNeedsStatusBarAppearanceUpdate()
    }

    /// 系统覆盖窗口/外部弹窗关闭后主窗口重新成为 keyWindow 时补刷一次方向偏好,
    /// 确保 UIKit 对主窗口根控制器重查 `supportedInterfaceOrientations` 与方向锁状态。
    @objc private func handleWindowDidBecomeKey(_ note: Notification) {
        guard #available(iOS 16.0, *) else { return }
        guard let keyWindow = note.object as? UIWindow, keyWindow === viewIfLoaded?.window else {
            return
        }
        guard OrientationPolicyStore.orientationMask != nil else { return }
        OrientationPolicyStore.notifyControllerHierarchy(from: self)
    }
}
