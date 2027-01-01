package io.legado.app.help.sync

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbAccessor
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.readSnapshot
import io.legado.app.help.book.copyProgressFrom
import io.legado.app.help.book.getRemoteUrl
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.upType
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.ui.compose.platform.syncGetString
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal object CloudShelf {

    private const val GROUPS_KEY = "groups"
    private const val BOOKS_KEY = "books"
    private val progressKeys = setOf(
        "durChapterIndex", "durChapterPos", "durChapterTitle", "durChapterTime", "syncTime", "lastCheckCount",
    )

    private fun JsonElement.shelfFields() = JsonObject(jsonObject - progressKeys)

    suspend fun snapshot(): JsonObject = withContext(IoDispatcher) {
        AppDbProviders.get().readSnapshot { buildDocument(this) }
    }

    suspend fun apply(target: JsonObject): JsonObject = withContext(IoDispatcher) {
        val groupsEl = target[GROUPS_KEY] as? JsonArray
            ?: throw IllegalArgumentException(syncGetString("cloud_shelf_missing_groups"))
        val booksEl = target[BOOKS_KEY] as? JsonArray
            ?: throw IllegalArgumentException(syncGetString("cloud_shelf_missing_books"))
        val targetGroups = syncJson.decodeFromJsonElement(ListSerializer(BookGroup.serializer()), groupsEl)
        val targetBooks = booksEl.map { syncJson.decodeFromJsonElement(Book.serializer(), it.shelfFields()) }
            .filterNot { it.isNotShelf }
            .distinctBy { it.bookUrl }

        val db = AppDbProviders.get()
        db.runInTransactionSuspending {
            val localBooks = db.bookDao.all().associateBy { it.bookUrl }.toMutableMap()
            val pureLocalUrls = localBooks.values.filter { it.isPureLocal() }
                .associate { (it.name to it.author) to it.bookUrl }
            val oldUserGroups = db.bookGroupDao.all().filter { it.groupId > 0 }
            db.bookGroupDao.deleteUserGroups()
            val groups = targetGroups.distinctBy { it.groupId }
            if (groups.isNotEmpty()) {
                db.bookGroupDao.insert(*groups.toTypedArray())
            }
            val newUserGroups = groups.filter { it.groupId > 0 }
            val newGroupsById = newUserGroups.associateBy { it.groupId }
            val keepUrls = targetBooks.mapTo(HashSet()) { it.bookUrl }
            val toDelete = localBooks.values.filter {
                !it.isNotShelf && !it.isPureLocal() && it.bookUrl !in keepUrls
            }
            val replaced = toDelete.associateBy { it.name to it.author }
            db.bookDao.deleteByBookUrls(toDelete.map { it.bookUrl })
            toDelete.forEach { localBooks.remove(it.bookUrl) }
            for (book in targetBooks) {
                val ownerUrl = pureLocalUrls[book.name to book.author]
                if (ownerUrl != null && ownerUrl != book.bookUrl && ownerUrl in localBooks) {
                    AppLog.put("同步书架跳过: 同名同作者本地书已存在 ${book.name}(${book.author})")
                    continue
                }
                book.upType()
                val current = localBooks[book.bookUrl]
                val previous = current ?: replaced[book.name to book.author]
                if (previous == null) {
                    // 新书没有阅读时间，不能用反序列化时的当前时间挡住进度拉取。
                    book.durChapterTime = 0L
                } else {
                    book.copyProgressFrom(previous)
                    book.syncTime = previous.syncTime
                }
                if (current == null) db.bookDao.insertNew(book) else db.bookDao.update(book)
                localBooks.remove(book.bookUrl)
            }
            for (localBook in localBooks.values) {
                if (localBook.isNotShelf) continue
                var group = 0L
                for (oldGroup in oldUserGroups) {
                    if (localBook.group and oldGroup.groupId == 0L) continue
                    val sameSlot = newGroupsById[oldGroup.groupId]
                    val mapped = when {
                        sameSlot != null && sameSlot.groupName == oldGroup.groupName -> sameSlot.groupId
                        else -> newUserGroups.singleOrNull { it.groupName == oldGroup.groupName }?.groupId
                    }
                    if (mapped != null) group = group or mapped
                }
                if (group != localBook.group) {
                    db.bookDao.update(localBook.copy(group = group))
                }
            }
            buildDocument(db)
        }
    }

    private fun Book.isPureLocal(): Boolean = isLocal && getRemoteUrl() == null

    private suspend fun buildDocument(db: AppDbAccessor): JsonObject {
        val groups = CloudImages.exportGroups(db.bookGroupDao.all().sortedWith(compareBy({ it.order }, { it.groupId })))
        val books = CloudImages.exportBooks(db.bookDao.all().filterNot { it.isNotShelf }.sortedBy { it.bookUrl })
        return JsonObject(
            mapOf(
                GROUPS_KEY to syncJson.encodeToJsonElement(ListSerializer(BookGroup.serializer()), groups),
                BOOKS_KEY to JsonArray(books.map { syncJson.encodeToJsonElement(Book.serializer(), it).shelfFields() }),
            )
        )
    }
}
