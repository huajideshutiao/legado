package io.legado.app.ui.book.info

import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.style.TextOverflow
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isVideo
import io.legado.app.help.image.ImageBitmapLoader
import io.legado.app.help.image.clearImageLoadFailed
import io.legado.app.help.toast.Toasters
import io.legado.app.ui.bookshelf.CoverSlotRatio
import io.legado.app.ui.bookshelf.LocalBookCoverSlot
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import io.legado.app.ui.reader.ReaderImageActionMenu
import io.legado.app.ui.reader.ReaderImageActions
import io.legado.app.ui.reader.readerMenuAnchor
import io.legado.app.ui.root.PlatformServiceProviders
import io.legado.app.ui.root.imageSaveFileName
import kotlinx.coroutines.launch
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.image_loading_error
import legado.ui.generated.resources.loading_error
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/*
 * BookInfoScreen L3 slot 的 CompositionLocal: 模糊封面背景。
 *
 * 宿主端用 [CompositionLocalProvider] 覆盖注入平台实现 —— 模糊封面背景: app `BookInfoBlurCoverBg`,
 * desktop/iOS/鸿蒙 `SharedBlurCoverBg`。简介内整宽图各端共用 `SharedIntroImage`, 不经 slot。
 * 供 shared 路由 [io.legado.app.ui.route.BookInfoRoute] 渲染, 避免 shared 路由硬编码平台组件。
 *
 * 模式参考 [io.legado.app.ui.bookshelf.LocalBookCoverSlot] / [io.legado.app.ui.browser.LocalWebViewSlot]。
 */

/**
 * 模糊封面背景 slot。
 *
 * 签名 `(Book?, Int, Boolean, Boolean, Modifier, Boolean) -> Unit` 对齐 app 端 [BookInfoBlurCoverBg] 入参:
 * - [Book]: 当前书籍 (可能为 null)
 * - Int: coverTick, 封面重载 key (对照 activity.coverTick)
 * - Boolean: inBookshelf, 是否在书架 (对照 activity.viewModel.inBookshelf)
 * - Boolean: isEInkMode, E-Ink 模式跳过模糊加载
 * - [Modifier]: 调用方传入的尺寸约束 (fillMaxSize 或 fillMaxWidth+height(300.dp))
 * - Boolean: land, 横屏布局 (左半列铺满, 渐变改水平; 竖屏顶部条垂直渐变)。
 *   2026-08 用户反馈: 横屏整列套垂直渐变 → 从上到下越来越黑, 与原版行为不符
 *
 * 实现须按自身绘制条件写回 [LocalBlurCoverPainted] (画出封面=true, 未画出=false):
 * 未画出而写成 true 会让顶栏白字压在页面底色上不可读; 画出而忘了写回则顶栏一直停在主题色
 * (在深色模糊封面上与默认背景同色, 字看不见)。
 */
val LocalBlurCoverBgSlot =
    staticCompositionLocalOf<@Composable (Book?, Int, Boolean, Boolean, Modifier, Boolean) -> Unit> {
        // 未注入即报错: 四端都在宿主根注入实现, 缺注入属配置错误, 不能靠"不画背景"蒙过去
        error("LocalBlurCoverBgSlot not provided, inject it at the host root")
    }

/**
 * 书籍详情封面: 委托书架通用封面 slot ([LocalBookCoverSlot], 默认 SharedBookCover)。
 *
 * [coverTick] 只作为封面重载信号传给组件 (reloadTick 不参与已解位图的 remember 键), **不再当组合键**
 * 销毁子树: 旧实现 `key(bookUrl, coverTick)` 会在每次计数变化时丢掉已解位图, 首帧退回默认封面 ——
 * 共享元素飞行中即为可见闪图; 改为传 reloadTick 后行为对照原版 ImageView: 旧图保留到新图就绪。
 * 原平台注入端点已随封面统一删除, 各端共用本实现。
 */
@Composable
fun BookInfoCover(
    book: Book?,
    coverTick: Int,
    modifier: Modifier,
) {
    if (book == null) return
    val coverSlot = LocalBookCoverSlot.current
    coverSlot(book, modifier, if (book.isVideo) CoverSlotRatio.AUTO else CoverSlotRatio.NOVEL, coverTick)
}

/**
 * 简介内整宽图: 走 [ImageBitmapLoader] 加载, 渲染为 Compose Image。
 *
 * 单击查看大图; 长按弹与正文图片同一套浮动菜单 (查看/刷新/保存), 见 [ReaderImageActionMenu]。
 * 未出图分两态, 共用同一占位高度 (不跳变): 加载中显示截断的图片地址, 加载失败显示错误图。
 * 两态均不铺底色。
 */
@Composable
fun SharedIntroImage(
    src: String,
    onClick: () -> Unit,
) {
    var bitmap by remember(src) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(src) { mutableStateOf(false) }
    // 刷新: 撤销失败记录后重跑一次加载 (失败表会挡下 10 分钟内的重试)
    var reloadTick by remember(src) { mutableIntStateOf(0) }
    var rootOffset by remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(src, reloadTick) {
        if (src.isBlank()) return@LaunchedEffect
        bitmap = null
        failed = false
        // 走 ImageBitmapLoader (内置栅格解码 + svg 兜底, 各端一致); data: URI 早返回解析
        val bmp = ImageBitmapLoader().loadBitmap(
            url = src,
            book = null,
            bookSource = null,
            isCover = false,
            widthPx = 0,
            heightPx = 0,
            useBitmapCache = true,
        )
        bitmap = bmp
        failed = bmp == null
    }
    // 单击与长按由同一个点击识别器处理 (两个识别器叠加会让内层先消费按下, 单击失效);
    // 长按点由 Initial 通道的观察节点记录 —— 该通道不消费事件, 不影响点击识别
    val currentOnClick by rememberUpdatedState(onClick)
    val pressPoint = remember { mutableStateOf(Offset.Zero) }
    val imageInput = Modifier
        .onGloballyPositioned { rootOffset = it.positionInRoot() }
        .pointerInput(Unit) {
            awaitEachGesture {
                pressPoint.value = awaitFirstDown(pass = PointerEventPass.Initial).position
            }
        }
        .combinedClickable(
            onClick = { currentOnClick() },
            onLongClick = {
                val point = rootOffset + pressPoint.value
                ReaderImageActionMenu.show(
                    // 与正文图片长按同一锚点规则 (长按点周围 40px 方区)
                    anchor = readerMenuAnchor(point.x, point.y),
                    actions = ReaderImageActions(
                        view = { currentOnClick() },
                        refresh = {
                            clearImageLoadFailed(src)
                            reloadTick++
                        },
                        save = {
                            scope.launch {
                                val bytes = ImageBitmapLoader()
                                    .loadBytes(src, null, null, isCover = false)
                                if (bytes == null) {
                                    Toasters.get().toast("保存图片失败")
                                } else {
                                    val files = PlatformServiceProviders.get().files
                                    when (
                                        files.saveImageToUser(
                                            imageSaveFileName(src, bytes), bytes
                                        )
                                    ) {
                                        true -> Toasters.get().toast("保存成功")
                                        false -> Toasters.get().toast("保存图片失败")
                                        else -> Unit
                                    }
                                }
                            }
                        },
                    ),
                    // 详情页不在阅读页内, 不走阅读页的"取消选择"收尾
                    onFinish = {},
                )
            },
        )
    val bmp = bitmap
    if (bmp != null) {
        DisableSelection {
            Image(
                bitmap = bmp,
                contentDescription = null,
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = DesignTokens.spacingXs)
                    .then(imageInput),
            )
        }
    } else {
        // 未出图: 两态共用同一高度且不铺底色, 加载完成/失败切换时简介不抽动
        DisableSelection {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(DesignTokens.viewHeightMax)
                    .then(imageInput),
                contentAlignment = Alignment.Center,
            ) {
                if (failed) {
                    Image(
                        painter = painterResource(Res.drawable.image_loading_error),
                        contentDescription = stringResource(Res.string.loading_error),
                        modifier = Modifier.size(DesignTokens.viewHeightMax),
                    )
                } else {
                    // 不引入新 string key: 只显示地址前段, 超长由 ellipsis 收尾
                    // (data: URI 会很长, 整段交给单行排版只是浪费); 截到代理对前避免半个字符
                    Text(
                        text = src.take(40).dropLastWhile { it.isHighSurrogate() },
                        color = AppTheme.colors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = DesignTokens.spacingDefault),
                    )
                }
            }
        }
    }
}
