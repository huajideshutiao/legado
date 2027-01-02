package io.legado.app.data

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.legado.app.data.AppDatabase.Companion.DATABASE_NAME
import io.legado.app.help.file.AppFilesDirs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import io.legado.app.utils.File

/**
 * 鸿蒙 (OHOS) 端 [AppDatabase] 单例持有者: Room KMP + [BundledSQLiteDriver]。
 *
 * @param dbPath 数据库文件路径, 默认 `{AppFilesDirs.filesDir}/legado.db`
 */
class OhosDatabaseDriver(
    dbPath: String = defaultDbPath()
) : NativeDatabaseDriver {

    private val dbFile: String = dbPath.apply {
        // 父目录不存在则递归创建 (与 jvmMain File(dbPath).apply { parentFile?.mkdirs() } 行为对齐)
        val parentDir = substringBeforeLast('/')
        if (parentDir.isNotEmpty()) {
            val parent = File(parentDir)
            if (!parent.exists()) {
                // mkdirs 失败静默 (退化路径可能无写权限, 不阻断构造流程,
                // 后续 Room.databaseBuilder.build() 时再报错更易定位)
                parent.mkdirs()
            }
        }
    }

    override val appDatabase: AppDatabase by lazy {
        Room.databaseBuilder<AppDatabase>(
            name = dbFile
        )
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            // 与 app 端一致: 仅旧包名 (io.legado.app) 时代的 v1..79 旧库属于不同应用、无法原地升级,
            // 走破坏性重建; 其余版本宁可让 Room 抛错也不静默清库 (dropAllTables 会丢光书架/分组/进度)。
            .fallbackToDestructiveMigrationFrom(
                false,
                1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
                21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40,
                41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60,
                61, 62, 63, 64, 65, 66, 67, 68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 78, 79
            )
            // 80..83 的手写 Migration (已下沉 commonMain), 与 app 端同一份
            // (鸿蒙首版即当前 @Database 版本, 不会命中)
            .addMigrations(*DatabaseMigrations.migrations)
            // 预置分组 + 键盘助手 (对照 app 端 dbCallback)
            .addCallback(AppDatabaseDefaults)
            .build()
    }

    fun close() {
        // 幂等: RoomDatabase.close() 内部已处理重复调用;
        // Room KMP 无 isOpen 可判断, 直接 try-close, 失败静默
        try {
            appDatabase.close()
        } catch (e: Exception) {
            // 关闭失败不传播, 避免退出流程中断
        }
    }

    companion object {
        /**
         * 默认数据库路径: `{AppFilesDirs.filesDir}/legado.db`；`filesDir` 为空串时为 `./legado_data/legado.db`。
         */
        fun defaultDbPath(): String {
            val filesDir = AppFilesDirs.get().filesDir
            val baseDir = if (filesDir.isEmpty()) {
                // OhosAppFilesDir stub 默认空串；OHOS CPF 不提供 JVM 的 System.getProperty。
                "./legado_data"
            } else {
                filesDir
            }
            return if (baseDir.endsWith("/")) "${baseDir}$DATABASE_NAME" else "$baseDir/$DATABASE_NAME"
        }
    }
}
