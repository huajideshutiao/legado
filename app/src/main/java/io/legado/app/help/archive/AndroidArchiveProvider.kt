package io.legado.app.help.archive

import androidx.core.net.toUri
import io.legado.app.utils.ArchiveUtils
import io.legado.app.utils.FileDoc

/** Android ZIP provider，文件和 SAF 入口使用 [ArchiveUtils]，内存读取使用 [ZipArchiveCodec]。 */
object AndroidArchiveProvider : ArchiveProvider {

    override val tempFolderName: String = ArchiveUtils.TEMP_FOLDER_NAME

    override fun deCompress(archivePath: String): ArchiveExtraction =
        ArchiveUtils.deCompressWithDirectory(FileDoc.fromUri(archivePath.toUri(), false))
            .let { (directory, files) ->
                ArchiveExtraction(directory.absolutePath, files.map { it.absolutePath })
            }

    /** 后缀和文件打开异常向外抛出，ZIP 解码、遍历失败返回空列表。 */
    override fun getFilesName(archivePath: String, filter: ((String) -> Boolean)?): List<String> =
        ArchiveUtils.getArchiveFilesName(archivePath.toUri(), filter)

    override fun getByteArrayContent(bytes: ByteArray, path: String): ByteArray? =
        ZipArchiveCodec.getByteArrayContent(bytes, path)
}
