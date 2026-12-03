package dev.eltermino.app

import dev.eltermino.app.agent.AgentSocketServer
import dev.eltermino.app.agent.AgentTools
import dev.eltermino.app.agent.LineChannel
import dev.eltermino.app.agent.McpBridge
import dev.eltermino.app.agent.agentSocketPath
import dev.eltermino.app.agent.serveOnSocket
import dev.eltermino.core.data.AgentRule
import dev.eltermino.core.data.Host
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * MCP as Claude speaks it: through the bridge that Claude starts and the socket the app listens
 * on, with the app closed, opened, turned off and on again.
 */
class AgentSocketTest {
    /** Claude's side of the bridge: lines in, lines out. */
    private class Claude(bridge: (java.io.InputStream, java.io.OutputStream) -> Unit) {
        private val toBridge = PipedOutputStream()
        private val bridgeIn = PipedInputStream(toBridge, 1 shl 20)
        private val fromBridge = PipedInputStream(1 shl 20)
        private val bridgeOut = PipedOutputStream(fromBridge)
        private val reader = BufferedReader(InputStreamReader(fromBridge, Charsets.UTF_8))
        private var nextId = 1

        init {
            thread(isDaemon = true) { bridge(bridgeIn, bridgeOut) }
        }

        fun request(method: String, params: String = "{}"): JsonObject {
            val id = nextId++
            toBridge.write("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}""".toByteArray() + '\n'.code.toByte())
            toBridge.flush()
            while (true) {
                val line = reader.readLine() ?: error("bridge closed")
                val message = Json.parseToJsonElement(line).jsonObject
                if (message["id"]?.jsonPrimitive?.content == "$id") return message
            }
        }

        fun notify(method: String, params: String = "{}") {
            toBridge.write("""{"jsonrpc":"2.0","method":"$method","params":$params}""".toByteArray() + '\n'.code.toByte())
            toBridge.flush()
        }

        fun tool(name: String, arguments: String = "{}"): Pair<Boolean, String> {
            val result = request("tools/call", """{"name":"$name","arguments":$arguments}""").getValue("result").jsonObject
            val text = result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
            return result.getValue("isError").jsonPrimitive.boolean to text
        }

        fun close() = toBridge.close()
    }

    @Test
    fun claudeReachesTheAppOnlyWhileItsAccessIsOn() {
        val dir = Files.createTempDirectory("mcp").toFile().apply { deleteOnExit() }
        val state = AppState(testServices(dir))
        val path = agentSocketPath(dir)
        try {
            runBlocking {
                withTimeout(60_000) {
                    val host = Host("h1", "web-01", "192.0.2.1", port = 22)
                    state.actions.saveHost(host)
                    state.agent.listenProblem = state.agent.serveOnSocket(path, state.scope)
                    state.agent.loaded.first { it }
                    assertFalse(Files.exists(path), "off: nobody listens")

                    val claude = Claude { input, output -> McpBridge(path, input, output, "9.9.9").run() }
                    val init = claude.request("initialize", """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"claude-code","version":"2.1"}}""")
                    val info = init.getValue("result").jsonObject
                    assertEquals("2025-06-18", info.getValue("protocolVersion").jsonPrimitive.content)
                    assertEquals("9.9.9", info.getValue("serverInfo").jsonObject.getValue("version").jsonPrimitive.content)
                    assertNotNull(info["instructions"])
                    claude.notify("notifications/initialized")
                    val tools = claude.request("tools/list").getValue("result").jsonObject.getValue("tools").jsonArray
                    assertEquals(AgentTools.all.map { it.name }, tools.map { it.jsonObject.getValue("name").jsonPrimitive.content })
                    assertTrue(tools.all { it.jsonObject.getValue("inputSchema").jsonObject.getValue("type").jsonPrimitive.content == "object" })

                    // The app doesn't listen yet: a clear error, and the bridge stays up.
                    val (closedError, closedText) = claude.tool("list_hosts")
                    assertTrue(closedError && "non è aperto" in closedText, closedText)

                    state.agent.update { it.copy(enabled = true, rules = listOf(AgentRule("host", host.id))) }
                    withTimeout(10_000) { while (!Files.exists(path)) kotlinx.coroutines.delay(50) }
                    // The folder is closed to others before the socket exists; the socket follows right after.
                    assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE), Files.getPosixFilePermissions(path.parent))
                    val ownerOnly = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                    withTimeout(5_000) { while (Files.getPosixFilePermissions(path) != ownerOnly) kotlinx.coroutines.delay(20) }

                    val (error, text) = claude.tool("list_hosts")
                    assertFalse(error, text)
                    assertEquals("web-01", Json.parseToJsonElement(text).jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
                    // The app knows who's there from Claude's own initialize.
                    assertEquals(listOf("Claude Code"), state.agent.activity.clients.value.map { it.displayName })

                    val unknown = claude.request("tools/call", """{"name":"format_disk","arguments":{}}""")
                    assertEquals(-32602, unknown.getValue("error").jsonObject.getValue("code").jsonPrimitive.int)
                    assertEquals(-32601, claude.request("resources/list").getValue("error").jsonObject.getValue("code").jsonPrimitive.int)

                    // Off: the socket goes, the client is let go, calls get the error again.
                    state.agent.update { it.copy(enabled = false) }
                    withTimeout(10_000) { while (Files.exists(path)) kotlinx.coroutines.delay(50) }
                    withTimeout(10_000) { state.agent.activity.clients.first { it.isEmpty() } }
                    assertTrue(claude.tool("list_hosts").first)

                    // On again: Claude carries on without restarting anything.
                    state.agent.update { it.copy(enabled = true) }
                    withTimeout(10_000) { while (!Files.exists(path)) kotlinx.coroutines.delay(50) }
                    assertFalse(claude.tool("list_hosts").first)
                    claude.close()
                }
            }
        } finally {
            state.scope.cancel()
        }
    }

    @Test
    fun aCancelledCallTakesItsQuestionAway() {
        val dir = Files.createTempDirectory("mcp").toFile().apply { deleteOnExit() }
        val state = AppState(testServices(dir))
        val path = agentSocketPath(dir)
        try {
            runBlocking {
                withTimeout(60_000) {
                    val host = Host("h1", "web-01", "192.0.2.1")
                    state.actions.saveHost(host)
                    // A leftover socket file from a crash doesn't stop the app from listening.
                    Files.createDirectories(path.parent)
                    Files.writeString(path, "vecchio")
                    state.agent.listenProblem = state.agent.serveOnSocket(path, state.scope)
                    state.agent.update { it.copy(enabled = true, rules = listOf(AgentRule("host", host.id))) }
                    withTimeout(10_000) { while (Files.isRegularFile(path)) kotlinx.coroutines.delay(50) }
                    withTimeout(10_000) { while (!Files.exists(path)) kotlinx.coroutines.delay(50) }
                    assertEquals(null, state.agent.listenProblem.value)

                    // A second app on the same data finds it taken.
                    val second = AgentSocketServer(path, state.agent, state.scope)
                    assertTrue(second.start()!!.startsWith("Un'altra El Termino"))

                    val app = LineChannel.connect(path)
                    app.writeLine("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","clientInfo":{"name":"claude-desktop"}}}""")
                    assertTrue("2024-11-05" in app.readLine()!!)
                    app.writeLine("""{"jsonrpc":"2.0","id":"a7","method":"tools/call","params":{"name":"run_command","arguments":{"host":"web-01","command":"reboot"}}}""")
                    val question = withTimeout(10_000) { state.agent.approvals.pending.first { it != null } }!!
                    assertEquals("reboot", question.detail)
                    assertEquals("Claude Desktop", question.client)
                    app.writeLine("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"a7","reason":"l'utente ha cambiato idea"}}""")
                    withTimeout(10_000) { state.agent.approvals.pending.first { it == null } }
                    // Nothing is answered for a cancelled call; the next one still is.
                    app.writeLine("""{"jsonrpc":"2.0","id":2,"method":"ping"}""")
                    assertEquals("""{"jsonrpc":"2.0","id":2,"result":{}}""", app.readLine())
                    app.close()
                    val entry = withTimeout(10_000) {
                        var found = state.agent.log.read().entries
                        while (found.isEmpty()) {
                            kotlinx.coroutines.delay(50)
                            found = state.agent.log.read().entries
                        }
                        found.single()
                    }
                    assertEquals("Interrotto", entry.message)
                    assertEquals(null, entry.approvedBy)
                }
            }
        } finally {
            state.scope.cancel()
        }
    }
}
