package io.legado.app.model.fileBook

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.storage.BackupFileOps
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

/**
 * 临时输入 (解压条目/请求暂存) 的暂存与长期化。
 *
 * - 外部打开单本压缩包条目 / 鸿蒙分享物化件先落缓存暂存目录 (`cacheDir/temp_books/req-...`)，
 *   退出丢弃即删，冷启动回收上轮强杀孤儿，不污染永久目录。
 * - 确认入架或显式批量导入才落应用内长期目录 (`filesDir/books/import-...`)。
 */
object TempBookPersistence {

    private const val TEMP_BOOKS_DIR = "temp_books"
    private val sequence = atomic(0L)
    private val cleaned = atomic(false)
    private val lock = SynchronizedObject()
    private val stagedRequestDirs = mutableSetOf<String>()

    private fun tempBooksRoot(): String {
        val sep = BackupFileOps.separator
        return AppFilesDirs.get().cacheDir.trimEnd('/', '\\') + sep + TEMP_BOOKS_DIR
    }

    private fun decodePercentUtf8(input: String): String {
        if ('%' !in input) return input
        val bytes = ByteArray(input.length * 3)
        var out = 0
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '%' && i + 2 < input.length) {
                val hi = hexDigit(input[i + 1])
                val lo = hexDigit(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    bytes[out++] = ((hi shl 4) or lo).toByte()
                    i += 3
                    continue
                }
            }
            val start = i
            i++
            while (i < input.length && input[i] != '%') i++
            val encoded = input.substring(start, i).encodeToByteArray()
            encoded.copyInto(bytes, out)
            out += encoded.size
        }
        return bytes.decodeToString(0, out)
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun normalizeForCompare(refOrPath: String): String {
        val raw = when {
            refOrPath.startsWith("file:///", ignoreCase = true) -> {
                val tail = decodePercentUtf8(refOrPath.substring("file://".length))
                // Windows: file:///C:/... → C:/...; POSIX: file:///var/... → /var/...
                if (tail.length >= 3 && tail[0] == '/' && tail[2] == ':') tail.substring(1) else tail
            }
            refOrPath.startsWith("file://", ignoreCase = true) ->
                decodePercentUtf8(refOrPath.substring("file://".length))
            refOrPath.startsWith("file:/", ignoreCase = true) -> {
                val tail = decodePercentUtf8(refOrPath.substring("file:".length))
                if (tail.length >= 3 && tail[0] == '/' && tail[2] == ':') tail.substring(1) else tail
            }
            else -> refOrPath
        }
        return raw.replace('\\', '/').trimEnd('/')
    }

    /** 分配一个新的应用内长期目标文件路径 (`filesDir/books/import-<ts>-<seq>/<fileName>`)。 */
    fun newPersistentTargetPath(fileName: String): String {
        val sep = BackupFileOps.separator
        val dir = AppFilesDirs.get().filesDir.trimEnd('/', '\\') + sep + "books"
        BackupFileOps.createFolderIfNotExist(dir)
        val requestDir = dir + sep + "import-" + systemCurrentTimeMillis() + "-" +
            sequence.incrementAndGet()
        BackupFileOps.createFolderIfNotExist(requestDir)
        return requestDir + sep + fileName
    }

    /**
     * 把 [tempPath] 复制为应用内长期文件，保留原文件名供展示，返回长期文件路径。
     */
    fun persist(tempPath: String, fileName: String, parent: Job? = null): String {
        val target = newPersistentTargetPath(fileName)
        BackupFileOps.copyFile(tempPath, target, parent)
        return target
    }

    /**
     * 把外部临时条目复制到缓存暂存目录 (`cacheDir/temp_books/req-<ts>-<seq>/<fileName>`)，
     * 供未入架临时阅读；退出丢弃或入架迁移后清理。
     */
    fun stageTemporary(sourcePath: String, fileName: String, parent: Job? = null): String {
        val sep = BackupFileOps.separator
        val root = tempBooksRoot()
        BackupFileOps.createFolderIfNotExist(root)
        val requestDir = root + sep + "req-" + systemCurrentTimeMillis() + "-" +
            sequence.incrementAndGet()
        BackupFileOps.createFolderIfNotExist(requestDir)
        val target = requestDir + sep + fileName
        BackupFileOps.copyFile(sourcePath, target, parent)
        synchronized(lock) { stagedRequestDirs += normalizeForCompare(requestDir) }
        return target
    }

    fun isStagedTemporary(refOrPath: String): Boolean = stagedRequestDirOf(refOrPath) != null

    /** 若 [targetPath] 位于 `filesDir/books/import-...` 下，删除其独占导入目录（批量入架失败回滚用）。 */
    fun deletePersistentCopy(targetPath: String) {
        val sep = BackupFileOps.separator
        val booksRoot = AppFilesDirs.get().filesDir.trimEnd('/', '\\') + sep + "books"
        val booksRootNorm = normalizeForCompare(booksRoot)
        val targetNorm = normalizeForCompare(targetPath)
        val prefix = "$booksRootNorm/"
        if (!targetNorm.startsWith(prefix)) return
        val firstSeg = targetNorm.substring(prefix.length).substringBefore('/')
        if (!firstSeg.startsWith("import-")) return
        FileUtilsCommon.delete(booksRoot + sep + firstSeg)
    }

    /** 返回 [refOrPath] 在 `temp_books` 下所属的一级请求目录路径，不在暂存区则返回 null。 */
    private fun stagedRequestDirOf(refOrPath: String): String? {
        if (refOrPath.startsWith("content:", ignoreCase = true)) return null
        val root = tempBooksRoot()
        val rootNorm = normalizeForCompare(root)
        val targetNorm = normalizeForCompare(refOrPath)
        val rel = when {
            targetNorm.startsWith("$rootNorm/") -> targetNorm.substring(rootNorm.length + 1)
            // Desktop 便携模式会把 cacheDir 下路径存为相对引用 (如 cache/temp_books/req-.../a.txt)
            targetNorm.startsWith("cache/$TEMP_BOOKS_DIR/") ->
                targetNorm.substring("cache/$TEMP_BOOKS_DIR/".length)
            targetNorm.startsWith("$TEMP_BOOKS_DIR/") ->
                targetNorm.substring("$TEMP_BOOKS_DIR/".length)
            else -> return null
        }
        val firstSeg = rel.substringBefore('/')
        if (firstSeg.isBlank()) return null
        return root + BackupFileOps.separator + firstSeg
    }

    /** 解除本进程活跃保护但不立即硬删（书址迁移后由下次冷启动安全回收，避免后台读取竞态）。 */
    fun unstageTemporary(refOrPath: String) {
        val reqDir = stagedRequestDirOf(refOrPath) ?: return
        synchronized(lock) { stagedRequestDirs -= normalizeForCompare(reqDir) }
    }

    /** 若 [refOrPath] 属于本应用暂存目录，删除其对应请求子目录；绝不触碰外部源文件。 */
    fun deleteStagedTemporary(refOrPath: String) {
        val reqDir = stagedRequestDirOf(refOrPath) ?: return
        synchronized(lock) { stagedRequestDirs -= normalizeForCompare(reqDir) }
        FileUtilsCommon.delete(reqDir)
    }

    /** 冷启动清理上一次进程遗留且未被书架引用的孤儿暂存目录（每进程至多跑一次）。 */
    suspend fun cleanOrphanedTemporaryDirs() {
        if (!cleaned.compareAndSet(false, true)) return
        FileBookProviders.get().cleanOrphanedTransientFiles()
        val root = tempBooksRoot()
        val subDirs = FileUtilsCommon.listSubDirs(root)
        if (subDirs.isEmpty()) return
        val active = synchronized(lock) { stagedRequestDirs.toSet() }
        val referencedDirs = try {
            AppDbProviders.get().bookDao.allBookUrlsWithName()
                .mapNotNull { stagedRequestDirOf(it.bookUrl)?.let(::normalizeForCompare) }
                .toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.put("暂存书籍目录清理中止: 读库失败 ${e.message}", e)
            return
        }
        for (dir in subDirs) {
            val dirNorm = normalizeForCompare(dir)
            if (dirNorm in active || dirNorm in referencedDirs) continue
            FileUtilsCommon.delete(dir)
        }
    }
}
