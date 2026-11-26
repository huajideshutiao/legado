import { ArkUIViewController, Compose } from '@cpf-kmp-cmp/compose';
// 视频画面 surface 的 Compose interop builder 注册 API (ArkUIView2 混排 ArkTS XComponent)。
// 包根 Index.d.ets 未 re-export 该函数, 只能从子模块直接导入。
import { registerComposeInteropBuilder } from '@cpf-kmp-cmp/compose/src/main/ets/compose/ArkUIView';
import { hilog } from '@kit.PerformanceAnalysisKit';
import webview from '@ohos.web.webview';
import legado from 'liblegado_napi.so';
import {
  initWebViewBridge,
  releaseWebViewBridge,
  handlePageEnd,
  handleErrorReceive,
  handleInterceptRequest,
  handleBackgroundControllerAttached,
  releaseBackgroundWebRecord,
  // 前台 Web (可见 Web 组件) 页面事件入口 —— 由 Index.ets 的 LegadoForegroundWeb 组件调用;
  // 命令入口 handleForegroundWebRequest 不在此调用, 它是 EntryAbility 注册的 tsfn 回调实参
  // (legado.registerWebControllerCallback), 见交付报告的「需在 EntryAbility 侧补的清单」。
  initForegroundWebBridge,
  handleForegroundControllerAttached,
  releaseForegroundWebRecord,
  handleForegroundPageEnd,
  handleForegroundTitleReceive,
  handleForegroundProgressChange,
  handleForegroundErrorReceive,
  handleForegroundWindowExit,
  handleForegroundUrlChanged,
  handleForegroundFullScreenEnter,
  handleForegroundFullScreenExit
} from '../bridge/WebViewBridgeHandler';
import {
  initMarkdownBridge,
  handlePageBegin as handleMarkdownPageBegin,
  handlePageEnd as handleMarkdownPageEnd
} from '../bridge/MarkdownBridgeHandler';
import { initKeyboardBridge } from '../bridge/KeyboardBridgeHandler';
import { initSystemBridgeUiContext } from '../bridge/SystemBridgeHandler';
import { initSysDialogBridgeUiContext } from '../bridge/SysDialogBridgeHandler';
import { registerVideoSurface, releaseVideoSurface, getVideoPixelSize, Size2D } from '../bridge/MediaBridgeHandler';

const DOMAIN: number = 0x0000;

// 视频画面 surface builder (K/N OhosVideoPlayPlatformProvider 的 ArkUIView2(name="legadoVideoSurface")
// 混排到 Compose 层级时由 CPF 调用)。
// 纯 ArkTS XComponent 的 onLoad 不带 surfaceId (回调参数是 native 侧自定义 context), 故绑
// 每个组件实例自己的 XComponentController, onLoad 后经 getXComponentSurfaceId() 取 id 交给
// MediaBridgeHandler, 由它按逻辑播放面 owner 记账并绑定到 videoBook AVPlayer。

/**
 * 视频画面 (XComponent surface + 画面缩放)。
 *
 * XComponent 是原生 surface 混排节点, Compose 的图层变换作用不到它, 所以缩放只能在本组件做:
 * Kotlin 侧把手势算出的 VideoZoom 经 media 命令通道推给 MediaBridgeHandler 写进 AppStorage,
 * 这里用 @StorageLink 订阅。
 *
 * - 缩放: scale 以组件中心为锚
 * - 平移: offset 按“画面 FIT 后的显示尺寸 × 倍数 − 容器”折算成 vp, 与 Kotlin 手势层同一口径
 * - 外层 Stack 裁剪: 放大后的画面不能盖到选集网格/控制栏以外的区域
 *
 * SURFACE 类盯能设置的动态属性以本机 SDK 组件文档为准: 从 API 18 起不支持清单是
 * background/animation/gesture/clip/align 等, 不含 scale/offset。
 */
@Component
struct LegadoVideoSurface {
  // 键字面量必与 MediaBridgeHandler.ets 的 VIDEO_ZOOM_*_KEY 一致 (@StorageLink 的键要求字面量)
  @StorageLink('legadoVideoZoomScale') zoomScale: number = 1;
  @StorageLink('legadoVideoZoomPanX') panX: number = 0;
  @StorageLink('legadoVideoZoomPanY') panY: number = 0;
  @State boxWidth: number = 0;
  @State boxHeight: number = 0;
  // 本面的逻辑播放面 owner (Kotlin 单调数值; 经 builder 参数下发, 面绑定按它归属)
  pipOwner: number = 0;
  // 本组件自己的画面控制器: 每个真实面一块 XComponentController, 不用模块级单例
  private surfaceController: XComponentController = new XComponentController();

  aboutToDisappear(): void {
    // 真实卸载只摘本面的 owner 记录 (controller 对不上继任者时不删)
    releaseVideoSurface(this.pipOwner, this.surfaceController);
  }

  build() {
    Stack() {
      XComponent({ id: 'legadoVideoSurface', type: XComponentType.SURFACE, controller: this.surfaceController })
        .onLoad((): void => {
          // 真实 onLoad 登记本 owner 的 surfaceId/controller; AVPlayer 只绑本 owner 的面,
          // 画中画也只用本面的 controller (PiPWindow.create 的 componentController)
          registerVideoSurface(this.pipOwner, this.surfaceController);
        })
        .onAreaChange((_oldArea: Area, newArea: Area): void => {
          this.boxWidth = newArea.width as number;
          this.boxHeight = newArea.height as number;
        })
        .width('100%')
        .height('100%')
        .scale({ x: this.zoomScale, y: this.zoomScale, centerX: '50%', centerY: '50%' })
        .offset({ x: this.panOffsetX(), y: this.panOffsetY() })
    }
    .width('100%')
    .height('100%')
    .clip(true)
  }

  /** 画面按宽高比 FIT 进容器的显示尺寸 (vp); 视频尺寸未知时按铺满容器 (同手势层的兜底口径)。 */
  private fitContent(): Size2D {
    const size: Size2D = getVideoPixelSize(this.pipOwner);
    if (size.width <= 0 || size.height <= 0 || this.boxWidth <= 0 || this.boxHeight <= 0) {
      return { width: this.boxWidth, height: this.boxHeight };
    }
    // px2vp 自 API 18 起弃用 (建议改走 UIContext.px2vp), 但后者需 API 18+ 而本工程兼容 API 12,
    // 故保留全局函数
    const videoWidth: number = px2vp(size.width);
    const videoHeight: number = px2vp(size.height);
    const fit: number = Math.min(this.boxWidth / videoWidth, this.boxHeight / videoHeight);
    return { width: videoWidth * fit, height: videoHeight * fit };
  }

  /** 横向平移量 (vp): 可平移范围 × 位置比例 (-1..1); 画面未超出容器时为 0 (居中)。 */
  private panOffsetX(): number {
    const content: Size2D = this.fitContent();
    return this.panX * Math.max(0, (content.width * this.zoomScale - this.boxWidth) / 2);
  }

  /** 同 [panOffsetX], 纵向。 */
  private panOffsetY(): number {
    const content: Size2D = this.fitContent();
    return this.panY * Math.max(0, (content.height * this.zoomScale - this.boxHeight) / 2);
  }
}

/** 视频面 builder 参数 (Kotlin ArkUIView2 parameter 同步下发)。 */
interface VideoSurfaceParams {
  pipOwner: number;
}

@Builder
function LegadoVideoSurfaceBuilder(param: object) {
  const args = param as Record<string, Object>;
  const params: VideoSurfaceParams = {
    pipOwner: args.pipOwner as number,
  };
  LegadoVideoSurface({ pipOwner: params.pipOwner })
}

// ===== Markdown 查看器 Web 组件 (interop builder) =====
// K/N MarkdownContent 的 ArkUIView2(name="legadoMarkdownWeb") 混排到 Compose 层级时由 CPF 调用本
// builder, 在 Compose 槽位内创建一个 Web 组件。页面内容不是 rawfile: 完整 viewer HTML 由 K/N
// 运行时从 composeResources 直读模板 + marked/hljs/css 内联拼装 (legado.buildMarkdownViewerHtml),
// MarkdownBridgeHandler 在首个 onPageEnd 后 loadData 加载 (零拷贝零重复, 见 bridge/MarkdownBridgeHandler.ets)。
// controller 为模块级单例, 与后台抓取 Web 实例相互独立。
const markdownWebController: webview.WebviewController = new webview.WebviewController();

@Builder
function LegadoMarkdownWebBuilder(param: object) {
  Web({ src: 'about:blank', controller: markdownWebController })
    .width('100%')
    .height('100%')
    // 页面 body 透明 + 组件透明, 露出 Compose 侧对话框底色 (fillet), 亮暗主题由 CSS 切换
    .backgroundColor(Color.Transparent)
    .onPageBegin((): void => {
      handleMarkdownPageBegin();
    })
    .onPageEnd((): void => {
      handleMarkdownPageEnd();
    })
    .onErrorReceive((event: OnErrorReceiveEvent): void => {
      console.error('[LegadoMarkdown] page error: ' + event.error.getErrorInfo());
    })
}

// ===== 前台 Web 组件 (interop builder) =====
// K/N OhosWebViewSlot 的 ArkUIView2(name="legadoForegroundWeb") 混排到 Compose 层级时由 CPF
// 调用本 builder, 在 Compose 槽位内创建**可见** Web 组件 (WebViewRoute/ReadRssRoute/登录 Overlay
// 的承载; 与本文件底部那个隐藏 Web 组件的"后台抓取"链相互独立)。
// 范式与视频 surface / Markdown 查看器完全相同 (ArkUIView2 + registerComposeInteropBuilder),
// 未注册时该 interop 节点为空 (前台 Web 不可用, 仅显示 Kotlin 侧占位文本)。
//
// 多实例: 每个槽位一个组件实例 (被压栈页面保留自己的历史与状态), 实例身份 instanceId
// 由 Kotlin 经 ArkUIView2 parameter 下发 (与视频 surface 的 pipOwner 同范式), 各实例的
// controller/加载状态/事件接线全部隔离。

/** 读 builder 参数里的实例身份 (Kotlin ArkUIView2 parameter 同步下发; 缺省为空串)。 */
function foregroundWebInstanceOf(param: object): string {
  const args = param as Record<string, Object>;
  return typeof args.instanceId === 'string' ? args.instanceId : '';
}

@Component
struct LegadoForegroundWeb {
  /** 实例身份 (builder 参数; Kotlin 每槽位随机生成且唯一, 用于桥的多实例路由)。 */
  instanceId: string = '';

  /** 本组件自己的控制器 (每实例独立, 不再模块级单例)。 */
  private fwController: webview.WebviewController = new webview.WebviewController();

  // 宽视口: metaViewport/overviewModeAccess 是 Web 组件的**静态属性** (只能 build 里设),
  // 而 show 命令里的 wideViewPort 是动态值, 故用本实例 @State 承载
  // (WebViewBridgeHandler.applyViewportSettings 经 initForegroundWebBridge 注入的更新器写,
  // 就地重渲染; 不再用全局 AppStorage/StorageLink, 多实例各自独立)。
  @State private wideViewPort: boolean = false;

  aboutToAppear(): void {
    // 本实例 controller/回送函数/宽视口更新器注入 (回送经 legado.webControllerCallback 到 KMP)。
    // 注入时机晚于 tsfn 回调注册是安全的: 早到的 show 命令由本实例记录缓存, 待本组件挂载后补执行。
    initForegroundWebBridge(
      this.instanceId,
      this.fwController,
      (requestId: number, resultJson: string): void => {
        legado.webControllerCallback(requestId, resultJson);
      },
      (wide: boolean): void => {
        this.wideViewPort = wide;
      },
    );
  }

  aboutToDisappear(): void {
    // 只解绑本实例记录 (控制器/待执行 show/全屏句柄随记录一并释放); 调用方身份为本组件
    // controller —— 同一 instanceId 重挂载后, 迟到的旧组件解绑不会删掉新实例的记录
    releaseForegroundWebRecord(this.instanceId, this.fwController);
  }

  build() {
    Web({ src: 'about:blank', controller: this.fwController })
      .width('100%')
      .height('100%')
      // 可见网页的通用设置: 对齐 app 端 WebViewUtil.applyCommonSettings
      // (javaScriptEnabled / mixedContentMode=ALWAYS_ALLOW / domStorageEnabled / builtInZoomControls
      //  · displayZoomControls=false)。后两项没有对应属性, 由 zoomAccess(true) + 双指缩放覆盖。
      .javaScriptAccess(true)
      .mixedMode(MixedMode.All)
      .domStorageAccess(true)
      .zoomAccess(true)
      // 宽视口开关 (show 命令经本实例 @State 驱动; false 时退回默认布局)
      .metaViewport(this.wideViewPort)
      .overviewModeAccess(this.wideViewPort)
      // 白底: 可见网页按常规底色绘制 (对齐 Android WebView 默认背景)
      .backgroundColor(Color.White)
      // Web 控制器成功附着 (ArkWeb 控制器初始化完成, 官方生命周期回调): 置就绪并补执行
      // 待执行 show —— aboutToAppear 只注入归属, 不在未附着时下发加载
      .onControllerAttached((): void => {
        handleForegroundControllerAttached(this.instanceId, this.fwController);
      })
      .onPageEnd((event: OnPageEndEvent): void => {
        handleForegroundPageEnd(this.instanceId, this.fwController, event.url);
      })
      .onTitleReceive((event: OnTitleReceiveEvent): void => {
        handleForegroundTitleReceive(this.instanceId, this.fwController, event.title);
      })
      .onProgressChange((event: OnProgressChangeEvent): void => {
        handleForegroundProgressChange(this.instanceId, this.fwController, event.newProgress);
      })
      .onErrorReceive((event: OnErrorReceiveEvent): void => {
        handleForegroundErrorReceive(this.instanceId, this.fwController, event.error.getErrorInfo());
      })
      // 页面要求关窗 (window.close / target=_blank 未开新窗): 回传 onCloseWindow 由路由关页面
      .onWindowExit((): void => {
        handleForegroundWindowExit(this.instanceId, this.fwController);
      })
      // HTML5 视频全屏: 记下本实例句柄, 供 exitFullScreen 命令 (路由返回键链) 退出
      .onFullScreenEnter((event: FullScreenEnterEvent): void => {
        handleForegroundFullScreenEnter(this.instanceId, this.fwController, event.handler);
      })
      .onFullScreenExit((): void => {
        handleForegroundFullScreenExit(this.instanceId, this.fwController);
      })
      // 主框架导航/重载完成 (含页面内跳转): 回传 onUrlChanged, 与 Android WebViewClient 在
      // onPageFinished 后同步 URL 同口径 (页面内跳转后菜单取最新链接)
      .onRefreshAccessedHistory((event: OnRefreshAccessedHistoryEvent): void => {
        handleForegroundUrlChanged(this.instanceId, this.fwController, event.url);
      })
  }
}

@Builder
function LegadoForegroundWebBuilder(param: object) {
  LegadoForegroundWeb({ instanceId: foregroundWebInstanceOf(param) })
}

/**
 * 后台隐藏 Web 组件: 每个后台请求 (requestId) 一个短命实例, 页面生命周期只为该请求;
 * 控制器就绪后交桥启动加载, 事件均带 requestId+controller 身份上送, 迟到事件不会串请求。
 */
@Component
struct LegadoBackgroundWeb {
  /** 后台请求身份 (桥记录键; ForEach 以 id.toString 为 key, 新请求必新组件)。 */
  requestId: number = 0;

  /** 本组件自己的控制器 (每实例独立)。 */
  private bgController: webview.WebviewController = new webview.WebviewController();

  aboutToDisappear(): void {
    // 停止加载并解除本实例控制器身份 (记录已终结时桥侧无操作)
    releaseBackgroundWebRecord(this.requestId, this.bgController);
  }

  build() {
    Web({ src: 'about:blank', controller: this.bgController })
      // visibility(Hidden) 不入渲染但仍执行网络与 JS; 尺寸 1vp 避免 0 尺寸组件被销毁
      .visibility(Visibility.Hidden)
      .width(1)
      .height(1)
      // JS 取源码与 DOM storage (Turnstile) 都必须打开; 官方文档: 二者未显式调用均默认关闭
      .javaScriptAccess(true)
      .domStorageAccess(true)
      // 控制器就绪 (ArkWeb 官方生命周期回调) 后才交桥启动加载; 记录已取消则不加载直接停
      .onControllerAttached((): void => {
        handleBackgroundControllerAttached(this.requestId, this.bgController);
      })
      .onPageEnd((event: OnPageEndEvent): void => {
        handlePageEnd(this.requestId, this.bgController, event.url);
      })
      .onErrorReceive((event: OnErrorReceiveEvent): void => {
        handleErrorReceive(this.requestId, this.bgController, event.error.getErrorInfo());
      })
      .onInterceptRequest((event: OnInterceptRequestEvent): WebResourceResponse | undefined => {
        return handleInterceptRequest(this.requestId, this.bgController, event);
      })
  }
}

/**
 * Legado 鸿蒙 Compose 入口。
 *
 * `@cpf-kmp-cmp/compose` 会依据 lib 中的 backend id 使用 FusionRendererCompose，
 * 把 Compose 绘制接入 ArkUI RenderNode；本页只负责控制器与完整生命周期转发。
 *
 * 隐藏 Web 组件: 书源 webView/webViewGetSource 规则与 CF 挑战求解的后台承载 (K/N 无法实例化
 * ArkUI Web 组件; 本页按桥推送的挂载 id 数组 ForEach 创建短命隐藏组件 LegadoBackgroundWeb,
 * WebViewBridgeHandler 驱动, 见 bridge/WebViewBridgeHandler.ets)。
 *
 * 前台 Web 组件: 用户可见的网页窗口承载 (书源登录/网页验证回传/RSS 网页阅读/内嵌浏览器),
 * 由 Kotlin OhosWebViewSlot 经 ArkUIView2(name="legadoForegroundWeb") 混排, 对应的 interop
 * builder (`LegadoForegroundWebBuilder`) 在本页注册; 组件本身在 Compose 槽位内创建。
 */
@Entry
@Component
struct Index {
  private controller: ArkUIViewController | undefined = undefined;
  // 后台请求挂载列表 (桥推送; ForEach 按需创建/卸载短命隐藏组件, 不再有单一常驻隐藏 Web)
  @State private backgroundWebIds: number[] = [];
  @State private errorMessage: string = 'Compose controller is not ready';

  aboutToAppear(): void {
    try {
      // 后台 Web 桥注入: 桥推送"需挂载的后台请求 id 数组"变化, ForEach 按需创建/卸载隐藏组件
      initWebViewBridge((ids: number[]): void => {
        this.backgroundWebIds = ids;
      });
      // Markdown 查看器桥注入 (K/N MarkdownContent 的 tsfn 渲染请求 + 链接回送事件)。
      // 独立 try: 失败不应阻断 Compose 控制器创建 (仅 Markdown 内容不渲染)。
      try {
        initMarkdownBridge(markdownWebController, (eventJson: string): void => {
          legado.markdownEvent(eventJson);
        });
      } catch (e) {
        hilog.warn(DOMAIN, 'LegadoCompose', 'initMarkdownBridge failed: %{public}s', JSON.stringify(e));
      }
      // 软键盘桥: 注入 UIContext (setKeyboardAvoidMode 需要; hide/show 走 @ohos.inputMethod 不依赖)。
      // 独立 try: 失败不应阻断 Compose 控制器创建 (仅 setAvoidMode 不可用)。
      try {
        initKeyboardBridge(this.getUIContext());
      } catch (e) {
        hilog.warn(DOMAIN, 'LegadoCompose', 'initKeyboardBridge failed (keyboard avoid mode unavailable): %{public}s', JSON.stringify(e));
      }
      // Toast 桥: 注入 UIContext (UIContext.getPromptAction().showToast 需要)。
      // 独立 try: 失败不应阻断 Compose 控制器创建 (仅 Toast 不可用)。
      try {
        initSystemBridgeUiContext(this.getUIContext());
      } catch (e) {
        hilog.warn(DOMAIN, 'LegadoCompose', 'initSystemBridgeUiContext failed (toast unavailable): %{public}s', JSON.stringify(e));
      }
      // 对话框桥: 注入 UIContext (UIContext.getPromptAction().showDialog / openCustomDialog 需要), 供
      // 候选列表 / 是-否确认框 / 多字段输入框使用 (KMP 侧经 window tsfn 发请求, 见 SysDialogBridgeHandler)。
      // 独立 try: 失败不应阻断 Compose 控制器创建 (仅对话框不可用, 调用方按未选择降级)。
      try {
        initSysDialogBridgeUiContext(this.getUIContext());
      } catch (e) {
        hilog.warn(DOMAIN, 'LegadoCompose', 'initSysDialogBridgeUiContext failed (dialog unavailable): %{public}s', JSON.stringify(e));
      }
      // 视频画面 surface builder 注册 (K/N ArkUIView2(name="legadoVideoSurface") 混排 XComponent 的入口;
      // 未注册时该 interop 节点为空, 视频只能出声。注册 key 与 OhosVideoPlayPlatformProvider.
      // ARKUI_BUILDER_VIDEO_SURFACE 字面量一致)。
      // 独立 try: 注册失败不应阻断 Compose 控制器创建 (视频退化为只能出声)。
      try {
        registerComposeInteropBuilder('legadoVideoSurface', LegadoVideoSurfaceBuilder);
      } catch (e) {
        hilog.warn(DOMAIN, 'LegadoCompose', 'registerComposeInteropBuilder failed (video surface unavailable): %{public}s', JSON.stringify(e));
      }
      // Markdown 查看器 Web 组件 builder 注册 (K/N ArkUIView2(name="legadoMarkdownWeb") 混排入口;
      // 未注册时该 interop 节点为空, Markdown 内容不渲染)。
      // 注册 key 与 MarkdownContent.ohos.kt ARKUI_BUILDER_MARKDOWN_WEB 字面量一致。
      try {
        registerComposeInteropBuilder('legadoMarkdownWeb', LegadoMarkdownWebBuilder);
      } catch (e) {
        hilog.warn(DOMAIN, 'LegadoCompose', 'registerComposeInteropBuilder failed (markdown web unavailable): %{public}s', JSON.stringify(e));
      }
      // 前台 Web 组件 builder 注册 (K/N OhosWebViewSlot 的 ArkUIView2(name="legadoForegroundWeb")
      // 混排入口, 可见 Web 组件在 Compose 槽位内创建; 未注册时该 interop 节点为空, 前台网页窗口
      // (书源登录/验证回传/RSS 网页阅读/内嵌浏览器) 只显示 Kotlin 侧占位文本)。
      // 注册 key 与 OhosWebViewStub.kt ARKUI_BUILDER_FOREGROUND_WEB 字面量一致。
      try {
        registerComposeInteropBuilder('legadoForegroundWeb', LegadoForegroundWebBuilder);
      } catch (e) {
        hilog.warn(DOMAIN, 'LegadoCompose', 'registerComposeInteropBuilder failed (foreground web unavailable): %{public}s', JSON.stringify(e));
      }
      this.controller = legado.MainArkUIViewController();
      if (!this.controller) {
        this.errorMessage = 'Compose controller creation returned null';
      }
    } catch (e) {
      const detail = JSON.stringify(e);
      hilog.error(DOMAIN, 'LegadoCompose', 'controller creation failed: %{public}s', detail);
      this.errorMessage = 'Compose controller creation failed: ' + detail;
    }
  }

  build() {
    Column() {
      if (this.controller) {
        Compose({
          controller: this.controller,
          libraryName: 'legado_napi',
          onBackPressed: (): boolean => this.controller!.onBackPress()
        })
      } else {
        Text(this.errorMessage)
      }
      // 后台 WebView: 每 requestId 一个短命隐藏组件承载书源 webView 规则/CF 挑战
      // (加载 + runJavaScript 取源码 / 轮询凭证; 普通请求仍单 activeNormal 页串行)
      ForEach(this.backgroundWebIds, (requestId: number) => {
        LegadoBackgroundWeb({ requestId: requestId })
      }, (requestId: number) => requestId.toString())
    }
    .width('100%')
    .height('100%')
  }

  onPageHide(): void {
    this.controller?.onPageHide();
  }

  aboutToDisappear(): void {
    // 本页卸载: 解绑后台桥挂载回调并按取消撤销现存后台请求, 防 mountNotify 闭包持有已卸载页面
    releaseWebViewBridge();
  }

  onPageShow(): void {
    this.controller?.onPageShow();
  }

  onBackPressed(): boolean {
    return this.controller ? this.controller.onBackPress() : false;
  }
}
