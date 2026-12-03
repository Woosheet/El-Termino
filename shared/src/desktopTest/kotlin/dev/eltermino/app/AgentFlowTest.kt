package dev.eltermino.app

import dev.eltermino.app.agent.AgentApproval
import dev.eltermino.app.agent.AgentClient
import dev.eltermino.app.agent.AgentResult
import dev.eltermino.core.data.AgentLevel
import dev.eltermino.core.data.AgentRule
import dev.eltermino.core.data.HostGroup
import dev.eltermino.core.data.HttpAuth
import dev.eltermino.core.data.HttpCollection
import dev.eltermino.core.data.HttpRequest
import dev.eltermino.core.data.Identity
import dev.eltermino.core.data.UiSettings
import dev.eltermino.core.data.newId
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An AI driving the app through the gateway, against the servers of testenv/: what it sees,
 * what runs at once and what waits for the user, what it gets back and what never leaves the vault.
 */
class AgentFlowTest {
    private val client = AgentClient("c1", "claude-code", "2.0", 0)

    private fun args(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
        pairs.forEach { (key, value) ->
            when (value) {
                null -> Unit
                is String -> put(key, value)
                is Number -> put(key, value)
                is Boolean -> put(key, value)
                is List<*> -> put(key, JsonArray(value.map { JsonPrimitive(it as String) }))
                else -> error("unsupported $value")
            }
        }
    }

    private fun obj(result: AgentResult): JsonObject {
        assertFalse(result.isError, result.text)
        return Json.parseToJsonElement(result.text).jsonObject
    }

    private fun list(result: AgentResult): JsonArray {
        assertFalse(result.isError, result.text)
        return Json.parseToJsonElement(result.text).jsonArray
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun anAiWorksOnlyWhereAndAsTheUserAllows() {
        val dir = Files.createTempDirectory("eltermino-agent").toFile().apply { deleteOnExit() }
        val state = AppState(testServices(dir))
        state.scope.launch {
            state.sessions.prompter.prompt.filterNotNull().collect { if (it is PendingPrompt.HostKey) it.answer(true) else it.cancel() }
        }
        val asked = CopyOnWriteArrayList<AgentApproval>()
        val approve: suspend (AgentApproval) -> Unit = { state.agent.approvals.approve(it) }
        val respond = AtomicReference(approve)
        state.scope.launch {
            state.agent.approvals.pending.filterNotNull().collect {
                asked += it
                respond.get()(it)
            }
        }
        val outputs = CopyOnWriteArrayList<String>()
        val port = 9100 + Random.nextInt(800)
        val token = "tok-SEGRETO-${newId().take(8)}"
        val base = "/home/dev/agent-${System.nanoTime()}"
        val actions = state.actions
        try {
            runBlocking {
                withTimeout(240_000) {
                    suspend fun call(tool: String, vararg pairs: Pair<String, Any?>): AgentResult =
                        state.agent.gateway.call(client, tool, args(*pairs)).also { outputs += it.text }

                    val identity = actions.keyIdentity()
                    val withPassword = actions.saveIdentity(Identity(newId(), "dev con password", TestEnv.USER), TestEnv.PASSWORD.encodeToByteArray())
                    val group = HostGroup(newId(), "Collaudo")
                    state.services.workspace.update { it.copy(groups = it.groups + group) }
                    val basic = actions.testHost("basic", TestEnv.BASIC_PORT, identity).copy(groupId = group.id).also { actions.saveHost(it) }
                    val readOnly = actions.testHost("basic-sola-lettura", TestEnv.BASIC_PORT, identity)
                    val byPassword = actions.testHost("basic-password", TestEnv.BASIC_PORT, withPassword)
                    val bastion = actions.testHost("bastion", TestEnv.BASTION_PORT, identity)
                    val internal = actions.testHost("internal", 22, identity, address = "internal", jumpHostId = bastion.id).copy(groupId = group.id).also { actions.saveHost(it) }
                    actions.testHost("otp", TestEnv.OTP_PORT, identity)

                    // Off by default: nothing works, and nothing is listed.
                    val off = call("list_hosts")
                    assertTrue(off.isError && "spento" in off.text, off.text)

                    state.agent.update {
                        it.copy(
                            enabled = true,
                            rules = listOf(
                                AgentRule("group", group.id, AgentLevel.Confirm.id),
                                AgentRule("host", internal.id, AgentLevel.Free.id),
                                AgentRule("host", readOnly.id, AgentLevel.ReadOnly.id),
                                AgentRule("host", byPassword.id, AgentLevel.Confirm.id),
                            ),
                        )
                    }
                    // The rules live in the vault: whoever can write workspace.json can't change them.
                    assertFalse("agent" in File(dir, "workspace.json").readText().lowercase())

                    val hosts = list(call("list_hosts")).map { it.jsonObject }
                    assertEquals(setOf("basic", "basic-sola-lettura", "basic-password", "internal"), hosts.map { it.text("name") }.toSet())
                    // Internal is "con conferma" through its group too: the strictest rule wins.
                    assertEquals("con conferma", hosts.first { it.text("name") == "internal" }.text("access"))
                    assertEquals("bastion", hosts.first { it.text("name") == "internal" }.text("via"))
                    assertTrue(call("run_command", "host" to "bastion", "command" to "hostname").let { it.isError && "non trovato" in it.text })
                    assertTrue(call("run_command", "host" to "otp", "command" to "hostname").isError)

                    // Read-only commands run without asking, the others wait for a click.
                    val uptime = obj(call("run_command", "host" to "internal", "command" to "uname -n"))
                    assertEquals("internal", uptime.text("stdout").trim())
                    assertEquals(0, uptime.getValue("exit_code").jsonPrimitive.content.toInt())
                    assertTrue(asked.isEmpty())
                    val touched = obj(call("run_command", "host" to "basic", "command" to "mkdir -p $base && echo fatto"))
                    assertEquals("fatto", touched.text("stdout").trim())
                    assertEquals(1, asked.size)
                    assertEquals("mkdir -p $base && echo fatto", asked.last().detail)
                    assertEquals("Claude Code", asked.last().client)

                    // A refusal comes back with its reason, and nothing ran.
                    respond.set { state.agent.approvals.refuse(it, "usa /srv invece") }
                    val refused = call("run_command", "host" to "basic", "command" to "touch $base/vietato")
                    assertTrue(refused.isError && "usa /srv invece" in refused.text, refused.text)
                    assertEquals("", state.sessions.connections.run(basic, "ls $base"))
                    respond.set(approve)

                    // Read-only: reading commands yes, anything else no, without even asking.
                    val before = asked.size
                    assertTrue("Filesystem" in obj(call("run_command", "host" to "basic-sola-lettura", "command" to "df -h")).text("stdout"))
                    val denied = call("run_command", "host" to "basic-sola-lettura", "command" to "rm -rf $base")
                    assertTrue(denied.isError && "solo la lettura" in denied.text, denied.text)
                    assertTrue(call("write_file", "host" to "basic-sola-lettura", "path" to "$base/x", "content" to "x").isError)
                    assertEquals(before, asked.size)

                    // A host logged in with the password from the vault: the AI never sees it.
                    assertEquals("basic", obj(call("run_command", "host" to "basic-password", "command" to "hostname")).text("stdout").trim())

                    // Output past the limit stops the command.
                    val endless = obj(call("run_command", "host" to "internal", "command" to "yes ciao"))
                    assertTrue("128 KB" in endless.text("note"))

                    // Files: written atomically after a look at the change, never over someone else's edit.
                    val file = "$base/app.conf"
                    obj(call("write_file", "host" to "basic", "path" to file, "content" to "porta=8080\nlog=info\n"))
                    assertEquals("Creare un file", asked.last().title)
                    assertTrue("+porta=8080" in asked.last().diff!!)
                    val read = obj(call("read_file", "host" to "basic", "path" to file))
                    assertEquals("porta=8080\nlog=info\n", read.text("text"))
                    obj(call("write_file", "host" to "basic", "path" to file, "content" to "porta=9090\nlog=info\n"))
                    assertTrue("-porta=8080\n+porta=9090" in asked.last().diff!!, asked.last().diff)
                    assertEquals("porta=9090\nlog=info", state.sessions.connections.run(basic, "cat $file"))
                    state.sessions.connections.run(basic, "echo 'debug=1' >> $file")
                    val stale = call("write_file", "host" to "basic", "path" to file, "content" to "porta=1\n")
                    assertTrue(stale.isError && "cambiato" in stale.text, stale.text)
                    state.sessions.connections.run(basic, "printf 'altro' > $base/mai-letto")
                    assertTrue(call("write_file", "host" to "basic", "path" to "$base/mai-letto", "content" to "x").text.contains("leggilo prima"))
                    val listing = obj(call("list_files", "host" to "basic", "path" to base))
                    assertEquals(setOf("app.conf", "mai-letto"), listing.getValue("entries").jsonArray.map { it.jsonObject.text("name") }.toSet())
                    obj(call("chmod_file", "host" to "basic", "path" to file, "mode" to "0600"))
                    assertEquals("0600", obj(call("stat_file", "host" to "basic", "path" to file)).text("mode"))
                    obj(call("move_file", "host" to "basic", "from" to "$base/mai-letto", "to" to "$base/letto"))
                    obj(call("make_directory", "host" to "basic", "path" to "$base/sub"))
                    assertTrue(call("delete_file", "host" to "basic", "path" to "$base/sub").text.contains("recursive"))
                    obj(call("delete_file", "host" to "basic", "path" to "$base/sub", "recursive" to true))
                    assertTrue(call("read_file", "host" to "basic", "path" to "relativo").isError)

                    // Through a link, as nginx's sites-enabled: the real file is read and written, and the link stays.
                    state.sessions.connections.run(
                        basic,
                        "mkdir -p $base/disponibili $base/attivi && printf 'v=1\\n' > $base/disponibili/app && ln -s ../disponibili/app $base/attivi/app" +
                            " && yes a | head -c 300000 > $base/disponibili/grande && ln -s $base/disponibili/grande $base/grande",
                    )
                    val viaLink = obj(call("read_file", "host" to "basic", "path" to "$base/attivi/app"))
                    assertEquals("v=1\n", viaLink.text("text"))
                    assertEquals(4, viaLink.getValue("size").jsonPrimitive.content.toInt())
                    assertEquals("$base/attivi/../disponibili/app", viaLink.text("link_to"))
                    obj(call("write_file", "host" to "basic", "path" to "$base/attivi/app", "content" to "v=2\n"))
                    assertTrue("../disponibili/app" in asked.last().detail, asked.last().detail)
                    assertEquals("../disponibili/app", state.sessions.connections.run(basic, "readlink $base/attivi/app"))
                    assertEquals("v=2", state.sessions.connections.run(basic, "cat $base/disponibili/app"))
                    val linkStat = obj(call("stat_file", "host" to "basic", "path" to "$base/attivi/app"))
                    assertEquals("link", linkStat.text("type"))
                    assertEquals("file", linkStat.getValue("points_to").jsonObject.text("type"))
                    assertEquals(4, linkStat.getValue("points_to").jsonObject.getValue("size").jsonPrimitive.content.toInt())
                    // A big file behind a link says it goes on.
                    val big = obj(call("read_file", "host" to "basic", "path" to "$base/grande"))
                    assertEquals(300000, big.getValue("size").jsonPrimitive.content.toInt())
                    assertTrue("continua" in big.text("note"), big.toString().take(300))

                    // A transfer from one host to another goes in the app's queue, marked as the AI's.
                    state.sessions.connections.run(basic, "head -c 300000 /dev/urandom > $base/blob.bin")
                    val source = state.sessions.connections.run(basic, "sha256sum $base/blob.bin").substringBefore(' ')
                    state.sessions.connections.run(internal, "mkdir -p $base")
                    val queued = obj(call("transfer", "from_host" to "basic", "from_path" to "$base/blob.bin", "to_host" to "internal", "to_dir" to base))
                    val transfer = state.transfers.transfers.value.single { it.id == queued.text("transfer") }
                    assertTrue(transfer.byAgent)
                    assertTrue(transfer.id in state.agent.activity.agentTransfers.value)
                    withTimeout(60_000) { transfer.state.first { it.isFinished } }
                    assertEquals(source, state.sessions.connections.run(internal, "sha256sum $base/blob.bin").substringBefore(' '))
                    assertTrue(list(call("list_transfers")).any { it.jsonObject.text("id") == transfer.id && it.jsonObject.text("state") == "finito" })

                    // HTTP from the server: GET goes, POST asks.
                    val health = obj(call("send_http", "host" to "basic", "url" to "http://localhost:8080/health.json"))
                    assertEquals(200, health.getValue("status").jsonPrimitive.content.toInt())
                    assertTrue("\"ok\"" in health.text("body"))
                    val asks = asked.size
                    val echo = obj(call("send_http", "host" to "basic", "method" to "POST", "url" to "http://localhost:8080/cgi-bin/echo", "body" to "ciao"))
                    assertTrue(echo.text("body").startsWith("POST"), echo.text("body"))
                    assertEquals(asks + 1, asked.size)

                    // A saved request with a token from the vault, to a server that echoes every header back.
                    state.sessions.connections.run(
                        basic,
                        "mkdir -p $base/http/cgi-bin && printf '%s\\n' '#!/bin/sh' 'printf \"Content-Type: text/plain\\r\\n\\r\\n\"' 'env | grep ^HTTP_' > $base/http/cgi-bin/h && " +
                            "chmod +x $base/http/cgi-bin/h && busybox httpd -p 127.0.0.1:$port -h $base/http && echo ok",
                    )
                    val collection = HttpCollection(newId(), "Diagnostica", variables = mapOf("port" to "$port", "chiave" to "valore-variabile-riservato"))
                    actions.saveCollection(collection)
                    val headers = actions.saveRequest(
                        collection.id,
                        HttpRequest(newId(), "Intestazioni", url = "http://localhost:{{port}}/cgi-bin/h", auth = HttpAuth("bearer")),
                        newSecret = token,
                    )
                    val collections = list(call("list_collections"))
                    assertFalse("valore-variabile-riservato" in collections.toString())
                    val echoed = obj(call("run_saved_request", "host" to "basic", "collection" to "Diagnostica", "request" to headers.name))
                    assertTrue("HTTP_AUTHORIZATION=«segreto»" in echoed.text("body"), echoed.text("body"))

                    // Commands on several hosts: one question for those that need it, the read-only one left out.
                    val beforeMany = asked.size
                    val many = list(call("run_on_hosts", "hosts" to listOf("basic", "internal", "basic-sola-lettura"), "command" to "hostname; true"))
                    assertEquals(beforeMany + 1, asked.size)
                    assertEquals("2 host", asked.last().where)
                    val byHost = many.associate { it.jsonObject.text("host") to it.jsonObject }
                    assertEquals("basic", byHost.getValue("basic").text("stdout").trim())
                    assertEquals("internal", byHost.getValue("internal").text("stdout").trim())
                    assertTrue("solo la lettura" in byHost.getValue("basic-sola-lettura").text("error"))

                    // Terminals: the AI's own opens without taking the keyboard; the user's asks before typing.
                    val mine = state.sessions.connect(internal)
                    val selected = state.sessions.selectedId.value
                    val opened = obj(call("open_terminal", "host" to "internal"))
                    val session = opened.text("session")
                    assertEquals(selected, state.sessions.selectedId.value)
                    assertTrue(session in state.agent.activity.agentTabs.value)
                    withTimeout(30_000) { (state.sessions.tabs.value.first { it.id == session } as SessionTab).status.first { it is TabStatus.Open } }
                    obj(call("send_to_terminal", "session" to session, "text" to "echo agente-\$((40+2))"))
                    withTimeout(10_000) {
                        while ("agente-42" !in obj(call("read_terminal", "session" to session)).text("screen")) delay(200)
                    }
                    withTimeout(30_000) { mine.status.first { it is TabStatus.Open } }
                    val beforeTyping = asked.size
                    obj(call("send_to_terminal", "session" to mine.id, "text" to "echo ciao"))
                    assertEquals(beforeTyping + 1, asked.size)
                    assertEquals("È un terminale aperto dall'utente.", asked.last().note)
                    assertTrue(list(call("list_sessions")).any { it.jsonObject.text("id") == session && it.jsonObject.getValue("opened_by_ai").jsonPrimitive.content == "true" })

                    // A call cancelled halfway stops.
                    val sleeping = async { state.agent.gateway.call(client, "run_command", args("host" to "internal", "command" to "sleep 30")) }
                    delay(1_500)
                    withTimeout(5_000) { sleeping.cancelAndJoin() }

                    // Nothing from the vault ever went to the AI or to the log.
                    val key = TestEnv.key("id_ed25519").readLines().filter { it.length > 20 && "PRIVATE KEY" !in it }
                    val log = File(dir, "ai-log.jsonl").readText()
                    for (text in outputs + log) {
                        assertFalse(TestEnv.PASSWORD in text, "password")
                        assertFalse(token in text, "token")
                        key.forEach { line -> assertFalse(line in text, "chiave") }
                    }

                    // The log has it all, untouched.
                    val entries = state.agent.log.read()
                    assertNull(entries.problem)
                    val outcomes = entries.entries.map { it.outcome }.toSet()
                    assertTrue(setOf("done", "refused", "denied", "error").all { it in outcomes }, outcomes.toString())
                    assertTrue(entries.entries.any { it.tool == "run_command" && it.approvedBy == "click" && it.summary.startsWith("mkdir -p") })
                    assertTrue(entries.entries.any { it.tool == "run_command" && it.summary == "sleep 30" && it.message == "Interrotto" })
                    assertTrue(entries.entries.all { it.client == "claude-code" })

                    // Turning it off stops everything at once.
                    state.agent.update { it.copy(enabled = false) }
                    assertTrue(call("list_hosts").isError)
                    state.sessions.connections.run(basic, "pkill -f '[h]ttpd -p 127.0.0.1:$port'; rm -rf $base; true")
                    state.sessions.connections.run(internal, "rm -rf $base")
                }
            }
        } finally {
            state.sessions.closeAll()
            state.scope.cancel()
        }
    }

    @Test
    fun nothingGoesThroughWhileTheAppIsLocked() = runBlocking {
        val services = testServices(platform = object : TestPlatform() {
            override val biometricAvailable = true
        })
        services.workspace.update { it.copy(ui = UiSettings(biometricLock = true)) }
        val state = AppState(services)
        try {
            state.agent.update { it.copy(enabled = true) }
            val result = state.agent.gateway.call(client, "list_hosts", JsonObject(emptyMap()))
            assertTrue(result.isError && "bloccato" in result.text, result.text)
            assertEquals("refused", state.agent.log.read().entries.single().outcome)
        } finally {
            state.scope.cancel()
        }
    }
}
