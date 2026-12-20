package io.legado.app.model.fileBook

import io.legado.app.utils.InputStream

/**
 * zip 容器统一读取面 (commonMain, 四端共用)。
 *
 * - `java.io.InputStream` → [io.legado.app.utils.InputStream] (expect/actual)
 * - `java.util.Enumeration<out ZipEntry>` → `List<ZipEntry>`
 *
 * 实现由各端注册的 [ZipFileWrapperFactory] 创建:
 * - Android: ContentZipWrapper (content:// PFD) / LocalZipWrapper (file 路径)
 * - 桌面: DesktopZipFileWrapperFactory (LocalZipWrapper / RemoteZipWrapper)
 * - iOS / 鸿蒙: NativeZipFileWrapperFactory (RemoteZipCore 解析本地 .cbz/.zip/.epub)
 */
interface ZipFileWrapper {

    /** 按条目名取条目元数据; 不存在返回 null。 */
    fun getEntry(name: String): ZipEntry?

    /** 打开条目内容流 (调用方负责 close); 条目不存在返回 null, 已找到但解压/读取失败抛出异常。 */
    fun getInputStream(entry: ZipEntry): InputStream?

    /**
     * 条目的展示/保存名 (按包内代码页解码后的完整条目名)。
     *
     * 条目身份始终是 [ZipEntry.name] (原始名字字节的无损映射): 定位/读取一律用它,
     * 本方法的结果只用于展示与落盘、查库。默认 null 时调用方使用 [ZipEntry.name]。
     */
    fun displayName(entry: ZipEntry): String? = null

    /** 全部条目 (顺序即 zip 中央目录顺序)。 */
    fun entries(): List<ZipEntry>

    /** 释放底层句柄 (幂等)。 */
    fun close()
}
