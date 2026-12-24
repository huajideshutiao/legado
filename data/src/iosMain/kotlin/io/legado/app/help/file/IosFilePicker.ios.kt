@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class,
)

package io.legado.app.help.file

import io.legado.app.help.topMostViewController
import io.legado.app.utils.File
import io.legado.app.utils.ignoreError
import io.legado.app.utils.systemCurrentTimeMillis
import kotlin.native.ref.WeakReference
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.readBytes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import okio.IOException
import okio.Path.Companion.toPath
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSIndexPath
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.UIKit.UIAction
import platform.UIKit.UIAdaptivePresentationControllerDelegateProtocol
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDefault
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIBarButtonItem
import platform.UIKit.UIBarButtonSystemItem
import platform.UIKit.UIColor
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIImage
import platform.UIKit.UINavigationController
import platform.UIKit.UIPresentationController
import platform.UIKit.UITableView
import platform.UIKit.UITableViewCell
import platform.UIKit.UITableViewCellAccessoryType
import platform.UIKit.UITableViewCellSelectionStyle
import platform.UIKit.UITableViewCellStyle
import platform.UIKit.UITableViewController
import platform.UIKit.UITableViewStyle
import platform.UIKit.UITextField
import platform.UIKit.labelColor
import platform.UIKit.navigationItem
import platform.UIKit.presentationController
import platform.UIKit.row
import platform.UIKit.secondaryLabelColor
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

val IOS_SANDBOX_INTERNAL_DIRS: Set<String> = setOf(
    "book_cache", "cache_manager", "covers", "customImg", "ruleData", "compat", "backup", "bg", "log", "Inbox",
)

// picker.delegate / presentationController.delegate 均为 weak, 需外部强引用防止 K/N GC 提前回收
private val activeDelegates = mutableListOf<Any>()

private val pickerGate = Mutex()

private class PickerLease(private val gate: Mutex) {
    private val released = atomic(false)
    fun release() {
        if (released.compareAndSet(false, true)) gate.unlock()
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
suspend fun pickDocuments(
    contentTypes: List<String>,
    allowsMultiple: Boolean = false,
): List<NSURL>? {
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
                lease.release()
                if (block.isActive) block.resumeWithException(IOException("顶层视图不可呈现, 无法弹出文件选择面板"))
                return@dispatch_async
            }
            val identifiers = contentTypes.distinct()
            val types = identifiers.mapNotNull { UTType.typeWithIdentifier(it) }.toMutableList()
            if (types.size < identifiers.size || types.isEmpty()) {
                UTType.typeWithIdentifier("public.data")?.let { dataType ->
                    if (types.none { it == dataType }) types += dataType
                }
            }
            val picker = UIDocumentPickerViewController(
                forOpeningContentTypes = types,
                asCopy = true,
            )
            picker.allowsMultipleSelection = allowsMultiple
            pickerRef = picker
            val holder = mutableListOf<Any?>()
            val delegate = DocumentPickerDelegate(
                onPick = { urls ->
                    holder.firstOrNull()?.let { activeDelegates.remove(it) }
                    lease.release()
                    block.resume(urls) { _, value, _ ->
                        value.forEach { url ->
                            ignoreError { NSFileManager.defaultManager.removeItemAtURL(url, null) }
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
            picker.presentationController?.delegate = delegate
            vc.presentViewController(picker, animated = true, completion = null)
        }
        block.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                if (pickerRef == null) {
                    delegateRef?.let { activeDelegates.remove(it) }
                    lease.release()
                }
            }
        }
    }
}

fun pickDocumentContent(url: NSURL): ByteArray? {
    val nsData = NSData.dataWithContentsOfURL(url) ?: return null
    val size = nsData.length.toInt()
    if (size == 0) return ByteArray(0)
    return nsData.bytes?.readBytes(size) ?: ByteArray(0)
}

suspend fun pickSandboxDirectory(
    initialDir: String? = null,
    title: String = "选择目录",
): String? {
    pickerGate.lock()
    val lease = PickerLease(pickerGate)
    return suspendCancellableCoroutine { block ->
        var navRef: UINavigationController? = null
        var delegateRef: PresentationDismissDelegate? = null
        var completed = false

        fun finish(result: String?, dismiss: Boolean) {
            if (completed) return
            completed = true
            val nav = navRef
            navRef = null
            val complete = {
                delegateRef?.let { activeDelegates.remove(it) }
                delegateRef = null
                lease.release()
                if (block.isActive) block.resume(result)
            }
            if (dismiss && nav != null && nav.presentingViewController != null) {
                nav.dismissViewControllerAnimated(true, completion = complete)
            } else {
                complete()
            }
        }

        dispatch_async(dispatch_get_main_queue()) {
            if (!block.isActive) {
                lease.release()
                return@dispatch_async
            }
            val vc = topMostViewController()
            if (vc == null || vc.viewIfLoaded?.window == null) {
                lease.release()
                if (block.isActive) block.resumeWithException(IOException("顶层视图不可呈现, 无法弹出目录选择面板"))
                return@dispatch_async
            }
            val rootDir = File(AppFilesDirs.get().filesDir).apply { mkdirs() }
            val rootCanonical = normalizeDirPath(rootDir.path)
            val chain = buildDirChain(rootDir, rootCanonical, initialDir)

            lateinit var makeController: (File, Boolean) -> SandboxDirListController
            makeController = { dir, isRoot ->
                val rel = relativeDirLabel(rootCanonical, dir.path)
                SandboxDirListController(
                    dir = dir,
                    isRoot = isRoot,
                    navTitle = if (isRoot) title else dir.name,
                    headerHint = if (rel.isEmpty()) {
                        "位置：我的 iPhone → Legado（可在「文件」App 管理）"
                    } else {
                        "位置：我的 iPhone → Legado/$rel"
                    },
                    onSelect = { path -> finish(path, dismiss = true) },
                    onCancel = { finish(null, dismiss = true) },
                    onPush = { child ->
                        navRef?.pushViewController(makeController(child, false), animated = true)
                    },
                )
            }

            val controllers = chain.mapIndexed { index, dir -> makeController(dir, index == 0) }
            val nav = UINavigationController()
            nav.setViewControllers(controllers, animated = false)
            navRef = nav
            val dismissDelegate = PresentationDismissDelegate { finish(null, dismiss = false) }
            delegateRef = dismissDelegate
            activeDelegates.add(dismissDelegate)
            nav.presentationController?.delegate = dismissDelegate
            vc.presentViewController(nav, animated = true, completion = null)
        }
        block.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                finish(null, dismiss = true)
            }
        }
    }
}

private fun normalizeDirPath(path: String): String =
    File(path).absolutePath.toPath(normalize = true).toString().trimEnd('/')

private fun relativeDirLabel(rootCanonical: String, path: String): String {
    val norm = normalizeDirPath(path)
    return if (norm.startsWith("$rootCanonical/")) norm.removePrefix("$rootCanonical/") else ""
}

private fun buildDirChain(rootDir: File, rootCanonical: String, initialDir: String?): List<File> {
    if (initialDir.isNullOrBlank() || !File(initialDir).isDirectory) return listOf(rootDir)
    val norm = normalizeDirPath(initialDir)
    if (norm == rootCanonical || !norm.startsWith("$rootCanonical/")) return listOf(rootDir)
    val segments = norm.removePrefix("$rootCanonical/").split('/').filter { it.isNotEmpty() }
    val chain = mutableListOf(rootDir)
    var current = rootDir
    for (seg in segments) {
        val next = File(current, seg)
        if (!next.isDirectory) break
        current = next
        chain += current
    }
    return chain
}

private class SandboxDirListController(
    private val dir: File,
    private val isRoot: Boolean,
    private val navTitle: String,
    private val headerHint: String,
    private val onSelect: (String) -> Unit,
    private val onCancel: () -> Unit,
    private val onPush: (File) -> Unit,
) : UITableViewController(style = UITableViewStyle.UITableViewStyleInsetGrouped) {

    private var subDirs: List<File> = emptyList()

    override fun viewDidLoad() {
        super.viewDidLoad()
        navigationItem.title = navTitle
        val cancel = onCancel
        val select = onSelect
        val currentPath = dir.path
        val weakSelf = WeakReference(this)
        if (isRoot) {
            navigationItem.leftBarButtonItem = UIBarButtonItem(
                barButtonSystemItem = UIBarButtonSystemItem.UIBarButtonSystemItemCancel,
                primaryAction = UIAction.actionWithHandler { _ -> cancel() },
            )
        }
        val selectItem = UIBarButtonItem(
            primaryAction = UIAction.actionWithTitle(
                title = "选定",
                image = null,
                identifier = null,
            ) { _ -> select(currentPath) },
        )
        val addItem = UIBarButtonItem(
            barButtonSystemItem = UIBarButtonSystemItem.UIBarButtonSystemItemAdd,
            primaryAction = UIAction.actionWithHandler { _ -> weakSelf.get()?.promptCreateDir() },
        )
        navigationItem.rightBarButtonItems = listOf(selectItem, addItem)
        reloadDirs()
    }

    private fun reloadDirs() {
        subDirs = dir.listFiles().orEmpty()
            .filter {
                it.isDirectory &&
                    !it.name.startsWith(".") &&
                    (!isRoot || it.name !in IOS_SANDBOX_INTERNAL_DIRS)
            }
            .sortedBy { it.name.lowercase() }
        tableView.reloadData()
    }

    private fun showError(message: String) {
        val alert = UIAlertController.alertControllerWithTitle(
            title = null,
            message = message,
            preferredStyle = UIAlertControllerStyleAlert,
        )
        alert.addAction(
            UIAlertAction.actionWithTitle(
                title = "确定",
                style = UIAlertActionStyleDefault,
                handler = { _ -> },
            )
        )
        presentViewController(alert, animated = true, completion = null)
    }

    private fun promptCreateDir() {
        val alert = UIAlertController.alertControllerWithTitle(
            title = "新建文件夹",
            message = null,
            preferredStyle = UIAlertControllerStyleAlert,
        )
        alert.addTextFieldWithConfigurationHandler { field ->
            field?.placeholder = "文件夹名称"
        }
        alert.addAction(
            UIAlertAction.actionWithTitle(
                title = "取消",
                style = UIAlertActionStyleCancel,
                handler = { _ -> },
            )
        )
        val weakSelf = WeakReference(this)
        val weakAlert = WeakReference(alert)
        alert.addAction(
            UIAlertAction.actionWithTitle(
                title = "创建",
                style = UIAlertActionStyleDefault,
                handler = { _ ->
                    val controller = weakSelf.get() ?: return@actionWithTitle
                    val name = (weakAlert.get()?.textFields?.firstOrNull() as? UITextField)
                        ?.text?.trim().orEmpty()
                    if (
                        name.isEmpty() ||
                        name.startsWith(".") ||
                        name.contains('/') ||
                        name.contains('\\') ||
                        (controller.isRoot && name in IOS_SANDBOX_INTERNAL_DIRS)
                    ) {
                        controller.showError("文件夹名称不可用")
                        return@actionWithTitle
                    }
                    val target = File(controller.dir, name)
                    if (!target.isDirectory && !target.mkdirs()) {
                        controller.showError("创建文件夹失败")
                        return@actionWithTitle
                    }
                    controller.reloadDirs()
                },
            )
        )
        presentViewController(alert, animated = true, completion = null)
    }

    @ObjCSignatureOverride
    override fun tableView(tableView: UITableView, numberOfRowsInSection: Long): Long =
        maxOf(1L, subDirs.size.toLong())

    @ObjCSignatureOverride
    override fun tableView(tableView: UITableView, titleForHeaderInSection: Long): String? =
        headerHint

    @ObjCSignatureOverride
    override fun tableView(tableView: UITableView, cellForRowAtIndexPath: NSIndexPath): UITableViewCell {
        val cell = tableView.dequeueReusableCellWithIdentifier("dir")
            ?: UITableViewCell(
                style = UITableViewCellStyle.UITableViewCellStyleDefault,
                reuseIdentifier = "dir",
            )
        if (subDirs.isEmpty()) {
            cell.textLabel?.text = "无子文件夹，可点右上角「选定」或「+」新建"
            cell.textLabel?.textColor = UIColor.secondaryLabelColor
            cell.imageView?.image = null
            cell.accessoryType = UITableViewCellAccessoryType.UITableViewCellAccessoryNone
            cell.selectionStyle = UITableViewCellSelectionStyle.UITableViewCellSelectionStyleNone
        } else {
            val child = subDirs[cellForRowAtIndexPath.row.toInt()]
            cell.textLabel?.text = child.name
            cell.textLabel?.textColor = UIColor.labelColor
            cell.imageView?.image = UIImage.systemImageNamed("folder")
            cell.accessoryType = UITableViewCellAccessoryType.UITableViewCellAccessoryDisclosureIndicator
            cell.selectionStyle = UITableViewCellSelectionStyle.UITableViewCellSelectionStyleDefault
        }
        return cell
    }

    @ObjCSignatureOverride
    override fun tableView(tableView: UITableView, didSelectRowAtIndexPath: NSIndexPath) {
        tableView.deselectRowAtIndexPath(didSelectRowAtIndexPath, animated = true)
        val child = subDirs.getOrNull(didSelectRowAtIndexPath.row.toInt()) ?: return
        onPush(child)
    }
}

suspend fun exportToUser(fileName: String, write: (File) -> Unit): String? {
    pickerGate.lock()
    val lease = PickerLease(pickerGate)
    try {
        currentCoroutineContext().ensureActive()
    } catch (e: Throwable) {
        lease.release()
        throw e
    }
    val tmpDir = File(
        NSTemporaryDirectory().trimEnd('/') + "/legado-export/req-" +
            systemCurrentTimeMillis() + "-" + exportSequence.incrementAndGet()
    )
    val tmpFile = File(tmpDir.path + "/" + fileName)
    runCatching {
        tmpDir.mkdirs()
        write(tmpFile)
    }.getOrElse { e ->
        ignoreError { tmpDir.deleteRecursively() }
        lease.release()
        throw IOException("准备导出文件失败: ${e.message}", e)
    }

    try {
        currentCoroutineContext().ensureActive()
    } catch (e: Throwable) {
        ignoreError { tmpDir.deleteRecursively() }
        lease.release()
        throw e
    }

    var handedOff = false
    fun cleanupPrepared() {
        if (!handedOff) ignoreError { tmpDir.deleteRecursively() }
    }
    val saved = suspendCancellableCoroutine<String?> { block ->
        var pickerRef: UIDocumentPickerViewController? = null
        var delegateRef: DocumentPickerDelegate? = null
        dispatch_async(dispatch_get_main_queue()) {
            if (!block.isActive) {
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
                onPick = { urls ->
                    holder.firstOrNull()?.let { activeDelegates.remove(it) }
                    handedOff = true
                    ignoreError { tmpDir.deleteRecursively() }
                    lease.release()
                    if (block.isActive) block.resume(urls.firstOrNull()?.absoluteString)
                },
                onCancel = {
                    holder.firstOrNull()?.let { activeDelegates.remove(it) }
                    cleanupPrepared()
                    lease.release()
                    if (block.isActive) block.resume(null)
                },
            )
            delegateRef = delegate
            holder.add(delegate)
            activeDelegates.add(delegate)
            picker.delegate = delegate
            picker.presentationController?.delegate = delegate
            vc.presentViewController(picker, animated = true, completion = null)
        }
        block.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                if (pickerRef == null) {
                    delegateRef?.let { activeDelegates.remove(it) }
                    cleanupPrepared()
                    lease.release()
                }
            }
        }
    }

    if (saved != null) {
        ignoreError { tmpDir.deleteRecursively() }
    }
    return saved
}

private val exportSequence = atomic(0L)

private class PresentationDismissDelegate(
    private val onDismiss: () -> Unit,
) : NSObject(), UIAdaptivePresentationControllerDelegateProtocol {

    override fun presentationControllerDidDismiss(presentationController: UIPresentationController) {
        onDismiss()
    }
}

private class DocumentPickerDelegate(
    private val onPick: (List<NSURL>) -> Unit,
    private val onCancel: () -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol, UIAdaptivePresentationControllerDelegateProtocol {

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

    override fun presentationControllerDidDismiss(presentationController: UIPresentationController) {
        if (completed) return
        completed = true
        onCancel()
    }
}
