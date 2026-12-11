package io.legado.app.help.compat

import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.Volatile

/** 可选包标识与发布资产名的一部分；不支持的端不注册服务。 */
enum class CompatModule(val id: String, val title: String) {
    QUICKJS("quickjs", "QuickJS"),
    PYTHON("python", "Python"),
    NODEJS("nodejs", "Node.js"),
}

data class CompatPackItem(
    val module: CompatModule,
    val installed: Boolean = false,
    val downloading: Boolean = false,
    val downloaded: Long = 0,
    val total: Long = 0,
    val restartRequired: Boolean = false,
    val error: String? = null,
)

interface CompatPackService {
    val packs: StateFlow<List<CompatPackItem>>
    val requested: StateFlow<CompatModule?>
    suspend fun install(module: CompatModule)
    suspend fun remove(module: CompatModule)
    fun dismissRequest()
}

object CompatPackServices {
    @Volatile
    private var service: CompatPackService? = null

    fun register(service: CompatPackService) {
        this.service = service
    }

    fun getOrNull(): CompatPackService? = service
}
