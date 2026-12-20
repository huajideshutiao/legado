package io.legado.app.lib.cronet

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Process
import androidx.annotation.Keep
import io.legado.app.App
import io.legado.app.BuildConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.Cronet
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.model.fileBook.RemoteZipWrapper
import io.legado.app.utils.FileUtilsBase
import io.legado.app.utils.atomicWriteTempPath
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.jvm.JvmStatic

@Suppress("ConstPropertyName")
@Keep
object CronetLoader : Cronet.LoaderInterface {

    private const val soVersion = BuildConfig.Cronet_Version
    private const val aarUrl =
        "https://maven.aliyun.com/repository/google/org/chromium/net/cronet-bundled/$soVersion/cronet-bundled-$soVersion.aar"
    private const val soName = "libcronet.$soVersion.so"

    /** 中间件名每次唯一: 落于目标同目录 (见 [io.legado.app.utils.atomicWriteTempPath])。 */
    private val soFile: File
    private var cpuAbi: String? = null

    /** "下载中"闸门: 两次并发触发只放一份进来, 判定必须是原子的读改写。 */
    private val download = AtomicBoolean(false)

    init {
        val cpuAbi = getCpuAbi()
        val dir = App.instance.getDir("cronet", Context.MODE_PRIVATE)
        soFile = File(dir, cpuAbi).apply { mkdirs() }.resolve(soName)
    }

    override fun install(): Boolean = cronetEngine != null

    fun isSoDownloaded(): Boolean {
        return soFile.exists()
    }

    override fun preDownload(onComplete: ((Boolean) -> Unit)?) {
        Coroutine.async {
            if (cronetEngine != null) {
                onComplete?.invoke(true)
                return@async
            }
            // 闸门原子地读改写: 两次并发触发都进来时, 两次落盘会共写同一份中间件
            if (!download.compareAndSet(false, true)) return@async
            Coroutine.async {
                val downloadDir = File(App.instance.cacheDir, "so_download")
                val downloadFile = File(downloadDir, soName)
                if (isSoDownloaded() && cronetEngine == null) {
                    // 本地 SO 存在但引擎加载失败: 删掉损坏文件重新下载; 同进程 CronetLibraryLoader
                    // 若已标记失败, 新 SO 将在下次启动生效
                    soFile.delete()
                    downloadFile.delete()
                }
                // 中间件名每次唯一: 两次落盘绝不共用同一份, 谁也读不到对方写了一半的那份
                val downloadFileTmp = File(atomicWriteTempPath(downloadFile.path))
                try {
                    val result = if (downloadFile.exists()) true
                    else try {
                        val webDav = WebDav(aarUrl, Authorization("", ""))
                        val response =
                            webDav.webDavClient.newCall(Request.Builder().url(aarUrl).head().build())
                                .execute()
                        val fileSize = response.header("Content-Length")?.toLong() ?: -1L
                        if (fileSize <= 0) throw IOException("Failed to get file size")
                        val remoteZip = RemoteZipWrapper(
                            { offset, length, fs, _ -> webDav.readRange(offset, length, fs) },
                            "cronet.aar", fileSize
                        )
                        val entry = remoteZip.entries().asSequence().find {
                            it.name.startsWith("jni/${getCpuAbi()}/libcronet") && it.name.endsWith(
                                ".so"
                            )
                        } ?: throw IOException("SO entry not found for ${getCpuAbi()}")

                        downloadFileTmp.parentFile?.mkdirs()
                        remoteZip.getInputStream(entry).use { input ->
                            downloadFileTmp.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        downloadFileTmp.renameTo(downloadFile)
                    } catch (e: Throwable) {
                        e.printStackTrace()
                        false
                    }

                    if (result && downloadFile.exists()) {
                        // 装载只看目标文件在不在: 半截 so 会被长期当成可用, 必须整份落到同目录临时文件再替换
                        soFile.parentFile?.mkdirs()
                        val staged = File(atomicWriteTempPath(soFile.path))
                        try {
                            downloadFile.inputStream().use { input ->
                                staged.outputStream().use { output -> input.copyTo(output) }
                            }
                            FileUtilsBase.replaceFileAtomically(staged, soFile)
                        } finally {
                            staged.delete()
                        }
                        soFile.setReadable(true)
                        onComplete?.invoke(initializeCronetEngineAfterSoDownload())
                    } else {
                        downloadFile.delete()
                        onComplete?.invoke(false)
                    }
                } finally {
                    // 中间件名随机唯一: 中途失败残留的那份只能由本次清; 闸门在失败与抛出路径上同样放行
                    downloadFileTmp.delete()
                    download.set(false)
                }
            }
        }
    }


    @JvmStatic
    @SuppressLint("UnsafeDynamicallyLoadedCode")
    fun loadLibrary(libName: String) {
        if (!libName.contains("cronet")) {
            System.loadLibrary(libName)
            return
        }
        try {
            System.loadLibrary(libName)
        } catch (e: UnsatisfiedLinkError) {
            if (soFile.exists()) {
                System.load(soFile.absolutePath)
            } else {
                throw e
            }
        }
    }

    private fun getCpuAbi(): String {
        cpuAbi?.let { return it }
        val supportedAbis = if (Process.is64Bit()) {
            Build.SUPPORTED_64_BIT_ABIS
        } else {
            Build.SUPPORTED_32_BIT_ABIS
        }
        return supportedAbis.first().also { cpuAbi = it }
    }

}
