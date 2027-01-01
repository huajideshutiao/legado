package io.legado.app.data.dao

import androidx.room3.Dao
import androidx.room3.Delete
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Dao
interface BookDao {

    fun flowByGroup(groupId: Long): Flow<List<Book>> {
        return when (groupId) {
            BookGroup.IdRoot -> flowRoot()
            BookGroup.IdAll -> flowAll()
            BookGroup.IdLocal -> flowLocal()
            BookGroup.IdUngrouped -> flowNoGroup()
            BookGroup.IdError -> flowUpdateError()
            else -> flowByUserGroup(groupId)
        }.map { list ->
            list.filterNot { (it.type and BookType.notShelf) > 0 }
        }
    }

    @Query(
        """
        select * from books where type & ${BookType.text} > 0
        and type & ${BookType.local} = 0
        and ((SELECT sum(groupId) FROM book_groups where groupId > 0) & `group`) = 0
        and (select show from book_groups where groupId = ${BookGroup.IdUngrouped}) != 1
        """
    )
    fun flowRoot(): Flow<List<Book>>

    @Query("SELECT * FROM books")
    fun flowAll(): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE type & ${BookType.local} > 0")
    fun flowLocal(): Flow<List<Book>>

    @Query(
        """
        select * from books
        where ((SELECT sum(groupId) FROM book_groups where groupId > 0) & `group`) = 0
        """
    )
    fun flowNoGroup(): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE (`group` & :group) > 0")
    fun flowByUserGroup(group: Long): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE type & ${BookType.updateError} > 0")
    fun flowUpdateError(): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE `name` in (:names)")
    suspend fun findByName(vararg names: String): List<Book>

    @Query("select * from books where originName = :fileName")
    suspend fun getBookByFileName(fileName: String): Book?

    /**
     * 按文件名取书架书籍: 本地书的文件名 (originName), 或远程压缩包内的书
     * (其 origin 是压缩包地址, 以压缩包文件名结尾)。与 [hasFile] 同一判据, 保证
     * "显示为已上架"的条目总能取到对应的书。同名时优先文件名完全相等的。
     *
     * 比对前先剔掉 origin 末尾的属性尾巴 (`,{"serverID":N}`, 仅自定义服务器才有):
     * 不剔的话“以包名结尾”在自定义服务器上永不命中, 已上架标记与点击全部失效。
     *
     * 尾名按字面相等比较, 且要求前一个字符是路径分隔符 (或整串就是该文件名):
     * 模糊匹配会把文件名里的 `_`/`%` 当成通配符, 让 `test_1` 认领 `testA1`。
     */
    @Query(
        """select * from books where type & ${BookType.local} > 0 
        and (originName = :fileName or (origin != '${BookType.localTag}' and
        substr(substr(origin, 1, case when instr(origin, ',{') > 0 then instr(origin, ',{') - 1 else length(origin) end),
        -length(:fileName)) = :fileName and
        (length(substr(origin, 1, case when instr(origin, ',{') > 0 then instr(origin, ',{') - 1 else length(origin) end))
        = length(:fileName) or substr(substr(origin, 1, case when instr(origin, ',{') > 0 then instr(origin, ',{') - 1 else length(origin) end),
        -length(:fileName) - 1, 1) = '/')))
        order by (originName = :fileName) desc limit 1"""
    )
    suspend fun getBookByFile(fileName: String): Book?

    @Query("SELECT * FROM books WHERE bookUrl = :bookUrl")
    suspend fun getBook(bookUrl: String): Book?

    @Query("SELECT * FROM books WHERE name = :name and author = :author")
    suspend fun getBook(name: String, author: String): Book?

    @Query("""select distinct bs.* from books, book_sources bs 
        where origin == bookSourceUrl and origin not like '${BookType.localTag}%' 
        and origin not like '${BookType.webDavTag}%'""")
    suspend fun getAllUseBookSource(): List<BookSource>

    @Query("SELECT * FROM books WHERE name = :name and origin = :origin")
    suspend fun getBookByOrigin(name: String, origin: String): Book?

    @Query("SELECT name, author, bookUrl FROM books")
    fun flowShelfBookKeys(): Flow<List<ShelfBookKey>>

    @Query(
        """
        SELECT * FROM books 
        WHERE name LIKE '%' || :key || '%' COLLATE NOCASE
        OR author LIKE '%' || :key || '%' COLLATE NOCASE
        OR originName LIKE '%' || :key || '%' COLLATE NOCASE
        OR kind LIKE '%' || :key || '%' COLLATE NOCASE
        OR intro LIKE '%' || :key || '%' COLLATE NOCASE
        ORDER BY durChapterTime DESC
        """
    )
    fun searchShelfBooks(key: String): Flow<List<Book>>

    @Query("SELECT * FROM books")
    suspend fun all(): List<Book>

    @Query("SELECT * FROM books where type & ${BookType.text} > 0 ORDER BY durChapterTime DESC limit 1")
    suspend fun lastReadBook(): Book?

    @Query("SELECT name, bookUrl, origin, type FROM books")
    suspend fun allBookUrlsWithName(): List<BookFolder>

    @Query("SELECT COUNT(*) FROM books")
    suspend fun allBookCount(): Int

    @Query("select exists(select 1 from books where bookUrl = :bookUrl)")
    suspend fun has(bookUrl: String): Boolean

    @Query("select exists(select 1 from books where name = :name and author = :author)")
    suspend fun has(name: String, author: String): Boolean

    /** 书架上是否有该文件 ([getBookByFile] 同一判据, 保证显示与点击一致) */
    suspend fun hasFile(fileName: String): Boolean = getBookByFile(fileName) != null

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(vararg book: Book)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertNew(book: Book)

    @Update
    suspend fun update(vararg book: Book)

    @Delete
    suspend fun delete(vararg book: Book)

    @Transaction
    suspend fun replace(oldBook: Book, newBook: Book) {
        delete(oldBook)
        insert(newBook)
    }

    /**
     * 仅 PATCH 当前章节定位 (目录选章节跳阅读). 整行 update 会冲掉并发写入的其他列,
     * 也会与阅读退出时的 [updateProgress] 互相覆盖.
     */
    @Query("update books set durChapterIndex = :index, durChapterPos = :pos where bookUrl = :bookUrl")
    suspend fun upDurChapter(bookUrl: String, index: Int, pos: Int)

    /**
     * 仅 PATCH 进度字段, 避免阅读/播放界面退出时的整行 update 冲掉后台
     * updateToc/refreshBookInfo 写入的最新元数据.
     */
    @Query(
        """update books set
            durChapterIndex = :durChapterIndex,
            durChapterPos = :durChapterPos,
            durChapterTime = :durChapterTime,
            durChapterTitle = :durChapterTitle,
            lastCheckCount = 0
            where bookUrl = :bookUrl"""
    )
    suspend fun updateProgress(
        bookUrl: String,
        durChapterIndex: Int,
        durChapterPos: Int,
        durChapterTime: Long,
        durChapterTitle: String?
    )

    /**
     * 按已接纳章节地址 PATCH 进度: 章节行仍存在才更新, 序号直接取章节表的当前值.
     * 不存在时不写任何字段, 调用方不得再按内存里的旧序号回退.
     */
    @Query(
        """update books set
            durChapterIndex = (select `index` from chapters where bookUrl = :bookUrl and url = :chapterUrl),
            durChapterPos = :durChapterPos,
            durChapterTime = :durChapterTime,
            durChapterTitle = :durChapterTitle,
            lastCheckCount = 0
            where bookUrl = :bookUrl
            and exists(select 1 from chapters where bookUrl = :bookUrl and url = :chapterUrl)"""
    )
    suspend fun updateProgressByChapterUrl(
        bookUrl: String,
        chapterUrl: String,
        durChapterPos: Int,
        durChapterTime: Long,
        durChapterTitle: String?
    ): Int

    /**
     * WebDAV 云端进度回写: 只 PATCH 同步进度与同步时间五列, 不覆盖
     * pinned/分组/书籍元数据等并发字段; [origin] 与 [bookUrl] 一起核实命中的是同一来源行,
     * 来源已变化(换源)时零写。
     */
    @Query(
        """update books set
            durChapterIndex = :index,
            durChapterPos = :pos,
            durChapterTitle = :title,
            durChapterTime = :time,
            syncTime = :syncTime
            where bookUrl = :bookUrl and origin = :origin"""
    )
    suspend fun patchSyncedProgress(
        bookUrl: String,
        origin: String,
        index: Int,
        pos: Int,
        title: String?,
        time: Long,
        syncTime: Long,
    )

    /**
     * WebDAV 上传进度成功后只落 syncTime
     */
    @Query("""update books set syncTime = :syncTime
        where bookUrl = :bookUrl and origin = :origin and name = :name and author = :author
        and syncTime < :syncTime""")
    suspend fun upSyncTime(bookUrl: String, origin: String, name: String, author: String, syncTime: Long)

    /**
     * 仅 PATCH 阅读配置列 (readConfig); 阅读界面菜单改的是整场持有的内存副本 book.config,
     * 整行 update 会冲掉并发 updateToc/refreshBookInfo 写入的其他字段.
     */
    @Query("update books set readConfig = :readConfig where bookUrl = :bookUrl")
    suspend fun updateReadConfig(bookUrl: String, readConfig: Book.ReadConfig?)

    /** 缓存补载失败只记原书的空目录，补详情失败时保留最新章节数。 */
    @Query("""update books set lastCheckTime = :lastCheckTime,
        totalChapterNum = case when :clearCount and totalChapterNum > 0 then 0 else totalChapterNum end
        where bookUrl = :bookUrl and origin = :origin
        and not exists(select 1 from chapters where bookUrl = :bookUrl)""")
    suspend fun updateLastCheckTime(bookUrl: String, origin: String, lastCheckTime: Long, clearCount: Boolean)

    /**
     * 仅 PATCH 目录相关列; 目录刷新 (getChapterListAwait) 改的是内存快照 book,
     * 整行 update 会冲掉阅读/播放界面并发 PATCH 写入的进度字段.
     */
    @Query(
        """update books set
            totalChapterNum = :totalChapterNum,
            lastCheckTime = :lastCheckTime,
            lastCheckCount = :lastCheckCount,
            latestChapterTitle = :latestChapterTitle,
            latestChapterTime = :latestChapterTime,
            durChapterTitle = :durChapterTitle
            where bookUrl = :bookUrl"""
    )
    suspend fun updateTocInfo(
        bookUrl: String,
        totalChapterNum: Int,
        lastCheckTime: Long,
        lastCheckCount: Int,
        latestChapterTitle: String?,
        latestChapterTime: Long,
        durChapterTitle: String?
    )

    @Query("update books set pinned = :pinned where bookUrl = :bookUrl")
    suspend fun upPinned(bookUrl: String, pinned: Boolean)

    @Query("update books set `group` = `group` - :group where `group` & :group > 0")
    suspend fun removeGroup(group: Long)

    @Query("delete from books where type & ${BookType.notShelf} > 0")
    suspend fun deleteNotShelfBook()

    @Query("delete from books where bookUrl in (:urls)")
    suspend fun deleteIn(urls: List<String>)

    /** 按 bookUrl 删除书籍 (分块避免 SQLite 变量数上限)。 */
    suspend fun deleteByBookUrls(bookUrls: List<String>) {
        // 用 for 循环替代 chunked { lambda }, 因为 chunked 的 lambda 非 suspend
        for (chunk in bookUrls.chunked(900)) {
            deleteIn(chunk)
        }
    }
}

data class BookFolder(
    val name: String,
    val bookUrl: String,
    val origin: String,
    val type: Int,
)

data class ShelfBookKey(
    val name: String,
    val author: String,
    val bookUrl: String
)
