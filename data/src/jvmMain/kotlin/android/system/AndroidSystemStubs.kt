// android.* JVM stub (桌面端 TVBox catvod 壳类用): 仅实现共享代码实际调用的 API 子集。
// 仅存在于 :data 的 jvm 变体 (data/src/jvmMain), :app (android 变体) 编译与打包不接触本目录。
package android.system

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/** android.system.ErrnoException 的 JVM 等价。 */
class ErrnoException(functionName: String?, errno: Int) : Exception("$functionName failed: errno=$errno") {

    @JvmField
    val errno: Int = errno
}

/** android.system.Os JVM surface used by shared CatVod extension code. */
object Os {

    @JvmStatic
    @Throws(ErrnoException::class)
    fun chmod(path: String?, mode: Int) {
        val file = java.nio.file.Paths.get(requireNotNull(path))
        val bits = listOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
            java.nio.file.attribute.PosixFilePermission.GROUP_WRITE,
            java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE,
            java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
            java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE,
            java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE,
        )
        try {
            val permissions = bits.filterIndexed { index, _ -> mode and (1 shl (8 - index)) != 0 }.toSet()
            java.nio.file.Files.setPosixFilePermissions(file, permissions)
        } catch (error: java.io.IOException) {
            throw ErrnoException("chmod", 1).apply { initCause(error) }
        } catch (error: UnsupportedOperationException) {
            throw ErrnoException("chmod", 95).apply { initCause(error) }
        }
    }

    /** 对齐 rename(2) 语义: 已存在的目标会被替换。 */
    @JvmStatic
    @Throws(ErrnoException::class)
    fun rename(oldPath: String?, newPath: String?) {
        val source = Paths.get(requireNotNull(oldPath))
        val target = Paths.get(requireNotNull(newPath))
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        } catch (error: IOException) {
            throw toErrnoException("rename", error)
        }
    }

    @JvmStatic
    @Throws(ErrnoException::class)
    fun remove(path: String?) {
        try {
            Files.delete(Paths.get(requireNotNull(path)))
        } catch (error: IOException) {
            throw toErrnoException("remove", error)
        }
    }

    @JvmStatic
    @Throws(ErrnoException::class)
    fun lstat(path: String?): StructStat {
        try {
            val attributes = Files.readAttributes(
                Paths.get(requireNotNull(path)),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            val mode = when {
                attributes.isDirectory -> OsConstants.S_IFDIR
                attributes.isRegularFile -> OsConstants.S_IFREG
                attributes.isSymbolicLink -> OsConstants.S_IFLNK
                else -> 0
            }
            return StructStat(mode)
        } catch (error: IOException) {
            throw toErrnoException("lstat", error)
        }
    }

    private fun toErrnoException(functionName: String, error: IOException): ErrnoException =
        ErrnoException(
            functionName,
            if (error is NoSuchFileException) OsConstants.ENOENT else OsConstants.EIO,
        ).apply { initCause(error) }
}

class StructStat(@JvmField val st_mode: Int)

object OsConstants {
    const val ENOENT = 2
    const val EIO = 5
    const val S_IFMT = 0xF000
    const val S_IFDIR = 0x4000
    const val S_IFREG = 0x8000
    const val S_IFLNK = 0xA000

    @JvmStatic
    fun S_ISDIR(mode: Int): Boolean = (mode and S_IFMT) == S_IFDIR
}
