package dev.eltermino.app.agent

import dev.eltermino.core.data.newId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * One MCP client connected to the app: reads its messages with [receive], answers through
 * [send]. Tool calls run side by side and stop when the client cancels them or goes away.
 */
class McpSession internal constructor(
    private val agent: AgentService,
    private val scope: CoroutineScope,
    private val send: suspend (String) -> Unit,
) {
    private var client: AgentClient? = null
    private val mutex = Mutex()
    private val calls = mutableMapOf<String, Job>()

    @OptIn(kotlin.time.ExperimentalTime::class)
    private fun now() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    suspend fun receive(line: String) {
        if (line.isBlank()) return
        val message = try {
            McpProtocol.json.parseToJsonElement(line)
        } catch (e: Exception) {
            send(McpProtocol.error(null, McpProtocol.PARSE_ERROR, "JSON non valido"))
            return
        }
        if (message is JsonArray) {
            send(McpProtocol.error(null, McpProtocol.INVALID_REQUEST, "Messaggi a gruppi non supportati"))
            return
        }
        val obj = message as? JsonObject ?: return send(McpProtocol.error(null, McpProtocol.INVALID_REQUEST, "Messaggio non valido"))
        // Answers to requests of ours: we never send any.
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull ?: return
        val id = obj["id"]
        val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
        when (method) {
            "initialize" -> {
                val info = params["clientInfo"] as? JsonObject
                val connected = AgentClient(
                    newId(),
                    (info?.get("name") as? JsonPrimitive)?.contentOrNull ?: "sconosciuto",
                    (info?.get("version") as? JsonPrimitive)?.contentOrNull,
                    now(),
                )
                client?.let { agent.activity.disconnected(it.id) }
                client = connected
                agent.activity.connected(connected)
                val requested = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
                send(McpProtocol.response(id, McpProtocol.initializeResult(requested, agent.appVersion)))
            }
            "ping" -> if (id != null) send(McpProtocol.response(id, JsonObject(emptyMap())))
            "tools/list" -> send(McpProtocol.response(id, McpProtocol.toolsList()))
            "tools/call" -> call(id, params)
            "notifications/cancelled" -> {
                val target = params["requestId"]?.toString() ?: return
                mutex.withLock { calls.remove(target) }?.cancel()
            }
            else -> if (id != null && !method.startsWith("notifications/")) {
                send(McpProtocol.error(id, McpProtocol.METHOD_NOT_FOUND, "Metodo non supportato: $method"))
            }
        }
    }

    private suspend fun call(id: JsonElement?, params: JsonObject) {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull
        if (id == null) return
        if (name == null || AgentTools.named(name) == null) {
            send(McpProtocol.error(id, McpProtocol.INVALID_PARAMS, "Strumento sconosciuto: $name"))
            return
        }
        val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val who = client ?: AgentClient(newId(), "sconosciuto", null, now()).also {
            client = it
            agent.activity.connected(it)
        }
        val key = id.toString()
        mutex.withLock {
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    val result = agent.gateway.call(who, name, args)
                    send(McpProtocol.response(id, McpProtocol.toolResult(result.text, result.isError)))
                } finally {
                    mutex.withLock { calls.remove(key) }
                }
            }
            calls[key] = job
            agent.track(job)
            job.start()
        }
    }

    /** The client went away: what it asked for stops. */
    suspend fun close() {
        val running = mutex.withLock { calls.values.toList().also { calls.clear() } }
        running.forEach { it.cancel() }
        client?.let { agent.activity.disconnected(it.id) }
        client = null
    }
}
