import webview from '@ohos.web.webview';

/**
 * ArkTS 侧后台 WebView 处理器 (桥接隐藏 Web 组件)。
 *
 * 接收 Kotlin OhosNativeBridge.invokeWebViewSync 通过 tsfn dispatch 过来的后台抓取请求
 * (书源 webView / webViewGetSource 规则), 用隐藏 Web 组件 (Index.ets 挂载) 加载页面,
 * onPageEnd 后 runJavaScript 执行 JS 取源码, 完成后通过 legado.webViewCallback(requestId, resultJson, bodyRaw)
 * 回送结果给 Kotlin。
 *
 * # 混合协议 (与 OhosNativeBridge.kt 对齐)
 * 传输分控制面 (JSON) 与数据面 (裸字符串) 两路, 避免大段 HTML/源码的 JSON 转义膨胀
 * 与双端编解码拷贝:
 *
 * ## 请求 (Kotlin → ArkTS, tsfn 回调双参数)
 * - 参数 1 (jsonControl, JSON):
 * ```
 * {
 *   "requestId": <number>,
 *   "action": "request" | "solveChallenge" | "cancel",
 *   "payload": "<JSON string, WebViewRequestPayload 不含 html>",
 *   "deadlineMs": <number>?   // 绝对截止 epoch ms (与 Date.now 同钟; 新发送必填, cancel 可缺省)
 * }
 * ```
 * - 参数 2 (htmlRaw, 裸字符串): 直接加载的 HTML 内容 (与 url 二选一, 空串=无)
 *
 * ## request payload (WebViewRequestPayload, 控制面小字段)
 * {
 *   "url": "<string>?",               // 目标 URL (与 html 二选一)
 *   "encode": "<string>?",            // HTML 编码 (默认 utf-8)
 *   "tag": "<string>?",               // cookie 保存标签 (书源 key, 回写用)
 *   "headers": [{"name","value"}],   // 请求头 (含 User-Agent)
 *   "sourceRegex": "<string>?",       // 资源嗅探正则 (onInterceptRequest 命中即返回该资源 URL)
 *   "overrideUrlRegex": "<string>?",  // URL 重定向嗅探正则 (命中即返回该 URL)
 *   "js": "<string>?",                // 页面加载后执行的 JS (为空走 document.documentElement.outerHTML)
 *   "delayTime": <number>,            // JS 执行延迟毫秒 (默认 1000)
 *   "cookie": "<string>?",            // 加载前注入的业务层 cookie ("k1=v1; k2=v2")
 *   "timeoutMs": <number>?            // 挑战求解窗 (action="solveChallenge" 专用; request 不传)
 * }
 *
 * ## 响应 (ArkTS → Kotlin, 由 legado.webViewCallback 三参数推送)
 * - 参数 1 (resultJson, JSON 控制面):
 *   - 成功: `{ ok: true, url: "<finalUrl>", cookie: "<k=v; ...>" }`
 *   - 挑战求解命中: `{ ok: true, cookie: "<k=v; ...>" }` (cookie 串回传后由 Kotlin 写回 CookieStore)
 *   - 命中嗅探: `{ ok: true, url: "<原始url>" }`
 *   - 失败: `{ ok: false, error: "<原因>" }` (实际 deadline 到期另带 timedOut: true;
 *     取消与普通业务错误不置该字段)
 * - 参数 2 (bodyRaw, 裸字符串): 源码 HTML / 命中 URL (失败或空结果时为空串)
 *
 * # 设计说明
 * - 每 requestId 一个短命隐藏 Web 组件 (Index.ets 按挂载 id 数组 ForEach 创建/卸载),
 *   迟到事件按 requestId+controller 身份核对丢弃;
 * - 普通网页请求 FIFO 串行 (单 activeNormal 页); 挑战求解不入普通 FIFO, 各自独立临时页
 *   并行 (每 host 去重在 native 层);
 * - 超时/取消从发送时起算: 根 deadlineMs 绝对截止, 登记即定时, 过期不派挂载、排队不重获;
 * - onPageEnd 先到提前执行 JS, 否则等 delayTime; JS 空结果按 1s×30 重试到原 deadline;
 * - onInterceptRequest 拦截全部子资源请求, 命中 sourceRegex/overrideUrlRegex 回传并吞掉;
 * - cookie: 加载前 configCookieSync 注入, 成功后 fetchCookieSync 回传 (有 tag 由 Kotlin 落库);
 * - 未初始化时回送明确错误, Kotlin 侧转为规则错误而非崩溃。
 */

interface WebViewBridgeRequest {
  requestId: number;
  action: string;
  payload: string;
  /** 绝对截止 epoch ms (与 Date.now 同设备系统时钟; Kotlin 新发送必填, 旧 wrapper 缺省回退接收时 + timeoutMs)。 */
  deadlineMs?: number;
}

interface WebViewHeader {
  name: string;
  value: string;
}

interface WebViewRequestPayload {
  url?: string;
  encode?: string;
  tag?: string;
  headers?: WebViewHeader[];
  sourceRegex?: string;
  overrideUrlRegex?: string;
  js?: string;
  delayTime?: number;
  cookie?: string;
  /** 原始实际挑战请求 URL (非 GET 求解页为站根; 凭证读取/清理按它; 未传回退 payload.url)。 */
  cookieUrl?: string;
  /** solveChallenge 必填非空: Kotlin 生成的完整 cf_clearance 过期 Set-Cookie 串列表
   *  (含适用 domain/path/HttpOnly, 本层只逐条执行); 缺失回参数契约错误。 */
  clearanceCookies?: string[];
  /** 挑战求解窗毫秒 (action="solveChallenge" 专用, 与 Kotlin WebViewRequestPayload.timeoutMs 对齐)。 */
  timeoutMs?: number;
}

interface WebViewResult {
  ok: boolean;
  url?: string;
  cookie?: string;
  error?: string;
  /** 实际 deadline 到期标记 (取消与普通业务错误不置; Kotlin 按此抛标准超时而非 CF 失败)。 */
  timedOut?: boolean;
}

// 由 EntryAbility 注入的结果回送函数类型 (内部调 legado.webViewCallback, 混合协议三参数)
export type WebViewCallback = (requestId: number, resultJson: string, bodyRaw: string) => void;

/**
 * 后台请求记录 (身份 requestId): 一条记录对应一个短命隐藏 Web 组件, 全部状态按记录隔离,
 * 迟到回调按记录与 controller 身份核对丢弃。
 */
class BackgroundRequest {
  requestId: number;
  callback: WebViewCallback;
  payload: WebViewRequestPayload;
  /** 数据面裸 html 入参 (空串=无, 走 url 加载)。 */
  htmlRaw: string;
  /** 请求类型 ('request' 抓取 | 'solveChallenge' CF 挑战求解, 决定加载与凭证分支)。 */
  action: string;
  /** 绝对截止 epoch ms (根 deadlineMs, 旧 wrapper 回退接收时 + timeoutMs); 计时从登记起不重置。 */
  deadline: number;
  /** 挑战凭证读取/清理 url (取 payload.cookieUrl, 未传回退 payload.url)。 */
  cookieUrl: string = '';
  /** CF 基线 cf_clearance (startChallenge 读一次)。 */
  oldClearance: string | null = null;
  /** 已起跑 (入挂载列表; 未起跑取消只移队列, 不创建组件)。 */
  started: boolean = false;
  /** 终态已回送 (单次完成防护)。 */
  finished: boolean = false;
  /** 本请求隐藏组件的控制器 (onControllerAttached 注入, 卸载解除)。 */
  controller?: webview.WebviewController;
  /** onErrorReceive 主框架错误信息 (非空则快速失败)。 */
  pageError: string | null = null;
  /** 已执行的 JS 重试次数。 */
  jsRetryCount: number = 0;
  /** 三个定时器都归属本记录: 绝对截止 / JS 重试 / 挑战轮询。 */
  deadlineTimer?: number;
  jsRetryTimer?: number;
  pollTimer?: number;

  constructor(requestId: number, callback: WebViewCallback, payload: WebViewRequestPayload,
    htmlRaw: string, action: string, deadline: number) {
    this.requestId = requestId;
    this.callback = callback;
    this.payload = payload;
    this.htmlRaw = htmlRaw;
    this.action = action;
    this.deadline = deadline;
  }
}

// ===== 模块级状态 (后台多记录; 挂载 id 数组驱动 Index.ets ForEach 创建/卸载隐藏组件) =====

/** 后台请求记录表 (身份 requestId; 排队与进行中统一在此)。 */
const backgroundRecords: Map<number, BackgroundRequest> = new Map();

/** 普通网页请求 FIFO (只存 id; solveChallenge 不入队, 各自独立临时页并行)。 */
const normalQueue: number[] = [];

/** 当前占用普通 FIFO 串行页的请求 id (undefined = 空闲)。 */
let activeNormalId: number | undefined = undefined;

/** Index.ets 注入的挂载列表变化回调 (数组变化触发 ForEach 创建/卸载隐藏组件)。 */
let mountNotify: ((ids: number[]) => void) | undefined = undefined;

const DEFAULT_JS = 'document.documentElement.outerHTML';
const MAX_JS_RETRY = 30;
const JS_RETRY_INTERVAL_MS = 1000;
const DEFAULT_TIMEOUT_MS = 15000;

/**
 * 初始化 WebView 桥 (由 Index.ets aboutToAppear 调用, 注入挂载列表变化回调)。
 *
 * @param notifyMountIds 需挂载的后台请求 id 数组变化回调 (Index.ets 写 @State 驱动 ForEach
 *   创建/卸载隐藏组件; 完成/取消移出数组即卸载)
 */
export function initWebViewBridge(notifyMountIds: (ids: number[]) => void): void {
  mountNotify = notifyMountIds;
}

/** Index 页面卸载: 解绑挂载回调并按取消撤销现存后台请求 (清记录/定时器/挂载),
 * 防 mountNotify 闭包持有已卸载页面。 */
export function releaseWebViewBridge(): void {
  mountNotify = undefined;
  backgroundRecords.forEach((record) => {
    cancelBackgroundRequest(record.requestId);
  });
}

/**
 * 处理来自 Kotlin 的 webView 请求 (由 EntryAbility 注册的 tsfn 回调调用, 混合协议双参数)。
 *
 * @param requestJson 控制面请求 JSON 字符串 (含 requestId/action/payload, payload 不含 html)
 * @param htmlRaw 数据面裸 HTML 字符串 (html 入参, 空串=无)
 * @param callback 回送结果的函数 (EntryAbility 注入 legado.webViewCallback)
 */
export function handleWebViewRequest(requestJson: string, htmlRaw: string, callback: WebViewCallback): void {
  let req: WebViewBridgeRequest;
  try {
    req = JSON.parse(requestJson) as WebViewBridgeRequest;
  } catch (e) {
    console.error('[WebViewBridge] parse request failed: ' + requestJson);
    return;
  }
  if (req.action === 'cancel') {
    cancelBackgroundRequest(req.requestId);
    return;
  }
  if (req.action !== 'request' && req.action !== 'solveChallenge') {
    const resp: WebViewResult = { ok: false, error: 'unknown action: ' + req.action };
    callback(req.requestId, JSON.stringify(resp), '');
    return;
  }
  let payload: WebViewRequestPayload;
  try {
    payload = JSON.parse(req.payload) as WebViewRequestPayload;
  } catch (e) {
    const resp: WebViewResult = { ok: false, error: 'parse payload failed' };
    callback(req.requestId, JSON.stringify(resp), '');
    return;
  }
  if (htmlRaw.length === 0 && (payload.url == null || payload.url.length === 0)) {
    const resp: WebViewResult = { ok: false, error: 'url与html不能同时为空' };
    callback(req.requestId, JSON.stringify(resp), '');
    return;
  }
  if (mountNotify == undefined) {
    // 桥未初始化 (Index.ets 未调用 initWebViewBridge): 明确错误而非静默失败
    const resp: WebViewResult = {
      ok: false,
      error: '鸿蒙端后台WebView不可用: initWebViewBridge 未注入挂载回调'
    };
    callback(req.requestId, JSON.stringify(resp), '');
    return;
  }
  if (req.action === 'solveChallenge' && (payload.clearanceCookies == null || payload.clearanceCookies.length === 0)) {
    // 无过期串无法精准清本轮凭证, 明确参数契约错误而非回退硬编码 Path=/ 盲清
    const resp: WebViewResult = { ok: false, error: 'solveChallenge 缺少 clearanceCookies 参数' };
    callback(req.requestId, JSON.stringify(resp), '');
    return;
  }
  const timeoutMs = (payload.timeoutMs != null && payload.timeoutMs > 0) ? payload.timeoutMs : DEFAULT_TIMEOUT_MS;
  const deadline = (req.deadlineMs != null && req.deadlineMs > 0) ? req.deadlineMs : Date.now() + timeoutMs;
  if (deadline <= Date.now()) {
    // 过期请求直接明确超时, 不登记不派挂载
    const resp: WebViewResult = { ok: false, error: '请求超时', timedOut: true };
    callback(req.requestId, JSON.stringify(resp), '');
    return;
  }
  const record = new BackgroundRequest(req.requestId, callback, payload, htmlRaw, req.action, deadline);
  backgroundRecords.set(record.requestId, record);
  armDeadlineTimer(record);
  if (record.action === 'solveChallenge') {
    startChallenge(record);
  } else {
    normalQueue.push(record.requestId);
    processNextNormal();
  }
}

// ===== 请求处理 (普通 FIFO 串行 + 挑战求解独立临时页并行) =====

/** 普通 FIFO 出队起跑: 单 activeNormal 页; 队列项超时/取消已被记录定时器/取消路径移除。 */
function processNextNormal(): void {
  if (activeNormalId != undefined || normalQueue.length === 0) {
    return;
  }
  const id = normalQueue.shift();
  if (id == undefined) {
    return;
  }
  const record = backgroundRecords.get(id);
  if (record == null) {
    return;
  }
  record.started = true;
  activeNormalId = id;
  notifyMountChanged();
}

/** 挂载列表 = 已起跑未终结的记录; 数组变化通知 Index.ets ForEach 创建/卸载隐藏组件。 */
function notifyMountChanged(): void {
  if (mountNotify == undefined) {
    return;
  }
  const ids: number[] = [];
  backgroundRecords.forEach((record) => {
    if (record.started) {
      ids.push(record.requestId);
    }
  });
  mountNotify(ids);
}

/** 隐藏组件控制器就绪 (onControllerAttached, 带身份): 记录已终结则不加载直接停;
 * 绑定后先查绝对截止 (过期直接超时终结, 避免排队事件顺序造成超时后又加载), 再启动加载。 */
export function handleBackgroundControllerAttached(requestId: number,
  controller: webview.WebviewController): void {
  const record = backgroundRecords.get(requestId);
  if (record == null || record.finished) {
    try {
      controller.stopLoading();
    } catch (e) {
      // 组件正随挂载列表卸载
    }
    return;
  }
  record.controller = controller;
  if (expireIfPastDeadline(record)) {
    return;
  }
  if (record.action === 'solveChallenge') {
    startChallengeLoad(record);
  } else {
    startLoad(record, controller);
  }
}

/** 组件卸载 (aboutToDisappear, 带身份): 记录仍在则按取消终结一次 (清记录/定时器/挂载并回执);
 * 已终结记录不在表中, 直接无操作。 */
export function releaseBackgroundWebRecord(requestId: number, controller: webview.WebviewController): void {
  const record = backgroundRecords.get(requestId);
  if (record == null || record.controller !== controller) {
    return;
  }
  finalizeRecord(record, { ok: false, error: '请求已取消' }, '');
}

/** 绝对截止定时器: 登记时按 deadline 设置, 到点经 expireIfPastDeadline 终结。 */
function armDeadlineTimer(record: BackgroundRequest): void {
  record.deadlineTimer = setTimeout((): void => {
    record.deadlineTimer = undefined;
    if (record.finished) {
      return;
    }
    expireIfPastDeadline(record);
  }, Math.max(0, record.deadline - Date.now()));
}

/** 完成/起跑前查绝对截止: 已过期立即按超时终结 (timedOut: true) 并返回 true,
 * 不等 deadline 定时器稍后调度。 */
function expireIfPastDeadline(record: BackgroundRequest): boolean {
  if (Date.now() < record.deadline) {
    return false;
  }
  finalizeRecord(record,
    { ok: false, error: record.action === 'solveChallenge' ? '挑战求解超时' : '请求超时', timedOut: true }, '');
  return true;
}

/** cancel action (原 requestId): 未起跑只移队列/记录, 起跑则停加载+挑战清 cf; 迟到取消无记录不回调。 */
function cancelBackgroundRequest(requestId: number): void {
  const record = backgroundRecords.get(requestId);
  if (record == null) {
    return;
  }
  finalizeRecord(record, { ok: false, error: '请求已取消' }, '');
}

/** 控制器就绪后启动页面加载: cookie 注入 → UA → loadUrl / loadData。 */
function startLoad(record: BackgroundRequest, controller: webview.WebviewController): void {
  const payload = record.payload;
  // 1. cookie 注入 + 2. UA 对齐 (普通加载失败仅记 log 继续, 旧语义不变)
  injectCookies(payload.url, payload.cookie);
  applyUserAgent(controller, payload.headers);
  // 3. 加载 (html 优先, 与 iOS loadHTMLString 语义一致)
  try {
    if (record.htmlRaw.length > 0) {
      controller.loadData(record.htmlRaw, 'text/html', payload.encode ?? 'utf-8', payload.url);
    } else if (payload.url != null && payload.url.length > 0) {
      const headers = toWebHeaders(payload.headers);
      if (headers.length > 0) {
        controller.loadUrl(payload.url, headers);
      } else {
        controller.loadUrl(payload.url);
      }
    }
  } catch (e) {
    finalizeRecord(record, { ok: false, error: 'loadUrl/loadData failed: ' + JSON.stringify(e) }, '');
    return;
  }
  // 4. 兜底定时器: 到 delayTime 后若页面未完成也尝试跑 JS
  const delay = (payload.delayTime != null && payload.delayTime > 0) ? payload.delayTime : 1000;
  record.jsRetryTimer = setTimeout(() => {
    record.jsRetryTimer = undefined;
    maybeRunJs(record);
  }, delay);
}

/** headers 协议形态 → webview.WebHeader[] (抓取与挑战共用)。 */
function toWebHeaders(headers?: WebViewHeader[]): webview.WebHeader[] {
  const result: webview.WebHeader[] = [];
  if (headers != null) {
    for (const h of headers) {
      result.push({ headerKey: h.name, headerValue: h.value });
    }
  }
  return result;
}

/** 注入业务层 cookie (configCookieSync 逐条; setCookie 自 API 11 废弃)。
 * 返回是否全部成功 (失败已记 log); 普通加载忽略返回, 挑战求解失败即提前结束不盲等。 */
function injectCookies(url?: string, cookie?: string): boolean {
  if (cookie == null || cookie.length === 0) {
    return true;
  }
  const cookieUrl = (url != null && url.length > 0) ? url : 'about:blank';
  const parts = cookie.split(';');
  for (const part of parts) {
    const kv = part.trim();
    if (kv.length === 0) {
      continue;
    }
    try {
      webview.WebCookieManager.configCookieSync(cookieUrl, kv);
    } catch (e) {
      console.error('[WebViewBridge] setCookie failed: ' + JSON.stringify(e));
      return false;
    }
  }
  return true;
}

/** UA 对齐: headers 带 User-Agent 则设置, 否则重置系统默认 (cf_clearance 绑定 UA)。
 * 返回是否成功 (失败已记 log); 普通加载忽略返回, 挑战求解失败即提前结束不盲等。 */
function applyUserAgent(controller: webview.WebviewController, headers?: WebViewHeader[]): boolean {
  let ua: string | undefined;
  if (headers != null) {
    for (const h of headers) {
      if (h.name.toLowerCase() === 'user-agent') {
        ua = h.value;
        break;
      }
    }
  }
  try {
    controller.setCustomUserAgent(ua ?? '');
  } catch (e) {
    console.error('[WebViewBridge] setCustomUserAgent failed: ' + JSON.stringify(e));
    return false;
  }
  return true;
}

/** 从 "; name=value; ..." 串提取 cf_clearance 值 (与 Kotlin clearanceValue 同语义)。 */
function clearanceOf(cookieStr: string): string | null {
  const parts = cookieStr.split(';');
  for (const pair of parts) {
    const index = pair.indexOf('=');
    if (index > 0 && pair.substring(0, index).trim() === 'cf_clearance') {
      return pair.substring(index + 1).trim();
    }
  }
  return null;
}

/**
 * 起跑挑战求解 (action="solveChallenge"): 注入业务层 cookie → 读 cookieUrl 真实旧
 * cf_clearance 作判定基线 → 逐条执行过期 Set-Cookie 串定向过期 → 起跑派挂载; 基线读取/
 * 过期配置/轮询读取真实失败均直接回错误提前结束, 不盲等。加载与轮询在控制器就绪后
 * (startChallengeLoad); 不依赖页面事件, 需人工交互的挑战由登记起的 deadline 定时器放弃。
 */
function startChallenge(record: BackgroundRequest): void {
  const cookieUrl = record.payload.cookieUrl ?? record.payload.url ?? '';
  record.cookieUrl = cookieUrl;
  if (!injectCookies(cookieUrl, record.payload.cookie)) {
    finalizeRecord(record, { ok: false, error: '注入cookie失败' }, '');
    return;
  }
  let oldClearance: string | null;
  try {
    oldClearance = clearanceOf(webview.WebCookieManager.fetchCookieSync(cookieUrl) ?? '');
  } catch (e) {
    finalizeRecord(record, { ok: false, error: '读取cookie基线失败: ' + JSON.stringify(e) }, '');
    return;
  }
  record.oldClearance = oldClearance;
  if (!expireClearanceCookies(cookieUrl, record.payload.clearanceCookies)) {
    finalizeRecord(record, { ok: false, error: '过期cf_clearance失败' }, '');
    return;
  }
  record.started = true;
  notifyMountChanged();
}

/** 控制器就绪后: UA 对齐 (cf_clearance 绑定 UA) → loadUrl → 进入轮询。 */
function startChallengeLoad(record: BackgroundRequest): void {
  const controller = record.controller;
  if (controller == undefined) {
    return;
  }
  if (!applyUserAgent(controller, record.payload.headers)) {
    finalizeRecord(record, { ok: false, error: '设置User-Agent失败' }, '');
    return;
  }
  try {
    const headers = toWebHeaders(record.payload.headers);
    if (headers.length > 0) {
      controller.loadUrl(record.payload.url ?? '', headers);
    } else {
      controller.loadUrl(record.payload.url ?? '');
    }
  } catch (e) {
    finalizeRecord(record, { ok: false, error: 'loadUrl failed: ' + JSON.stringify(e) }, '');
    return;
  }
  pollChallengeCookie(record);
}

/** 逐条执行过期 Set-Cookie 串定向过期 cf_clearance (三参 configCookieSync API11+ value 带
 * HttpOnly 才能覆盖; 相同 host/path/name 才替换, 其余 cookie 不动); 配置失败返回 false。 */
function expireClearanceCookies(cookieUrl: string, clearanceCookies?: string[]): boolean {
  if (clearanceCookies == null) {
    return false;
  }
  for (const value of clearanceCookies) {
    try {
      webview.WebCookieManager.configCookieSync(cookieUrl, value);
    } catch (e) {
      console.error('[WebViewBridge] expire cf_clearance failed: ' + JSON.stringify(e));
      return false;
    }
  }
  return true;
}

/** 按 delayTime 间隔轮询挑战 cookie (读 cookieUrl): 新 cf_clearance != 基线即命中回传完整
 * cookie 串; 读取真实失败回错误不盲等; 截止由登记起的 deadline 定时器统一收敛。 */
function pollChallengeCookie(record: BackgroundRequest): void {
  const delay = (record.payload.delayTime != null && record.payload.delayTime > 0)
    ? record.payload.delayTime : 1000;
  record.pollTimer = setTimeout((): void => {
    record.pollTimer = undefined;
    if (record.finished || expireIfPastDeadline(record)) {
      return;
    }
    let cookieStr: string;
    try {
      cookieStr = webview.WebCookieManager.fetchCookieSync(record.cookieUrl) ?? '';
    } catch (e) {
      finalizeRecord(record, { ok: false, error: '读取cookie失败: ' + JSON.stringify(e) }, '');
      return;
    }
    const clearance = clearanceOf(cookieStr);
    if (clearance != null && clearance !== record.oldClearance) {
      finalizeRecord(record, { ok: true, cookie: cookieStr }, '');
      return;
    }
    pollChallengeCookie(record);
  }, delay);
}

/** onPageEnd 回调 (Index.ets 隐藏组件事件, 带 requestId+controller+url 身份; 先到提前跑 JS)。 */
export function handlePageEnd(requestId: number, controller: webview.WebviewController, url: string): void {
  const record = backgroundRecords.get(requestId);
  if (record == null || record.finished || record.controller !== controller) {
    return;
  }
  // 目标为真实 URL 时忽略 about:blank 事件 (组件起载空页, 真实导航尚未完成);
  // 合法 about:blank 请求 (无 baseURL 的 html 加载或显式目标) 保留
  if (url === 'about:blank' && record.payload.url != null && record.payload.url.length > 0
    && record.payload.url !== 'about:blank') {
    return;
  }
  maybeRunJs(record);
}

/** onErrorReceive 回调 (主框架加载失败, 快速失败); 挑战求解不依赖页面事件, 事件不干预轮询。 */
export function handleErrorReceive(requestId: number, controller: webview.WebviewController,
  errorInfo: string): void {
  const record = backgroundRecords.get(requestId);
  if (record == null || record.finished || record.controller !== controller || record.action !== 'request') {
    return;
  }
  record.pageError = errorInfo;
  maybeRunJs(record);
}

/** 到 delayTime (或 onPageEnd 先到) 后执行 JS; 页面未完成也照跑 (与 iOS 等 delayTime 语义一致)。 */
function maybeRunJs(record: BackgroundRequest): void {
  if (record.finished || record.action !== 'request') {
    return;
  }
  if (record.pageError != null) {
    finalizeRecord(record, { ok: false, error: 'webView页面加载失败: ' + record.pageError }, '');
    return;
  }
  if (expireIfPastDeadline(record)) {
    return;
  }
  runJsOnce(record);
}

/** 执行一次 JS 取源码; 结果为空按 1s 间隔重试; 异步回调按记录身份与绝对截止核对。 */
function runJsOnce(record: BackgroundRequest): void {
  if (record.finished) {
    return;
  }
  // 清掉未触发的 delayTime 兜底定时器, 避免与重试定时器并发执行 JS
  clearJsRetryTimer(record);
  const controller = record.controller;
  if (controller == undefined) {
    finalizeRecord(record, { ok: false, error: 'webController 未注入' }, '');
    return;
  }
  const payload = record.payload;
  const script = (payload.js != null && payload.js.length > 0) ? payload.js : DEFAULT_JS;
  try {
    controller.runJavaScript(script, (error: Error, result: string) => {
      if (record.finished || backgroundRecords.get(record.requestId) !== record) {
        return;
      }
      if (expireIfPastDeadline(record)) {
        return;
      }
      if (error != null) {
        // JS 执行异常: 视为空结果继续重试
        retryOrTimeout(record);
        return;
      }
      const body = result ?? '';
      if (body.length > 0 && body !== 'null') {
        finalizeRecord(record, {
          ok: true,
          url: controller.getUrl(),
          cookie: readActiveCookie(controller),
        }, body);
        return;
      }
      retryOrTimeout(record);
    });
  } catch (e) {
    finalizeRecord(record, { ok: false, error: 'runJavaScript failed: ' + JSON.stringify(e) }, '');
  }
}

/** JS 结果为空: 未超时则 1s 后重试; 到截止报超时 (timedOut: true), 重试次数耗尽报错 (非截止超时)。 */
function retryOrTimeout(record: BackgroundRequest): void {
  if (record.finished) {
    return;
  }
  if (Date.now() >= record.deadline) {
    finalizeRecord(record, { ok: false, error: 'js执行超时', timedOut: true }, '');
    return;
  }
  if (record.jsRetryCount >= MAX_JS_RETRY) {
    finalizeRecord(record, { ok: false, error: 'js执行超时' }, '');
    return;
  }
  record.jsRetryCount++;
  clearJsRetryTimer(record);
  record.jsRetryTimer = setTimeout(() => {
    record.jsRetryTimer = undefined;
    if (record.pageError != null) {
      finalizeRecord(record, { ok: false, error: 'webView页面加载失败: ' + record.pageError }, '');
      return;
    }
    runJsOnce(record);
  }, JS_RETRY_INTERVAL_MS);
}

/** 读取指定控制器当前页面的 cookie (回传 Kotlin, 有 tag 才落库)。 */
function readActiveCookie(controller: webview.WebviewController): string {
  try {
    const url = controller.getUrl();
    if (url.length === 0) {
      return '';
    }
    // getCookie 自 API 11 废弃, 用 fetchCookieSync (同为静态方法)
    return webview.WebCookieManager.fetchCookieSync(url) ?? '';
  } catch (e) {
    return '';
  }
}

/**
 * 嗅探拦截 (Index.ets Web 组件 onInterceptRequest 回调, 拦截所有子资源请求)。
 *
 * 注: OnInterceptRequestEvent/WebResourceRequest/WebResourceResponse 是 ArkUI 全局声明
 * (component/web.d.ts), 不属于 @ohos.web.webview 命名空间。
 */
export function handleInterceptRequest(requestId: number, controller: webview.WebviewController,
  event: OnInterceptRequestEvent): WebResourceResponse | undefined {
  const record = backgroundRecords.get(requestId);
  if (record == null || record.finished || record.controller !== controller) {
    return undefined;
  }
  if (expireIfPastDeadline(record)) {
    return undefined;
  }
  const payload = record.payload;
  const target: string = event.request.getRequestUrl();
  if (target.length === 0) {
    return undefined;
  }
  try {
    if (payload.overrideUrlRegex != null && payload.overrideUrlRegex.length > 0) {
      if (new RegExp(payload.overrideUrlRegex).test(target)) {
        finalizeRecord(record, { ok: true, url: payload.url ?? target }, target);
        return emptyResponse();
      }
    }
    if (payload.sourceRegex != null && payload.sourceRegex.length > 0) {
      if (new RegExp(payload.sourceRegex).test(target)) {
        finalizeRecord(record, { ok: true, url: payload.url ?? target }, target);
        return emptyResponse();
      }
    }
  } catch (e) {
    console.error('[WebViewBridge] regex match failed: ' + JSON.stringify(e));
  }
  return undefined;
}

/** 命中嗅探后吞掉该请求用的空响应 (WebResourceResponse 只有无参构造, 字段走 setter)。 */
function emptyResponse(): WebResourceResponse {
  const resp = new WebResourceResponse();
  resp.setResponseData('');
  resp.setResponseEncoding('utf-8');
  resp.setResponseMimeType('text/plain');
  resp.setResponseCode(200);
  resp.setReasonMessage('OK');
  resp.setResponseHeader([]);
  resp.setResponseIsReady(true);
  return resp;
}

/** 终结记录: 停加载/清定时器/失败挑战清本轮 cf → 移记录/通知挂载列表 → 回送 → 普通下一项。 */
function finalizeRecord(record: BackgroundRequest, result: WebViewResult, bodyRaw: string): void {
  if (record.finished) {
    return;
  }
  record.finished = true;
  stopRecordLoading(record);
  clearJsRetryTimer(record);
  clearPollTimer(record);
  clearDeadlineTimer(record);
  if (record.action === 'solveChallenge' && !result.ok) {
    // 失败/超时/取消统一在此清本轮 cf; 清理失败叠加真实原因并保留 timedOut 事实,
    // 仍释放记录与挂载 (已超时不能被伪成 CF 失败)
    if (!expireClearanceCookies(record.cookieUrl, record.payload.clearanceCookies)) {
      result = { ok: false, error: '清理cf_clearance失败: ' + (result.error ?? ''), timedOut: result.timedOut };
    }
  }
  const wasActiveNormal = activeNormalId === record.requestId;
  if (wasActiveNormal) {
    activeNormalId = undefined;
  }
  if (!record.started) {
    const index = normalQueue.indexOf(record.requestId);
    if (index >= 0) {
      normalQueue.splice(index, 1);
    }
  }
  backgroundRecords.delete(record.requestId);
  notifyMountChanged();
  try {
    record.callback(record.requestId, JSON.stringify(result), bodyRaw);
  } catch (e) {
    console.error('[WebViewBridge] callback failed: ' + JSON.stringify(e));
  }
  if (wasActiveNormal) {
    processNextNormal();
  }
}

function clearJsRetryTimer(record: BackgroundRequest): void {
  if (record.jsRetryTimer != undefined) {
    clearTimeout(record.jsRetryTimer);
    record.jsRetryTimer = undefined;
  }
}

function clearPollTimer(record: BackgroundRequest): void {
  if (record.pollTimer != undefined) {
    clearTimeout(record.pollTimer);
    record.pollTimer = undefined;
  }
}

function clearDeadlineTimer(record: BackgroundRequest): void {
  if (record.deadlineTimer != undefined) {
    clearTimeout(record.deadlineTimer);
    record.deadlineTimer = undefined;
  }
}

function stopRecordLoading(record: BackgroundRequest): void {
  if (record.controller != undefined) {
    try {
      record.controller.stopLoading();
    } catch (e) {
      // 组件可能正随挂载列表卸载
    }
  }
}

// =====================================================================================
// 前台 Web 控制器桥 (可见 Web 组件, 与上方"后台抓取"链相互独立)
// =====================================================================================
//
// 上方是**后台抓取**链 (书源 webView/webViewGetSource 规则): 隐藏 Web 组件 + 混合协议
// (控制面 JSON + 数据面裸 HTML) + legado.webViewCallback 三参数回送。
// 本节是**前台 Web**链: Compose 槽位 (WebViewRoute/ReadRssRoute/登录 Overlay) 内由
// Index.ets 的 interop builder ('legadoForegroundWeb', 复用仓库既有 ArkUIView2 +
// registerComposeInteropBuilder 范式) 创建**可见** Web 组件, 单 JSON 字符串协议 +
// legado.webControllerCallback(requestId, resultJson) 两参数回送。两条链各有独立 Web
// 实例与 tsfn, 互不抢占 (后台链的状态机/队列完全不受本节点影响)。
//
// # JSON 协议 (与 OhosWebViewControllerBridge.kt 逐字段对齐)
//
// ## 请求 (Kotlin → ArkTS, tsfn 回调单参数)
// {
//   "requestId": <number>,
//   "action": "show" | "loadUrl" | "runJavaScript" | "getCookies" |
//             "getUrl" | "canGoBack" | "goBack" | "reload" | "exitFullScreen",
//   "payload": "<JSON string, 各 action 的入参>"      // 注意: payload 是字符串, 需二次 JSON.parse
// }
//
// ## 请求 payload
// - show:          OhosWebViewControllerPayload
//                  { url?, html?, headers?: [{name,value}], wideViewPort?, isLogin?, sourceKey? }
// - loadUrl/getCookies: OhosWebUrlPayload { url? }
// - runJavaScript: OhosWebScriptPayload { script }
// - goBack/reload/exitFullScreen/getUrl/canGoBack: 空对象 {}
//
// ## 响应/事件 (ArkTS → Kotlin, 由 legado.webControllerCallback 两参数推送)
// 字段与 Kotlin OhosWebControllerResult 同名同义:
// { ok, result?, cookie?, canGoBack?, url?, error?, event?, title?, progress? }
// - requestId > 0: 命令响应 (回 Kotlin 下发的同值)
// - requestId == 0: 主动页面事件, event ∈ onPageFinished | onUrlChanged |
//   onReceivedTitle | onProgressChanged | onCloseWindow
// 注: show/loadUrl/goBack/reload/exitFullScreen 为 fire-and-forget (不回响应, 回送
// 反而会让 Kotlin 侧打出"未知 requestId 的前台 Web 回调"调试日志)。
//
// # cookie 语义
// onPageFinished 事件带页面 host 域 cookie (WebCookieManager.fetchCookieSync);
// ArkTS 侧**不落库**, 由 Kotlin OhosWebViewSlot 写 CookieStoreProviders (含 isLogin 时按
// sourceKey 另存), 与 Android/iOS slot 同口径。
//
// # show 命令缓存
// 本实例保存加载配置, 控制器附着后执行; 相同配置/身份不重复加载。

/**
 * 前台 Web 请求 payload: show (与 Kotlin OhosWebViewControllerPayload 逐字段对齐)。
 * headers 复用后台抓取的同形 [{name,value}] (即 Kotlin OhosNativeBridge.WebViewHeader)。
 */
interface ForegroundWebShowPayload {
  url?: string;
  html?: string;
  headers?: WebViewHeader[];
  wideViewPort?: boolean;
  isLogin?: boolean;
  sourceKey?: string;
  /** 加载身份 (Kotlin OhosWebViewControllerPayload.loadId; 同身份重组不重载)。 */
  loadId?: number;
}

/** 前台 Web 请求 payload: runJavaScript (Kotlin OhosWebScriptPayload)。 */
interface ForegroundWebScriptPayload {
  script?: string;
}

/** 前台 Web 请求 payload: loadUrl / getCookies (Kotlin OhosWebUrlPayload; 无参命令省略)。 */
interface ForegroundWebUrlPayload {
  url?: string;
}

/**
 * 前台 Web 响应/事件 (与 Kotlin OhosWebControllerResult 逐字段对齐; Kotlin 侧
 * ignoreUnknownKeys=true, 多传字段无害)。instanceId 仅在主动事件 (requestId=0) 上必带,
 * Kotlin 侧按实例路由。
 */
interface ForegroundWebResult {
  ok: boolean;
  result?: string;
  cookie?: string;
  canGoBack?: boolean;
  url?: string;
  error?: string;
  event?: string;
  title?: string;
  progress?: number;
  instanceId?: string;
}

/** 前台 Web 结果/事件回送函数类型 (EntryAbility 侧传 legado.webControllerCallback)。 */
export type WebControllerCallback = (requestId: number, resultJson: string) => void;

/**
 * 前台 Web 请求信封 (与后台抓取链的 WebViewBridgeRequest 相互独立):
 * instanceId 为必需字段 (多实例路由; 后台链不要求该字段, 后台协议不动)。
 */
interface ForegroundWebBridgeRequest {
  requestId: number;
  action: string;
  instanceId: string;
  payload: string;
}

// ===== 模块级状态 (前台 Web 多实例, 按 instanceId 隔离; 与后台链的 queue/active 完全独立) =====

/**
 * 前台 Web 实例记录: 每 Compose 槽位 (每存活网页) 一份 —— 控制器/加载状态/全屏句柄/
 * 待执行 show/宽视口更新器全部按实例隔离, 被压栈页面仍保留自己的历史与状态。
 */
class ForegroundWebRecord {
  /** 可见 Web 组件控制器 (组件 aboutToAppear 注入; show 早于挂载时为 undefined)。 */
  controller?: webview.WebviewController;

  /** 结果/事件回送函数 (组件 aboutToAppear 注入, 内部调 legado.webControllerCallback)。 */
  eventCallback?: WebControllerCallback;

  /** 宽视口更新器 (组件 aboutToAppear 注入, 写本实例 @State 就地重渲染)。 */
  viewportUpdater?: (wide: boolean) => void;

  /** Web 控制器是否已成功附着 (onControllerAttached 置位; 未附着时不下发加载)。 */
  attached: boolean = false;

  /** 本实例待执行的 show 配置 (加载配置的权威来源; null = 无待加载配置)。 */
  pendingShow: ForegroundWebShowPayload | null = null;

  /** 本实例最近一次"已成功下发加载"的配置去重键 (含 loadId; 避免同配置重复加载)。 */
  appliedShowKey: string = '';

  /** 是否已有真实内容加载过 (pageEnd 判空白页用; 组件起载/复位后的 about:blank 不算)。 */
  contentLoaded: boolean = false;

  /** 本实例 HTML5 视频全屏退出句柄 (onFullScreenEnter 给; 退出/未全屏时为 undefined)。 */
  fullScreenHandler?: FullScreenExitHandler;
}

/** 按 instanceId 管理的前台实例表 (show 可早于组件挂载: 先建记录占位, 挂载后绑定补执行)。 */
const foregroundRecords: Map<string, ForegroundWebRecord> = new Map();

/** 取或建实例记录 (命令可早于组件挂载到达, 先建占位记录)。 */
function ensureForegroundRecord(instanceId: string): ForegroundWebRecord {
  let record = foregroundRecords.get(instanceId);
  if (record == null) {
    record = new ForegroundWebRecord();
    foregroundRecords.set(instanceId, record);
  }
  return record;
}

/**
 * 绑定本实例的真实 Web 组件 (由 Index.ets 的 LegadoForegroundWeb 组件 aboutToAppear 调用):
 * 注入控制器/回送函数/宽视口更新器。此刻控制器尚未附着 (Web 未绑定), 不在此下发加载 ——
 * 待执行 show 只缓存, 等 onControllerAttached 置位后补执行。
 *
 * @param instanceId 实例身份 (Kotlin 经 ArkUIView2 parameter 下发, 每槽位唯一)
 * @param controller 本组件自己的 WebviewController (多实例各自独立, 被压栈页面保留历史与状态)
 * @param eventCallback 结果/事件回送函数 (内部调 legado.webControllerCallback; 页面事件用 requestId=0)
 * @param viewportUpdater 宽视口更新器 (写本实例 @State 就地重渲染, 不再用全局 AppStorage)
 */
export function initForegroundWebBridge(
  instanceId: string,
  controller: webview.WebviewController,
  eventCallback: WebControllerCallback,
  viewportUpdater: (wide: boolean) => void,
): void {
  if (instanceId.length === 0) {
    // Kotlin 侧未下发实例身份 (parameter 缺失): 拒绝绑定, 不建孤儿记录 (释放钩子按空串不删)
    console.error('[WebControllerBridge] foreground init without instanceId');
    return;
  }
  const record = ensureForegroundRecord(instanceId);
  record.controller = controller;
  record.eventCallback = eventCallback;
  record.viewportUpdater = viewportUpdater;
  record.attached = false;
  console.info('[WebControllerBridge] foreground controller injected: ' + instanceId);
}

/**
 * Web 控制器成功附着 (Index.ets 的 Web.onControllerAttached 转发, 官方生命周期回调:
 * ArkWeb 控制器初始化完成, API 10+): 置就绪并补执行本实例待执行的 show 配置。
 */
export function handleForegroundControllerAttached(
  instanceId: string,
  callerController: webview.WebviewController,
): void {
  const record = foregroundRecords.get(instanceId);
  if (record == null || record.controller !== callerController) {
    return;
  }
  record.attached = true;
  loadPendingShow(instanceId);
}

/**
 * 解绑本实例记录 (组件 aboutToDisappear 时调用): 只有调用方仍是当前绑定的 controller 才
 * 解绑 —— 同一 instanceId 重挂载后迟到旧 controller 的解绑不会删掉重挂载新实例的记录。
 */
export function releaseForegroundWebRecord(
  instanceId: string,
  callerController: webview.WebviewController,
): void {
  const record = foregroundRecords.get(instanceId);
  if (record == null || record.controller !== callerController) {
    return;
  }
  foregroundRecords.delete(instanceId);
  console.info('[WebControllerBridge] foreground record released: ' + instanceId);
}

/**
 * 处理来自 Kotlin 的前台 Web 命令 (由 EntryAbility 注册的 tsfn 回调调用)。
 * 从 req.instanceId 定位本实例记录: show 早到可暂存 (先建占位记录), release 删除本实例
 * 记录; 其余非 show 查询/动作在记录不存在 (已释放/未挂载) 时拒绝处理, 不得建新记录。
 *
 * @param requestJson 请求 JSON 字符串 (含 requestId/action/instanceId/payload)
 * @param callback 回送命令响应的函数 (EntryAbility 注入 legado.webControllerCallback)
 */
export function handleForegroundWebRequest(requestJson: string, callback: WebControllerCallback): void {
  let req: ForegroundWebBridgeRequest;
  try {
    req = JSON.parse(requestJson) as ForegroundWebBridgeRequest;
  } catch (e) {
    console.error('[WebControllerBridge] parse request failed: ' + requestJson);
    return;
  }
  const instanceId: string = req.instanceId ?? '';
  if (instanceId.length === 0) {
    console.error('[WebControllerBridge] request without instanceId: ' + req.action);
    if (req.requestId > 0) {
      callback(req.requestId, JSON.stringify({ ok: false, error: 'missing instanceId' } as ForegroundWebResult));
    }
    return;
  }
  const payload: string = (req.payload != null) ? req.payload : '';
  if (req.action === 'release') {
    // Kotlin 侧实例已释放 (pending/async/listener 已清): 删除本实例记录; 早到的旧异步回送
    // 因记录不存在被丢弃, 不会复活旧实例。共享 tsfn FIFO 保证既有命令先处理。
    foregroundRecords.delete(instanceId);
    console.info('[WebControllerBridge] foreground record released by command: ' + instanceId);
    return;
  }
  if (req.action === 'show') {
    // show 是加载配置的权威来源且可早于组件挂载到达: 先建占位记录暂存
    applyShow(instanceId, ensureForegroundRecord(instanceId), payload);
    return;
  }
  const record = foregroundRecords.get(instanceId);
  if (record == null) {
    console.warn('[WebControllerBridge] request dropped (record not found): ' + req.action + ' / ' + instanceId);
    if (req.requestId > 0) {
      callback(req.requestId, JSON.stringify({ ok: false, error: 'foreground web record not found' } as ForegroundWebResult));
    }
    return;
  }
  switch (req.action) {
    // ===== fire-and-forget (ArkTS → Kotlin 不回响应) =====
    case 'loadUrl':
      applyLoadUrl(record, payload);
      return;
    case 'goBack':
      applyGoBack(record);
      return;
    case 'reload':
      applyReload(record);
      return;
    case 'exitFullScreen':
      applyExitFullScreen(record);
      return;
    // ===== runJavaScript 结果异步到达: 在回调里回送 (不能同步返回) =====
    case 'runJavaScript':
      applyRunJavaScript(record, instanceId, req.requestId, payload, callback);
      return;
    // ===== 同步查询 (请求-响应) =====
    case 'getCookies':
      callback(req.requestId, JSON.stringify(queryCookies(record, payload)));
      return;
    case 'getUrl':
      callback(req.requestId, JSON.stringify(queryUrl(record)));
      return;
    case 'canGoBack':
      callback(req.requestId, JSON.stringify(queryCanGoBack(record)));
      return;
    default:
      callback(req.requestId, JSON.stringify({ ok: false, error: 'unknown action: ' + req.action } as ForegroundWebResult));
      return;
  }
}

// ===== 请求处理: show (加载配置下发) =====

/** `show`: 加载配置存入本实例记录并下发 (控制器附着后执行; 相同配置/身份不重复加载)。 */
function applyShow(instanceId: string, record: ForegroundWebRecord, payloadJson: string): void {
  const p: ForegroundWebShowPayload | undefined = parseShowPayload(payloadJson);
  if (p === undefined) {
    return;
  }
  record.pendingShow = p;
  loadPendingShow(instanceId);
}

/** 解析 show payload (解析失败返回 undefined, 只记日志)。 */
function parseShowPayload(payloadJson: string): ForegroundWebShowPayload | undefined {
  try {
    return JSON.parse(payloadJson.length > 0 ? payloadJson : '{}') as ForegroundWebShowPayload;
  } catch (e) {
    console.error('[WebControllerBridge] parse show payload failed: ' + payloadJson);
    return undefined;
  }
}

/**
 * 下发本实例待执行的 show 配置: 仅在控制器已附着 (onControllerAttached 置位) 后调用
 * loadData/loadUrl —— 未附着时 show 只缓存 (早到配置不丢), 不靠异常判断组件是否挂载。
 * 加载调用成功才记 appliedShowKey (含 loadId); 真实加载失败记日志即止, 不伪装成功。
 */
function loadPendingShow(instanceId: string): void {
  const record = foregroundRecords.get(instanceId);
  if (record == null || !record.attached) {
    return;
  }
  const p = record.pendingShow;
  const controller = record.controller;
  if (p == null || controller == null) {
    return;
  }
  const key = showKey(p);
  if (key === record.appliedShowKey) {
    return;
  }
  applyViewportSettings(record, p);
  const url: string = p.url ?? '';
  const html: string = p.html ?? '';
  const headers: webview.WebHeader[] = toWebHeaders(p.headers);
  try {
    if (html.length > 0) {
      // html 优先 (对齐 Android loadDataWithBaseURL / iOS loadHTMLString); baseUrl 取 url, 无则 about:blank
      controller.loadData(html, 'text/html', 'utf-8', url.length > 0 ? url : 'about:blank');
    } else if (url.length > 0) {
      if (headers.length > 0) {
        controller.loadUrl(url, headers);
      } else {
        controller.loadUrl(url);
      }
    } else {
      // url 与 html 皆空: 无内容可加载 (不记键, 后续配置变化仍可下发)
      return;
    }
  } catch (e) {
    // 真实加载失败进普通错误通道 (记日志), 不伪装成功, pendingShow 不再重试
    console.error('[WebControllerBridge] loadUrl/loadData failed: ' + JSON.stringify(e));
    return;
  }
  record.appliedShowKey = key;
  record.contentLoaded = true;
}

/** 配置去重键: 只含影响加载结果的字段 (isLogin/sourceKey 只影响 cookie 落库, 不触发重载;
 * loadId 为加载身份: 同身份重组不重载, 明确 RSS 加载相同 HTML 照样加载)。 */
function showKey(p: ForegroundWebShowPayload): string {
  const hs: WebViewHeader[] = p.headers ?? [];
  const headerKey = hs.map((h: WebViewHeader): string => h.name + '=' + h.value).join('&');
  const wide = p.wideViewPort === true ? '1' : '0';
  const loadId = (p.loadId != null) ? String(p.loadId) : '0';
  return loadId + '\u0001' + (p.url ?? '') + '\u0001' + (p.html ?? '') + '\u0001' + headerKey + '\u0001' + wide;
}

/** 应用视口/UA 设置 (宽视口经本实例 viewportUpdater 写组件 @State 就地重渲染)。 */
function applyViewportSettings(record: ForegroundWebRecord, p: ForegroundWebShowPayload): void {
  // 宽视口默认 false (对齐 Android: useWideViewPort/loadWithOverviewMode 默认关闭, config 打开才设)
  if (record.viewportUpdater != null) {
    record.viewportUpdater(p.wideViewPort === true);
  }
  // UA: headers 带 User-Agent 则设之, 否则重置为系统默认 (空串语义与后台链一致)
  const controller = record.controller;
  if (controller == null) {
    return;
  }
  const ua: string | undefined = findUserAgent(p.headers);
  try {
    controller.setCustomUserAgent(ua ?? '');
  } catch (e) {
    console.warn('[WebControllerBridge] setCustomUserAgent failed: ' + JSON.stringify(e));
  }
}

/** 取 headers 里的 User-Agent (大小写不敏感; 无则 undefined)。 */
function findUserAgent(headers?: WebViewHeader[]): string | undefined {
  if (headers == null) {
    return undefined;
  }
  for (const h of headers) {
    if (h.name.toLowerCase() === 'user-agent') {
      return h.value;
    }
  }
  return undefined;
}

/** headers 转 ArkUI WebHeader[] (headerKey/headerValue 命名与 web.d.ts 一致)。 */
function toWebHeaders(headers?: WebViewHeader[]): webview.WebHeader[] {
  const out: webview.WebHeader[] = [];
  if (headers == null) {
    return out;
  }
  for (const h of headers) {
    out.push({ headerKey: h.name, headerValue: h.value });
  }
  return out;
}

// ===== 请求处理: loadUrl / goBack / reload / exitFullScreen =====

/** `loadUrl`: 直接加载 URL; 页面内导航保留配置加载键, 相同配置不触发重载。 */
function applyLoadUrl(record: ForegroundWebRecord, payloadJson: string): void {
  const p: ForegroundWebUrlPayload | undefined = parseUrlPayload(payloadJson);
  const url: string = p?.url ?? '';
  const controller = record.controller;
  if (controller == null || url.length === 0) {
    return;
  }
  try {
    controller.loadUrl(url);
    record.contentLoaded = true;
  } catch (e) {
    console.warn('[WebControllerBridge] loadUrl failed: ' + JSON.stringify(e));
  }
}

/** `goBack`: 可后退才后退 (对齐 Android WebView.goBack 前的 canGoBack 守卫语义)。 */
function applyGoBack(record: ForegroundWebRecord): void {
  const controller = record.controller;
  if (controller == null) {
    return;
  }
  try {
    if (controller.accessBackward()) {
      controller.backward();
    }
  } catch (e) {
    console.warn('[WebControllerBridge] goBack failed: ' + JSON.stringify(e));
  }
}

/** `reload`: 重新加载当前页 (对齐 Android WebView.reload)。 */
function applyReload(record: ForegroundWebRecord): void {
  const controller = record.controller;
  if (controller == null) {
    return;
  }
  try {
    controller.refresh();
  } catch (e) {
    console.warn('[WebControllerBridge] reload failed: ' + JSON.stringify(e));
  }
}

/** `exitFullScreen`: 退出网页 HTML5 视频全屏 (无全屏会话时静默)。 */
function applyExitFullScreen(record: ForegroundWebRecord): void {
  const handler = record.fullScreenHandler;
  if (handler == null) {
    return;
  }
  record.fullScreenHandler = undefined;
  try {
    handler.exitFullScreen();
  } catch (e) {
    console.warn('[WebControllerBridge] exitFullScreen failed: ' + JSON.stringify(e));
  }
}

/** 解析仅带 url 的 payload (无 payload/空对象时返回空对象)。 */
function parseUrlPayload(payloadJson: string): ForegroundWebUrlPayload | undefined {
  if (payloadJson.length === 0) {
    return {};
  }
  try {
    return JSON.parse(payloadJson) as ForegroundWebUrlPayload;
  } catch (e) {
    console.error('[WebControllerBridge] parse url payload failed: ' + payloadJson);
    return undefined;
  }
}

/** 解析 runJavaScript payload (解析失败返回 undefined, 由调用方回送错误响应)。 */
function parseScriptPayload(payloadJson: string): ForegroundWebScriptPayload | undefined {
  try {
    return JSON.parse(payloadJson.length > 0 ? payloadJson : '{}') as ForegroundWebScriptPayload;
  } catch (e) {
    console.error('[WebControllerBridge] parse script payload failed: ' + payloadJson);
    return undefined;
  }
}

// ===== 请求处理: 同步查询 (getCookies / getUrl / canGoBack) =====

/** `getCookies`: 取指定 url (缺省 = 当前页 URL) 的 cookie; 取不到回 ok:false 由 Kotlin 兜底。 */
function queryCookies(record: ForegroundWebRecord, payloadJson: string): ForegroundWebResult {
  const p: ForegroundWebUrlPayload | undefined = parseUrlPayload(payloadJson);
  if (p === undefined) {
    return { ok: false, error: 'parse payload failed' };
  }
  const url: string = (p.url != null && p.url.length > 0) ? p.url : currentForegroundUrl(record);
  if (url.length === 0) {
    return { ok: false, error: '前台 Web 未就绪或当前无页面 URL' };
  }
  return { ok: true, cookie: readForegroundCookie(url) };
}

/** `getUrl`: 当前页 URL (取不到回 ok:false, Kotlin 侧回退预取 URL)。 */
function queryUrl(record: ForegroundWebRecord): ForegroundWebResult {
  const url = currentForegroundUrl(record);
  if (url.length === 0) {
    return { ok: false, error: '前台 Web 未就绪或当前无页面 URL' };
  }
  return { ok: true, url: url };
}

/** `canGoBack`: 是否可后退 (取不到回 ok:false, Kotlin 侧按 false 处理)。 */
function queryCanGoBack(record: ForegroundWebRecord): ForegroundWebResult {
  const controller = record.controller;
  if (controller == null) {
    return { ok: false, error: '鸿蒙端前台WebView不可用: 可见 Web 组件未挂载' };
  }
  try {
    return { ok: true, canGoBack: controller.accessBackward() };
  } catch (e) {
    return { ok: false, error: (e as Error).message ?? String(e) };
  }
}

/** 当前页 URL (controller 未注入/未挂载时为空串)。 */
function currentForegroundUrl(record: ForegroundWebRecord): string {
  const controller = record.controller;
  if (controller == null) {
    return '';
  }
  try {
    const current: string = controller.getUrl();
    return current != null ? current : '';
  } catch (e) {
    return '';
  }
}

/** 读页面 cookie (fetchCookieSync; getCookie 自 API 11 废弃)。 */
function readForegroundCookie(url: string): string {
  if (url.length === 0) {
    return '';
  }
  try {
    // getCookie 自 API 11 废弃, 用 fetchCookieSync (与后台链同一取值方式)
    return webview.WebCookieManager.fetchCookieSync(url) ?? '';
  } catch (e) {
    console.warn('[WebControllerBridge] fetchCookieSync failed: ' + JSON.stringify(e));
    return '';
  }
}

// ===== 请求处理: runJavaScript (结果异步到达, 在回调里回送) =====

/**
 * `runJavaScript`: 执行 JS 并把返回值经 callback 回送 `{ ok:true, result:"<JS返回值>" }`。
 *
 * 必须异步回送: WebviewController.runJavaScript 只有回调/Promise 形态, 命令本身不返回结果;
 * Kotlin 侧 `OhosVisibleWebViewBridge.invokeSync("runJavaScript")` 阻塞等待该响应 (15s 超时)。
 */
function applyRunJavaScript(record: ForegroundWebRecord, instanceId: string, requestId: number, payloadJson: string, callback: WebControllerCallback): void {
  const p: ForegroundWebScriptPayload | undefined = parseScriptPayload(payloadJson);
  if (p === undefined) {
    callback(requestId, JSON.stringify({ ok: false, error: 'parse payload failed' } as ForegroundWebResult));
    return;
  }
  const script: string = p.script ?? '';
  const controller = record.controller;
  if (script.length === 0) {
    callback(requestId, JSON.stringify({ ok: false, error: 'runJavaScript: script 为空' } as ForegroundWebResult));
    return;
  }
  if (controller == null) {
    // 可见 Web 组件未挂载: 明确错误而非静默失败 (Kotlin 侧 evaluateJavascript 收到 null)
    callback(requestId, JSON.stringify({
      ok: false,
      error: '鸿蒙端前台WebView不可用: 可见 Web 组件未挂载'
    } as ForegroundWebResult));
    return;
  }
  try {
    // 回调形参必填两个 (ArkTS 无可选参数重载): error 非空即执行失败, 此时 result 无意义;
    // 回送前核本实例记录仍存活且 controller 仍是当初发起的那一份 (实例已释放/重挂载后
    // 旧挂载的迟到结果不回送, 不回给后来的实例)
    controller.runJavaScript(script, (error: Error, result: string): void => {
      const current = foregroundRecords.get(instanceId);
      if (current !== record || current.controller !== controller) {
        console.warn('[WebControllerBridge] runJavaScript result dropped (record released): ' + instanceId);
        return;
      }
      if (error != null) {
        console.error('[WebControllerBridge] runJavaScript failed: ' + JSON.stringify(error));
        callback(requestId, JSON.stringify({
          ok: false,
          error: (error as Error).message ?? String(error)
        } as ForegroundWebResult));
        return;
      }
      callback(requestId, JSON.stringify({ ok: true, result: result ?? '' } as ForegroundWebResult));
    });
  } catch (e) {
    callback(requestId, JSON.stringify({ ok: false, error: (e as Error).message ?? String(e) } as ForegroundWebResult));
  }
}

// ===== 页面事件 (Index.ets 的 Web 组件回调 → requestId=0 推送 Kotlin) =====
// 多实例: 每个回调都由组件自己的事件桥接转发 (Index.ets 的 LegadoForegroundWeb 组件把
// 本实例 instanceId 连同自身 controller 一起传入), 处理前按 instanceId 定位记录并核
// 当前绑定 controller 归属 —— 同一 instanceId 重挂载后, 旧挂载的迟到事件不会写入新挂载;
// 记录已释放 (组件已销毁) 或归属不符时丢弃。

/** 按事件调用方定位记录并核 controller 归属 (不符/不存在即 null)。 */
function foregroundRecordFor(instanceId: string, callerController: webview.WebviewController): ForegroundWebRecord | undefined {
  const record = foregroundRecords.get(instanceId);
  return record != null && record.controller === callerController ? record : undefined;
}

/**
 * onPageEnd (主框架加载完成): 回送所属实例的 onPageFinished 事件与 host 域 cookie;
 * 空 URL 或 contentLoaded=false 的 about:blank 不回送。
 */
export function handleForegroundPageEnd(
  instanceId: string,
  callerController: webview.WebviewController,
  urlFromEvent: string,
): void {
  const record = foregroundRecordFor(instanceId, callerController);
  if (record == null) {
    return;
  }
  const url: string = (urlFromEvent != null && urlFromEvent.length > 0) ? urlFromEvent : currentForegroundUrl(record);
  if (url.length === 0 || (url === 'about:blank' && !record.contentLoaded)) {
    // 空 URL 或尚未加载内容的 about:blank (组件起载/复位态): 不回送
    return;
  }
  const event: ForegroundWebResult = { ok: true, event: 'onPageFinished' };
  event.url = url;
  const cookie: string = readForegroundCookie(url);
  if (cookie.length > 0) {
    event.cookie = cookie;
  }
  emitForegroundEvent(instanceId, event);
  // onUrlChanged 由 Kotlin 侧 onPageFinished 分支同步, 本回调不单独回送
}

/**
 * onRefreshAccessedHistory: 回送 onUrlChanged (页面内跳转/重载后 URL 变化同步给 Kotlin,
 * 与 Kotlin OhosWebViewPageListener 的 onUrlChanged 分支对齐; Kotlin 用它刷新页面 URL 状态)。
 *
 * 空白页 (about:blank) 不下发: 那是组件初始/复位态, 不是用户可见页面。
 */
export function handleForegroundUrlChanged(
  instanceId: string,
  callerController: webview.WebviewController,
  url: string,
): void {
  if (url == null || url.length === 0 || url === 'about:blank') {
    return;
  }
  if (foregroundRecordFor(instanceId, callerController) == null) {
    return;
  }
  emitForegroundEvent(instanceId, { ok: true, event: 'onUrlChanged', url: url });
}

/** onTitleReceive: 回送 onReceivedTitle (无标题时 ArkUI/Android 都按 URL 兜底, 语义一致)。 */
export function handleForegroundTitleReceive(
  instanceId: string,
  callerController: webview.WebviewController,
  title: string,
): void {
  if (foregroundRecordFor(instanceId, callerController) == null) {
    return;
  }
  emitForegroundEvent(instanceId, { ok: true, event: 'onReceivedTitle', title: title != null ? title : '' });
}

/** onProgressChange: 回送 onProgressChanged (0..100, Kotlin 侧 progress 为 Int)。 */
export function handleForegroundProgressChange(
  instanceId: string,
  callerController: webview.WebviewController,
  progress: number,
): void {
  if (foregroundRecordFor(instanceId, callerController) == null) {
    return;
  }
  emitForegroundEvent(instanceId, { ok: true, event: 'onProgressChanged', progress: Math.round(progress) });
}

/**
 * onWindowExit: 回送 onCloseWindow (页面要求关窗, Kotlin 侧 onCloseWindow 回调非空时才处理)。
 *
 * 空白页 (about:blank/空 URL) 的窗口关闭不算用户可见页面, 过滤掉以免误触关页面逻辑。
 */
export function handleForegroundWindowExit(
  instanceId: string,
  callerController: webview.WebviewController,
): void {
  const record = foregroundRecordFor(instanceId, callerController);
  if (record == null) {
    return;
  }
  const url: string = currentForegroundUrl(record);
  if (url.length === 0 || url === 'about:blank') {
    return;
  }
  emitForegroundEvent(instanceId, { ok: true, event: 'onCloseWindow' });
}

/** onErrorReceive: 只记日志 (加载失败的用户提示由 Kotlin 预取层负责, 与 Android 端口径一致)。 */
export function handleForegroundErrorReceive(
  instanceId: string,
  callerController: webview.WebviewController,
  errorInfo: string,
): void {
  if (foregroundRecordFor(instanceId, callerController) == null) {
    return;
  }
  console.error('[WebControllerBridge] page error: ' + errorInfo);
}

/** onFullScreenEnter: 记下本实例全屏退出句柄 (供 exitFullScreen 命令使用)。 */
export function handleForegroundFullScreenEnter(
  instanceId: string,
  callerController: webview.WebviewController,
  handler: FullScreenExitHandler,
): void {
  const record = foregroundRecordFor(instanceId, callerController);
  if (record == null) {
    return;
  }
  record.fullScreenHandler = handler;
}

/** onFullScreenExit: 清掉本实例全屏句柄 (会话已结束)。 */
export function handleForegroundFullScreenExit(
  instanceId: string,
  callerController: webview.WebviewController,
): void {
  const record = foregroundRecordFor(instanceId, callerController);
  if (record == null) {
    return;
  }
  record.fullScreenHandler = undefined;
}

/** 回送主动页面事件 (requestId=0, 事件 JSON 带 instanceId 供 Kotlin 按实例路由; 未注入回送函数时静默)。 */
function emitForegroundEvent(instanceId: string, result: ForegroundWebResult): void {
  const record = foregroundRecords.get(instanceId);
  const cb: WebControllerCallback | undefined = record?.eventCallback;
  if (cb == null) {
    return;
  }
  result.instanceId = instanceId;
  try {
    cb(0, JSON.stringify(result));
  } catch (e) {
    console.error('[WebControllerBridge] event callback failed: ' + JSON.stringify(e));
  }
}
