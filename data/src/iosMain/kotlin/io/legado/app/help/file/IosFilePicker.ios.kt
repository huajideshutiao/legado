@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.legado.app.help.file

import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.atomic

import io.legado.app.help.topMostViewController
import kotlinx.cinterop.readBytes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.IOException
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerMode
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import io.legado.app.utils.File

/**
 * iOS 端文件选择器桥接: 用 [UIDocumentPickerViewController] 选文件, suspend 封装回调。
 *
 * # 模式参考
 * - UIKit present 必须主线程: `dispatch_async(dispatch_get_main_queue())` 切主线程 +
 *   [topMostViewController] 取顶层 vc (共用 [IosPlatformOps.ios.kt] 下沉的顶层函数);
 * - [io.legado.app.help.http.OkHttpUtils.kt] `KmpCall.await`: `suspendCancellableCoroutine`
 *   回调转 suspend 模式。
 *
 * # 设计要点
 * - **主线程**: UIKit present 必须主线程, 用 `dispatch_async(dispatch_get_main_queue())` 切换;
 * - **选择模式**: `asCopy=true` 把文件复制到沙盒临时目录; `asCopy=false` 原地打开并回传受 security scope 保护的原 URL;
 *   原地模式须先持久化 bookmark, 后续访问由授权租约完成;
 * - **delegate 强引用**: `picker.delegate` 是 weak 引用, 用 [activeDelegates] 持有强引用防止
 *   Kotlin/Native tracing GC 回收 delegate 导致回调失效 (自引用不构成 GC root, 需外部持有);
 * - **取消**: 协程取消时调 `picker.dismissViewControllerAnimated` 关闭弹窗, delegate 回调 resume 为 no-op。
 *
 * # macOS 编译验证 (Windows 无法编译 iOS target)
 * ```
 * ./gradlew :data:compileKotlinIosArm64
 * ```
 */
private val activeDelegates = mutableListOf<Any>()

// 三入口共用一次系统选择器占用: 已 present 的面板在真实 didPick/WasCancelled 前不释放。
private val pickerGate = Mutex()
private class PickerLease(private val gate: Mutex) {
    private val released = atomic(false)
    fun release() {
        if (released.compareAndSet(false, true)) gate.unlock()
    }

}

/**
 * 弹 [UIDocumentPickerViewController] 选文件, 返回选中的 [NSURL] 列表。
 *
 * @param contentTypes UTI 字符串列表 (如 "public.json", "public.text"), 用现代 opening API 过滤可选文件类型;
 * @param allowsMultiple 是否允许多选 (默认 false)
 * @param asCopy true 将文件复制到沙盒临时目录; false 原地打开并回传 security-scoped URL
 * @return 选中的 [NSURL] 列表, 用户取消返回 null
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
suspend fun pickDocuments(
    contentTypes: List<String>,
    allowsMultiple: Boolean = false,
    asCopy: Boolean = true,
): List<NSURL>? {
    pickerGate.lock()
    val lease = PickerLease(pickerGate)
    return suspendCancellableCoroutine { block ->
    // 持有 picker 引用, 供协程取消时 dismiss (dispatch_async 异步, picker 在主线程块内才创建)
    var pickerRef: UIDocumentPickerViewController? = null
    var delegateRef: DocumentPickerDelegate? = null
    dispatch_async(dispatch_get_main_queue()) {
        if (!block.isActive) {
            lease.release()
            return@dispatch_async
        }
        val vc = topMostViewController()
        if (vc == null || vc.viewIfLoaded?.window == null) {
            // 无可用界面/未挂窗口不是用户取消: 如实失败, 不返回 null 冒充取消
            lease.release()
            if (block.isActive) block.resumeWithException(IOException("顶层视图不可呈现, 无法弹出文件选择面板"))
            return@dispatch_async
        }
        val identifiers = contentTypes.distinct()
        val types = identifiers.mapNotNull { UTType.typeWithIdentifier(it) }.toMutableList()
        if (types.size < identifiers.size) {
            UTType.typeWithIdentifier("public.item")?.let { itemType ->
                if (types.none { it == itemType }) types += itemType
            }
        }
        if (types.isEmpty()) {
            UTType.typeWithIdentifier("public.item")?.let { types += it }
        }
        val picker = UIDocumentPickerViewController(
            forOpeningContentTypes = types,
            asCopy = asCopy,
        )
        picker.allowsMultipleSelection = allowsMultiple
        pickerRef = picker
        // holder 让 delegate 回调内引用自身以从 activeDelegates 移除 (避免自引用防 GC 失效)
        val holder = mutableListOf<Any?>()
        val delegate = DocumentPickerDelegate(
            onPick = { urls ->
                holder.firstOrNull()?.let { activeDelegates.remove(it) }
                lease.release()
                // 复制模式产生的临时件若在消费前取消需要删除; 原地模式的 URL 属于用户原文件, 绝不删除。
                block.resume(urls) { _, value, _ ->
                    if (asCopy) {
                        value.forEach { url ->
                            runCatching { NSFileManager.defaultManager.removeItemAtURL(url, null) }
                        }
                    }
                }
            },
            onCancel = {
                holder.firstOrNull()?.let { activeDelegates.remove(it) }
                lease.release()
                if (block.isActive) block.resume(null)
            },
        )
        delegateRef = delegate
        holder.add(delegate)
        activeDelegates.add(delegate)
        picker.delegate = delegate
        vc.presentViewController(picker, animated = true, completion = null)
    }
    // 协程取消: dismiss 已 present 的 picker (pickerRef 可能为 null, 表示主线程块尚未执行)
    block.invokeOnCancellation {
        dispatch_async(dispatch_get_main_queue()) {
            val picker = pickerRef
            if (picker == null) {
                // 尚未 present: 没有平台作业, 可以撤强引用并释放占用
                delegateRef?.let { activeDelegates.remove(it) }
                lease.release()
            }
            // 已 present 时不程序 dismiss: UIDocumentPicker 无“程序关闭即作业终止”的
            // 一手合同, 保留 delegate 等真实 didPick/WasCancelled 排空; 晚到 URL 由 resume onCancellation 清
        }
    }
    }
}

/**
 * 读取选中文件的内容为 [ByteArray]。
 *
 * 用 [NSData.dataWithContentsOfURL] 读取 (仅复制模式下文件已在沙盒临时目录; 原地 URL 必须由调用方先起 security scope);
 * NSData → ByteArray 用 `bytes.readBytes` 拷贝 (模式同 [IosImageOps.toByteArray])。
 *
 * @param url 从 [pickDocuments] 返回的 [NSURL]
 * @return 文件字节内容, 读取失败返回 null
 */
fun pickDocumentContent(url: NSURL): ByteArray? {
    val nsData = NSData.dataWithContentsOfURL(url) ?: return null
    val size = nsData.length.toInt()
    if (size == 0) return ByteArray(0)
    return nsData.bytes?.readBytes(size) ?: ByteArray(0)
}

/**
 * 弹 [UIDocumentPickerViewController] 选目录 (书籍保存位置等场景), 返回选中的 [NSURL]。
 *
 * 与 [pickDocuments] 区别:
 * - **模式**: 用 [UIDocumentPickerMode.Open] (Import 模式不支持目录);
 * - **UTI**: "public.folder" 过滤可选目录 (kUTTypeFolder);
 * - **单选**: 目录选择不允许多选 (allowsMultipleSelection = false);
 * - **Security-Scoped**: Open 模式返回的 [NSURL] 是 security-scoped URL,
 *   调用方访问前需 `startAccessingSecurityScopedResource()`, 用完 `stopAccessingSecurityScopedResource()`;
 *   持久化访问 (app 重启后) 需 `bookmarkData()` 保存 bookmark, 下次 `startAccessingSecurityScopedBookmark` 恢复。
 *
 * 对照 app 端 [io.legado.app.ui.file.HandleFileDialog.selectDocTree]
 * (`ActivityResultContracts.OpenDocumentTree`) + `takePersistableUriPermission`。
 *
 * @return 选中的目录 [NSURL], 用户取消返回 null
 */
suspend fun pickDirectory(): NSURL? {
    pickerGate.lock()
    val lease = PickerLease(pickerGate)
    return suspendCancellableCoroutine { block ->
    var pickerRef: UIDocumentPickerViewController? = null
    var delegateRef: DocumentPickerDelegate? = null
    dispatch_async(dispatch_get_main_queue()) {
        if (!block.isActive) {
            lease.release()
            return@dispatch_async
        }
        val vc = topMostViewController()
        if (vc == null || vc.viewIfLoaded?.window == null) {
            // 无可用界面/未挂窗口不是用户取消: 如实失败
            lease.release()
            if (block.isActive) block.resumeWithException(IOException("顶层视图不可呈现, 无法弹出目录选择面板"))
            return@dispatch_async
        }
        @Suppress("DEPRECATION")
        val picker = UIDocumentPickerViewController(
            documentTypes = listOf("public.folder"),
            inMode = UIDocumentPickerMode.UIDocumentPickerModeOpen,
        )
        picker.allowsMultipleSelection = false
        pickerRef = picker
        val holder = mutableListOf<Any?>()
        val delegate = DocumentPickerDelegate(
            onPick = { urls ->
                holder.firstOrNull()?.let { activeDelegates.remove(it) }
                lease.release()
                if (block.isActive) block.resume(urls.firstOrNull())
            },
            onCancel = {
                holder.firstOrNull()?.let { activeDelegates.remove(it) }
                lease.release()
                if (block.isActive) block.resume(null)
            },
        )
        delegateRef = delegate
        holder.add(delegate)
        activeDelegates.add(delegate)
        picker.delegate = delegate
        vc.presentViewController(picker, animated = true, completion = null)
    }
    block.invokeOnCancellation {
        dispatch_async(dispatch_get_main_queue()) {
            if (pickerRef == null) {
                delegateRef?.let { activeDelegates.remove(it) }
                lease.release()
            }
            // 已 present: 保留 delegate/占用, 等真实 didPick/WasCancelled 释放
        }
    }
    }
}

/**
 * 弹系统"文件"面板把内容导出到用户选定位置 (对照 desktop `FileDialog(SAVE)`)。
 *
 * 两步: 先由 [write] 把内容写进沙盒临时目录 (`NSTemporaryDirectory()/legado-export/<fileName>`),
 * 再弹 `UIDocumentPickerViewController(forExportingURLs:)` 让用户挑目标位置 (iOS "文件" app,
 * 含 iCloud Drive / 本机 / 第三方网盘)。系统把临时文件**拷贝**到目标位置, 临时文件仍归我们管,
 * 弹窗关闭后即刻删除。
 *
 * 与 [pickDocuments] 的结构差异:
 * - **模式**: `forExportingURLs:` 专用构造器 (非 documentTypes/inMode), 无需声明 UTI;
 * - **回调语义**: 用户完成保存时 `didPickDocumentsAtURLs` 带回目标 URL, 取消时
 *   `documentPickerWasCancelled`。
 *
 * @param fileName 建议文件名 (含扩展名, 如 "bookSource.json")
 * @param write 把内容写进给定的临时文件 (系统随后按用户选择拷贝出去)
 * @return 保存后的目标地址 (目标 URL 串); 用户取消返回 null
 * @throws IOException 临时文件准备失败或拿不到顶层视图 (无法弹出面板)
 */
suspend fun exportToUser(fileName: String, write: (File) -> Unit): String? {
    pickerGate.lock()
    val lease = PickerLease(pickerGate)
    // 锁的空闲快路径不检查取消: 取到占用后先确认本次消费仍有资格, 否则不得开始写
    try {
        currentCoroutineContext().ensureActive()
    } catch (e: Throwable) {
        lease.release()
        throw e
    }
    // 1. 写本次导出独占的沙盒临时件 (kotlin.io.File 走 POSIX fs, 与 nativeMain FileDownloader 同模式)
    val tmpDir = File(
        NSTemporaryDirectory().trimEnd('/') + "/legado-export/req-" +
            systemCurrentTimeMillis() + "-" + exportSequence.incrementAndGet()
    )
    val tmpFile = File(tmpDir.path + "/" + fileName)
    runCatching {
        tmpDir.mkdirs()
        write(tmpFile)
    }.getOrElse { e ->
        // 准备阶段失败: 未送平台, 可立即清本次目录并释放占用后如实抛错
        runCatching { tmpDir.deleteRecursively() }
        lease.release()
        throw IOException("准备导出文件失败: ${e.message}", e)
    }

    // 写入已真实结束; 若消费方在华档前已取消, 清本次目录并归还占用, 不再启动平台作业
    try {
        currentCoroutineContext().ensureActive()
    } catch (e: Throwable) {
        runCatching { tmpDir.deleteRecursively() }
        lease.release()
        throw e
    }

    // 2. 弹系统保存器 (结构照抄 pickDocuments: 主线程 present + activeDelegates 强引用 + 取消 dismiss)
    var handedOff = false
    fun cleanupPrepared() {
        if (!handedOff) runCatching { tmpDir.deleteRecursively() }
    }
    val saved = suspendCancellableCoroutine<String?> { block ->
        var pickerRef: UIDocumentPickerViewController? = null
        var delegateRef: DocumentPickerDelegate? = null
            dispatch_async(dispatch_get_main_queue()) {
            if (!block.isActive) {
                // 尚未展示: 本次准备目录没有交给平台, 立即清理并释放占用
                cleanupPrepared()
                lease.release()
                return@dispatch_async
            }
            val vc = topMostViewController()
            if (vc == null || vc.viewIfLoaded?.window == null) {
                cleanupPrepared()
                lease.release()
                if (block.isActive) {
                    block.resumeWithException(IOException("顶层视图不可呈现, 无法弹出导出面板"))
                }
                return@dispatch_async
            }
            val srcUrl = NSURL.fileURLWithPath(tmpFile.path)
            val picker = UIDocumentPickerViewController(forExportingURLs = listOf(srcUrl))
            pickerRef = picker
            val holder = mutableListOf<Any?>()
            val delegate = DocumentPickerDelegate(
                // 导出完成: 系统回传目标 URL
                onPick = { urls ->
                    holder.firstOrNull()?.let { activeDelegates.remove(it) }
                    // 成功回执: 系统已完成拷贝; 即使 resume 被取消丢弃, 本次准备目录也可立即清
                    handedOff = true
                    runCatching { tmpDir.deleteRecursively() }
                    lease.release()
                    if (block.isActive) block.resume(urls.firstOrNull()?.absoluteString)
                },
                onCancel = {
                    holder.firstOrNull()?.let { activeDelegates.remove(it) }
                    // 用户取消: 平台不会继续拷贝, 本次准备目录可立即清
                    cleanupPrepared()
                    lease.release()
                    if (block.isActive) block.resume(null)
                },
            )
            delegateRef = delegate
            holder.add(delegate)
            activeDelegates.add(delegate)
            picker.delegate = delegate
            vc.presentViewController(picker, animated = true, completion = null)
        }
        block.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                val picker = pickerRef
                if (picker == null) {
                    // 尚未进入主线程 present: 无平台作业, 撤强引用并清本次准备目录
                    delegateRef?.let { activeDelegates.remove(it) }
                    cleanupPrepared()
                    lease.release()
                }
                // pickerRef 非空但 presentation completion 尚未确认 accepted 时:
                // 不释放/不清, 交给 completion 判定; accepted 后保留责任到真实 didPick/WasCancelled
            }
        }
    }

    // 3. didPick 成功回执: 系统已把副本放到目标位置 (官方文档), 本次准备件可清;
    //    取消/dismiss 不是完成回执, 来源留给系统临时目录清理
    if (saved != null) {
        runCatching { tmpDir.deleteRecursively() }
    }
    return saved
}

/** 导出准备件序号: 同一毫秒内并发导出也各有独立目录。 */
private val exportSequence = atomic(0L)

/**
 * [UIDocumentPickerDelegate] 实现: 桥接 UIKit 回调到 suspend continuation。
 *
 * Kotlin/Native 实现 ObjC 协议用 `NSObject() + Protocol` 形式,
 * 方法签名与 [UIDocumentPickerDelegateProtocol] 一致 (K/N 自动映射 ObjC 方法名)。
 */
private class DocumentPickerDelegate(
    private val onPick: (List<NSURL>) -> Unit,
    private val onCancel: () -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {

    private var completed = false

    override fun documentPicker(
        controller: UIDocumentPickerViewController,
        didPickDocumentsAtURLs: List<*>,
    ) {
        if (completed) return
        completed = true
        @Suppress("UNCHECKED_CAST")
        onPick(didPickDocumentsAtURLs as List<NSURL>)
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        if (completed) return
        completed = true
        onCancel()
    }
}
