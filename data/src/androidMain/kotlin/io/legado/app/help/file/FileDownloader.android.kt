package io.legado.app.help.file

import io.legado.app.help.FileUtilsCommon
import io.legado.app.help.copyToFileAtomically
import io.legado.app.help.deleteOrphanAtomicWriteTempFilesInDir
import io.legado.app.help.http.OkHttpClientProviders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException

/**
 * [FileDownloader] 的安卓端实现 (书籍缓存媒体本体等落盘)。
 *
 * 与 app 端 `DownloadService` (系统 `DownloadManager`) 是不同的两条通道: 后者落的是
 * 服务可见的下载件, 本实现落的是书籍缓存目录里的章节媒体, 供播放器直接读。
 *
 * - 网络栈复用共享 [OkHttpClientProviders] 全局 OkHttpClient (与项目其他 OkHttp 调用一致,
 *   含书源 Referer/UA/Cookie 等请求头透传)
 * - 落盘走共享整份写入契约 [copyToFileAtomically]: 响应体分块流式写目标同目录的唯一临时件,
 *   写完原子改名就位, 内存峰值与文件体积无关; 目标名上始终是完整内容
 * - 下载目录是缓存目录, 写入方自清本层已成孤儿的临时件
 *   ([deleteOrphanAtomicWriteTempFilesInDir]: 只认共享契约的临时件名且超过可回收时限,
 *   正在写的那份不会被判成孤儿)
 * - 取消原样传播 (非普通失败): OkHttp call 随本协程取消中止, 流式写入每块前核资格, 取消直接
 *   抛 [kotlinx.coroutines.CancellationException] 并由整份写入契约删掉临时件; 其余失败返回 false
 *
 * 注册: app 端 App.onCreate 早期调用 [registerAndroidFileDownloader]
 * (网络栈经 `registerAndroidWebBookProviders` 注册 [OkHttpClientProviders] 之后)。
 */
class AndroidFileDownloader : FileDownloader {

    override suspend fun download(
        url: String,
        destPath: String,
        fileName: String,
        headers: Map<String, String>,
    ): Boolean = withContext(Dispatchers.IO) {
        deleteOrphanAtomicWriteTempFilesInDir(destPath)
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        // 目标目录不存在时由整份写入契约建立 (临时件与目标同目录)
        val targetPath = FileUtilsCommon.getPath(destPath, fileName)
        val call = OkHttpClientProviders.get().okHttpClient.newCall(request)
        // 等响应头/读块都是阻塞调用, 撤销时中止 call 才能让 execute 及时退回
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Unexpected code ${response.code}")
                }
                response.body.byteStream().use { input ->
                    // 本请求 Job 作父门: 每块前核资格, 取消由契约删临时件并原样抛
                    copyToFileAtomically(targetPath, input, coroutineContext[Job])
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 中止 call 引发的 IO 异常属于取消而不是下载失败, 不得进入失败重试
            coroutineContext.ensureActive()
            // 写失败时临时件已由契约清掉, 目标保持原有完整内容 (或不存在)
            false
        } finally {
            cancelHandle?.dispose()
        }
    }
}

/** 注册 [AndroidFileDownloader] 到 [FileDownloaders] (App 启动早期调用一次)。 */
fun registerAndroidFileDownloader() {
    FileDownloaders.register(AndroidFileDownloader())
}
