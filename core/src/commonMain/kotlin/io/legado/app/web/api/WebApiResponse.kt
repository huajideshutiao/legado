package io.legado.app.web.api

import io.legado.app.api.ReturnData
import io.legado.app.utils.InputStream

/**
 * 平台无关的 web 响应模型 (零 android import)。
 * 传输编码 (JSON 序列化/流式/静态资源读取) 留给各平台壳。
 *
 * 下沉 commonMain: 仅依赖 [ReturnData] (已下沉), sealed interface + data class 纯 Kotlin, 消费方 import 不变。
 */
sealed interface WebApiResponse {

    /** 普通 JSON 结果; 壳按 data 是否为大 List 决定定长/流式 */
    data class Json(val returnData: ReturnData) : WebApiResponse

    /** 原始字节 + mime (封面/正文图, image/png)。 */
    class Bytes(
        val bytes: ByteArray,
        val contentType: String,
    ) : WebApiResponse

    /** 带状态码的原始字节响应 (备份下载、MCP 固定 JSON、410 下线提示); 壳按 contentLength 决定定长/分块。 */
    class Stream(
        val inputStream: InputStream,
        val contentType: String,
        val contentLength: Long? = null,
        val statusCode: Int = 200,
        val statusMessage: String = "OK",
        val headers: Map<String, String> = emptyMap(),
    ) : WebApiResponse

    /** 非 API 路由, 回退到平台静态资源 */
    data class StaticAsset(val path: String) : WebApiResponse
}
