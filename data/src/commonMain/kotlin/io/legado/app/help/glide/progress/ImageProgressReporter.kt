package io.legado.app.help.glide.progress

/**
 * 书内图片字节读取的进度上报 (四端共用)。
 *
 * 网络图片的进度由 HTTP 层拦截器按图片地址分发; 书内图片 (cbz/zip 内取图) 的字节来自
 * 远程压缩包的区间读取, 不经过图片地址的 HTTP 请求, 故由读取侧显式按同一图片地址上报,
 * 使漫画页转圈环心对两者显示同一条进度链路。
 *
 * @param url 图片地址 (与漫画页注册监听用的地址一致)
 * @param bytesRead 该图已读字节
 * @param totalBytes 该图总字节 (未知时为 0 或 -1)
 * @param isComplete 本次读取是否已结束; 仅 jvm/Android 的进度注册表用它清掉累计已读量,
 *   iOS/鸿蒙的注册表不存累计状态 (100% 由已读与总量算出), 该端不上报完成态
 */
expect fun reportImageProgress(url: String, bytesRead: Long, totalBytes: Long, isComplete: Boolean)
