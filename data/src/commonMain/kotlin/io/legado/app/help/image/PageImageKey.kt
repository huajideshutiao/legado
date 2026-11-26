package io.legado.app.help.image

import io.legado.app.data.entities.Book

/**
 * 书内页图身份: 书 + 页地址。
 *
 * 页地址在压缩包书里就是包内条目名 (如 `001.jpg`), 两本书的同名页只用页地址会互相顶掉;
 * 内存/解码缓存键、归档读取的进度上报与监听都按本身份对齐。
 */
fun pageImageKey(bookUrl: String, src: String): String = "$bookUrl\u0000$src"

/**
 * 页图缓存/进度身份: 网络页仍按地址本身 (普通网络图缓存键规则不变), 书内归档页按书 + 页地址。
 *
 * 包内页地址就是条目名 (如 001.jpg), 只用页地址会让两本书的同名页互相顶掉; 网络页地址本身
 * 已含书源信息, 再拼书会让普通网络图缓存键变成新规则。
 */
fun pageImageCacheKey(bookUrl: String, src: String): String =
    if (src.startsWith("http://") || src.startsWith("https://")) src else pageImageKey(bookUrl, src)

/**
 * 漫画页进度监听的 key: 网络页由 HTTP 层按真实地址上报, 书内归档页由归档读取按书内页身份上报
 * (见 `CbzFile.getImage`), 两者不可混用。
 *
 * 放在 commonMain: 四端 UI 都要用, 而鸿蒙的 UI 源集看不到 nonOhosUiMain。
 */
fun mangaPageProgressKey(book: Book?, url: String): String =
    if (book == null) url else pageImageCacheKey(book.bookUrl, url)
