package io.legado.app.ui.book.audio

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import io.legado.app.model.AudioPlayShared
import io.legado.app.ui.compose.component.AppDropdownMenu
import io.legado.app.ui.compose.component.AppMenuCheckbox
import io.legado.app.ui.compose.component.AppSlider
import io.legado.app.ui.compose.platform.rememberPainter
import io.legado.app.ui.compose.platform.rememberString
import io.legado.app.ui.compose.platform.platformStatusBarPadding
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.compose.theme.LocalEInk
import io.legado.app.ui.root.PhotoSharedCoverHost
import io.legado.app.utils.format
import io.legado.app.utils.toDurationTime
import kotlinx.coroutines.flow.StateFlow
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.audio_edge_glow_title
import legado.ui.generated.resources.audio_energy_glow_title
import legado.ui.generated.resources.audio_play
import legado.ui.generated.resources.back
import legado.ui.generated.resources.chapter_list
import legado.ui.generated.resources.ic_arrow_back
import legado.ui.generated.resources.ic_more_vert
import legado.ui.generated.resources.more_menu
import legado.ui.generated.resources.next_chapter
import legado.ui.generated.resources.play_mode
import legado.ui.generated.resources.previous_chapter
import legado.ui.generated.resources.set_timer
import legado.ui.generated.resources.speed
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * 宽屏右侧面板内容类型 (评论/目录共用同一面板槽位, 互斥显示)。
 * 窄屏 (窗口宽 < [DesignTokens.wideScreenMinWidth]) 时面板不启用, 入口保持原版交互 (弹窗/全屏页)。
 */
enum class AudioPlaySidePanelKind { TOC, REVIEW }

/**
 * 音频播放页主体内容 (模糊封面背景 + 遮罩 + 标题栏 + 副标题 + 封面/歌词区 + 进度条 + 播放控制排)。
 *
 * 结构对照原版 AudioPlayActivity, 通过 slot 注入可替换部分 (四端现已共用同一份实参,
 * 见 [SharedAudioPlayScreenContent]):
 * - [coverSlot]: 封面图加载 (SharedAudioCoverSlot: BookImageLoaders + keep-previous 交叉淡化)
 * - [blurBgSlot]: 模糊封面背景加载槽 (null=复用 coverSlot; SharedAudioBlurBgSlot 走整图模糊 + 淡入)
 * - [lrcSlot]: 歌词渲染 (LrcViewShared: 复刻原版自绘 LrcView)
 * - [titleBarTrailingSlot]: 标题栏尾部 (默认评论钮, 四端一致; 见 SharedAudioPlayScreenContent)
 * - [timerDialogSlot]/[speedDialogSlot]: 定时/倍速弹窗 (四端共用 AlertDialog 实现)
 *
 * 视觉参数 (图标/控制排透明度/内边距) 由本文件统一给出, 不接受平台注入;
 * 控制钮按压底用 Compose 默认指示 (不绘制 arco_fill_3 圆形底)。
 *
 * @param title 标题 (书名)
 * @param subTitle 副标题 (章节名)
 * @param coverUrl 封面 URL (null/空 → 不加载)
 * @param coverVisible 封面圆形图显隐 (点击封面切到 false, 由调用方管理状态)
 * @param timerMinute 定时分钟数 (>0 时左上角回显标签)
 * @param speed 倍速 (!=1f 时右上角回显标签)
 * @param progress 位置/缓冲/时长子状态 (只有进度区在这一层订阅, 心跳不牵动整页重组)
 * @param durationMs 总时长 ms
 * @param bufferMs 缓冲进度 ms
 * @param isPlaying 真正播放中 (仅 PLAY, 供歌词/背景等展示)
 * @param canPause 按钮可暂停 (PLAY 或 LOADING)
 * @param loading 显示加载等待圈 (loading 或 LOADING 状态)
 * @param playMode 播放模式 (回显播放模式钮图标)
 * @param prevEnabled 上一章钮可用
 * @param nextEnabled 下一章钮可用
 * @param accentColor 强调色 (圆形封面描边 + SeekBar 已播层 + 加载指示器)
 * @param lrcActiveColor SeekBar 已播层颜色 (null=用 accentColor; 调用方从 lrcColors 取)
 * @param lrcInactiveColor SeekBar 缓冲层颜色 (null=用 accentColor.copy(0.5); 调用方从 lrcColors 取)
 * @param onBack 返回
 * @param onCoverClick 封面点击 (隐藏封面)
 * @param onCoverLongClick 封面长按 (查看封面大图; 无封面 URL 时由调用方内部判空不动作)
 * @param onTogglePlay 播放/暂停切换
 * @param onPrev 上一章
 * @param onNext 下一章
 * @param onChangePlayMode 切换播放模式
 * @param onOpenToc 打开目录
 * @param onSeek 进度跳转 (ms)
 * @param onSetTimer 设定定时 (分钟)
 * @param onSetSpeed 设定倍速
 * @param coverSlot 封面加载槽 (url, modifier) → 平台图片加载 Composable
 * @param blurBgSlot 模糊封面背景加载槽 (null=复用 coverSlot; 整图模糊 + 交叉淡化)
 * @param edgeGlowSlot 页面边缘光效槽 (画在压暗遮罩之上、内容之下; null=不绘制)
 * @param lrcSlot 歌词渲染槽 (modifier) → 平台歌词 Composable
 * @param titleBarTrailingSlot 标题栏尾部槽 (默认评论钮, 四端一致)
 * @param timerDialogSlot 定时弹窗槽 (initial, onProgressChanged, onDismiss)
 * @param speedDialogSlot 倍速弹窗槽 (initial, onProgressChanged, onDismiss)
 */
@Composable
fun AudioPlayScreenContent(
    title: String,
    subTitle: String,
    coverUrl: String?,
    coverVisible: Boolean,
    timerMinute: Int,
    speed: Float,
    progress: StateFlow<AudioPlayProgress>,
    isPlaying: Boolean,
    canPause: Boolean,
    loading: Boolean,
    playMode: AudioPlayShared.PlayMode,
    prevEnabled: Boolean,
    nextEnabled: Boolean,
    accentColor: Color,
    lrcActiveColor: Color? = null,
    lrcInactiveColor: Color? = null,
    onBack: () -> Unit,
    /** 点顶栏标题进书籍详情 */
    onOpenBookInfo: () -> Unit,
    onCoverClick: () -> Unit,
    onCoverLongClick: () -> Unit,
    onTogglePlay: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onChangePlayMode: () -> Unit,
    onOpenToc: () -> Unit,
    onSeek: (Int) -> Unit,
    onSetTimer: (Int) -> Unit,
    onSetSpeed: (Float) -> Unit,
    overflowActions: AudioPlayOverflowActions? = null,
    coverSlot: @Composable (String?, Modifier) -> Unit,
    blurBgSlot: (@Composable (String?, Modifier, Boolean) -> Unit)? = null,
    edgeGlowSlot: (@Composable (Modifier) -> Unit)? = null,
    lrcSlot: @Composable (Modifier) -> Unit,
    titleBarTrailingSlot: @Composable RowScope.() -> Unit = {},
    timerDialogSlot: @Composable (initial: Int, onProgressChanged: (Int) -> Unit, onDismiss: () -> Unit) -> Unit,
    speedDialogSlot: @Composable (initial: Float, onProgressChanged: (Float) -> Unit, onDismiss: () -> Unit) -> Unit,
    /** 宽屏右侧面板宽度 (0=不启用; 由路由层按窗口宽计算)。 */
    sidePanelWidth: Dp = 0.dp,
    /** 面板当前是否显示 (驱动滑入/滑出与左侧挤压动画)。 */
    sidePanelVisible: Boolean = false,
    /** 面板当前内容类型 (null=无; 切换时直接替换内容)。 */
    sidePanelKind: AudioPlaySidePanelKind? = null,
    /** 面板内容渲染 (评论/目录各自的内容组件)。 */
    sidePanelSlot: @Composable (AudioPlaySidePanelKind) -> Unit = {},
    /** 点击左侧内容区空白处时回调 (右侧面板打开时点击外部关闭, 对话框语义; null=不监听)。 */
    onTapOutsideSidePanel: (() -> Unit)? = null,
    /** 目录按钮是否显示 (外部直投音频无目录) */
    showToc: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // 宽屏面板动画: 滑入位移 + 左侧挤压同步 (E-Ink 一律 snap 无动画, 项目惯例)
    val eInk = LocalEInk.current
    val panelSlideAnim: FiniteAnimationSpec<IntOffset> =
        if (eInk) snap() else tween(durationMillis = 300, easing = FastOutSlowInEasing)
    val panelWidthAnim: FiniteAnimationSpec<Dp> =
        if (eInk) snap() else tween(durationMillis = 300, easing = FastOutSlowInEasing)
    val animatedPanelWidth = animateDpAsState(
        targetValue = if (sidePanelVisible) sidePanelWidth else 0.dp,
        animationSpec = panelWidthAnim,
        label = "audioSidePanelWidth",
    )
    Box(
        modifier
            .fillMaxSize()
        // 键盘快捷键 (空格/←/→/↑/↓) 由 AudioPlayRoute 的 AppShortcutHandler 快捷键栈
        // 统一分发 (桌面 Window / Android Activity 层无条件收键, 不依赖 Compose 焦点,
        // 含 → 长短按: 短按 seek +10s / 长按 2x 倍速松手恢复), 本层不再挂键盘处理器
    ) {
        // 模糊封面背景 (平台 blurBgSlot 加载; null 时复用 coverSlot)
        val bgSlot: @Composable (String?, Modifier, Boolean) -> Unit =
            blurBgSlot ?: { url, modifier, _ -> coverSlot(url, modifier) }
        bgSlot(coverUrl, Modifier.matchParentSize(), isPlaying)
        // 半透明遮罩 (对照 app 端 0x3A000000): 压暗背景保证歌词与控件的对比度
        Box(Modifier.matchParentSize().background(Color(0x3A000000)))
        // 边缘光效: 在遮罩之上、内容之下 —— 光在文字背后, 不糊内容
        edgeGlowSlot?.invoke(Modifier.matchParentSize())
        // 左区: 右侧随面板宽度动画挤压 (面板滑入时内容同步变窄); 面板打开时点击
        // 左区空白 (未被子级消费的点击) 关闭面板, 对话框语义
        Column(
            Modifier
                .fillMaxSize()
                .sidePanelSqueeze(animatedPanelWidth)
                .tapOnUnconsumed { onTapOutsideSidePanel?.invoke() },
        ) {
            AudioTitleBar(
                title = title,
                onBack = onBack,
                onOpenBookInfo = onOpenBookInfo,
                overflowActions = overflowActions,
                trailingSlot = titleBarTrailingSlot,
            )
            // 歌名 (章节名) 不再单独置顶, 随封面一起走 (见下方封面区 AudioSongTitle)
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                // 宽屏 (弹性区宽 ≥ DesignTokens.wideScreenMinWidth, 官方 Compact/Medium
                // 分界, 手机横屏起): 封面与歌词并排 —— 封面区占容器宽 35% (上限
                // DesignTokens.sidePanelMaxWidth, 与右侧评论/目录面板同款), 封面在区内
                // 居中不贴左, 尺寸上限 300dp (用户拍板 2026-08); 窄屏保持竖排 (封面在上、
                // 歌词在下, 歌词保留最小可视高, 封面保持原版 200dp)。
                // 封面尺寸受封面区宽高双重钳制 (桌面窗口可自由缩放, 防向下溢出压住
                // 进度条/操作区); 竖排时封面还须给歌词让出 COVER_MIN_LRC_HEIGHT。
                val landscape = maxWidth >= DesignTokens.wideScreenMinWidth
                val coverTopPad = DesignTokens.spacingLg
                // 封面区宽度 (0.35 比例 + 上限 600dp, 用户拍板) — 区内居中显示封面
                val coverAreaWidth =
                    (maxWidth * 0.35f).coerceAtMost(DesignTokens.audioCoverAreaMaxWidth)
                val coverSize = if (coverVisible) {
                    if (landscape) {
                        minOf(
                            COVER_MAX_SIZE_LANDSCAPE,
                            (maxHeight - coverTopPad * 2 - COVER_TITLE_SPACE)
                                .coerceAtLeast(0.dp),
                            (coverAreaWidth - coverTopPad * 2).coerceAtLeast(0.dp),
                        )
                    } else {
                        (maxHeight - coverTopPad - COVER_TITLE_SPACE - COVER_MIN_LRC_HEIGHT)
                            .coerceIn(0.dp, COVER_MAX_SIZE)
                    }
                } else {
                    0.dp
                }
                if (landscape) {
                    // 并排: 封面区 (占宽比例, 区内水平+垂直居中) + 歌词 (weight 占剩余宽, 高度占满)
                    Row(
                        Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (coverVisible && coverSize > 0.dp) {
                            Box(
                                Modifier
                                    .width(coverAreaWidth)
                                    .fillMaxHeight(),
                                // 封面右对齐 (用户拍板): 紧贴歌词区, 消除封面与歌词之间的空白;
                                // 左侧留白由封面区承载
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    // 歌名跟随封面 (居中于封面宽, 隐藏封面时一并隐藏)
                                    if (subTitle.isNotBlank()) {
                                        AudioSongTitle(
                                            text = subTitle,
                                            modifier = Modifier.width(coverSize),
                                        )
                                        Spacer(Modifier.height(DesignTokens.spacingLg))
                                    }
                                    CoverImage(
                                        coverUrl = coverUrl,
                                        accentColor = lrcActiveColor ?: accentColor,
                                        onClick = onCoverClick,
                                        onLongClick = onCoverLongClick,
                                        coverSlot = coverSlot,
                                        size = coverSize,
                                        modifier = Modifier.padding(coverTopPad),
                                    )
                                }
                            }
                        }
                        lrcSlot(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                } else {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (coverVisible && coverSize > 0.dp) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                // 歌名跟随封面 (居中于封面宽, 隐藏封面时一并隐藏)
                                if (subTitle.isNotBlank()) {
                                    AudioSongTitle(
                                        text = subTitle,
                                        modifier = Modifier.width(coverSize),
                                    )
                                    Spacer(Modifier.height(DesignTokens.spacingLg))
                                }
                                CoverImage(
                                    coverUrl = coverUrl,
                                    accentColor = lrcActiveColor ?: accentColor,
                                    onClick = onCoverClick,
                                    onLongClick = onCoverLongClick,
                                    coverSlot = coverSlot,
                                    size = coverSize,
                                    modifier = Modifier.padding(top = coverTopPad),
                                )
                            }
                        }
                        // 上下 16dp = 原版 iv_lrc layout_marginTop/Bottom (arco_spacing_lg);
                        // 左右留白在 LrcViewShared 内部 (当前行放大要留溢出余量, 见 H_PADDING)
                        lrcSlot(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(vertical = DesignTokens.spacingLg),
                        )
                    }
                }
                // 定时回显标签 (左上; 底色固定半透明黑, 见 FilletLabel)
                if (timerMinute > 0) {
                    FilletLabel(
                        text = "${timerMinute}m",
                        iconKey = "ic_timer_black_24dp",
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(DesignTokens.spacingLg),
                    )
                }
                // 倍速回显标签 (右上; 底色固定半透明黑, 见 FilletLabel)
                if (speed != 1f) {
                    FilletLabel(
                        text = "%.1fX".format(speed),
                        iconKey = null,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(DesignTokens.spacingLg),
                    )
                }
            }
            ProgressRow(
                progress = progress,
                accentColor = accentColor,
                lrcActiveColor = lrcActiveColor,
                lrcInactiveColor = lrcInactiveColor,
                onSeek = onSeek,
            )
            PlayMenu(
                canPause = canPause,
                loading = loading,
                playMode = playMode,
                timerMinute = timerMinute,
                speed = speed,
                prevEnabled = prevEnabled,
                nextEnabled = nextEnabled,
                accentColor = accentColor,
                onTogglePlay = onTogglePlay,
                onPrev = onPrev,
                onNext = onNext,
                onChangePlayMode = onChangePlayMode,
                onOpenToc = onOpenToc,
                showToc = showToc,
                onSetTimer = onSetTimer,
                onSetSpeed = onSetSpeed,
                timerDialogSlot = timerDialogSlot,
                speedDialogSlot = speedDialogSlot,
            )
        }
        // 宽屏右侧面板 (仅启用时组合; 滑入/滑出动画, 内容由路由层注入)
        if (sidePanelWidth > 0.dp) {
            // exit 动画期间保留旧内容 (否则滑出时面板内容先消失);
            // sidePanelKind 为空时沿用上次内容 (面板已开时切 kind 直接替换)
            var lastKind by remember { mutableStateOf<AudioPlaySidePanelKind?>(null) }
            lastKind = sidePanelKind ?: lastKind
            AnimatedVisibility(
                visible = sidePanelVisible,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight(),
                enter = slideInHorizontally(panelSlideAnim) { it },
                exit = slideOutHorizontally(panelSlideAnim) { it },
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(sidePanelWidth)
                        // 左缘分隔线 (与左区内容区分)
                        .drawBehind {
                            val stroke = 1.dp.toPx()
                            drawLine(
                                color = Color.White.copy(alpha = 0.1f),
                                start = Offset(0f, 0f),
                                end = Offset(0f, size.height),
                                strokeWidth = stroke,
                            )
                        }
                ) {
                    lastKind?.let { sidePanelSlot(it) }
                }
            }
        }
    }
}

// ---- 标题栏 (返回 + 标题 + 尾部槽) ----

@Composable
private fun AudioTitleBar(
    title: String,
    onBack: () -> Unit,
    onOpenBookInfo: () -> Unit,
    overflowActions: AudioPlayOverflowActions?,
    trailingSlot: @Composable RowScope.() -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .platformStatusBarPadding()
            .heightIn(min = DesignTokens.viewHeightMax)
            // 整行点击打开书籍详情 (对齐阅读/漫画页顶栏)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onOpenBookInfo() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                painter = painterResource(Res.drawable.ic_arrow_back),
                contentDescription = stringResource(Res.string.back),
                tint = Color.White,
            )
        }
        Text(
            text = title,
            color = Color.White,
            fontSize = 20.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // 平台尾部槽 (review 钮等)
        trailingSlot()
        // 共享溢出菜单 (登录/复制URL/源变量/书变量/编辑书源/书签/日志)
        if (overflowActions != null) {
            AudioPlayOverflowMenu(actions = overflowActions)
        }
    }
}

// ---- 溢出菜单 (下沉自 app 端 AudioOverflowMenu) ----

@Composable
private fun AudioPlayOverflowMenu(actions: AudioPlayOverflowActions) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                painter = painterResource(Res.drawable.ic_more_vert),
                contentDescription = stringResource(Res.string.more_menu),
                tint = Color.White,
            )
        }
        AppDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val dismiss = { expanded = false }
            if (actions.hasLogin) {
                AudioOverflowItem("login") {
                    dismiss()
                    actions.onLogin()
                }
            }
            AudioOverflowItem("copy_play_url") {
                dismiss()
                actions.onCopyAudioUrl()
            }
            if (!actions.isDirect) {
                AudioOverflowItem("set_source_variable") {
                    dismiss()
                    actions.onSetSourceVariable()
                }
                AudioOverflowItem("set_book_variable") {
                    dismiss()
                    actions.onSetBookVariable()
                }
                AudioOverflowItem("edit_book_source") {
                    dismiss()
                    actions.onEditBookSource()
                }
                actions.onPickLrc?.let { pick ->
                    AudioOverflowItem("audio_pick_lrc") {
                        dismiss()
                        pick()
                    }
                }
                AudioOverflowItem("bookmark_add") {
                    dismiss()
                    actions.onAddBookmark()
                }
            }
            if (actions.showLyricOverlayToggle) {
                DropdownMenuItem(onClick = { dismiss(); actions.onToggleLyricOverlay() }) {
                    Text(
                        rememberString("audio_lyric_overlay"),
                        color = AppTheme.colors.primaryText,
                        modifier = Modifier.weight(1f),
                    )
                    AppMenuCheckbox(checked = actions.lyricOverlayEnabled)
                }
                if (actions.onOpenLyricOverlayStyle != null) {
                    AudioOverflowItem("audio_lyric_overlay_style") {
                        dismiss()
                        actions.onOpenLyricOverlayStyle.invoke()
                    }
                }
            }
            if (actions.showGlowToggle) {
                DropdownMenuItem(onClick = { dismiss(); actions.onToggleGlow() }) {
                    Text(
                        stringResource(Res.string.audio_energy_glow_title),
                        color = AppTheme.colors.primaryText,
                        modifier = Modifier.weight(1f),
                    )
                    AppMenuCheckbox(checked = actions.glowEnabled)
                }
            }
            DropdownMenuItem(onClick = { dismiss(); actions.onToggleEdgeGlow() }) {
                Text(
                    stringResource(Res.string.audio_edge_glow_title),
                    color = AppTheme.colors.primaryText,
                    modifier = Modifier.weight(1f),
                )
                AppMenuCheckbox(checked = actions.edgeGlowEnabled)
            }
            AudioOverflowItem("log") {
                dismiss()
                actions.onShowAppLog()
            }
        }
    }
}

@Composable
private fun AudioOverflowItem(textKey: String, onClick: () -> Unit) {
    DropdownMenuItem(onClick = onClick) {
        Text(
            rememberString(textKey),
            color = AppTheme.colors.primaryText,
        )
    }
}

// ---- 圆形封面 (默认 200dp 圆形 + accent 描边, 平台 coverSlot 加载; 尺寸/内边距由调用方按布局模式决定) ----

/** 竖排模式歌词区最小可视高度 (封面压缩时保留的歌词空间)。 */
private val COVER_MIN_LRC_HEIGHT = 120.dp

/** 封面尺寸上限: 竖排 (原版语义, 200dp); 并排宽屏放大到 300dp (用户拍板 2026-08)。 */
private val COVER_MAX_SIZE = 200.dp
private val COVER_MAX_SIZE_LANDSCAPE = 300.dp

/** 封面上方歌名区总高 (单行文本 ≈ 24dp + 16dp spacer), 计算封面尺寸时预留, 避免顶掉歌词区。 */
private val COVER_TITLE_SPACE = 40.dp

/** 歌名: 随封面一起走 (居中于封面宽, 单行省略), 封面隐藏时一并隐藏。 */
@Composable
private fun AudioSongTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = Color.White,
        fontSize = 15.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = modifier.padding(horizontal = DesignTokens.spacingDefault),
    )
}

@Composable
private fun CoverImage(
    coverUrl: String?,
    accentColor: Color,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    coverSlot: @Composable (String?, Modifier) -> Unit,
    size: Dp = COVER_MAX_SIZE,
    modifier: Modifier = Modifier,
) {
    // align/padding/尺寸约束留在父 Box: 与封面同节点的装饰会被算进共享元素起止盒,
    // 而共享端点必须是封面自己链首的那个节点
    Box(modifier) {
        // 圆形封面同样是两套共享端点的封面端 (页转场 + 长按看大图): 圆角/描边/手势写进共享节点之内,
        // 飞行副本才带得起来; 尺寸留在外层, 内容被 AnimatedVisibility 卸载时本格不塌
        PhotoSharedCoverHost(
            cover = coverUrl,
            outerModifier = Modifier.size(size),
            sharedModifier = Modifier
                .clip(CircleShape)
                .border(DesignTokens.strokeMedium, accentColor, CircleShape)
                // 单击隐藏封面 (原版语义) + 长按查看大图; combinedClickable 保证长按不触发单击,
                // 不会误隐藏封面。无封面 URL 时手势仍挂着, 由回调内部判空不动作
                // (同书籍详情页封面: 可按但不响应, 不做 disabled)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        ) {
            coverSlot(coverUrl, Modifier.matchParentSize())
        }
    }
}

// ---- 定时/倍速回显标签 (半透明黑圆角底 + 可选图标 + 白字) ----
// 底色固定半透明黑, 不跟随主题: 本页背景恒为模糊封面 + 深色压暗层, 主题填充色在浅色主题下
// 是近白 #FFE6E6E6, 与白字同色, 标签读不出来。白字配 50% 黑底, 纯白封面下对比度仍约 6:1。

/** 回显标签底色: 50% 黑, 保证白字在任意封面图上可读。 */
private val FilletLabelBackground = Color(0x80000000)

@Composable
private fun FilletLabel(
    text: String,
    iconKey: String?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .background(FilletLabelBackground, DesignTokens.shapeDefault)
            .padding(horizontal = DesignTokens.spacingDefault),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconKey != null) {
            Icon(
                painter = rememberPainter(iconKey),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(text, color = Color.White, fontSize = 14.sp)
    }
}

// ---- 进度条 (时间 + 自绘 SeekBar + 时间) ----

@Composable
private fun ProgressRow(
    progress: StateFlow<AudioPlayProgress>,
    accentColor: Color,
    lrcActiveColor: Color?,
    lrcInactiveColor: Color?,
    onSeek: (Int) -> Unit,
) {
    // 拖动中的值 (拖动期间不回显事件进度): 只用于左侧进度文本; 滑块位置由 AppSlider 自己按手指位置持有,
    // 因此这里不回灌给滑条 —— 调整被中断时本预览不会回滚, 回灌会把作废的预览当成业务值把滑块冻住
    var dragValue by remember { mutableStateOf<Int?>(null) }
    // 位置/缓冲/时长只在这一层收集: 播放心跳每秒钟只重组进度区, 不牵动标题、菜单与背景
    val snapshot by progress.collectAsState()
    val progressMs = snapshot.progressMs
    val bufferMs = snapshot.bufferMs
    val durationMs = snapshot.durationMs
    // 时长未知 (流式资源 READY 前/无时长): 显示 --:-- 并禁用拖动, 避免“进度超过时长”的观感
    val durationKnown = durationMs > 0
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = DesignTokens.spacingLg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            (dragValue ?: if (durationKnown) progressMs.coerceIn(0, durationMs) else progressMs)
                .toDurationTime(),
            color = Color.White,
            fontSize = 14.sp,
        )
        AppSlider(
            value = progressMs,
            max = durationMs,
            secondary = bufferMs,
            color = lrcActiveColor ?: accentColor,
            // 轨道底色 / 缓冲层色对齐原版 media3 PlayerView
            trackColor = Color(0xB3FFFFFF),
            secondaryColor = lrcInactiveColor ?: accentColor.copy(alpha = 0.5f),
            enabled = durationKnown,
            onValueChange = { dragValue = it },
            onValueChangeFinished = {
                dragValue = null
                onSeek(it)
            },
            modifier = Modifier
                .weight(1f)
                .height(25.dp),
        )
        Text(
            if (durationKnown) durationMs.toDurationTime() else "--:--",
            color = Color.White,
            fontSize = 14.sp,
        )
    }
}

// ---- 播放控制排 (定时 + 倍速 + 上一章 + 播放/暂停 + 下一章 + [停止] + 播放模式 + 目录) ----

@Composable
private fun PlayMenu(
    canPause: Boolean,
    loading: Boolean,
    playMode: AudioPlayShared.PlayMode,
    timerMinute: Int,
    speed: Float,
    prevEnabled: Boolean,
    nextEnabled: Boolean,
    accentColor: Color,
    onTogglePlay: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onChangePlayMode: () -> Unit,
    onOpenToc: () -> Unit,
    showToc: Boolean = true,
    onSetTimer: (Int) -> Unit,
    onSetSpeed: (Float) -> Unit,
    timerDialogSlot: @Composable (initial: Int, onProgressChanged: (Int) -> Unit, onDismiss: () -> Unit) -> Unit,
    speedDialogSlot: @Composable (initial: Float, onProgressChanged: (Float) -> Unit, onDismiss: () -> Unit) -> Unit,
) {
    var showTimer by remember { mutableStateOf(false) }
    var showSpeed by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            // 控制排整体透明度 (统一 app 原版 0.7f)
            .alpha(0.7f)
            .padding(horizontal = DesignTokens.spacingDefault),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 定时
        Box {
            PlayMenuButton(
                iconKey = "ic_timer_black_24dp",
                contentDescription = stringResource(Res.string.set_timer),
            ) { showTimer = true }
            if (showTimer) {
                timerDialogSlot(timerMinute, onSetTimer) { showTimer = false }
            }
        }
        Spacer(Modifier.weight(1f))
        // 倍速
        Box {
            PlayMenuButton(
                iconKey = "ic_fast_forward",
                contentDescription = stringResource(Res.string.speed),
            ) { showSpeed = true }
            if (showSpeed) {
                speedDialogSlot(speed, onSetSpeed) { showSpeed = false }
            }
        }
        Spacer(Modifier.weight(1f))
        // 上一章
        PlayMenuButton(
            iconKey = "ic_skip_previous",
            contentDescription = stringResource(Res.string.previous_chapter),
            enabled = prevEnabled,
        ) { onPrev() }
        // 播放/暂停 (圆形白底)
        Box(contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .padding(DesignTokens.spacingMd)
                    .size(56.dp)
                    .shadow(6.dp, CircleShape)
                    .clip(CircleShape)
                    .background(Color.White)
                    .clickable { onTogglePlay() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = rememberPainter(if (canPause) "ic_pause_24dp" else "ic_play_24dp"),
                    contentDescription = stringResource(Res.string.audio_play),
                    tint = Color.Black,
                    modifier = Modifier.size(24.dp),
                )
            }
            if (loading) {
                // 64dp 视图 - 4dp stroke = 60dp 圈环, 内缘贴 56dp 按钮外缘
                CircularProgressIndicator(
                    color = accentColor,
                    modifier = Modifier.size(64.dp),
                )
            }
        }
        // 下一章
        PlayMenuButton(
            iconKey = "ic_skip_next",
            contentDescription = stringResource(Res.string.next_chapter),
            enabled = nextEnabled,
        ) { onNext() }
        Spacer(Modifier.weight(1f))
        // 播放模式
        PlayMenuButton(
            iconKey = playModeIconKey(playMode),
            contentDescription = stringResource(Res.string.play_mode),
            iconPadding = 8.dp,
        ) { onChangePlayMode() }
        Spacer(Modifier.weight(1f))
        // 目录
        if (showToc) {
            PlayMenuButton(
                iconKey = "ic_chapter_list",
                contentDescription = stringResource(Res.string.chapter_list),
            ) { onOpenToc() }
        }
    }
}

/** 46dp 圆钮: Compose 默认按压指示 (ripple) + 白图标/禁用 25% 白 */
@Composable
private fun PlayMenuButton(
    iconKey: String,
    contentDescription: String,
    enabled: Boolean = true,
    iconPadding: Dp = 8.dp,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(46.dp)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = rememberPainter(iconKey),
            contentDescription = contentDescription,
            tint = if (enabled) Color.White else Color(0x3FFFFFFF),
            modifier = Modifier
                .fillMaxSize()
                .padding(iconPadding),
        )
    }
}

/** 播放模式 → 图标 key (各端 rememberPainter 解析: app→R.drawable.ic_play_mode_*; desktop→SVG) */
private fun playModeIconKey(mode: AudioPlayShared.PlayMode): String = when (mode) {
    AudioPlayShared.PlayMode.LIST_END_STOP -> "ic_play_mode_list_end_stop"
    AudioPlayShared.PlayMode.SINGLE_LOOP -> "ic_play_mode_single_loop"
    AudioPlayShared.PlayMode.RANDOM -> "ic_play_mode_random"
    AudioPlayShared.PlayMode.LIST_LOOP -> "ic_play_mode_list_loop"
}

/**
 * 右侧面板挤压: 宽度在测量期读, 动画每帧只重测不改组。
 *
 * 逐条对应 Foundation `padding(end = width)` 的 PaddingNode 做法: 子级可用宽度扣掉挤压量,
 * 自身尺寸含挤压量, 子级按 placeRelative 落位 —— 从右到左布局时空出的那条边自动换到左侧。
 * 在组合期读这个值会让整页组装在 300ms 里逐帧重跑。
 */
private fun Modifier.sidePanelSqueeze(width: State<Dp>): Modifier =
    layout { measurable, constraints ->
        val squeeze = width.value.roundToPx()
        val placeable = measurable.measure(constraints.offset(-squeeze, 0))
        val measuredWidth = constraints.constrainWidth(placeable.width + squeeze)
        val measuredHeight = constraints.constrainHeight(placeable.height)
        layout(measuredWidth, measuredHeight) {
            placeable.placeRelative(0, 0)
        }
    }

/**
 * 只响应未被子级消费的点击 (子级按钮/歌词等消费后不触发); 用于"面板打开时点击外部关闭"。
 * 消费语义: down 被子级消费 (requireUnconsumed=true) 时直接跳过; up 未取消 (非拖动) 才回调。
 */
private fun Modifier.tapOnUnconsumed(onTap: () -> Unit): Modifier = pointerInput(onTap) {
    awaitEachGesture {
        // requireUnconsumed=true 已保证子级消费的 down 不会返回, 无需再判空
        awaitFirstDown(requireUnconsumed = true)
        val up = waitForUpOrCancellation()
        if (up != null) onTap()
    }
}
