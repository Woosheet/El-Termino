package dev.eltermino.app.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The part of MCP that El Termino speaks: JSON-RPC 2.0 one message a line, `initialize`, `ping`,
 * `tools/list`, `tools/call` and `notifications/cancelled`. The app and the bridge share it, so
 * the bridge can answer by itself while the app is closed.
 */
object McpProtocol {
    /** Newest first; a client asking for another one gets the newest. */
    val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun initializeResult(requested: String?, appVersion: String?): JsonObject = buildJsonObject {
        put("protocolVersion", requested?.takeIf { it in versions } ?: versions.first())
        putJsonObject("capabilities") {
            putJsonObject("tools") { put("listChanged", false) }
        }
        putJsonObject("serverInfo") {
            put("name", "eltermino")
            put("title", "El Termino")
            put("version", appVersion ?: "dev")
        }
        put("instructions", AGENT_INSTRUCTIONS)
    }

    fun toolsList(): JsonObject = buildJsonObject {
        putJsonArray("tools") { AgentTools.all.forEach { add(it.toJson()) } }
    }

    fun toolResult(text: String, isError: Boolean): JsonObject = buildJsonObject {
        putJsonArray("content") {
            addJsonObject {
                put("type", "text")
                put("text", text)
            }
        }
        put("isError", isError)
    }

    fun response(id: JsonElement?, result: JsonObject): String = line(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            put("result", result)
        },
    )

    fun error(id: JsonElement?, code: Int, message: String): String = line(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        },
    )

    fun notification(method: String, params: JsonObject): String = line(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        },
    )

    /** One line, as the stdio transport wants: JSON escapes every newline inside strings. */
    fun line(message: JsonObject): String = json.encodeToString(JsonObject.serializer(), message)
}
