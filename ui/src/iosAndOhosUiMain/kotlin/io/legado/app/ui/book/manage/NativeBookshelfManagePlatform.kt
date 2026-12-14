package io.legado.app.ui.book.manage

import io.legado.app.data.entities.Book
import io.legado.app.help.book.BookStorageProviders

// iOS/鸿蒙书架管理平台实现，复用 commonMain 的 BookStorageProviders
class NativeBookshelfManagePlatform : BookshelfManagePlatform {

    // migrateBook 用接口默认实现 (直接调下沉后的 Book.migrateTo), 不再自写简化版

    // 列出已缓存章节文件名集合: 委托 BookStorageProviders
    override fun getChapterFiles(book: Book): HashSet<String> {
        return BookStorageProviders.get().getChapterFiles(book).toHashSet()
    }
}

// iOS/鸿蒙宿主注册入口 (对照 app 端 registerAndroidBookshelfManagePlatform)
fun registerNativeBookshelfManagePlatform() {
    BookshelfManagePlatformProviders.register(NativeBookshelfManagePlatform())
}
