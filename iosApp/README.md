# iosApp - legado KMP iOS 宿主工程

UIKit 宿主通过 `LegadoRootViewController` 承载 `:ui` 导出的 `MainViewController()`（Compose Multiplatform）。

## 工程结构

```
iosApp/
├── iOSApp.swift       # UIKit 入口 AppDelegate 和场景委托 LegadoSceneDelegate
├── ContentView.swift  # 窗口根控制器 LegadoRootViewController
├── ShareExtension/    # 随主应用嵌入的分享扩展
├── Info.plist         # iOS App 配置 (屏幕方向/ATS/后台模式/Bundle ID/文档类型)
├── project.yml        # XcodeGen 配置 (生成 .xcodeproj, 避免 git 二进制冲突)
├── AppIcon.png        # 主图标 (由 scripts/GenerateIosIcons.kt 从 Android 矢量图生成)
├── Icon1/4/5.png      # 交替图标 (换桌面图标, 对照 Android Launcher1/4/5)
├── *.lproj/           # InfoPlist.strings: App 显示名本地化 (en/zh-Hans/zh-Hant/zh-Hant-HK)
└── README.md          # 本文件 (macOS 构建说明)
```

## 图标重生成

图标 PNG 由 `scripts/GenerateIosIcons.kt` 从 `app/src/main/res/drawable/` 的 Android
矢量图渲染 (与鸿蒙共用 `scripts/VectorIconCommon.kt`)。

图标资源基本不改: 只有换 launcher 图标或改 `drawable/ic_launcher*.xml` 里的矢量时,
才需要按脚本头部注释的命令手工重跑一次, 重跑后把 `iosApp/*.png` 一并提交。
脚本是备用工具, 没有 Gradle/CI 调用点, 不会随构建自动跑。

鸿蒙侧对应脚本为 `scripts/GenerateOhosIcons.kt`, 输出到
`ohosApp/AppScope/resources/base/media/`。

## iOS 宿主侧接线 (与 Kotlin 侧的分工)

`AppDelegate` 在启动时注册 Kotlin 侧服务并安装 `IosNotificationDelegate`，通知点击由 Kotlin 处理。
`LegadoSceneDelegate` 创建主窗口、挂载 Compose 根控制器，接收主屏快捷项（bookshelf、lastRead、readAloud）与外部 URL。
`project.yml` 中的 `NSLocalNetworkUsageDescription` 提供本地网络权限说明。

## App 显示名本地化

iOS 的 App 名以各 `<lang>.lproj/InfoPlist.strings` 的 `CFBundleDisplayName` 为准,
系统按当前语言挑选; `Info.plist` 与 `project.yml` 里的同名键只是缺本地化资源时的兜底。
本工程四份与 app 端 `res/values*` 的 `app_name` 逐字对应:

| .lproj | 显示名 | 对照 Android |
| --- | --- | --- |
| `en` | Legado | `res/values/strings.xml` |
| `zh-Hans` | 阅读 | `res/values-zh/strings.xml` |
| `zh-Hant` | 閱讀 | `res/values-zh-rTW/strings.xml` |
| `zh-Hant-HK` | 閲讀 | `res/values-zh-rHK/strings.xml` |

`Info.plist` 与 `project.yml` 里的 `CFBundleDisplayName` 只是缺本地化资源时的兜底,
改显示名要改上面四份 `.strings`。

## 调用链

```
AppDelegate → LegadoSceneDelegate → LegadoRootViewController
  └── MainViewControllerKt.MainViewController()  [shared.framework]
        └── ComposeUIViewController → AppTheme → LegadoApp → RouteContent
```

## iOS 构建范围

[手动工作流](../.github/workflows/ios.yml) 在 `ubuntu-24.04-arm` 的 iDroid 客体中运行 macOS 工具链。

| `stage` | 最后执行的构建步骤 | 发布 |
| --- | --- | --- |
| `klib` | `:ui:compileKotlinIosArm64`，含真实 cinterop | 否 |
| `link` | `:ui:linkDebugFrameworkIosArm64` | 否 |
| `ipa` | `:ui:linkReleaseFrameworkIosArm64` → Xcode 归档 → 未签名 IPA | 成功后更新 `multiplatform-test` 的 IPA |

`link` 不验证 Release 优化。只复现 Release 链接、不归档发布时，在 macOS 上准备好下述静态库后，
从仓库根目录运行 `./gradlew :ui:linkReleaseFrameworkIosArm64`。本项目的 iOS 链接默认在 Gradle JVM 内执行，
`org.gradle.jvmargs` 的 `-Xmx` 只限制 Java 堆，不限制 LLVM 的原生内存。

## macOS 本地构建

使用完整的 Git 历史、JDK 21、Xcode（含 iOS 27 SDK）和 [XcodeGen](https://github.com/yonaskolb/XcodeGen)。
`syncIosVersion` 依赖提交数，会更新 `iosApp/project.yml` 与 `Info.plist`，应在生成工程前执行。
从路径不含空格的仓库根目录运行：

```bash
bash scripts/build-ios-native.sh
./gradlew syncIosVersion
(cd iosApp && xcodegen generate)
open iosApp/iosApp.xcodeproj
```

静态库脚本默认构建真机和模拟器的 `libquickjs.a`，只需真机时可传 `ios_arm64`。
没有 Android SDK 的 iOS 专用构建环境可在其 `$GRADLE_USER_HOME/gradle.properties` 设置
`enableAndroidNative=false`，使 Xcode 调用 Gradle 时也跳过 Android NDK 配置。

`project.yml` 使用 Kotlin 官方 `embedAndSignAppleFrameworkForXcode` 任务。Xcode 每次构建会根据
当前 `SDK_NAME`、`ARCHS` 和 Debug/Release 自动选择正确的 Kotlin target，复制 framework 到
`TARGET_BUILD_DIR`，按构建设置签名。CI 归档明确关闭签名。

直接在 Xcode 构建即可；如由 Android Studio/IntelliJ 的 iOS 运行配置发起，脚本会通过
`OVERRIDE_KOTLIN_BUILD_IDE_SUPPORTED` 避免重复调用 Gradle。

## Windows 编译检查

非 macOS 默认不开启 iOS 目标。Windows 可显式启用该目标，检查大部分 Kotlin 源码：

```powershell
.\gradlew.bat -PenableIosTarget=true :ui:compileKotlinIosArm64
```

`core`、`data`、`ui` 在非 macOS 主机上排除依赖 Apple SDK 的部分实现，使用 `iosWindowsCheckMain` 替代。
这不验证真实 cinterop、`shared.framework` 链接或 Xcode 归档。

## Bundle ID

- App: `shutiao.reader`（Debug 构建 `shutiao.reader.debug`，Release 构建 `shutiao.reader.release`，与安卓
  applicationId 对齐）
- 共享 framework: `shutiao.reader.shared`（`:ui` 模块，`baseName = "shared"`）

## 签名

本项目 iOS 端没有 App Store 上架计划，不将 App Store 上架审核要求作为技术选型、
依赖选择或功能设计的限制条件。

`project.yml` 默认 `CODE_SIGN_STYLE: Automatic`, `DEVELOPMENT_TEAM: ""` (空)。

本地调试: 用 Personal Team (Apple ID 免费账号即可, 7 天签名)

## iOS 端零薄壳架构

iOS 端零薄壳架构: `MainViewController.kt` 直接调用 shared `LegadoApp`, 53 路由由 shared
`RouteContent` 统一分发, 不再维护 `IosNavHost` / `IosBookshelfScreen` / `IosReaderScreen` /
`IosSearchScreen` / `IosBookInfoScreen` / `IosBookSourceScreen` 等平台薄壳 Composable。

### 内部调用关系 (ui/src/iosMain/.../MainViewController.kt)

```
ComposeUIViewController
  └── AppTheme
        ├── 顶部 48dp 着色条 (themeStoreProvider.accentColor)
        ├── Box (ESC/BackSpace 触发 navigator.pop())
        │     └── LegadoApp(navigator, screenModelStore)  [shared]
        │           └── RouteContent  [shared]  按 AppRoute 类型分发 53 路由
        ├── SourceUiEventBridgeHost()  (订阅 SOURCE_UI_REQUEST, 承接 JS 弹窗)
        └── DeepLinkImportHost()  (legado:// deep link 导入)
```

### iOS 平台能力 actual 实现 (ui/src/iosMain/)

| 模块                  | 实现                                                                                                            |
|---------------------|---------------------------------------------------------------------------------------------------------------|
| UI 入口               | `MainViewController.kt` (ComposeUIViewController + shared LegadoApp)                                          |
| 平台能力聚合              | `IosPlatformCapabilities.kt` + `IosProviderRegistry.kt` (与 desktop Main.kt 对齐)                                |
| Compose 平台 Provider | `IosProviders.kt` (ThemeStore / AppConfig / EventBus / PreferenceStore 4 个 Provider)                          |
| 数据库                 | `IosDatabaseDriver.kt` (Room KMP + BundledSQLiteDriver) + `IosAppDbAccessor.kt`                               |
| JS 引擎               | `RegisterNativeJsEngines.native.kt` (nativeMain, quickjs cinterop, iOS/鸿蒙共用)                                  |
| HTTP 层              | `IosHttpProvider.kt` (Ktor CIO 包装 KmpHttpClient)                                                              |
| TTS                 | `IosSystemTtsEngine.kt` (AVSpeechSynthesizer)                                                                 |
| 图片加载                | `IosBitmapProvider.kt` + `BookImageLoader.ios.kt` + `ImageBitmapLoader.ios.kt`                                |
| 图片操作                | `IosImageOps.kt` (UIImage + UIGraphics 真实像素操作: decode/encode/split/stitch/crop/size)                          |
| Toast               | `Toaster.ios.kt` (:ui, 投递到共享窗口内 toast 宿主 `UiToastHost`, 底部胶囊自动消失)                              |
| 进度通知                | `NotificationProgress.ios.kt` (UNUserNotificationCenter 本地通知 + 权限请求, NSLog 兜底)                                |
| Crypto              | `NativeSignOps.ios.kt` / `NativeKryptoOps.ios.kt` / `NativeAsymmetricCryptoOps.ios.kt` / `IosCryptoNative.kt` |
| 其他                  | `IosFilePicker.ios.kt` / `IosImagePicker.ios.kt` / `IosOpenUrlProvider.kt` / `NativeUserAgentProvider.kt` 等   |
