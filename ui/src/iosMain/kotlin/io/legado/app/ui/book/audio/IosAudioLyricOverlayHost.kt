@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.legado.app.ui.book.audio

import io.legado.app.constant.AppLog
import io.legado.app.constant.Status
import io.legado.app.model.AudioPlayCommanders
import io.legado.app.model.AudioPlayShared
import io.legado.app.model.Lrc
import io.legado.app.model.audio.AudioLyricOverlay
import io.legado.app.model.audio.LyricOverlayStyle
import io.legado.app.model.audio.nextLineText
import io.legado.app.model.audio.resolve
import io.legado.app.ui.compose.platform.syncGetString
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.seekToTime
import platform.AVKit.AVPictureInPictureController
import platform.AVKit.AVPictureInPictureControllerDelegateProtocol
import platform.CoreGraphics.CGRect
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTimeMake
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSOperationQueue
import platform.Foundation.setValue
import platform.UIKit.UIApplication
import platform.UIKit.UIScreen
import platform.UIKit.UIColor
import platform.UIKit.UIFont
import platform.UIKit.UIFontWeightRegular
import platform.UIKit.UIFontWeightSemibold
import platform.UIKit.UILabel
import platform.UIKit.NSLineBreakByWordWrapping
import platform.UIKit.NSTextAlignmentLeft
import platform.UIKit.UIView
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth
import platform.UIKit.UIWindow
import platform.darwin.NSObject

/**
 * iOS 跨应用歌词: 系统画中画承载。
 *
 * 参考项目实测路径 (ShiQiangMu/AVPictureInPictureController-lyrics 仅 README/视频,
 * for-meng/CustomPictureInPicture 有完整 Swift/OC 实现):
 * - AVPlayerLayer + AVPictureInPictureController 是系统公开入口;
 * - 起画中画前把自定义 UIView 加到 `UIApplication.shared.windows.first` (画中画窗口),
 *   自定义界面铺满视频层;
 * - `setValue(1, forKey = "controlsStyle")` 隐藏系统播放/快进按钮 (私有 KVC, 参考项目同款,
 *   有审核风险);
 * - 画中画窗口比例由视频决定, 应用不能任意调宽, 故外观设置隐藏宽度。
 *
 * 不支持/无视频资源/起画中画失败一律关闭开关; 画中画已起但找不到歌词窗口时保留系统 PiP 与开关。
 * 任何路径都不退回自绘悬浮窗或静音后台服务。
 * 画中画只在系统支持且本次播放会话仍存活时启动; 版本门槛就是 AVPictureInPictureController
 * 的公开可用条件 (本工程部署目标 iOS 14.0)。
 */
object IosAudioLyricOverlayHost {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var attached = false

    private var player: AVPlayer? = null
    private var endObserver: Any? = null
    private var pip: AVPictureInPictureController? = null
    private var delegate: IosLyricPipDelegate? = null
    private var overlayView: LyricPipOverlayView? = null

    /** 由本端主动 stop (关开关) 时, didStop 回调不再反手关一次开关。 */
    private var internalStopPending = false
    /** 已发出 start 但系统还没回 didStart: 250ms 轮询不得重复调用 start。 */
    private var startRequested = false

    fun attach() {
        if (attached) return
        attached = true
        if (!AVPictureInPictureController.isPictureInPictureSupported()) {
            AppLog.put("iOS 画中画不受支持, 不启用桌面歌词")
            return
        }
        scope.launch {
            AudioLyricOverlay.enabled.collect { enabled ->
                if (enabled) startIfPossible() else stopInternal()
            }
        }
        scope.launch {
            AudioLyricOverlay.style.collect { style ->
                overlayView?.applyStyle(style)
                updateText()
            }
        }
        scope.launch {
            AudioPlayShared.durLrc.collect { updateText() }
        }
        // 播放/暂停与进度不另造事件源: 250ms 回读同一份 AudioPlayShared 状态,
        // 起画中画只在地面播放态发生, 文本随引擎位置推进。
        scope.launch {
            while (isActive) {
                if (AudioLyricOverlay.enabled.value) {
                    if (AudioPlayShared.status == Status.STOP) stopInternal() else startIfPossible()
                }
                updateText()
                delay(250)
            }
        }
    }

    private fun startIfPossible() {
        if (!attached) return
        if (!AudioLyricOverlay.enabled.value) return
        val status = AudioPlayShared.status
        if (status != Status.PLAY && status != Status.PAUSE) return
        if (pip == null) setupPlayer()
        val controller = pip ?: return
        if (controller.pictureInPictureActive) {
            startRequested = false
            return
        }
        if (startRequested) return
        if (!controller.pictureInPicturePossible) return
        startRequested = true
        player?.play()
        controller.startPictureInPicture()
    }

    private fun setupPlayer() {
        val url = NSBundle.mainBundle.URLForResource("pip_lyric", withExtension = "mp4")
        if (url == null) {
            AppLog.put("iOS 桌面歌词缺少 pip_lyric.mp4 资源, 不启用")
            AudioLyricOverlay.setEnabled(false)
            return
        }
        val layer = AVPlayerLayer()
        val videoView = UIView(CGRectMake(0.0, 0.0, 160.0, 90.0)).apply {
            alpha = 0.01
            setUserInteractionEnabled(false)
        }
        layer.setFrame(videoView.bounds)
        videoView.layer().addSublayer(layer)
        val window = UIApplication.sharedApplication.keyWindow
            ?: UIApplication.sharedApplication.windows.firstOrNull() as? UIWindow
        if (window == null) {
            AppLog.put("iOS 桌面歌词找不到窗口, 不启用")
            AudioLyricOverlay.setEnabled(false)
            return
        }
        window.addSubview(videoView)

        val item = AVPlayerItem(asset = AVURLAsset(url, null))
        val p = AVPlayer(playerItem = item).apply {
            play()
        }
        layer.player = p

        endObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            AVPlayerItemDidPlayToEndTimeNotification,
            `object` = item,
            queue = NSOperationQueue.mainQueue,
        ) {
            p.seekToTime(CMTimeMake(0, 1))
            p.play()
        }

        val controller = AVPictureInPictureController(playerLayer = layer)
        val d = IosLyricPipDelegate().also { it.host = this }
        controller.delegate = d
        // 与参考项目一致: 1 = 隐藏播放/快进等系统按钮; 这是私有 KVC, 审核需自行承担风险。
        // 先 respondsToSelector 再写, 系统升级后键名失效时只保留系统控件, 不触发 NSUnknownKeyException。
        if (controller.respondsToSelector(NSSelectorFromString("setControlsStyle:"))) {
            controller.setValue(1, forKey = "controlsStyle")
        }

        player = p
        pip = controller
        delegate = d
    }

    private fun stopInternal() {
        startRequested = false
        player?.pause()
        removeOverlay()
        val controller = pip ?: return
        if (controller.pictureInPictureActive) {
            internalStopPending = true
            controller.stopPictureInPicture()
        }
    }

    private fun removeOverlay() {
        overlayView?.removeFromSuperview()
        overlayView = null
    }

    /** 画中画将要弹出: 从窗口表里挑系统新建的小尺寸画中画窗口 (参考项目用 first, 这里加尺寸/keyWindow 保护)。 */
    internal fun attachOverlayToPipWindow() {
        // PiP 窗口不是 App 自己创建的窗口; 只选"非 keyWindow 且小于屏幕"的窗口,
        // 避免 UIApplication.windows 里的全屏 App/系统窗口被误当画中画而把 App 整个盖住。
        // 如果系统没有把 PiP 窗口暴露在 windows 里, 这里直接跳过, 画中画仍显示视频层 (不遮 App, 不自绘降级)。
        val keyWindow = UIApplication.sharedApplication.keyWindow
        val (screenWidth, screenHeight) = UIScreen.mainScreen.bounds.useContents {
            size.width to size.height
        }
        val window = UIApplication.sharedApplication.windows
            .mapNotNull { it as? UIView }
            .firstOrNull { candidate ->
                if (candidate === keyWindow) return@firstOrNull false
                val (width, height) = candidate.bounds.useContents { size.width to size.height }
                width > 0.0 && height > 0.0 &&
                    width < screenWidth * 0.9 && height < screenHeight * 0.9
            }
        if (window == null) {
            AppLog.put("iOS 桌面歌词找不到画中画窗口, 跳过自定义叠加")
            return
        }
        removeOverlay()
        val view = LyricPipOverlayView(window.bounds)
        view.setFrame(window.bounds)
        view.autoresizingMask =
            UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
        window.addSubview(view)
        overlayView = view
        updateText()
    }

    internal fun onPipDidStart() {
        startRequested = false
        if (!AudioLyricOverlay.enabled.value) {
            // 关开关发生在 start 过渡中: stopInternal 当时拿不到 active, 这里补一次。
            internalStopPending = true
            pip?.stopPictureInPicture()
            return
        }
        if (overlayView == null) {
            // A2: 找不到可挂载的画中画窗口时保留系统 PiP 与开关, 只放弃歌词叠加。
            AppLog.put("iOS 桌面歌词未能挂到画中画窗口, 保留系统画中画")
        }
    }

    internal fun onPipDidStop() {
        startRequested = false
        removeOverlay()
        if (internalStopPending) {
            internalStopPending = false
            return
        }
        // 用户从系统画中画关掉: 开关同步落回 false, 不留"开着但看不到"的假状态
        if (AudioLyricOverlay.enabled.value) {
            AudioLyricOverlay.setEnabled(false)
        }
    }

    internal fun onPipFailed(error: NSError) {
        startRequested = false
        AppLog.put("iOS 桌面歌词画中画启动失败: ${error.localizedDescription}")
        internalStopPending = false
        removeOverlay()
        if (AudioLyricOverlay.enabled.value) {
            AudioLyricOverlay.setEnabled(false)
        }
    }

    private fun updateText() {
        val view = overlayView ?: return
        val style = AudioLyricOverlay.style.value
        val lrc = AudioPlayShared.durLrc.value
        val hasTimeline = lrc?.hasTimeline == true
        if (!hasTimeline) {
            val title = AudioPlayShared.durChapter?.title?.takeIf { it.isNotBlank() }
                ?: AudioPlayShared.book?.name.orEmpty()
            view.update(
                primary = title,
                secondary = syncGetString("audio_lyric_overlay_no_sync"),
                style = style,
            )
            return
        }
        val position = AudioPlayCommanders.getOrNull()?.positionMs ?: AudioPlayShared.durChapterPos
        val index = lrc.indexAt(position + Lrc.OFFSET_MS)
        val text = style.displayMode.resolve(lrc.lines.getOrNull(index)?.text)
        view.update(
            primary = text,
            secondary = lrc.nextLineText(style, index),
            style = style,
        )
    }
}

/** 画中画自定义视图: 黑底圆角歌词条, 与共享内容同一字号/颜色/背景不透明度/显示模式。 */
internal class LyricPipOverlayView : UIView {

    private val primaryLabel = UILabel()
    private val secondaryLabel = UILabel()
    private var appliedStyle: LyricOverlayStyle? = null
    private var appliedPrimary: String? = null
    private var appliedSecondary: String? = null

    @OverrideInit
    constructor(frame: CValue<CGRect>) : super(frame = frame) {
        clipsToBounds = true
        layer().cornerRadius = 8.0
        setUserInteractionEnabled(false)
        primaryLabel.numberOfLines = 0
        primaryLabel.lineBreakMode = NSLineBreakByWordWrapping
        primaryLabel.textAlignment = NSTextAlignmentLeft
        secondaryLabel.numberOfLines = 0
        secondaryLabel.lineBreakMode = NSLineBreakByWordWrapping
        secondaryLabel.textAlignment = NSTextAlignmentLeft
        addSubview(primaryLabel)
        addSubview(secondaryLabel)
    }

    fun applyStyle(style: LyricOverlayStyle) {
        backgroundColor = UIColor.blackColor.colorWithAlphaComponent(
            style.backgroundAlphaPercent.toDouble() / 100.0
        )
        val font = UIFont.systemFontOfSize(
            style.fontSizeSp.toDouble(),
            weight = UIFontWeightSemibold,
        )
        val secondaryFont = UIFont.systemFontOfSize(
            style.fontSizeSp.toDouble(),
            weight = UIFontWeightRegular,
        )
        val color = argbToColor(style.textColorArgb)
        primaryLabel.font = font
        primaryLabel.textColor = color
        secondaryLabel.font = secondaryFont
        secondaryLabel.textColor = color.colorWithAlphaComponent(0.7)
        setNeedsLayout()
    }

    fun update(primary: String, secondary: String?, style: LyricOverlayStyle) {
        if (primary == appliedPrimary && secondary == appliedSecondary &&
            style == appliedStyle
        ) {
            return
        }
        appliedPrimary = primary
        appliedSecondary = secondary
        primaryLabel.text = primary
        secondaryLabel.text = secondary.orEmpty()
        secondaryLabel.hidden = secondary == null
        applyStyle(style)
        appliedStyle = style
        setNeedsLayout()
        layoutIfNeeded()
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        val (width, height) = bounds.useContents { size.width to size.height }
        val padX = 12.0
        val usableWidth = (width - padX * 2).coerceAtLeast(1.0)
        val primaryHeight = labelHeight(primaryLabel, usableWidth)
        val secondaryHeight = if (secondaryLabel.hidden) {
            0.0
        } else {
            labelHeight(secondaryLabel, usableWidth) + 4.0
        }
        val totalHeight = primaryHeight + secondaryHeight
        val top = ((height - totalHeight) / 2.0).coerceAtLeast(8.0)
        primaryLabel.setFrame(CGRectMake(padX, top, usableWidth, primaryHeight))
        if (secondaryLabel.hidden) {
            secondaryLabel.setFrame(CGRectMake(padX, top, usableWidth, 0.0))
        } else {
            secondaryLabel.setFrame(CGRectMake(
                padX,
                top + primaryHeight + 4.0,
                usableWidth,
                secondaryHeight - 4.0,
            ))
        }
    }

    private fun labelHeight(label: UILabel, width: Double): Double {
        val measured = label.sizeThatFits(
            CGSizeMake(width, 1_000_000.0)
        ).useContents { height }
        return measured.coerceAtLeast(label.font?.lineHeight ?: 0.0)
    }

    private fun argbToColor(argb: Int): UIColor {
        val alpha = ((argb ushr 24) and 0xFF) / 255.0
        val red = ((argb ushr 16) and 0xFF) / 255.0
        val green = ((argb ushr 8) and 0xFF) / 255.0
        val blue = (argb and 0xFF) / 255.0
        return UIColor(red = red, green = green, blue = blue, alpha = alpha)
    }
}

/** 系统画中画 delegate 是弱引用, 由宿主强持; 只转发到本端宿主, 不碰视频页的画中画绑定。 */
internal class IosLyricPipDelegate : NSObject(), AVPictureInPictureControllerDelegateProtocol {
    var host: IosAudioLyricOverlayHost? = null

    override fun pictureInPictureControllerWillStartPictureInPicture(
        pictureInPictureController: AVPictureInPictureController,
    ) {
        host?.attachOverlayToPipWindow()
    }

    override fun pictureInPictureControllerDidStartPictureInPicture(
        pictureInPictureController: AVPictureInPictureController,
    ) {
        host?.onPipDidStart()
    }

    override fun pictureInPictureControllerDidStopPictureInPicture(
        pictureInPictureController: AVPictureInPictureController,
    ) {
        host?.onPipDidStop()
    }

    override fun pictureInPictureController(
        pictureInPictureController: AVPictureInPictureController,
        failedToStartPictureInPictureWithError: NSError,
    ) {
        host?.onPipFailed(failedToStartPictureInPictureWithError)
    }
}
