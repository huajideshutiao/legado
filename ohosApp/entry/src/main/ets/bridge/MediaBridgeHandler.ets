import media from '@ohos.multimedia.media';
import audio from '@ohos.multimedia.audio';
import PiPWindow from '@ohos.PiPWindow';
import fs from '@ohos.file.fs';
import image from '@ohos.multimedia.image';
import avSession from '@ohos.multimedia.avsession';
import wantAgent, { WantAgent } from '@ohos.app.ability.wantAgent';
import common from '@ohos.app.ability.common';
import deviceInfo from '@ohos.deviceInfo';
import { BusinessError } from '@kit.BasicServicesKit';
import type Want from '@ohos.app.ability.Want';
import { BridgeCommand, parseBridgeCommand } from './BridgeDispatch';
import { acquireAudioTask, releaseAudioTask } from './ContinuousTaskArbiter';
import {
  emitPlatformEvent,
  AudioDeviceChangeEvent,
  AudioFocusChangeEvent,
  VideoPipStateEvent,
} from './PlatformEventBridge';

/**
 * ArkTS 侧媒体播放与播控中心处理器 (KP8+)。
 *
 * 1. 接收 Kotlin OhosNativeBridge.sendMediaCommand 通过 tsfn dispatch 过来的播放器命令,
 *    调用 @ohos.multimedia.media AVPlayer 执行真实音频播放;
 * 2. 接入 @ohos.multimedia.avsession 媒体会话, 实现系统播控中心、锁屏媒体卡片元数据/进度同步与远程控制响应;
 * 3. 接入长时任务 (AUDIO_PLAYBACK) 保障后台播放不被冻结 —— 申请/释放统一走 [ContinuousTaskArbiter]
 *    (音频优先级最高: 会抢占占槽的后台作业; 目前会申请长时任务的只有音频与缓存下载/Web 服务,
 *    导出/校验书源/更新书籍三种业务按官方场景表无可用模式, 不申请保活);
 * 4. AVPlayer 事件与系统播控指令通过 legado.mediaEvent(eventJson) 回送给 Kotlin。
 *
 * # 多实例 (playerId)
 * 音频书 (audioBook)、HttpTTS 朗读 (httpTts) 与视频书 (videoBook) 需同时各持一个 AVPlayer,
 * 故按 playerId 维护 Map<playerId, PlayerSlot>。命令与事件均带 playerId; 缺省时按 DEFAULT_PLAYER_ID
 * 处理 (向后兼容旧协议 / ArkTS UI 页面直驱)。
 * 命令按 action 分发, 不按 playerId 白名单: setSource(fd) 与 setSourceUrl(网络) 两条装源通道
 * 对任何 playerId 一视同仁 (音频书用 fd 通道播缓存, 视频书用 fd 通道播外部投来的授权体 URI)。
 *
 * # JSON 协议 (与 HttpTtsPlayer.ohos.kt / OhosAudioPlayCommander.ohos.kt / OhosNativeBridge.kt /
 *   OhosMediaNotificationController.kt 对齐)
 *
 * ## 命令 (Kotlin → ArkTS, fire-and-forget)
 * {
 *   "playerId": "<string?>",   // 缺省 = "default"; syncNowPlaying/clearNowPlaying 不带
 *   "action": "setSource" | "setSourceUrl" | "play" | "pause" | "stop" | "seekTo" |
 *             "setSpeed" | "setVolume" | "release" | "syncNowPlaying" | "clearNowPlaying" |
 *             "enterPictureInPicture" | "setVideoZoom" | "bindVideoOwner",
 *   "owner": <number?>,        // 视频逻辑播放面 owner (媒体槽/画面/画中画归属)
 *   "seq": <number?>,          // 装源为本次序号; 视频播控/stop/release 为本面最后一次实际装源序号
 *   "path": "<string?>",       // setSource 时交 fs.openSync 的本地地址 (沙箱绝对路径或 file URI)
 *   "url": "<string?>",        // setSourceUrl 时为网络流地址
 *   "headers": <Record?>,      // setSourceUrl 时为请求头
 *   "position": <number?>,     // seekTo / syncNowPlaying 的位置 (毫秒)
 *   "speed": <number?>,        // setSpeed / syncNowPlaying 的浮点倍速
 *   // 以下仅 syncNowPlaying: 播控卡片元数据与状态
 *   "title": "<string?>",      // 章节名
 *   "artist": "<string?>",     // 书名
 *   "album": "<string?>",      // 作者
 *   "duration": <number?>,     // 总时长 (毫秒)
 *   "isPlaying": <boolean?>,
 *   "isPaused": <boolean?>,
 *   "isLoading": <boolean?>,
 *   "coverUrl": "<string?>"    // 封面 URL / 本地路径, 无封面时不带
 * }
 *
 * ## 事件 (ArkTS → Kotlin, via legado.mediaEvent)
 * {
 *   "playerId": "<string>",    // 必带, 与命令的 playerId 对应; 播控指令固定 "session"
 *   "event": "onReady" | "onEndOfMedia" | "onError" | "onBufferingUpdate" |
 *            "onDuration" | "onPosition" | "onPlaying" | "onPaused" | "onCommand",
 *   "message": "<string?>",    // onError 时含错误信息
 *   "percent": <number?>,      // onBufferingUpdate 时为缓冲百分比 (0-100)
 *   "duration": <number?>,     // onDuration 时为总时长 (毫秒)
 *   "position": <number?>,     // onPosition / seek 指令的位置 (毫秒)
 *   "command": "<string?>",    // onCommand: play|pause|stop|next|previous|seek
 *   "seq": <number?>,          // 本槽本次装源序号 (所有 id 回带)
 *   "owner": <number?>         // 视频逻辑播放面 owner (音频事件不带)
 * }
 *
 * ## 平台事件 (ArkTS → Kotlin, via legado.platformEvent, 非本模块的 mediaEvent)
 * 音频设备变化与音频打断、视频面就绪与画中画生命周期不经 mediaEvent, 而是
 * PlatformEventBridge 的统一通道:
 * `{ type: 'audioDeviceChange', disconnected: true }` /
 * `{ type: 'audioFocusChange', change: 'gain'|'loss'|'lossTransient'|'lossTransientCanDuck' }` /
 * `{ type: 'videoPipSurfaceReady', owner, surfaceId }` /
 * `{ type: 'videoPipState', owner, surfaceId?, isPip, terminal, message? }`
 *
 * # AVPlayer 状态机
 * idle → (设源) → initialized → (prepare) → prepared → (play) → playing ↔ paused
 *   → (stop) → stopped → (reset) → idle → ... → (release) → released
 *
 * 完整事件链:
 * - setSource/setSourceUrl 命令 → 设源 → prepare() → stateChange('prepared') → 发 onReady
 * - play 命令 → avPlayer.play() → stateChange('playing') → 发 onPlaying
 * - pause 命令 → avPlayer.pause() → stateChange('paused') → 发 onPaused
 * - 播放结束 → stateChange('completed') → 发 onEndOfMedia
 * - 错误 → error 事件 / stateChange('error') → 发 onError
 * - 时长更新 → durationUpdate 事件 → 发 onDuration
 * - 位置更新 → timeUpdate 事件 → 发 onPosition
 */

// Media 事件回调类型 (由 EntryAbility 注入, 内部调 legado.mediaEvent)
export type MediaEventCallback = (eventJson: string) => void;

/** 缺省 playerId: 无 playerId 字段的旧协议消息落到这里。 */
export const DEFAULT_PLAYER_ID: string = 'default';

/** 音频书播放实例 (Kotlin OhosAudioPlayCommander + ArkTS AudioPlay 页共用)。 */
export const PLAYER_ID_AUDIO_BOOK: string = 'audioBook';

/** HttpTTS 朗读播放实例 (Kotlin OhosHttpTtsPlayer 专用)。 */
export const PLAYER_ID_HTTP_TTS: string = 'httpTts';

/** 视频播放实例 (Kotlin OhosVideoPlayerController 专用)。 */
export const PLAYER_ID_VIDEO: string = 'videoBook';

/** 系统播控会话交互 id (AVSession 远程播控指令派发)。 */
export const PLAYER_ID_SESSION: string = 'session';

/** 单个播放实例的状态 (AVPlayer + 其打开的本地文件 fd + 本次装源序号)。 */
class PlayerSlot {
  player: media.AVPlayer | null = null;
  fd: number | null = null;
  /** 本次装源的序号 (= Kotlin 命令里的 seq): 同一 id 换源时旧链的晚到结果不得写/释放新槽 */
  seq: number = 0;
  /** 视频逻辑播放面 owner (Kotlin 单调分配, 同面换源不变); 音频槽保持 0 */
  owner: number = 0;
  /** 是否已在 initialized 设置过 surfaceId (SDK: 之后才允许在后续状态重设) */
  surfaceBound: boolean = false;
  /** 创建本槽实例的 Promise (同步登记后才 await; 兑现实例先归本槽) */
  playerPromise: Promise<media.AVPlayer> | null = null;
  /** 前驱槽完整退休 (含前驱正在等的更早退休) */
  predecessorRetired: Promise<void> = Promise.resolve();
  /** 本槽完整退休 (只建一次, 重复调用等同一份) */
  retired: Promise<void> | null = null;
  /** 装源流程落定信号: 兑现时 player/fd 已就位或本槽已放弃 */
  setupSettled: Promise<void>;
  private resolveSetup: () => void = () => {};
  /** 本次 prepare 是否已启动 (同一来源只 prepare 一次) */
  prepareStarted: boolean = false;
  /** 本次 prepare Promise */
  preparePromise: Promise<void> | null = null;

  constructor() {
    this.setupSettled = new Promise<void>((resolve) => {
      this.resolveSetup = () => resolve(undefined);
    });
  }

  /** 装源流程落定 (可重复调用, 只兑现一次) */
  settleSetup(): void {
    this.resolveSetup();
  }
}

// playerId → 播放实例
let players: Map<string, PlayerSlot> = new Map<string, PlayerSlot>();

// Media 事件回调 (由 EntryAbility 注入)
let eventCallback: MediaEventCallback | null = null;

// UIAbilityContext (由 EntryAbility 注入, 供 AVSession 与 BackgroundTaskManager 使用)
let abilityContext: common.UIAbilityContext | undefined;

// AVSession 单例 + 创建中的 Promise (命令是 fire-and-forget, 连发两条会并发创建, 同应用只允许一个会话)
let currentAvSession: avSession.AVSession | undefined;
let avSessionPending: Promise<avSession.AVSession | undefined> | undefined;

// 长时后台任务状态 + 启停中的 Promise (同上, 避免并发重复启停)
let isContinuousTaskRunning: boolean = false;
let continuousTaskPending: Promise<void> | undefined;

// 音频设备变化监听是否已安装 (拔耳机/蓝牙断开 → 暂停播放)
let routingMonitorInstalled: boolean = false;

/**
 * 音频播控卡片点击后的目标路由 (与 app 端音频通知的 route extra 逐字一致)。
 *
 * 只在播控卡片用: 长时任务的保活拉起不带它 (保活不应改变用户当前页面)。
 */
const AUDIO_PLAY_ROUTE: string = 'route:audio_play';

// 已下发的卡片元数据指纹 (相同就跳过 setAVMetadata, 对照 app 端 loadCover 的 lastCoverUrl 短路)
let lastMetadataKey: string = '';

// 播控卡片最近一次字段: 系统歌词组件只换 lyric 时不能把标题/封面从元数据里丢掉。
let lastCardTitle: string = '';
let lastCardArtist: string = '';
let lastCardAuthor: string = '';
let lastCardCover: string = '';
let lastCardDuration: number = 0;

// 系统桌面歌词 (AVSession 歌词组件) 状态; 只在 ArkTS 主线程读写
let currentLyricText: string = '';
let desktopLyricEnabled: boolean = false;

// ===== 视频画面: 按逻辑播放面 owner 记真实 XComponent 面 =====
// 每个真实面 (Index.ets LegadoVideoSurface 的实例 controller) 由 Kotlin 逻辑播放面 owner 归属:
// 真实 onLoad 登记该 owner 的 surfaceId/controller, 真实 disappear/release 按 controller 引用摘自己,
// 不清/不覆盖继任面。AVPlayer 绑面只取本槽 owner 的记录; 画中画也直接挂在本面记录上。
interface VideoSurfaceRecord {
  owner: number;
  controller: XComponentController;
  surfaceId: string;
  /** 本面复用的 native PiPController (一个实际面一个; 面记录被摘后由在飞/在窗绑定持到终态) */
  pipController: PiPWindow.PiPController | null;
  /** 本面当前在飞/在窗的进入绑定 (真实终态清回 null; 不存在按请求编号的全局表) */
  pipRecord: VideoPipRecord | null;
}

let videoSurfaces: Map<number, VideoSurfaceRecord> = new Map<number, VideoSurfaceRecord>();

/** 已认领的最高视频 owner 与其中仍活跃的当前面 (owner 单调, 退休后保留最高值不复活)。 */
let highestVideoOwner: number = 0;
let highestVideoOwnerActive: boolean = false;

/** 只认最高且活跃 owner 的视频面 (旧 owner 不得施加缩放/改新面)。 */
function isCurrentVideoOwner(owner?: number): boolean {
  return owner != undefined && owner === highestVideoOwner && highestVideoOwnerActive;
}

/** 接纳视频 owner: 更大者成为新的最高面; 相等只在该 owner 仍活跃时接纳; 更小或已退休均丢弃。 */
function acceptVideoOwner(owner: number): boolean {
  if (owner <= 0) {
    return false;
  }
  if (owner > highestVideoOwner) {
    highestVideoOwner = owner;
    highestVideoOwnerActive = true;
    return true;
  }
  return owner === highestVideoOwner && highestVideoOwnerActive;
}

/** 本 owner 退页: 只退休最高值, 不清掉数值 (迟到旧命令不得复活)。 */
function retireVideoOwner(owner: number): void {
  if (owner === highestVideoOwner) {
    highestVideoOwnerActive = false;
  }
}

/**
 * 登记某 owner 的真实画面 (Index.ets LegadoVideoSurface 的真实 onLoad 调用)。
 *
 * surfaceId 与 controller 一起记在该 owner 名下; 就绪事实经统一平台事件通道回送 Kotlin
 * (owner+surfaceId 归属当前实际面, 不再携认领串)。
 */
export function registerVideoSurface(owner: number, controller: XComponentController): void {
  const surfaceId: string = controller.getXComponentSurfaceId();
  const record: VideoSurfaceRecord = {
    owner: owner,
    controller: controller,
    surfaceId: surfaceId,
    pipController: null,
    pipRecord: null,
  };
  videoSurfaces.set(owner, record);
  emitPlatformEvent({
    type: 'videoPipSurfaceReady',
    owner: owner,
    surfaceId: surfaceId,
  });
  bindSurfaceToSlot(record);
}

/** 释放某 owner 的面记录 (真实 disappear/release): controller 仍是本记录才摘, 不清继任面。 */
export function releaseVideoSurface(owner: number, controller: XComponentController): void {
  const record = videoSurfaces.get(owner);
  if (record != null && record.controller === controller) {
    // 真实面卸载: 只摘本面记录; 本面 native PiPController 由在飞/在窗绑定持到终态
    videoSurfaces.delete(owner);
  }
}

/** 面就绪时为本 owner 的当前槽补绑 (首绑只在 initialized; 已首设过可在后续状态重设)。 */
function bindSurfaceToSlot(record: VideoSurfaceRecord): void {
  const slot = players.get(PLAYER_ID_VIDEO);
  if (slot == null || slot.owner !== record.owner || slot.player == null) {
    return;
  }
  const player: media.AVPlayer = slot.player;
  if (player.state === 'initialized') {
    bindVideoSurfaceOnLoad(slot, player, record.surfaceId);
  } else if (slot.surfaceBound) {
    applySurfaceId(slot, player, record.surfaceId, 're-set');
  }
}

// ===== 视频画中画 (PiPWindow, 仅 videoBook 播放器使用) =====
// 进入绑定直接挂在真实面记录上 (不按请求编号建表): 逻辑 owner / 实际捕获的面 / start 与 stop 状态;
// 本面复用自己的 native PiPController (存在面记录上)。状态闭包捕获本次绑定而不读全局最新绑定;
// 复用同一 nativeController (同一实际面) 时先 off 再挂本次闭包, 旧排队闭包回旧绑定并被面身份检查丢弃。
interface VideoPipRecord {
  owner: number;
  /** 本次请求实际捕获的真实面记录 (强持到本次终态, 面卸载后迟到 create 不得重新入缓存) */
  surface: VideoSurfaceRecord;
  startSettled: boolean;
  windowStarted: boolean;
  releaseRequested: boolean;
  stopRequested: boolean;
}

// 已确认在窗的绑定 (控制条/stop 归属); 只由真实 STARTED/start 兑现写入, 真实 STOPPED 清回
let actualVideoPipWindow: VideoPipRecord | null = null;

/** 本地事件监听项: listener + 关注的 playerId (null = 全收)。 */
class LocalListenerEntry {
  listener: (eventJson: string) => void;
  playerId: string | null;

  constructor(listener: (eventJson: string) => void, playerId: string | null) {
    this.listener = listener;
    this.playerId = playerId;
  }
}

// 本地 media 事件监听器 (ArkTS UI 页面订阅 AVPlayer 事件用于状态更新, 与 KMP 回调并行)
let localListeners: Array<LocalListenerEntry> = [];

/**
 * 注册本地 media 事件监听 (UI 页面 aboutToAppear 调用)。
 * 与 eventCallback (→ KMP) 并行触发, 互不影响。
 *
 * @param playerId 只接收该 playerId 的事件; 省略则接收全部 (旧行为)
 */
export function addMediaEventListener(listener: (eventJson: string) => void, playerId?: string): void {
  localListeners.push(new LocalListenerEntry(listener, playerId ?? null));
}

/** 注销本地 media 事件监听 (UI 页面 aboutToDisappear 调用)。 */
export function removeMediaEventListener(listener: (eventJson: string) => void): void {
  for (let i = localListeners.length - 1; i >= 0; i--) {
    if (localListeners[i].listener === listener) {
      localListeners.splice(i, 1);
    }
  }
}

// ===== 命令接口定义 (与 Kotlin 侧 JSON 协议对齐) =====

interface MediaCommand extends BridgeCommand {
  playerId?: string;
  path?: string;
  /** 仅 fetchMediaCover: 封面 JPEG 目标路径 */
  coverPath?: string;
  url?: string;
  headers?: Record<string, string>;
  position?: number;
  speed?: number;
  volume?: number;
  // 视频画面缩放 (与 Kotlin VideoZoom 同口径: scale 倍数, pan 为本轴可平移范围的比例 -1..1)
  scale?: number;
  panX?: number;
  panY?: number;
  // AVSession 元数据与播放状态同步字段
  title?: string;
  artist?: string;
  album?: string;
  duration?: number;
  isPlaying?: boolean;
  isPaused?: boolean;
  isLoading?: boolean;
  coverUrl?: string;
  /** 仅 setDesktopLyric: AVSession 元数据的 LRC 全文 (≤40960 字节) */
  lyric?: string;
  /** 仅 setDesktopLyric: true=显示系统歌词组件, false=隐藏并关闭组件 */
  visible?: boolean;
  /** 装源为本次序号; 视频播控/stop/release 回带本面最后一次实际装源序号 (按 owner+seq 核当前槽) */
  seq?: number;
  /** 视频逻辑播放面 owner (Kotlin 单调分配; 音频命令不带) */
  owner?: number;
}

interface MediaEventPayload {
  playerId?: string;
  event: string;
  message?: string;
  percent?: number;
  duration?: number;
  /** 已缓存时长 ms (BUFFERING_PERCENT 之外的 CACHED_DURATION 档, 供进度条缓冲层用) */
  cachedDuration?: number;
  position?: number;
  command?: string; // 播控指令: play / pause / stop / next / previous / seek
  /** 仅 desktopLyricSupported: 系统/设备是否支持 AVSession 歌词组件 */
  supported?: boolean;
  /** 仅 onVideoSizeChange: 视频解码分辨率 (px), 供画面缩放算平移边界 */
  width?: number;
  height?: number;
  /** 仅 onAmplitude: AVPlayer 上报的各声道最大电平值 (供歌词辉光呼吸) */
  amplitude?: Array<number>;
  /** 本槽本次装源序号 (所有 id 回带; Kotlin 据此丢弃旧链晚到事件) */
  seq?: number;
  /** 视频逻辑播放面 owner (Kotlin 据此丢弃别面事件); 音频事件不带 */
  owner?: number;
}

/** 尺寸 (px)。 */
export interface Size2D {
  width: number;
  height: number;
}

/**
 * 初始化 Media 桥接 (由 EntryAbility.onCreate 调用, 注入事件回送函数与 Ability 上下文)。
 *
 * @param callback 事件回送函数 (EntryAbility 注入 legado.mediaEvent)
 * @param context UIAbilityContext
 */
export function initMediaBridge(callback: MediaEventCallback, context: common.UIAbilityContext): void {
  eventCallback = callback;
  abilityContext = context;
  installAudioRoutingMonitor().catch((err: Error) => {
    console.error('[MediaBridge] installAudioRoutingMonitor failed: ' + (err.message ?? String(err)));
  });
}

/**
 * 设 surfaceId 的唯一执行点 (只在 SDK 声明的可设状态调用; 见两个调用点的前置条件)。
 *
 * @param reason 日志用来源 (initialized / re-set / 面后到)
 */
function applySurfaceId(
  slot: PlayerSlot, player: media.AVPlayer, surfaceId: string, reason: string
): void {
  try {
    player.surfaceId = surfaceId;
    slot.surfaceBound = true;
    console.info('[MediaBridge] video surface bound (' + reason + '): id=' + surfaceId
      + ' state=' + player.state);
  } catch (e) {
    console.error('[MediaBridge] bind video surface failed: ' + (e as Error).message);
  }
}

/**
 * 处理来自 Kotlin 的 media 命令 (由 EntryAbility 注册的 tsfn 回调调用)。
 *
 * @param commandJson 命令 JSON 字符串 (含 playerId/action/path/url/position)
 */
export function handleMediaCommand(commandJson: string): void {
  const parsed = parseBridgeCommand(commandJson, 'MediaBridge', 'command');
  if (parsed == null) {
    return;
  }
  const cmd = parsed as MediaCommand;

  const id: string = cmd.playerId ?? DEFAULT_PLAYER_ID;

  switch (cmd.action) {
    case 'setSource':
      // 装源失败按本次捕获的槽身份 (seq+owner) 在 handler 内回送, 不在这里拿命令重建身份
      handleSetSource(id, cmd.path ?? '', cmd.owner, cmd.seq ?? 0).catch((err: Error) => {
        console.error('[MediaBridge] setSource unhandled: ' + (err.message ?? String(err)));
      });
      break;
    case 'setSourceUrl':
      handleSetSourceUrl(id, cmd.url ?? '', cmd.headers, cmd.owner, cmd.seq ?? 0).catch((err: Error) => {
        console.error('[MediaBridge] setSourceUrl unhandled: ' + (err.message ?? String(err)));
      });
      break;
    case 'play':
      handlePlay(id, cmd.owner, cmd.seq);
      break;
    case 'pause':
      handlePause(id, cmd.owner, cmd.seq);
      break;
    case 'stop':
      handleStop(id, cmd.owner, cmd.seq);
      break;
    case 'seekTo':
      handleSeekTo(id, cmd.position ?? 0, cmd.owner, cmd.seq);
      break;
    case 'setSpeed':
      handleSetSpeed(id, cmd.speed ?? 1, cmd.owner, cmd.seq);
      break;
    case 'setVolume':
      handleSetVolume(id, cmd.volume ?? 1, cmd.owner, cmd.seq);
      break;
    case 'bindVideoOwner':
      // Kotlin VideoRoute live 栈顶绑定实际当前视频面: 旧 owner 的全局缩放不再施加
      if (cmd.owner != undefined) {
        acceptVideoOwner(cmd.owner);
      }
      break;
    case 'syncNowPlaying':
      handleSyncNowPlaying(cmd).catch((err: Error) => {
        console.error('[MediaBridge] syncNowPlaying failed: ' + (err.message ?? String(err)));
      });
      break;
    case 'clearNowPlaying':
      handleClearNowPlaying().catch((err: Error) => {
        console.error('[MediaBridge] clearNowPlaying failed: ' + (err.message ?? String(err)));
      });
      break;
    case 'queryDesktopLyric':
      handleQueryDesktopLyric().catch((err: Error) => {
        console.error('[MediaBridge] queryDesktopLyric failed: ' + (err.message ?? String(err)));
      });
      break;
    case 'setDesktopLyric':
      handleSetDesktopLyric(cmd).catch((err: Error) => {
        console.error('[MediaBridge] setDesktopLyric failed: ' + (err.message ?? String(err)));
      });
      break;
    case 'enterPictureInPicture':
      startVideoPip(cmd.owner ?? 0).catch((err: Error) => {
        console.error('[MediaBridge] enterPictureInPicture failed: ' + (err.message ?? String(err)));
      });
      break;
    case 'setVideoZoom':
      handleSetVideoZoom(cmd);
      break;
    case 'release':
      handleRelease(id, cmd.owner, cmd.seq);
      break;
    case 'fetchMediaCover':
      handleFetchMediaCover(id, cmd.path ?? '', cmd.coverPath ?? '').catch((err: Error) => {
        console.error('[MediaBridge] fetchMediaCover unhandled: ' + (err.message ?? String(err)));
      });
      break;
    default:
      console.warn('[MediaBridge] unknown action: ' + cmd.action);
  }
}

/**
 * 取媒体封面: 音频内嵌专辑封面优先, 无封面时取视频首帧, 写成 JPEG 到 coverPath。
 * 结果以 media 事件回送 (event=coverDone, message=ok|fail), 由 Kotlin 侧等待后返回。
 */
async function handleFetchMediaCover(id: string, srcPath: string, coverPath: string): Promise<void> {
  let pixelMap: image.PixelMap | undefined = undefined;
  if (srcPath !== '') {
    try {
      const extractor = await media.createAVMetadataExtractor();
      const file = fs.openSync(srcPath, fs.OpenMode.READ_ONLY);
      try {
        extractor.fdSrc = { fd: file.fd };
        pixelMap = await extractor.fetchAlbumCover();
      } finally {
        fs.closeSync(file);
        await extractor.release();
      }
    } catch (e) {
      pixelMap = undefined;
    }
    if (pixelMap === undefined) {
      try {
        const generator = await media.createAVImageGenerator();
        const file = fs.openSync(srcPath, fs.OpenMode.READ_ONLY);
        try {
          generator.fdSrc = { fd: file.fd };
          pixelMap = await generator.fetchFrameByTime(
            0, media.AVImageQueryOptions.AV_IMAGE_QUERY_NEXT_SYNC, { width: 512, height: 512 },
          );
        } finally {
          fs.closeSync(file);
          await generator.release();
        }
      } catch (e) {
        pixelMap = undefined;
      }
    }
  }
  const ok = pixelMap !== undefined ? await writePixelMapJpeg(pixelMap, coverPath) : false;
  if (pixelMap !== undefined) {
    try {
      pixelMap.release();
    } catch (e) {
      // 释放失败不影响结果
    }
  }
  emitEvent(id, { event: 'coverDone', message: ok ? 'ok' : 'fail' });
}

/** PixelMap 编码为 JPEG 写到 destPath (父目录由 Kotlin 侧已建)。 */
async function writePixelMapJpeg(pixelMap: image.PixelMap, destPath: string): Promise<boolean> {
  let packer: image.ImagePacker | undefined = undefined;
  try {
    packer = image.createImagePacker();
    const option: image.PackingOption = { format: 'image/jpeg', quality: 90 };
    // packToData 需要 API 13；当前 compatibleSdkVersion 为 12，低版本保留旧 packing 回退
    const data: ArrayBuffer = deviceInfo.sdkApiVersion >= 13
      ? await packer.packToData(pixelMap, option)
      : await packer.packing(pixelMap, option);
    const file = fs.openSync(destPath, fs.OpenMode.CREATE | fs.OpenMode.READ_WRITE | fs.OpenMode.TRUNC);
    try {
      fs.writeSync(file.fd, data);
    } finally {
      fs.closeSync(file);
    }
    return true;
  } catch (e) {
    console.error('[MediaBridge] write cover failed: ' + (e as Error).message);
    return false;
  } finally {
    // release() 返回 Promise, 必须等待完成; 编码/写盘成败都要释放 (失败只记录, 不改变本次结果)
    if (packer !== undefined) {
      try {
        await packer.release();
      } catch (e) {
        console.error('[MediaBridge] write cover: packer.release failed: ' + String((e as Error).message ?? e));
      }
    }
  }
}

// ===== setSource: 等前驱退休 → 创建 AVPlayer → 打开文件 → 设源 → prepare (initialized 后同一门启动) =====

/**
 * 本地 (fd) 通道装源。
 *
 * path 的两种形态同一条 `fs.openSync` 都收 (@ohos.file.fs.d.ts openSync: "Application sandbox
 * path or file URI of the file to open", @since 12), 故不按形态分流:
 * - 音频书/HttpTTS 的缓存文件绝对路径 (`/data/storage/el2/base/...`, 见
 *   OhosAudioPlayCommander.ohos.kt 的 `setSource(file.path, ...)`);
 * - 外部投来的授权体 URI (`file://media/Video/<id>` 媒体库 / `file://docs/...` 文档) ——
 *   这类地址走 MediaSource 通道播不了 (createMediaSourceWithUrl 只覆盖 HLS / HTTP-FLV /
 *   DASH / HTTPS), 只能开成 fd; 能不能开得起来取决于系统随投递给的 URI 授权
 *   (@ohos.app.ability.Want.d.ts: "ability.params.stream: File URIs to be authorized to the
 *   target ability"), 开不出来就走下面的错误通道。
 *
 * 开不出来 (权限失效 / 文件已删) 按本次槽身份回 onError;
 * 失败前必须把已占的槽位与已开的 fd 收干净 (失败态下 fd 泄漏比音频严重: 视频 URI 更常被打回)。
 */
async function handleSetSource(
  id: string, path: string, owner: number | undefined, seq: number
): Promise<void> {
  if (path.length === 0) {
    emitEvent(id, {
      event: 'onError', seq: seq,
      owner: id === PLAYER_ID_VIDEO ? (owner ?? 0) : undefined,
      message: 'setSource: path is empty'
    });
    return;
  }
  if (id === PLAYER_ID_VIDEO && refuseVideoSource(owner ?? 0, seq)) {
    return;
  }

  // 同步先发布本槽 (前驱退休 Promise 记在本槽), 创建实例前先等前驱完整退休
  const slot = beginLoad(id, owner ?? 0, seq);
  try {
    await slot.predecessorRetired;
    if (!isCurrentSlot(id, slot)) {
      slot.settleSetup();
      await retireSlot(slot);
      return;
    }

    // 创建 AVPlayer 并注册事件监听 (回调带本次装源序号, 旧链晚到事件不会写给新槽)
    const player = await startPlayerCreate(slot);
    if (!isCurrentSlot(id, slot)) {
      slot.settleSetup();
      await retireSlot(slot);
      return;
    }
    registerPlayerEvents(id, player, slot);

    // 设源: 用 fd:// 协议指向本地文件
    const file = openLocalFile(path);
    slot.fd = file.fd;
    player.url = 'fd://' + file.fd;
    console.info('[MediaBridge] setSource: id=' + id + ' seq=' + seq + ' path=' + path + ' fd=' + file.fd);
    // 本槽 player/fd 已就位, 退休方可收尾
    slot.settleSetup();
    maybePrepare(id, slot, player);
  } catch (err) {
    // 装载中途失败 (开不出 fd / 建实例 / 被取代): 先落定本槽再退休自己, 后改的不报错
    const current = isCurrentSlot(id, slot);
    slot.settleSetup();
    await failSlot(id, slot);
    if (!current) return;
    const e = err as Error;
    console.error('[MediaBridge] setSource failed: ' + (e.message ?? String(err)));
    emitSlotEvent(id, slot, { event: 'onError', message: 'setSource failed: ' + (e.message ?? String(err)) });
  }
}

/**
 * 只读打开本地地址, 失败时按沙盒路径形态重试一次。
 *
 * 首选形态就是入参本身 (fs.openSync 同时吃绝对路径与 file URI); 重试只为首选报错而触发,
 * 成功路径上行为零变化。需要重试的只有一种情况: KMP 侧 VideoDirect 把裸绝对路径补成
 * `file:///...` 时会对空格 / '#' / '?' / '%' 做百分号编码, URI 里的编码形式未必能被
 * 文件系统直接解析 (它不是 picker 交出的那种原样 URI)。
 */
function openLocalFile(path: string): fs.File {
  try {
    return fs.openSync(path, fs.OpenMode.READ_ONLY);
  } catch (e) {
    const alt = sandboxPathFromFileUri(path);
    if (alt === null || alt.length === 0 || alt === path) {
      throw e as Error;
    }
    try {
      const file: fs.File = fs.openSync(alt, fs.OpenMode.READ_ONLY);
      console.info('[MediaBridge] setSource: URI 直开失败, 改按沙盒路径打开: ' + alt);
      return file;
    } catch (e2) {
      // 两种形态都开不出来: 报首选形态 (调用方给的那个串) 的错, 与用户看到的地址对得上;
      // 兜底形态的错只进日志
      console.warn('[MediaBridge] setSource: fallback path also failed: ' + (e2 as Error).message);
      throw e as Error;
    }
  }
}

/**
 * file URI → 可直开的 POSIX 路径; 兼容不了的形式返回 null (不兜底)。
 *
 * 只处理两种"authority 段不是真实挂载点"的形态:
 * - `file:///data/...` (空 authority, VideoDirect 把裸绝对路径补成这个形式);
 * - `file://docs/storage/...` (docs 授权体去前缀即挂载点真实路径 —— 与 Kotlin 侧
 *   OhosPlatformServices.toSandboxPath 同一口径)。
 * 媒体库 `file://media/...` 没有对应的裸路径形态 (去前缀得到的不是挂载点), 故不兜底。
 */
function sandboxPathFromFileUri(uri: string): string | null {
  let rest: string;
  if (uri.startsWith('file:///')) {
    rest = uri.substring('file://'.length);
  } else if (uri.startsWith('file://docs/')) {
    rest = uri.substring('file://docs'.length);
  } else {
    return null;
  }
  try {
    return decodeURIComponent(rest);
  } catch (e) {
    // 残缺的 % 序列: 原样交回, 让调用方抛首选错误
    return rest;
  }
}

// ===== setSourceUrl: 网络流播 (免预下载), 带请求头 (API 12+) =====
async function handleSetSourceUrl(
  id: string, url: string, headers: Record<string, string> | undefined,
  owner: number | undefined, seq: number
): Promise<void> {
  if (url.length === 0) {
    emitEvent(id, {
      event: 'onError', seq: seq,
      owner: id === PLAYER_ID_VIDEO ? (owner ?? 0) : undefined,
      message: 'setSourceUrl: url is empty'
    });
    return;
  }
  if (id === PLAYER_ID_VIDEO && refuseVideoSource(owner ?? 0, seq)) {
    return;
  }

  // 同步先发布本槽, 创建实例前先等前驱完整退休
  const slot = beginLoad(id, owner ?? 0, seq);
  try {
    await slot.predecessorRetired;
    if (!isCurrentSlot(id, slot)) {
      slot.settleSetup();
      await retireSlot(slot);
      return;
    }
    const player = await startPlayerCreate(slot);
    if (!isCurrentSlot(id, slot)) {
      slot.settleSetup();
      await retireSlot(slot);
      return;
    }
    registerPlayerEvents(id, player, slot);

    // MediaSource 支持自定义请求头 (Referer/User-Agent/Cookie), 直接设 url 属性做不到
    const source: media.MediaSource = media.createMediaSourceWithUrl(url, headers);
    await player.setMediaSource(source);
    if (!isCurrentSlot(id, slot)) {
      slot.settleSetup();
      await retireSlot(slot);
      return;
    }
    // 只记条数不记内容: headers 里常是 Cookie/Token, 不得进日志
    console.info('[MediaBridge] setSourceUrl: id=' + id + ' seq=' + seq + ' url=' + url
      + ' headerCount=' + (headers === undefined ? 0 : Object.keys(headers).length));
    // 本槽 player 已就位, 退休方可收尾; setMediaSource 完成即进入 initialized
    slot.settleSetup();
    maybePrepare(id, slot, player);
  } catch (e) {
    const current = isCurrentSlot(id, slot);
    slot.settleSetup();
    await failSlot(id, slot);
    if (!current) return;
    const err = e as BusinessError;
    console.error('[MediaBridge] setSourceUrl failed: ' + (err.message ?? String(e)));
    emitSlotEvent(id, slot, { event: 'onError', message: 'setSourceUrl failed: ' + (err.message ?? String(e)) });
  }
}

// ===== play =====
function handlePlay(id: string, owner?: number, seq?: number): void {
  const slot = slotOf(id, owner, seq);
  if (slot == null || slot.player == null) {
    console.warn('[MediaBridge] play: slot is null, id=' + id + ' owner=' + String(owner) + ' seq=' + String(seq));
    return;
  }
  const player: media.AVPlayer = slot.player;
  player.play().catch((err: Error) => {
    emitSlotEvent(id, slot, { event: 'onError', message: 'play failed: ' + (err.message ?? String(err)) });
  });
}

// ===== pause =====
function handlePause(id: string, owner?: number, seq?: number): void {
  const slot = slotOf(id, owner, seq);
  if (slot == null || slot.player == null) {
    console.warn('[MediaBridge] pause: slot is null, id=' + id + ' owner=' + String(owner) + ' seq=' + String(seq));
    return;
  }
  const player: media.AVPlayer = slot.player;
  player.pause().catch((err: Error) => {
    emitSlotEvent(id, slot, { event: 'onError', message: 'pause failed: ' + (err.message ?? String(err)) });
  });
}

// ===== stop =====
function handleStop(id: string, owner?: number, seq?: number): void {
  const slot = slotOf(id, owner, seq);
  // 只有音频书的旧 attempt 走退休; 视频/TTS/其它 playerId 保留原来的 stop 契约:
  // 视频 stop 只停播放器、保留槽, 现有 reload 等流程依赖该生命周期。
  if (id === PLAYER_ID_AUDIO_BOOK && seq != undefined) {
    if (slot == null) {
      console.warn('[MediaBridge] stop: slot is null, id=' + id + ' owner=' + String(owner) + ' seq=' + String(seq));
      return;
    }
    if (slot.seq !== seq) {
      console.warn('[MediaBridge] stop: stale seq, id=' + id + ' slotSeq=' + slot.seq + ' seq=' + seq);
      return;
    }
    // 退休 Promise 立即登记到槽上: 后续 setSource(B) 仍能在 Map 里拿到同一槽并等它的
    // release; Map 等 release 完成后才 identity-guard 删除, 不会截断前驱链。
    const retirement = retireAudioSlot(id, slot);
    retirement.then(() => {
      if (players.get(id) === slot) {
        players.delete(id);
      }
    }).catch((err: Error) => {
      console.error('[MediaBridge] stop retire slot cleanup error: ' + (err.message ?? String(err)));
    });
    return;
  }
  if (slot == null || slot.player == null) {
    console.warn('[MediaBridge] stop: slot is null, id=' + id + ' owner=' + String(owner) + ' seq=' + String(seq));
    return;
  }
  const player: media.AVPlayer = slot.player;
  // stop 只在 prepared/playing/paused/completed 合法 (官方接口约束), 其余状态调用会以
  // 5400102 被当播放错误上报; 已停止/未装载时停止本就是幂等空操作, 直接跳过
  const state = player.state;
  if (state !== 'prepared' && state !== 'playing' && state !== 'paused' && state !== 'completed') {
    return;
  }
  player.stop().catch((err: Error) => {
    emitSlotEvent(id, slot, { event: 'onError', message: 'stop failed: ' + (err.message ?? String(err)) });
  });
}

// ===== seekTo =====
function handleSeekTo(id: string, position: number, owner?: number, seq?: number): void {
  const slot = slotOf(id, owner, seq);
  if (slot == null || slot.player == null) {
    console.warn('[MediaBridge] seekTo: slot is null, id=' + id + ' owner=' + String(owner) + ' seq=' + String(seq));
    return;
  }
  slot.player.seek(position);
}

// ===== setSpeed (倍速, 浮点 → PlaybackSpeed 枚举档位) =====
function handleSetSpeed(id: string, speed: number, owner?: number, seq?: number): void {
  const slot = slotOf(id, owner, seq);
  if (slot == null || slot.player == null) {
    console.warn('[MediaBridge] setSpeed: slot is null, id=' + id + ' owner=' + String(owner) + ' seq=' + String(seq));
    return;
  }
  slot.player.setSpeed(mapSpeed(speed));
}

function handleSetVolume(id: string, volume: number, owner?: number, seq?: number): void {
  const slot = slotOf(id, owner, seq);
  if (slot == null || slot.player == null) {
    console.warn('[MediaBridge] setVolume: slot is null, id=' + id + ' owner=' + String(owner) + ' seq=' + String(seq));
    return;
  }
  // 0..1 归一后夹住: Kotlin 侧手势给的就是 0..1, 越界会被 AVPlayer 拒报错
  const v = Math.min(Math.max(volume, 0), 1);
  try {
    slot.player.setVolume(v);
  } catch (err) {
    console.warn('[MediaBridge] setVolume failed: ' + String(err));
  }
}

// 浮点倍速 → 最近支持档位
function mapSpeed(rate: number): media.PlaybackSpeed {
  if (rate <= 0.875) return media.PlaybackSpeed.SPEED_FORWARD_0_75_X;
  if (rate <= 1.125) return media.PlaybackSpeed.SPEED_FORWARD_1_00_X;
  if (rate <= 1.5) return media.PlaybackSpeed.SPEED_FORWARD_1_25_X;
  if (rate <= 1.875) return media.PlaybackSpeed.SPEED_FORWARD_1_75_X;
  return media.PlaybackSpeed.SPEED_FORWARD_2_00_X;
}

// ===== release =====
function handleRelease(id: string, owner?: number, seq?: number): void {
  // 音频 release: 保留同一退休 Promise 在 Map 中给后继 setSource 当前驱,
  // release 完成才 identity-guard 摘 Map; 带 seq 时不一致绝不碰继任槽, 无 seq 也不提前截断。
  if (id === PLAYER_ID_AUDIO_BOOK) {
    const slot = players.get(id);
    if (slot == null) {
      return;
    }
    if (seq != undefined && slot.seq !== seq) {
      return;
    }
    const retirement = retireSlot(slot);
    retirement.then(() => {
      if (players.get(id) === slot) {
        players.delete(id);
      }
    }).catch((err: Error) => {
      console.error('[MediaBridge] release retire slot error: ' + (err.message ?? String(err)));
    });
    return;
  }
  if (id === PLAYER_ID_VIDEO && owner != undefined) {
    // 旧 owner release 只停自己/本 owner 小窗, 不清新 owner 的槽与缩放
    stopVideoPipOfOwner(owner);
    if (isCurrentVideoOwner(owner)) {
      handleSetVideoZoom({ action: 'setVideoZoom' }, true);
      retireVideoOwner(owner);
    }
  }
  releasePlayer(id, owner, seq).catch((err: Error) => {
    console.error('[MediaBridge] release failed: ' + (err.message ?? String(err)));
  });
}

// ===== 视频画中画 =====

/**
 * 回送一条画中画生命周期事件 (统一平台事件通道, 控制器注销媒体监听后仍能送达结算)。
 * 归属按 owner+本面真实 surfaceId; 面还未登记时的拒绝只带 owner (Kotlin 在飞绑定自归属)。
 */
function emitVideoPipState(
  owner: number, surface: VideoSurfaceRecord | undefined, isPip: boolean, terminal: boolean, message?: string
): void {
  const payload: VideoPipStateEvent = {
    type: 'videoPipState', owner: owner, isPip: isPip, terminal: terminal
  };
  if (surface != undefined) {
    payload.surfaceId = surface.surfaceId;
  }
  if (message != undefined) {
    payload.message = message;
  }
  emitPlatformEvent(payload);
}

/**
 * 拉起 videoBook 的画中画小窗 (PiPWindow, 模板 VIDEO_PLAY)。
 *
 * 进入绑定直接挂在本实际面记录上 (不再按请求编号建全局表):
 * - 任何 create/start await 前先挂上本面, create 期 release/换面仍能归属本面;
 * - 面按 owner 取真实面, 本面复用自己的 native PiPController (面卸载不迟入缓存);
 * - 复用同一 native controller 前先 off 再挂本次闭包, 旧排队闭包回旧绑定且按本面身份自动丢弃;
 * - create/start 拒绝按本面失败回送; 页面已释放的请求在 start 兑现后只 stop 自己的 controller 一次。
 *
 * @param owner 逻辑播放面 owner (真实面记录与本面 PiPController 归属)
 */
async function startVideoPip(owner: number): Promise<void> {
  const context = abilityContext;
  if (context == undefined) {
    emitVideoPipState(owner, undefined, false, true, '画中画不可用: 视频画面未就绪');
    return;
  }
  const surface = videoSurfaces.get(owner);
  if (surface == undefined) {
    emitVideoPipState(owner, undefined, false, true, '画中画不可用: 视频画面未就绪');
    return;
  }
  // 任何 create/start await 前先挂到本实际面: release 在 create 期间也能看到并标记本面
  const record: VideoPipRecord = {
    owner: owner,
    surface: surface,
    startSettled: false,
    windowStarted: false,
    releaseRequested: false,
    stopRequested: false,
  };
  surface.pipRecord = record;
  if (!acceptVideoOwner(owner)) {
    cancelVideoPipRecord(record);
    return;
  }

  let controller = surface.pipController;
  if (controller == null) {
    let created: PiPWindow.PiPController;
    try {
      created = await PiPWindow.create({
        context: context,
        componentController: surface.controller,
        templateType: PiPWindow.PiPTemplateType.VIDEO_PLAY,
      });
    } catch (e) {
      // 本面已被新绑定/释放收走: 不再重复失败
      if (surface.pipRecord !== record) {
        return;
      }
      const err = e as Error;
      console.error('[MediaBridge] videoPip create failed: ' + (err.message ?? String(e)));
      record.startSettled = true;
      emitVideoPipState(record.owner, surface, false, true,
        '画中画启动失败: ' + (err.message ?? String(e)));
      surface.pipRecord = null;
      return;
    }
    controller = created;
    // 只有本请求捕获的真实面仍挂载时才登记复用; 旧面卸载后迟到结果不得重新入缓存
    if (videoSurfaces.get(owner) === surface) {
      surface.pipController = controller;
    }
  }

  if (surface.pipRecord !== record) {
    return;
  }
  const nativeController = controller;
  // create 期间释放/换面/owner 退休或被更大 owner 取代: 不再发 start, 本面从未创建系统窗
  if (videoSurfaces.get(owner) !== surface || !isCurrentVideoOwner(owner) ||
    record.releaseRequested) {
    cancelVideoPipRecord(record);
    return;
  }

  // 复用同一 nativeController 时先摘旧闭包再挂本次闭包 (旧 SDK 排队闭包仍捕获旧绑定)
  nativeController.off('stateChange');
  nativeController.off('controlPanelActionEvent');
  nativeController.on('stateChange', (state: PiPWindow.PiPState, reason: string) => {
    handleVideoPipState(record, state, reason);
  });
  nativeController.on('controlPanelActionEvent', (event: PiPWindow.PiPActionEventType, status?: number) => {
    if (event !== 'playbackStateChanged') {
      return;
    }
    // 控制条只驱本绑定确认在窗的 owner 当前槽 (不冻结进入时 seq, 不控制别 owner)
    if (actualVideoPipWindow !== record) {
      return;
    }
    const slot = players.get(PLAYER_ID_VIDEO);
    if (slot == null || slot.owner !== record.owner || slot.player == null) {
      return;
    }
    if (status === 0) {
      handlePause(PLAYER_ID_VIDEO, record.owner, slot.seq);
    } else {
      handlePlay(PLAYER_ID_VIDEO, record.owner, slot.seq);
    }
  });
  try {
    await nativeController.startPiP();
  } catch (e) {
    const err = e as Error;
    console.error('[MediaBridge] videoPip start failed: owner=' + owner + ' ' + (err.message ?? String(e)));
    // 真实终态已收走本绑定/本面换了新绑定时不再重复失败
    if (surface.pipRecord !== record) {
      return;
    }
    if (!record.startSettled) {
      record.startSettled = true;
      if (actualVideoPipWindow === record) {
        actualVideoPipWindow = null;
      }
      emitVideoPipState(record.owner, surface, false, true,
        '画中画启动失败: ' + (err.message ?? String(e)));
      surface.pipRecord = null;
    }
    return;
  }
  if (surface.pipRecord !== record) {
    return;
  }
  record.startSettled = true;
  markVideoPipStarted(record);
  if (record.releaseRequested) {
    stopVideoPipRecord(record);
  }
}

/** 未发 start 的绑定取消: 从未创建系统窗, 以 isPip=false、terminal=true、无错误提示终结本面绑定; 不清其它在窗绑定。 */
function cancelVideoPipRecord(record: VideoPipRecord): void {
  if (record.surface.pipRecord !== record) {
    return;
  }
  record.surface.pipRecord = null;
  emitVideoPipState(record.owner, record.surface, false, true);
}

/** 真实 STARTED/start 兑现才记实际在窗; 本面绑定被新绑定取代后的旧事件不再抢窗。 */
function markVideoPipStarted(record: VideoPipRecord): void {
  if (record.surface.pipRecord !== record) {
    return;
  }
  actualVideoPipWindow = record;
  if (!record.windowStarted) {
    record.windowStarted = true;
    emitVideoPipState(record.owner, record.surface, true, false);
  }
}

/** 本面的 native 小窗状态 (闭包捕获本次绑定; 只对仍是本面当前绑定的事件生效)。 */
function handleVideoPipState(record: VideoPipRecord, state: PiPWindow.PiPState, reason: string): void {
  if (record.surface.pipRecord !== record) {
    return;
  }
  console.info('[MediaBridge] videoPip stateChange: owner=' + record.owner
    + ' surfaceId=' + record.surface.surfaceId + ' state=' + state + ' reason=' + reason);
  if (state === PiPWindow.PiPState.ABOUT_TO_START) {
    // 请求期不宣布实际在窗; 进入事实只由 STARTED / start 真实兑现确认
    return;
  }
  if (state === PiPWindow.PiPState.STARTED) {
    markVideoPipStarted(record);
    return;
  }
  if (state === PiPWindow.PiPState.ABOUT_TO_STOP || state === PiPWindow.PiPState.ABOUT_TO_RESTORE) {
    // 非终态: 不预清实际在窗事实, 保持到真实 STOPPED
    return;
  }
  if (state === PiPWindow.PiPState.STOPPED) {
    record.surface.pipRecord = null;
    if (actualVideoPipWindow === record) {
      actualVideoPipWindow = null;
    }
    emitVideoPipState(record.owner, record.surface, false, true);
    return;
  }
  if (state === PiPWindow.PiPState.ERROR) {
    // start 未落定: 真实 start 拒绝由 catch 报唯一失败结果, 此处不宣告关闭
    if (!record.startSettled) {
      return;
    }
    // 已在窗/停止拒绝: 只提示非终态错误, 实际窗事实与绑定保留到真正 STOPPED
    emitVideoPipState(record.owner, record.surface, record.windowStarted, false,
      '画中画异常: ' + reason);
  }
}

/** 停本绑定的 native 小窗一次 (重复调用只发一次; 绑定由真实 STOPPED/失败收尾)。 */
function stopVideoPipRecord(record: VideoPipRecord): void {
  if (record.stopRequested) {
    return;
  }
  const controller = record.surface.pipController;
  if (controller == null) {
    return;
  }
  record.stopRequested = true;
  controller.stopPiP().catch((err: Error) => {
    if (record.surface.pipRecord !== record) {
      return;
    }
    // 停止拒绝按本窗非终态错误提示: 不删绑定、不伪结算、保持实际窗事实
    emitVideoPipState(record.owner, record.surface, record.windowStarted, false,
      '画中画停止失败: ' + (err.message ?? String(err)));
  });
}

/**
 * 停某逻辑 owner 实际绑定的在飞/在窗实例:
 * 已在窗/已兑现的立即停自己; 仍在飞 start 的只标记释放, 等 start 真实结果后由 start 收口。
 * 只处理本 owner 自己的绑定, 不停新 owner、不重建播放服务。
 */
function stopVideoPipOfOwner(owner: number): void {
  // 面记录可能已被真实卸载摘掉: 在窗绑定仍在 actualVideoPipWindow 上, 可归本 owner 直接取
  const actual = actualVideoPipWindow;
  const record = (actual != null && actual.owner === owner)
    ? actual
    : (videoSurfaces.get(owner)?.pipRecord ?? null);
  if (record == null) {
    return;
  }
  record.releaseRequested = true;
  // start 仍在飞时不能伪撤销: 等本次 start 真实结果后由 start 收口停自己的 controller
  if (record.startSettled) {
    stopVideoPipRecord(record);
  }
}

// ===== 音频设备变化与音频焦点事件源 =====

/**
 * `audio.InterruptHint` → Kotlin 侧四档焦点事件串 (与 Android AUDIOFOCUS_* 对应表同上)。
 *
 * 对应关系取自 OpenHarmony 官方《音频焦点》文档对每个 hint 的语义措辞 (逐档对 Android
 * `AudioManager.OnAudioFocusChangeListener` 的档位):
 * - RESUME/UNDUCK: "音频流可恢复播放…恢复正常音量" → AUDIOFOCUS_GAIN (`gain`);
 * - PAUSE: "音频暂停, **暂时**失去音频焦点。后续待焦点可用时, 会再收到 INTERRUPT_HINT_RESUME"
 *   → AUDIOFOCUS_LOSS_TRANSIENT (`lossTransient`);
 * - STOP: "音频停止, **彻底**失去音频焦点" → AUDIOFOCUS_LOSS (`loss`) ——
 *   即 "暂停并放弃焦点" (AudioFocusHandler 的 Loss 分支: onPause(abandonFocus = true));
 *   这一档早先被当成"Android 侧无对应档"漏掉, 结果是"另一个应用永久抢走焦点"在鸿蒙上
 *   只被当成临时暂停 (之后还会 auto-resume);
 * - DUCK: "降低音量播放" → AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK (`lossTransientCanDuck`)。
 *
 * 返回 null = 该档在 Android 侧无对应语义, 不派发 (不得硬安到某个档上):
 * NONE (无提示) 与 MUTE/UNMUTE (API 20 的"静音/取消静音该流", Android 的音频焦点没有这一档)。
 */
function mapInterruptHint(hint: audio.InterruptHint): string | null {
  switch (hint) {
    // 系统让出焦点: 对应 AUDIOFOCUS_GAIN (短暂丢失后的恢复)
    case audio.InterruptHint.INTERRUPT_HINT_RESUME:
    case audio.InterruptHint.INTERRUPT_HINT_UNDUCK:
      return 'gain';
    // 停止: 彻底失去焦点 → AUDIOFOCUS_LOSS (永久丢失, 暂停并放弃焦点)
    case audio.InterruptHint.INTERRUPT_HINT_STOP:
      return 'loss';
    // 暂停但不丢焦点: 对应 AUDIOFOCUS_LOSS_TRANSIENT
    case audio.InterruptHint.INTERRUPT_HINT_PAUSE:
      return 'lossTransient';
    // 仅压低音量: 对应 AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
    case audio.InterruptHint.INTERRUPT_HINT_DUCK:
      return 'lossTransientCanDuck';
    default:
      // NONE / MUTE / UNMUTE: Android 音频焦点无对应档, 不派发
      return null;
  }
}

/**
 * 安装音频设备变化监听 (拔耳机 / 蓝牙音频设备断开 → 暂停当前出声的一方)。
 *
 * 对照 Android `ACTION_AUDIO_BECOMING_NOISY` 与 iOS
 * `AVAudioSessionRouteChangeReasonOldDeviceUnavailable`。
 *
 * # 为何只看"输出设备减少"
 * `DeviceChangeAction` 只给 `type` (CONNECT/DISCONNECT) 与当前设备列表, 没有"哪个设备刚掉"。
 * 而拔耳机与插耳机都走 DISCONNECT (切换输出设备时旧设备也是 DISCONNECT), 故不能只看
 * type —— 那会把"插上耳机"也当成断开。判据用"断开后输出侧还剩什么":
 * 只剩听筒/扬声器这类内置扬声器即视为音频离开了外接设备 (蓝牙断开后系统会回扬声器),
 * 还有其它外接输出 (如音箱) 则不动。
 *
 * # 已知覆盖缺口 (如实报告)
 * 系统 TTS (`@kit.CoreSpeechKit` textToSpeech) 不走 AVPlayer, 不经本文件的播放器事件;
 * 但设备断开是全局音频路由事件, 与播放器无关, 所以本监听对系统 TTS 也生效。
 * 反之 `audioInterrupt` 挂在 AVPlayer 上, 只覆盖有声书/HttpTTS/视频书。
 */
async function installAudioRoutingMonitor(): Promise<void> {
  if (routingMonitorInstalled) {
    return;
  }
  routingMonitorInstalled = true;
  try {
    const manager = audio.getAudioManager().getRoutingManager();
    // 带 DeviceFlag 的重载 (仅监听输入/输出设备变化): 不带 flag 的旧重载 d.ts 标 deprecated
    manager.on('deviceChange', audio.DeviceFlag.OUTPUT_DEVICES_FLAG,
      (action: audio.DeviceChangeAction) => {
      if (action.type !== audio.DeviceChangeType.DISCONNECT) {
        return;
      }
      const hasExternalOutput: boolean = action.deviceDescriptors
        .some((d: Readonly<audio.AudioDeviceDescriptor>) =>
          d.deviceRole === audio.DeviceRole.OUTPUT_DEVICE &&
          d.deviceType !== audio.DeviceType.EARPIECE &&
          d.deviceType !== audio.DeviceType.SPEAKER);
      if (hasExternalOutput) {
        return;
      }
      const payload: AudioDeviceChangeEvent = { type: 'audioDeviceChange', disconnected: true };
      emitPlatformEvent(payload);
    });
    console.info('[MediaBridge] audio deviceChange listener installed');
  } catch (e) {
    console.error('[MediaBridge] install audio deviceChange failed: ' + JSON.stringify(e));
  }
}

/** 释放设备变化监听 (应用退出; 幂等)。 */
function removeAudioRoutingMonitor(): void {
  if (!routingMonitorInstalled) {
    return;
  }
  routingMonitorInstalled = false;
  try {
    audio.getAudioManager().getRoutingManager()
      // off 只有 (type, callback?) 一个重载 (SDK: off(type: 'deviceChange', callback?: ...)),
      // 不接受 on 那个 deviceFlag 参数。
      .off('deviceChange');
  } catch (e) {
    console.error('[MediaBridge] remove audio deviceChange failed: ' + JSON.stringify(e));
  }
}

// ===== AVPlayer 事件注册 =====
/**
 * 注册事件回调。视频回调带本次装源槽身份: 槽已被同 id 的下一次装源/释放取代时, 旧实例的
 * 晚到回调一律丢弃 (不写新槽状态、不回送旧结果)。
 */
function registerPlayerEvents(id: string, player: media.AVPlayer, slot: PlayerSlot): void {
  const isCurrent = (): boolean => isCurrentSlot(id, slot);
  // 音频打断 (系统/其它应用抢焦点) → 统一平台事件通道, Kotlin 侧落在 SystemMediaControl
  // 的四档状态机上。只对有声书与 HttpTTS 两个音频实例有意义; 语义映射逐档对齐 Android
  // AudioManager.AUDIOFOCUS_* (RESUME→gain / STOP→loss / PAUSE→lossTransient / DUCK→canDuck /
  // UNDUCK→gain), 四档齐; NONE/MUTE/UNMUTE 无 Android 对应档, 不派发 (不静默降级成别的档)。
  if (id === PLAYER_ID_AUDIO_BOOK || id === PLAYER_ID_HTTP_TTS) {
    player.on('audioInterrupt', (info: audio.InterruptEvent) => {
      const change: string | null = mapInterruptHint(info.hintType);
      if (change == null) {
        console.info('[MediaBridge] audioInterrupt 未映射: id=' + id + ' hint=' + info.hintType);
        return;
      }
      const payload: AudioFocusChangeEvent = { type: 'audioFocusChange', change: change };
      emitPlatformEvent(payload);
    });
  }

  // 音频最大电平值定时上报 (API 13+) → 发 onAmplitude, Kotlin 侧据此驱动歌词辉光
  // 只有音频书实例消费该事件; 低版本系统没有该事件, 订阅会抛错, 记一次日志即放弃 (不影响发声)
  if (id === PLAYER_ID_AUDIO_BOOK) {
    try {
      player.on('amplitudeUpdate', (value: Array<number>) => {
        emitEvent(id, { event: 'onAmplitude', amplitude: value });
      });
    } catch (e) {
      console.warn('[MediaBridge] amplitudeUpdate 订阅失败(系统版本过低): ' + JSON.stringify(e));
    }
  }

  // 状态变化 → 转换为 Kotlin 侧事件
  player.on('stateChange', (state: string, reason: media.StateChangeReason) => {
    if (!isCurrent()) return;
    console.info('[MediaBridge] stateChange: id=' + id + ' state=' + state + ' reason=' + reason);
    switch (state) {
      case 'initialized':
        // 来源已进入 initialized: 走同一道 prepare 门 (先面后 prepare, 缺面等真实 onLoad)
        maybePrepare(id, slot, player);
        break;
      case 'prepared':
        // 准备就绪 → 发 onReady (Kotlin 侧据此触发段落推进)
        emitSlotEvent(id, slot, { event: 'onReady' });
        break;
      case 'playing':
        emitSlotEvent(id, slot, { event: 'onPlaying' });
        break;
      case 'paused':
        emitSlotEvent(id, slot, { event: 'onPaused' });
        break;
      case 'completed':
        // 播放结束 → 发 onEndOfMedia (Kotlin 侧据此推进到下一段)
        emitSlotEvent(id, slot, { event: 'onEndOfMedia' });
        break;
      case 'error':
        emitSlotEvent(id, slot, {
          event: 'onError',
          message: 'AVPlayer entered error state, reason=' + reason,
        });
        break;
      default:
        // idle / initialized / stopped / released 等状态不转发
        break;
    }
  });

  // 错误事件 → 发 onError
  player.on('error', (err: Error) => {
    if (!isCurrent()) return;
    emitSlotEvent(id, slot, { event: 'onError', message: err.message ?? String(err) });
  });

  // 时长更新 → 发 onDuration (供 Kotlin 缓存 duration getter)
  player.on('durationUpdate', (duration: number) => {
    if (!isCurrent()) return;
    emitSlotEvent(id, slot, { event: 'onDuration', duration: duration });
  });

  // 解码分辨率变化 (装载完成 / 切清晰度) → 发 onVideoSizeChange
  // 画面缩放的平移边界取它 (与 Kotlin 手势层同一口径), 缺失时按铺满容器兜底
  // 回调实参是两个 number (SDK d.ts: OnVideoSizeChangeHandler = (width, height) => void)
  player.on('videoSizeChange', (width: number, height: number) => {
    if (!isCurrent()) return;
    emitSlotEvent(id, slot, { event: 'onVideoSizeChange', width: width, height: height });
  });

  // 播放位置更新 → 发 onPosition (供 Kotlin 缓存 currentPosition getter)
  player.on('timeUpdate', (time: number) => {
    if (!isCurrent()) return;
    emitSlotEvent(id, slot, { event: 'onPosition', position: time });
  });

  // 缓冲更新 → 发 onBufferingUpdate
  // 回调签名为 (infoType, value): BufferingInfoType 是枚举, 百分比在 value 中,
  // BUFFERING_PERCENT 档携带 0-100 百分比; BUFFERING_START/END 是起止标记, 显式映射
  // 为 0/100, 避免 Kotlin 侧停在上一轮的旧百分比 (转圈常亮/常灭)
  // CACHED_DURATION 档携带已缓存时长 ms, 单独走 cachedDuration 字段 (进度条缓冲层用:
  // 百分比是"起播缓冲进度", 缓冲完成后恒 100, 折算成时长就是一条永远铺满的假缓冲条)
  player.on('bufferingUpdate', (infoType: media.BufferingInfoType, value: number) => {
    if (!isCurrent()) return;
    if (infoType === media.BufferingInfoType.BUFFERING_PERCENT) {
      emitSlotEvent(id, slot, { event: 'onBufferingUpdate', percent: value });
    } else if (infoType === media.BufferingInfoType.BUFFERING_START) {
      emitSlotEvent(id, slot, { event: 'onBufferingUpdate', percent: 0 });
    } else if (infoType === media.BufferingInfoType.BUFFERING_END) {
      emitSlotEvent(id, slot, { event: 'onBufferingUpdate', percent: 100 });
    } else if (infoType === media.BufferingInfoType.CACHED_DURATION) {
      emitSlotEvent(id, slot, { event: 'onCachedDuration', cachedDuration: value });
    }
  });
}

// ===== 视频画面缩放 (Kotlin → ArkTS) =====

/**
 * XComponent 是原生 surface 混排节点, Compose 的图层变换作用不到它 —— 画面缩放只能在
 * ArkTS 侧做。Kotlin 侧把缩放状态经 media 命令通道推来 (与 VideoZoom 同口径: scale 倍数,
 * pan 为本轴可平移范围的比例 -1..1), 这里写进 AppStorage; Index.ets 的 LegadoVideoSurface
 * 组件用 @StorageLink 订阅后施加到 XComponent。
 */
export const VIDEO_ZOOM_SCALE_KEY: string = 'legadoVideoZoomScale';
export const VIDEO_ZOOM_PAN_X_KEY: string = 'legadoVideoZoomPanX';
export const VIDEO_ZOOM_PAN_Y_KEY: string = 'legadoVideoZoomPanY';

function handleSetVideoZoom(cmd: MediaCommand, force: boolean = false): void {
  // 缩放属于逻辑 owner 的真实面: 只由最高且活跃 owner 施加 (同页换源不清 zoom)
  if (!force && !isCurrentVideoOwner(cmd.owner)) {
    return;
  }
  AppStorage.setOrCreate(VIDEO_ZOOM_SCALE_KEY, cmd.scale ?? 1);
  AppStorage.setOrCreate(VIDEO_ZOOM_PAN_X_KEY, cmd.panX ?? 0);
  AppStorage.setOrCreate(VIDEO_ZOOM_PAN_Y_KEY, cmd.panY ?? 0);
}

/** 视频解码分辨率 (px); 未装载 / 未就绪时返回 0 (调用方按铺满容器兜底)。 */
export function getVideoPixelSize(owner?: number): Size2D {
  const slot = players.get(PLAYER_ID_VIDEO);
  if (slot == null || owner == undefined || slot.owner !== owner || slot.player == null) {
    return { width: 0, height: 0 };
  }
  return { width: slot.player.width, height: slot.player.height };
}

// ===== 内部工具函数 =====

// ===== 装源槽的换代 (同一 playerId 换源不交错) =====

/** 视频装源槽发布前的 owner/seq 门禁: 旧 owner 不接管; 同 owner 不新于当前真实槽的 seq 不重占。 */
function refuseVideoSource(owner: number, seq: number): boolean {
  if (!acceptVideoOwner(owner)) {
    return true;
  }
  const current = players.get(PLAYER_ID_VIDEO);
  if (current != null && current.owner === owner && seq <= current.seq) {
    return true;
  }
  return false;
}

/**
 * 发布新装源槽 (同步, 在任何 await 之前): Map 立即指向本次新槽, 旧槽从此只能自己收尾。
 * 前驱的完整退休 Promise 记入本槽, 创建播放器前必须先等它 (含前驱正在等的更早退休)。
 */
function beginLoad(id: string, owner: number, seq: number): PlayerSlot {
  const slot = new PlayerSlot();
  slot.owner = owner;
  slot.seq = seq;
  const previous = players.get(id);
  slot.predecessorRetired = previous == null ? Promise.resolve() : retireSlot(previous);
  players.set(id, slot);
  return slot;
}

/** 槽仍是该 id 的当前槽 (被同一 id 的下一次装源/释放取代后为 false)。 */
function isCurrentSlot(id: string, slot: PlayerSlot): boolean {
  // 已发起退休的槽即使还留在 Map 里等 release, 也不再是当前槽: 旧 setup 不得继续 prepare。
  return players.get(id) === slot && slot.retired == null;
}

/**
 * 命令目标槽: 带 owner (视频) 时必须同时是本次实际装源 seq 的槽 —— 新 owner 接管或同面换源后,
 * 旧 owner/旧 seq 的命令不碰继任槽; 不带 owner (音频/旧协议) 保持按 id 取槽。
 */
function slotOf(id: string, owner?: number, seq?: number): PlayerSlot | null {
  const slot = players.get(id);
  if (slot == null || slot.retired != null) {
    return null;
  }
  if (owner == undefined) {
    return slot;
  }
  if (slot.owner !== owner) {
    return null;
  }
  if (id === PLAYER_ID_VIDEO && (seq == undefined || slot.seq !== seq)) {
    return null;
  }
  return slot;
}

/** 创建本槽实例: Promise 先同步登记到本槽, 兑现实例先归本槽, 其它 await 者才看得到。 */
function startPlayerCreate(slot: PlayerSlot): Promise<media.AVPlayer> {
  try {
    const promise = media.createAVPlayer().then((player: media.AVPlayer) => {
      slot.player = player;
      return player;
    });
    slot.playerPromise = promise;
    return promise;
  } catch (e) {
    const promise: Promise<media.AVPlayer> = Promise.reject(e as Error);
    slot.playerPromise = promise;
    return promise;
  }
}

/**
 * 退休一个槽: 等本槽装源流程落定 → 等本槽实例 release 兑现 → 取并关本槽自己的 fd 一次。
 * 重复调用返回同一份退休 Promise; 不动 Map, 不影响接替的新槽。
 */
async function retireSlotBody(slot: PlayerSlot): Promise<void> {
  await slot.setupSettled;
  const player = slot.player;
  slot.player = null;
  if (player != null) {
    try {
      await player.release();
    } catch (e) {
      console.error('[MediaBridge] release AVPlayer error: ' + (e as Error).message);
    }
  }
  const fd = slot.fd;
  slot.fd = null;
  if (fd != null) {
    try {
      fs.closeSync(fd);
    } catch (e) {
      console.error('[MediaBridge] close fd error: ' + (e as Error).message);
    }
  }
}

function retireSlot(slot: PlayerSlot): Promise<void> {
  if (slot.retired != null) return slot.retired;
  const retired = retireSlotBody(slot);
  slot.retired = retired;
  return retired;
}

/**
 * 音频 stop 的退休: 同一份 Promise 先等 setup 落定、按原状态白名单 stop, 再走
 * [retireSlotBody] release/fd。登记到 slot.retired 后, 紧随的 beginLoad 仍能用
 * [retireSlot] 拿到同一份前驱退休 Promise。
 */
function retireAudioSlot(id: string, slot: PlayerSlot): Promise<void> {
  if (slot.retired != null) return slot.retired;
  const retired = retireAudioSlotBody(id, slot);
  slot.retired = retired;
  return retired;
}

async function retireAudioSlotBody(id: string, slot: PlayerSlot): Promise<void> {
  await slot.setupSettled;
  const player = slot.player;
  const state = player == null ? '' : player.state;
  if (player != null &&
    (state === 'prepared' || state === 'playing' || state === 'paused' || state === 'completed')) {
    try {
      await player.stop();
    } catch (err) {
      emitSlotEvent(id, slot, {
        event: 'onError',
        message: 'stop failed: ' + ((err as Error).message ?? String(err)),
      });
    }
  }
  await retireSlotBody(slot);
}

/** 当前槽失败: 先摘掉 Map 指针 (仅当仍指向它), 再退休本槽。 */
async function failSlot(id: string, slot: PlayerSlot): Promise<void> {
  if (slot.retired != null) {
    // 音频 stop 已把同一份退休 Promise 留在 Map 中给后继 setSource 当前驱;
    // 失败链必须先等它 release, 再 identity-check 摘 Map, 不能提前截断前驱链。
    await retireSlot(slot);
    if (players.get(id) === slot) {
      players.delete(id);
    }
    return;
  }
  if (players.get(id) === slot) {
    players.delete(id);
  }
  await retireSlot(slot);
}

/**
 * 首绑画面: 面已 onLoad 且在 initialized 时先设 surfaceId 再 prepare;
 * 面后到时若已首设过, 在 SDK 允许的后续状态重设 (不重 prepare)。
 */
function bindVideoSurfaceOnLoad(slot: PlayerSlot, player: media.AVPlayer, surfaceId: string): void {
  if (!slot.surfaceBound && player.state !== 'initialized') {
    console.warn('[MediaBridge] video surface not bound: state=' + player.state
      + ' (首绑只在 initialized, 等下一次装源的真实 initialized)');
    return;
  }
  applySurfaceId(slot, player, surfaceId, slot.surfaceBound ? 're-set' : 'initialized');
  maybePrepare(PLAYER_ID_VIDEO, slot, player);
}

/**
 * 启动 prepare 的唯一门 (视频: 实际槽仍 current + initialized + 面已 onLoad 且首设成功; 先 surface 再 prepare)。
 * 缺条件时等真实事件 (来源设完 / stateChange('initialized') / surface onLoad), 不预先 prepare。
 */
function maybePrepare(id: string, slot: PlayerSlot, player: media.AVPlayer): void {
  if (slot.prepareStarted) return;
  if (!isCurrentSlot(id, slot) || slot.player !== player) return;
  if (id === PLAYER_ID_VIDEO) {
    if (player.state !== 'initialized') return;
    const surface = videoSurfaces.get(slot.owner);
    if (surface == null) return;
    if (!slot.surfaceBound) applySurfaceId(slot, player, surface.surfaceId, 'initialized');
    if (!slot.surfaceBound) return;
  }
  slot.prepareStarted = true;
  const handlePrepareError = (err: Error): void => {
    if (!isCurrentSlot(id, slot)) return;
    emitSlotEvent(id, slot, {
      event: 'onError',
      message: 'prepare failed: ' + (err.message ?? String(err)),
    });
    failSlot(id, slot).catch((e: Error) => {
      console.error('[MediaBridge] prepare 失败后释放失败: ' + (e.message ?? String(e)));
    });
  };
  try {
    const preparePromise = player.prepare();
    slot.preparePromise = preparePromise;
    preparePromise.catch(handlePrepareError);
  } catch (e) {
    handlePrepareError(e as Error);
  }
}

/**
 * 释放指定 playerId 的 AVPlayer 并关闭文件 fd (同步摘 Map, 在飞装源链随后自行放弃)。
 *
 * 视频带 owner/seq: 只退休本 owner 且仍是本面最后一次实际装源的那个槽;
 * 旧 owner 的释放不删新 owner 的槽, 也不拿已递增的空源序号指错槽。
 */
async function releasePlayer(id: string, owner?: number, seq?: number): Promise<void> {
  const slot = players.get(id);
  if (slot == null) {
    return;
  }
  if (owner != undefined && slot.owner !== owner) {
    return;
  }
  if (owner != undefined && seq != undefined && slot.seq !== seq) {
    return;
  }
  players.delete(id);
  await retireSlot(slot);
}

/** 按本次捕获的槽身份回送事件 (seq + 视频 owner; 不在 async 返回后另贴当前身份)。 */
function emitSlotEvent(id: string, slot: PlayerSlot, event: MediaEventPayload): void {
  event.seq = slot.seq;
  if (id === PLAYER_ID_VIDEO) {
    event.owner = slot.owner;
  }
  emitEvent(id, event);
}

/** 发送事件到 Kotlin (通过 EntryAbility 注入的 legado.mediaEvent 回调) + 本地 UI 监听器 */
function emitEvent(id: string, event: MediaEventPayload): void {
  event.playerId = id;
  const json = JSON.stringify(event);
  if (eventCallback != null) {
    eventCallback(json);
  } else {
    console.warn('[MediaBridge] eventCallback not set, event=' + event.event);
  }
  // 并行推送给本地 UI 监听器 (AudioPlay 页面据此更新进度/状态)
  for (let i = 0; i < localListeners.length; i++) {
    const entry = localListeners[i];
    if (entry.playerId != null && entry.playerId !== id) {
      continue;
    }
    try {
      entry.listener(json);
    } catch (e) {
      console.error('[MediaBridge] local listener error: ' + (e as Error).message);
    }
  }
}

// ===== AVSession (系统播控中心与锁屏卡片) & 后台长时任务 =====

/**
 * 获取或创建 AVSession。
 *
 * 同一应用只允许一个会话, 而命令是 fire-and-forget 的 (状态变化 + 变速可以连着来两条),
 * 故把创建中的 Promise 存下来复用, 避免并发建出第二个会话。
 */
async function ensureAvSession(): Promise<avSession.AVSession | undefined> {
  if (currentAvSession != undefined) {
    return currentAvSession;
  }
  if (avSessionPending != undefined) {
    return avSessionPending;
  }
  if (abilityContext == undefined) {
    console.warn('[MediaBridge] ensureAvSession: abilityContext is undefined');
    return undefined;
  }
  avSessionPending = createAvSession();
  try {
    return await avSessionPending;
  } finally {
    avSessionPending = undefined;
  }
}

async function createAvSession(): Promise<avSession.AVSession | undefined> {
  const context = abilityContext;
  if (context == undefined) {
    return undefined;
  }
  try {
    const session = await avSession.createAVSession(context, 'LegadoAudioSession', 'audio');
    registerAvSessionCallbacks(session);
    // 点击播控卡片拉起应用并直达音频页 (对照 app 端音频通知的 contentIntent:
    // 那里 putExtra("route", "audio_play"), 这里走同一条 route: 前缀约定)
    try {
      await session.setLaunchAbility(await buildLaunchWantAgent(context, AUDIO_PLAY_ROUTE));
    } catch (e) {
      console.error('[MediaBridge] setLaunchAbility failed: ' + (e as Error).message);
    }
    await session.activate();
    currentAvSession = session;
    console.info('[MediaBridge] AVSession created and activated');
    return session;
  } catch (e) {
    console.error('[MediaBridge] createAVSession failed: ' + (e as Error).message);
    return undefined;
  }
}

/**
 * 拉起本 Ability 的 WantAgent (播控卡片点击 / 长时任务 / 通知点击 / 通知按钮共用)。
 *
 * 本函数导出于本模块: EntryAbility 的通知回调需要它给 NotificationRequest.wantAgent
 * 挂跳转目标 (对照 app 端通知的 contentIntent)、给 actionButtons 每项挂 wantAgent
 * (对照 app 端通知的 addAction), 与播控卡片/长时任务共用同一份构建逻辑。
 *
 * @param uri 非空时写进 Want.uri。播控卡片传 `route:audio_play` —— 与 app 端音频通知
 *   contentIntent 的 route extra 同一个串, 点击后由 EntryAbility.handleDeepLink 走
 *   `legado.handleLaunchRequest` → `OhosLaunchRequests.parse` 解回 `NavigateTo("audio_play")`
 *   (不需要新增任何协议); 长时任务不传 (保活拉起不应改变用户当前页面)。
 * @param parameters 非空时写进 Want.parameters (与 shortcuts_config.json 的 `wants.parameters`
 *   同一形制: 系统把参数放进被拉起 Ability 的 `want.parameters`, 不出现在 want.uri);
 *   通知按钮用它携带动作文本 (值一律字符串), 由 EntryAbility 读回后回送 Kotlin。
 */
export async function buildLaunchWantAgent(
  context: common.UIAbilityContext,
  uri?: string,
  parameters?: Record<string, Object>
): Promise<WantAgent> {
  const want: Want = {
    bundleName: context.abilityInfo.bundleName,
    abilityName: context.abilityInfo.name
  };
  if (uri !== undefined && uri.length > 0) {
    want.uri = uri;
  }
  if (parameters !== undefined) {
    want.parameters = parameters;
  }
  const wantAgentInfo: wantAgent.WantAgentInfo = {
    wants: [want],
    operationType: wantAgent.OperationType.START_ABILITY,
    requestCode: 0,
    wantAgentFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG]
  };
  try {
    return await wantAgent.getWantAgent(wantAgentInfo);
  } catch (e) {
    console.error('[MediaBridge] getWantAgent failed: ' + JSON.stringify(e));
    throw e as Error;
  }
}

/** 注册 AVSession 的远程播控回调 (指令统一回传 Kotlin 侧 SystemMediaControl 判定归属)。 */
function registerAvSessionCallbacks(session: avSession.AVSession): void {
  try {
    session.on('play', () => {
      emitEvent(PLAYER_ID_SESSION, { event: 'onCommand', command: 'play' });
    });

    session.on('pause', () => {
      emitEvent(PLAYER_ID_SESSION, { event: 'onCommand', command: 'pause' });
    });

    session.on('stop', () => {
      emitEvent(PLAYER_ID_SESSION, { event: 'onCommand', command: 'stop' });
    });

    session.on('playNext', () => {
      emitEvent(PLAYER_ID_SESSION, { event: 'onCommand', command: 'next' });
    });

    session.on('playPrevious', () => {
      emitEvent(PLAYER_ID_SESSION, { event: 'onCommand', command: 'previous' });
    });

    session.on('seek', (positionMs: number) => {
      emitEvent(PLAYER_ID_SESSION, { event: 'onCommand', command: 'seek', position: positionMs });
    });
  } catch (e) {
    console.error('[MediaBridge] registerAvSessionCallbacks failed: ' + JSON.stringify(e));
  }
}

/** 开启/关闭后台长时音频播放保活任务 (AUDIO_PLAYBACK 要求会话已注册, 故先 ensureAvSession)。 */
async function setBackgroundTask(running: boolean): Promise<void> {
  const context = abilityContext;
  if (context == undefined || running === isContinuousTaskRunning) {
    return;
  }
  if (continuousTaskPending != undefined) {
    await continuousTaskPending;
    if (running === isContinuousTaskRunning) {
      return;
    }
  }
  continuousTaskPending = switchBackgroundTask(context, running);
  try {
    await continuousTaskPending;
  } finally {
    continuousTaskPending = undefined;
  }
}

async function switchBackgroundTask(
  context: common.UIAbilityContext,
  running: boolean
): Promise<void> {
  try {
    if (running) {
      // 音频绝对优先: 交仲裁器申请 (它会先把占槽的后台作业让出去);
      // 没拿到就不置标志, 下次播放事件重试
      const wantAgentObj: WantAgent = await buildLaunchWantAgent(context);
      const acquired: boolean = await acquireAudioTask(context, wantAgentObj);
      if (!acquired) {
        console.error('[MediaBridge] audio continuous task not acquired');
        return;
      }
    } else {
      // 释放后仲裁器会把仍在期望中的后台作业重新申请回来
      await releaseAudioTask(context);
    }
    isContinuousTaskRunning = running;
    console.info('[MediaBridge] continuous task running=' + running);
  } catch (e) {
    console.error('[MediaBridge] switch continuous task failed: ' + (e as Error).message);
  }
}

/** 系统是否支持 AVSession 歌词组件; API 缺失=false, 查询异常=undefined (不是能力结论)。 */
async function isDesktopLyricSupportedSafe(): Promise<boolean | undefined> {
  try {
    if (typeof avSession.isDesktopLyricSupported !== 'function') {
      return false;
    }
    return await avSession.isDesktopLyricSupported();
  } catch (e) {
    console.error('[MediaBridge] isDesktopLyricSupported failed: ' + (e as Error).message);
    return undefined;
  }
}

/**
 * 下发 AVSession 元数据: 复用最近一次播控字段, 只更新 lyric/封面等变化项。
 * 歌词组件只认 AVMetadata.lyric, 但它与播控卡片共用同一份元数据, 不能每次只写 lyric。
 */
async function pushAvMetadata(session: avSession.AVSession): Promise<void> {
  const metadataKey: string = lastCardTitle + '#' + lastCardArtist + '#' + lastCardAuthor +
    '#' + lastCardCover + '#' + lastCardDuration.toString() + '#' + currentLyricText;
  if (metadataKey === lastMetadataKey) {
    return;
  }
  lastMetadataKey = metadataKey;
  const metadata: avSession.AVMetadata = {
    assetId: 'legado_media',
    title: lastCardTitle,
    artist: lastCardArtist,
    author: lastCardAuthor,
    duration: lastCardDuration
  };
  // 空字符串会被当成非法图片路径, 无封面时不带该字段
  if (lastCardCover.length > 0) {
    metadata.mediaImage = lastCardCover;
  }
  // 系统歌词组件只接受 LRC 格式; 空文本时不要带该字段
  if (currentLyricText.length > 0) {
    metadata.lyric = currentLyricText;
  }
  try {
    await session.setAVMetadata(metadata);
  } catch (e) {
    lastMetadataKey = '';
    console.error('[MediaBridge] setAVMetadata failed: ' + ((e as Error).message ?? String(e)));
    throw e as Error;
  }
}

/** 查询系统/设备是否支持歌词组件, 结果回投 Kotlin 决定音频页入口显隐。 */
async function handleQueryDesktopLyric(): Promise<void> {
  const supported = await isDesktopLyricSupportedSafe();
  if (supported === undefined) {
    // 查询本身失败不等于设备不支持; 不写能力终态, 稍后重查。
    setTimeout(() => {
      handleQueryDesktopLyric().catch((e: Error) => {
        console.error('[MediaBridge] queryDesktopLyric retry error: ' + e.message);
      });
    }, 2000);
    return;
  }
  emitEvent(PLAYER_ID_SESSION, { event: 'desktopLyricSupported', supported: supported });
}

/**
 * 显示/隐藏系统桌面歌词组件。
 *
 * 顺序对齐官方文档: 先把 LRC 写进 AVMetadata.lyric, 再 enableDesktopLyric, 最后控制可见性。
 * 不支持时只回投不可用事件, 不创建替代悬浮窗。
 */
async function handleSetDesktopLyric(cmd: MediaCommand): Promise<void> {
  const visible: boolean = cmd.visible === true;
  // 隐藏只走现有会话: 会话正在退役时不要 ensureAvSession 重建幽灵卡片。
  const session = visible ? await ensureAvSession() : currentAvSession;
  if (session == undefined) {
    return;
  }
  const supported = await isDesktopLyricSupportedSafe();
  if (supported === false) {
    emitEvent(PLAYER_ID_SESSION, { event: 'desktopLyricUnsupported' });
    return;
  }
  if (supported === undefined) {
    // 查询异常不是能力结论; 保留开关与入口, 本次只放弃下发。
    return;
  }
  try {
    currentLyricText = visible ? (cmd.lyric ?? '') : '';
    await pushAvMetadata(session);
    if (visible) {
      if (!desktopLyricEnabled) {
        await session.enableDesktopLyric(true);
        desktopLyricEnabled = true;
      }
      await session.setDesktopLyricVisible(true);
    } else {
      if (desktopLyricEnabled) {
        await session.setDesktopLyricVisible(false);
        await session.enableDesktopLyric(false);
        desktopLyricEnabled = false;
      }
    }
  } catch (e) {
    console.error('[MediaBridge] setDesktopLyric error: ' + (e as Error).message);
    // 只有 6600111 是"设备不支持"的能力结论; 传输/销毁竞态等错误不降级为永久不可用。
    if ((e as BusinessError).code === 6600111) {
      emitEvent(PLAYER_ID_SESSION, { event: 'desktopLyricUnsupported' });
    }
  }
}

/** 同步元数据与状态至系统播控卡片。 */
async function handleSyncNowPlaying(cmd: MediaCommand): Promise<void> {
  const session = await ensureAvSession();
  if (session == undefined) {
    return;
  }

  // 只管开: 暂停/切章都要保住长时任务, 收任务由 clearNowPlaying (真退场) 负责
  if (cmd.isPlaying === true) {
    await setBackgroundTask(true);
  }

  try {
    lastCardTitle = cmd.title ?? '';
    lastCardArtist = cmd.artist ?? '';
    lastCardAuthor = cmd.album ?? '';
    lastCardCover = cmd.coverUrl ?? '';
    lastCardDuration = cmd.duration ?? 0;
    await pushAvMetadata(session);

    let stateCode = avSession.PlaybackState.PLAYBACK_STATE_STOP;
    if (cmd.isPlaying === true) {
      stateCode = avSession.PlaybackState.PLAYBACK_STATE_PLAY;
    } else if (cmd.isPaused === true) {
      stateCode = avSession.PlaybackState.PLAYBACK_STATE_PAUSE;
    } else if (cmd.isLoading === true) {
      stateCode = avSession.PlaybackState.PLAYBACK_STATE_BUFFERING;
    }

    const playbackState: avSession.AVPlaybackState = {
      state: stateCode,
      position: {
        elapsedTime: cmd.position ?? 0,
        updateTime: new Date().getTime()
      },
      speed: cmd.speed ?? 1.0,
      duration: lastCardDuration
    };
    await session.setAVPlaybackState(playbackState);
  } catch (e) {
    console.error('[MediaBridge] syncNowPlaying error: ' + (e as Error).message);
  }
}

/**
 * 撤掉播控卡片。
 *
 * 只把 state 置 STOP 卡片仍会留在播控中心, 对照 app 端 `mediaSessionCompat.release()`
 * 要 deactivate + destroy; 下次播放由 [ensureAvSession] 重建。
 */
async function handleClearNowPlaying(): Promise<void> {
  await setBackgroundTask(false);
  lastMetadataKey = '';
  lastCardTitle = '';
  lastCardArtist = '';
  lastCardAuthor = '';
  lastCardCover = '';
  lastCardDuration = 0;
  currentLyricText = '';
  desktopLyricEnabled = false;
  const session = currentAvSession;
  if (session == undefined) {
    return;
  }
  currentAvSession = undefined;
  try {
    await session.deactivate();
    await session.destroy();
    console.info('[MediaBridge] AVSession destroyed');
  } catch (e) {
    console.error('[MediaBridge] clearNowPlaying error: ' + (e as Error).message);
  }
}
