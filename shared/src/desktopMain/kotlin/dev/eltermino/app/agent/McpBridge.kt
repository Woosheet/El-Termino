package dev.eltermino.app.agent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.file.Path

/**
 * What Claude Code and Claude Desktop start as an MCP server over stdio: El Termino launched
 * with `--mcp`. It answers `initialize`, `ping` and `tools/list` itself and passes tool calls
 * on to the app through the socket at [socket], connecting when the first call comes and again
 * whenever the app has been closed and reopened. While the app can't be reached, calls get an
 * error that says what to do. It never writes anything but protocol to [output].
 */
class McpBridge(
    private val socket: Path,
    private val input: InputStream,
    private val output: OutputStream,
    private val appVersion: String?,
    private val report: (String) -> Unit = { System.err.println(it) },
) {
    private val lock = Any()
    private var app: LineChannel? = null
    private var initialize: JsonObject? = null

    /** Calls passed to the app and not answered yet, by id as written. */
    private val pending = mutableMapOf<String, JsonElement>()

    /** Reads stdin until it ends, then lets the app go. */
    fun run() {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        try {
            while (true) {
                val line = reader.readLine() ?: break
                handle(line)
            }
        } finally {
            synchronized(lock) { app?.close(); app = null }
        }
    }

    private fun handle(line: String) {
        if (line.isBlank()) return
        val message = runCatching { McpProtocol.json.parseToJsonElement(line) }.getOrNull()
        val obj = message as? JsonObject ?: return write(McpProtocol.error(null, McpProtocol.PARSE_ERROR, "Messaggio non valido"))
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull ?: return
        val id = obj["id"]
        val params = obj["params"] as? JsonObject
        when (method) {
            "initialize" -> {
                synchronized(lock) { initialize = obj }
                val requested = (params?.get("protocolVersion") as? JsonPrimitive)?.contentOrNull
                write(McpProtocol.response(id, McpProtocol.initializeResult(requested, appVersion)))
            }
            "ping" -> if (id != null) write(McpProtocol.response(id, JsonObject(emptyMap())))
            "tools/list" -> write(McpProtocol.response(id, McpProtocol.toolsList()))
            "tools/call" -> if (id != null) {
                val connection = connected()
                if (connection == null) {
                    write(McpProtocol.response(id, McpProtocol.toolResult(APP_CLOSED, isError = true)))
                } else {
                    synchronized(lock) { pending[id.toString()] = id }
                    if (!send(connection, line)) answerPending(APP_GONE)
                }
            }
            "notifications/cancelled" -> {
                val target = params?.get("requestId")?.toString()
                val connection = synchronized(lock) { if (target != null && pending.remove(target) != null) app else null }
                connection?.let { send(it, line) }
            }
            else -> if (id != null && !method.startsWith("notifications/")) {
                write(McpProtocol.error(id, McpProtocol.METHOD_NOT_FOUND, "Metodo non supportato: $method"))
            }
        }
    }

    /** The app, connecting and introducing the client to it first if needed; null when it can't be reached. */
    private fun connected(): LineChannel? = synchronized(lock) {
        app?.let { return it }
        val channel = try {
            LineChannel.connect(socket)
        } catch (e: IOException) {
            return null
        }
        try {
            // The app learns who the client is from the same initialize Claude sent, under an id of ours.
            val params = initialize?.get("params") as? JsonObject ?: buildJsonObject {
                put("protocolVersion", McpProtocol.versions.first())
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") { put("name", "sconosciuto") }
            }
            channel.writeLine(
                McpProtocol.line(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", BRIDGE_INIT)
                        put("method", "initialize")
                        put("params", params)
                    },
                ),
            )
            val answer = channel.readLine() ?: throw IOException("El Termino ha chiuso la connessione")
            if (BRIDGE_INIT !in answer) throw IOException("Risposta inattesa da El Termino")
            channel.writeLine(McpProtocol.notification("notifications/initialized", JsonObject(emptyMap())))
        } catch (e: IOException) {
            channel.close()
            report("El Termino non ha risposto: ${e.message}")
            return null
        }
        app = channel
        Thread({ relay(channel) }, "mcp-bridge-app").apply { isDaemon = true }.start()
        channel
    }

    /** Copies the app's answers to Claude until the app goes away. */
    private fun relay(channel: LineChannel) {
        try {
            while (true) {
                val line = channel.readLine() ?: break
                val id = (runCatching { McpProtocol.json.parseToJsonElement(line) }.getOrNull() as? JsonObject)?.get("id")
                if (id != null) synchronized(lock) { pending.remove(id.toString()) }
                write(line)
            }
        } catch (e: IOException) {
            // The app closed, or its AI access went off.
        }
        synchronized(lock) { if (app === channel) app = null }
        channel.close()
        answerPending(APP_GONE)
    }

    private fun send(channel: LineChannel, line: String): Boolean = try {
        channel.writeLine(line)
        true
    } catch (e: IOException) {
        synchronized(lock) { if (app === channel) app = null }
        channel.close()
        false
    }

    /** Calls the app will never answer get an error, so Claude doesn't wait for them. */
    private fun answerPending(message: String) {
        val ids = synchronized(lock) { pending.values.toList().also { pending.clear() } }
        ids.forEach { write(McpProtocol.response(it, McpProtocol.toolResult(message, isError = true))) }
    }

    private fun write(line: String) {
        synchronized(output) {
            output.write((line + "\n").toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    private companion object {
        const val BRIDGE_INIT = "eltermino-bridge-init"
        const val APP_CLOSED =
            "El Termino non è aperto, oppure l'accesso per le IA è spento (Impostazioni → Accesso per le IA). " +
                "Chiedi all'utente di aprirlo e di accenderlo, poi riprova: non serve riavviare niente."
        const val APP_GONE = "El Termino si è chiuso, o ha spento l'accesso per le IA, prima di rispondere. Non so se l'azione è stata eseguita: controlla prima di riprovare."
    }
}
