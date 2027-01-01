package io.legado.app.help.sync

import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.AppWebDavShared
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.ui.compose.platform.syncGetString
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object CloudProgress {

    private const val CONTENT_TYPE_JSON = "application/json"

    suspend fun sync(round: SyncRound, direction: SyncDirection, action: SyncAction): Unit =
        withContext(IoDispatcher) {
            round.checkBinding()
            val books = localShelfBooks()
            if (books.isEmpty()) return@withContext
            val needPush = when (action) {
                SyncAction.SYNC, SyncAction.BOTH -> direction == SyncDirection.PUSH || direction == SyncDirection.BOTH
                SyncAction.OVERWRITE -> true
                SyncAction.RESTORE -> false
            }
            if (needPush) {
                val dirDav = round.webDav(AppWebDavShared.progressDirUrl(round.root))
                if (!dirDav.makeAsDir()) throw WebDavException(syncGetString("cloud_progress_create_dir_failed"))
            }
            for (book in books) {
                currentCoroutineContext().ensureActive()
                syncBook(round, book, direction, action)
            }
        }

    private suspend fun syncBook(
        round: SyncRound,
        book: Book,
        direction: SyncDirection,
        action: SyncAction,
    ) {
        val payload = BookProgress(book)
        val fileName = AppWebDavShared.getProgressFileName(payload.name, payload.author)
        val cloud = readCloud(round, fileName)
        if (cloud != null) {
            AppWebDavShared.requireProgressIdentity(cloud, payload.name, payload.author)
        }
        val remote = cloud?.let { it to compareProgress(payload, it) }
        when (action) {
            SyncAction.SYNC, SyncAction.BOTH -> when (direction) {
                SyncDirection.PULL -> {
                    if (remote != null && remote.second < 0) {
                        AppWebDavShared.applyCloudProgressToLocal(book, remote.first, onlyNewer = true)
                    }
                }
                SyncDirection.PUSH -> {
                    if (remote == null || remote.second > 0) {
                        upload(round, book, payload)
                    }
                }
                SyncDirection.BOTH -> {
                    if (remote == null || remote.second > 0) {
                        upload(round, book, payload)
                    } else if (remote.second < 0) {
                        AppWebDavShared.applyCloudProgressToLocal(book, remote.first, onlyNewer = true)
                    }
                }
                SyncDirection.OFF -> Unit
            }
            SyncAction.RESTORE -> {
                if (cloud != null) {
                    AppWebDavShared.applyCloudProgressToLocal(book, cloud, onlyNewer = false)
                }
            }
            SyncAction.OVERWRITE -> upload(round, book, payload)
        }
    }

    private fun compareProgress(a: BookProgress, b: BookProgress): Int =
        AppWebDavShared.compareProgressPosition(
            a.durChapterIndex, a.durChapterPos, b.durChapterIndex, b.durChapterPos,
        )

    private suspend fun readCloud(round: SyncRound, fileName: String): BookProgress? {
        require(
            fileName.isNotBlank() && fileName != "." && fileName != ".." &&
                '/' !in fileName && '\\' !in fileName && fileName.endsWith(".json")
        ) { syncGetString("cloud_progress_invalid_filename", fileName) }
        val dav = round.webDav(AppWebDavShared.progressFileUrl(round.root, fileName))
        return if (dav.exists()) AppWebDavShared.decodeProgress(dav.download()) else null
    }

    private suspend fun upload(round: SyncRound, book: Book, progress: BookProgress) {
        val url = AppWebDavShared.progressUrlIn(round.root, progress.name, progress.author)
        val bytes = syncJson.encodeToString(BookProgress.serializer(), progress).encodeToByteArray()
        round.webDav(url).upload(bytes, CONTENT_TYPE_JSON)
        val now = systemCurrentTimeMillis()
        AppDbProviders.get().bookDao.upSyncTime(book.bookUrl, book.origin, book.name, book.author, now)
        book.syncTime = now
    }

    private suspend fun localShelfBooks(): List<Book> =
        AppDbProviders.get().bookDao.all().filter { !it.isNotShelf }
}
