package io.legado.app.web.mcp

import io.legado.app.help.AppVersionProviders
import io.legado.app.utils.toInputStream
import io.legado.app.web.api.WebApiResponse
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.putJsonArray

class McpTool(
    val name: String,
    val description: String,
    val properties: JsonObject,
    val required: List<String> = emptyList(),
    val handler: suspend (arguments: JsonObject) -> JsonElement,
)

/**
 * MCP 服务端, Streamable HTTP 无状态 (协议 2025-11-25): 只答 POST, 每条请求回单个 JSON,
 * 不签发 Mcp-Session-Id、不推 SSE; 通知回 202 无 body, GET/DELETE 由 WebApi 回 405。
 */
object McpServer {

    const val PATH = "/mcp"
    private const val PROTOCOL_VERSION = "2025-11-25"
    private val supportedVersions = listOf("2025-03-26", "2025-06-18", PROTOCOL_VERSION)
    private val tools = SourceTools.all.associateBy { it.name }

    /** 非 JSON 回 -32700; 非对象 (含批请求数组) 回 -32600; 通知 (无 id) 不执行, 回 202。 */
    suspend fun handle(body: String): WebApiResponse {
        val element = runCatching { Json.parseToJsonElement(body) }
            .getOrElse { return error(JsonNull, -32700, "Parse error") }
        val request = element as? JsonObject ?: return error(JsonNull, -32600, "Invalid Request")
        val id = request["id"]?.takeUnless { it is JsonNull } ?: return respond("", 202)
        val method = (request["method"] as? JsonPrimitive)?.contentOrNull
            ?: return error(id, -32600, "Invalid Request")
        val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
        return try {
            when (method) {
                "initialize" -> result(id, initialize(params))
                "ping" -> result(id, JsonObject(emptyMap()))
                "tools/list" -> result(id, listTools())
                "tools/call" -> result(id, callTool(params))
                else -> error(id, -32601, "Method not found")
            }
        } catch (e: InvalidParams) {
            error(id, -32602, e.message ?: "Invalid params")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error(id, -32603, e.message ?: "Internal error")
        }
    }

    fun methodNotAllowed(): WebApiResponse = respond("", 405)

    private class InvalidParams(message: String) : IllegalArgumentException(message)

    private fun initialize(params: JsonObject) = buildJsonObject {
        val requested = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
        put("protocolVersion", requested?.takeIf { it in supportedVersions } ?: PROTOCOL_VERSION)
        putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
        putJsonObject("serverInfo") {
            put("name", "legado")
            put("version", AppVersionProviders.get().versionCode.toString())
        }
    }

    private fun listTools() = buildJsonObject {
        putJsonArray("tools") {
            tools.values.forEach { tool ->
                addJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    putJsonObject("inputSchema") {
                        put("type", "object")
                        put("properties", tool.properties)
                        put("required", JsonArray(tool.required.map(::JsonPrimitive)))
                    }
                }
            }
        }
    }

    /** 未知工具名走 JSON-RPC -32602; 参数缺失等由工具抛出, 以 isError 结果回给模型。 */
    private suspend fun callTool(params: JsonObject): JsonObject {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull
        val tool = name?.let { tools[it] } ?: throw InvalidParams("Unknown tool: $name")
        val arguments = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val output = try {
            tool.handler(arguments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return toolResult(e.message ?: e.toString(), isError = true)
        }
        return toolResult((output as? JsonPrimitive)?.content ?: output.toString())
    }

    private fun toolResult(text: String, isError: Boolean = false) = buildJsonObject {
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", text) } }
        put("isError", isError)
    }

    private fun result(id: JsonElement, result: JsonElement) = json { put("id", id); put("result", result) }

    private fun error(id: JsonElement, code: Int, message: String) = json {
        put("id", id)
        putJsonObject("error") { put("code", code); put("message", message) }
    }

    private inline fun json(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        respond(buildJsonObject { put("jsonrpc", "2.0"); build() }.toString())

    private fun respond(body: String, statusCode: Int = 200): WebApiResponse {
        val bytes = body.encodeToByteArray()
        return WebApiResponse.Stream(bytes.toInputStream(), "application/json", bytes.size.toLong(), statusCode)
    }
}
