package dev.eltermino.app.agent

import dev.eltermino.app.ConflictPolicy
import dev.eltermino.app.DockerTab
import dev.eltermino.app.EditorTab
import dev.eltermino.app.Endpoint
import dev.eltermino.app.FilesTab
import dev.eltermino.app.HttpCertificateException
import dev.eltermino.app.HttpRequestException
import dev.eltermino.app.HttpResponse
import dev.eltermino.app.HttpRunner
import dev.eltermino.app.LinkState
import dev.eltermino.app.Location
import dev.eltermino.app.MonitorTab
import dev.eltermino.app.RemoteEditor
import dev.eltermino.app.RemoteFileSystem
import dev.eltermino.app.ReplayTab
import dev.eltermino.app.RequestsTab
import dev.eltermino.app.RunCell
import dev.eltermino.app.HttpOutcome
import dev.eltermino.app.SessionTab
import dev.eltermino.app.SessionsController
import dev.eltermino.app.Tab
import dev.eltermino.app.TabStatus
import dev.eltermino.app.TransferManager
import dev.eltermino.app.TransferState
import dev.eltermino.app.AppServices
import dev.eltermino.app.evaluate
import dev.eltermino.app.failureMessage
import dev.eltermino.app.files
import dev.eltermino.app.followLinks
import dev.eltermino.app.formatPermissions
import dev.eltermino.app.linkKey
import dev.eltermino.app.prepare
import dev.eltermino.app.sendRequest
import dev.eltermino.app.usernameFor
import dev.eltermino.core.data.AgentAccess
import dev.eltermino.core.data.AgentLevel
import dev.eltermino.core.data.AgentLogEntry
import dev.eltermino.core.data.Host
import dev.eltermino.core.data.HttpCollection
import dev.eltermino.core.data.HttpHeader
import dev.eltermino.core.data.HttpRequest
import dev.eltermino.core.data.Workspace
import dev.eltermino.core.data.groupPath
import dev.eltermino.core.data.newId
import dev.eltermino.core.ssh.RemoteFile
import dev.eltermino.core.ssh.SshConnection
import dev.eltermino.core.terminal.KeyModifiers
import dev.eltermino.core.terminal.TerminalInput
import dev.eltermino.core.terminal.TerminalKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeSource

/** What a tool call gives back: text for the AI, an error when [isError]. */
class AgentResult(val text: String, val isError: Boolean = false)

/** Something the AI asked that can't be done as asked: a wrong path, a missing parameter, a host that's down. */
internal class AgentFailure(message: String) : Exception(message)

/** The rules say no: a write on a read-only host. */
internal class AgentDenied(message: String) : Exception(message)

/** The user said no, or didn't answer in time. */
internal class AgentRefused(message: String, val timedOut: Boolean) : Exception(message)

/**
 * The tools of [AgentTools], carried out with what the app already has: the shared links of
 * [sessions], the queue of [transfers], the requests of [requests]. Every call goes through the
 * rules of [access], asks [approvals] for what changes something, shows in [activity] and lands
 * in [log]. Nothing from the vault is ever part of an answer.
 */
class AgentGateway internal constructor(
    private val services: AppServices,
    private val sessions: SessionsController,
    private val transfers: TransferManager,
    private val requests: HttpRunner,
    private val access: () -> AgentAccess,
    private val locked: () -> Boolean,
    val approvals: AgentApprovals,
    val activity: AgentActivity,
    private val log: AgentLog,
    private val scope: CoroutineScope,
    private val linkIdle: Duration = 2.minutes,
    private val loginWait: Duration = 2.minutes,
) {
    @OptIn(ExperimentalTime::class)
    private fun now(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

    private fun ws(): Workspace = services.workspace.workspace.value

    /** Runs [tool] for [client]. Never throws but for cancellation: failures come back as errors for the AI. */
    suspend fun call(client: AgentClient, tool: String, args: JsonObject): AgentResult {
        val started = TimeSource.Monotonic.markNow()
        val call = Call(client, tool)
        if (AgentTools.named(tool) == null) return AgentResult("Strumento sconosciuto: $tool", isError = true)
        var outcome = "done"
        var message: String? = null
        val result = try {
            if (!access().enabled) throw AgentRefused("L'accesso per le IA è spento nelle Impostazioni di El Termino", false)
            if (locked()) throw AgentRefused("El Termino è bloccato: chi lo usa deve sbloccarlo prima", false)
            AgentResult(pretty.encodeToString(JsonElement.serializer(), dispatch(call, args)))
        } catch (e: CancellationException) {
            withContext(NonCancellable) { finish(call, "error", "Interrotto", started.elapsedNow().inWholeMilliseconds, null) }
            throw e
        } catch (e: AgentDenied) {
            outcome = "denied"
            message = e.message
            AgentResult(e.message.orEmpty(), isError = true)
        } catch (e: AgentRefused) {
            outcome = if (e.timedOut) "timeout" else "refused"
            message = e.message
            val text = when {
                e.timedOut -> "Nessuno ha confermato in El Termino: ${e.message}. L'azione non è stata eseguita."
                e.message == REFUSED_DEFAULT -> "L'utente ha rifiutato in El Termino. L'azione non è stata eseguita."
                call.approvalAsked -> "L'utente ha rifiutato in El Termino: ${e.message}"
                else -> e.message.orEmpty()
            }
            AgentResult(text, isError = true)
        } catch (e: AgentFailure) {
            outcome = "error"
            message = e.message
            AgentResult(e.message.orEmpty(), isError = true)
        } catch (e: HttpCertificateException) {
            outcome = "error"
            message = e.message
            AgentResult("${e.message}. Solo l'utente può accettare il certificato, dalla scheda Richieste di El Termino.", isError = true)
        } catch (e: HttpRequestException) {
            outcome = "error"
            message = e.message
            AgentResult(e.message ?: "Richiesta non riuscita", isError = true)
        } catch (e: Exception) {
            outcome = "error"
            AgentResult(failureMessage(e).also { message = it }, isError = true)
        }
        withContext(NonCancellable) { finish(call, outcome, message, started.elapsedNow().inWholeMilliseconds, result.text) }
        return result
    }

    private suspend fun finish(call: Call, outcome: String, message: String?, millis: Long, output: String?) {
        val entries = call.perHost.ifEmpty {
            listOf(
                AgentLogEntry(
                    atEpochMillis = now(),
                    client = call.client.name,
                    tool = call.tool,
                    hostId = call.host?.id,
                    hostLabel = call.host?.label,
                    summary = call.summary,
                    outcome = outcome,
                    message = message,
                    approvedBy = call.approvedBy.takeIf { outcome == "done" || outcome == "error" },
                    durationMillis = millis,
                    exitCode = call.exitCode,
                    bytes = call.bytes,
                ),
            )
        }
        entries.forEach { entry ->
            runCatching { log.append(entry) }
            activity.record(AgentEvent(entry, output?.take(OUTPUT_PREVIEW)))
        }
    }

    private inner class Call(val client: AgentClient, val tool: String) {
        var host: Host? = null
        var summary: String = ""
        var approvedBy: String? = null
        var approvalAsked = false
        var exitCode: Int? = null
        var bytes: Long? = null

        /** For a call on several hosts: one entry each, instead of one for the call. */
        val perHost = mutableListOf<AgentLogEntry>()

        fun read(host: Host, summary: String) {
            this.host = host
            this.summary = summary
            approvedBy = "rule"
        }

        /** Goes ahead, asks the user or refuses, by [grant]; [alwaysAsk] says why to ask even where nothing else does. */
        suspend fun write(host: Host, grant: AgentGrant, summary: String, title: String, detail: String, diff: String? = null, alwaysAsk: String? = null) {
            this.host = host
            this.summary = summary
            when {
                grant.level == AgentLevel.ReadOnly -> throw AgentDenied(
                    "Su ${host.label} hai solo la lettura: ${title.replaceFirstChar { it.lowercase() }} non è permesso. " +
                        "Se serve, l'utente può cambiare il livello nelle Impostazioni di El Termino.",
                )
                grant.level == AgentLevel.Free && alwaysAsk == null -> approvedBy = "rule"
                else -> {
                    approvalAsked = true
                    val answer = approvals.ask(AgentApproval(client.displayName, host.label, title, detail, diff, grant.strongConfirm, alwaysAsk))
                    if (!answer.approved) throw AgentRefused(answer.reason ?: REFUSED_DEFAULT, answer.timedOut)
                    approvedBy = answer.approvedBy
                }
            }
        }

        suspend fun <T> work(host: Host?, summary: String, block: suspend () -> T): T {
            val operation = AgentOperation(newId(), client.displayName, tool, host?.id, host?.label, summary, now())
            activity.started(operation)
            try {
                return block()
            } finally {
                activity.finished(operation.id)
            }
        }
    }

    private suspend fun dispatch(call: Call, args: JsonObject): JsonElement = when (call.tool) {
        "list_hosts" -> listHosts(args)
        "list_groups" -> listGroups()
        "run_command" -> runCommand(call, args)
        "run_on_hosts" -> runOnHosts(call, args)
        "list_sessions" -> listSessions()
        "open_terminal" -> openTerminal(call, args)
        "read_terminal" -> readTerminal(call, args)
        "send_to_terminal" -> sendToTerminal(call, args)
        "list_files" -> listFiles(call, args)
        "stat_file" -> statFile(call, args)
        "read_file" -> readFile(call, args)
        "write_file" -> writeFile(call, args)
        "make_directory" -> makeDirectory(call, args)
        "move_file" -> moveFile(call, args)
        "delete_file" -> deleteFile(call, args)
        "chmod_file" -> chmodFile(call, args)
        "transfer" -> transfer(call, args)
        "list_transfers" -> listTransfers()
        "cancel_transfer" -> cancelTransfer(call, args)
        "list_collections" -> listCollections()
        "send_http" -> sendHttp(call, args)
        "run_saved_request" -> runSavedRequest(call, args)
        "run_collection" -> runCollection(call, args)
        "discover_apis" -> discoverApis(call, args)
        else -> throw AgentFailure("Strumento sconosciuto: ${call.tool}")
    }

    // ---- Hosts ----

    private fun visible(): List<Pair<Host, AgentGrant>> = ws().agentHosts(access())

    /** [ref] as an id or a name among the hosts the AI may see; the others don't exist for it. */
    private fun host(ref: String): Pair<Host, AgentGrant> {
        val list = visible()
        list.firstOrNull { it.first.id == ref }?.let { return it }
        val named = list.filter { it.first.label.equals(ref.trim(), ignoreCase = true) }
        return when (named.size) {
            1 -> named.single()
            0 -> throw AgentFailure("Host non trovato: $ref. Usa list_hosts per vedere quelli che puoi usare.")
            else -> throw AgentFailure("Ci sono più host chiamati $ref: usa l'id (${named.joinToString { it.first.id }})")
        }
    }

    private fun levelName(level: AgentLevel) = when (level) {
        AgentLevel.ReadOnly -> "sola lettura"
        AgentLevel.Confirm -> "con conferma"
        AgentLevel.Free -> "senza conferma"
    }

    private suspend fun isConnected(hostId: String): Boolean =
        hostId in sessions.connectedHostIds.value || heldMutex.withLock { held[hostId] }?.fs?.link?.state?.value is LinkState.Up

    private suspend fun listHosts(args: JsonObject): JsonElement {
        val workspace = ws()
        val query = args.optString("query")?.trim()?.lowercase()
        val connected = visible().map { it.first.id }.filter { isConnected(it) }.toSet()
        return buildJsonArray {
            visible().forEach { (host, grant) ->
                val group = workspace.groupPath(host.groupId).joinToString(" / ")
                if (query != null && listOf(host.label, host.address, group, *host.tags.toTypedArray()).none { query in it.lowercase() }) return@forEach
                addJsonObject {
                    put("id", host.id)
                    put("name", host.label)
                    put("address", host.address)
                    put("port", host.port)
                    workspace.usernameFor(host)?.let { put("user", it) }
                    if (group.isNotEmpty()) put("group", group)
                    if (host.tags.isNotEmpty()) putJsonArray("tags") { host.tags.forEach { add(it) } }
                    workspace.host(host.jumpHostId)?.let { put("via", it.label) }
                    put("connected", host.id in connected)
                    put("access", levelName(grant.level))
                }
            }
        }
    }

    private fun listGroups(): JsonElement {
        val workspace = ws()
        val hosts = visible().map { it.first }
        return buildJsonArray {
            workspace.groups.forEach { group ->
                val below = workspace.groupAndBelow(group.id)
                val count = hosts.count { it.groupId in below }
                if (count == 0) return@forEach
                addJsonObject {
                    put("id", group.id)
                    put("name", group.name)
                    put("path", workspace.groupPath(group.id).joinToString(" / "))
                    put("hosts", count)
                }
            }
        }
    }

    /** Hosts named in "hosts" and those of "group", among the visible ones. */
    private fun targets(args: JsonObject): List<Pair<Host, AgentGrant>> {
        val names = args.strings("hosts").orEmpty()
        val group = args.optString("group")
        if (names.isEmpty() && group == null) throw AgentFailure("Indica gli host (hosts) o un gruppo (group)")
        val workspace = ws()
        val all = visible()
        val fromGroup = group?.let { ref ->
            val candidates = workspace.groups.filter { g ->
                (g.id == ref || g.name.equals(ref, ignoreCase = true) || workspace.groupPath(g.id).joinToString(" / ").equals(ref, ignoreCase = true)) &&
                    all.any { it.first.groupId in workspace.groupAndBelow(g.id) }
            }
            when (candidates.size) {
                0 -> throw AgentFailure("Gruppo non trovato: $ref. Usa list_groups.")
                1 -> workspace.groupAndBelow(candidates.single().id).let { ids -> all.filter { it.first.groupId in ids } }
                else -> throw AgentFailure("Ci sono più gruppi chiamati $ref: usa l'id (${candidates.joinToString { it.id }})")
            }
        }.orEmpty()
        return (names.map(::host) + fromGroup).distinctBy { it.first.id }
    }

    /**
     * Who of [targets] may go ahead with something that changes things: those without
     * confirmations, and those the user approves in one question for all. The rest are
     * reasons, by host id.
     */
    private suspend fun Call.writeMany(targets: List<Pair<Host, AgentGrant>>, title: String, detail: String): Map<String, String?> {
        val verdicts = mutableMapOf<String, String?>()
        val ask = mutableListOf<Pair<Host, AgentGrant>>()
        targets.forEach { (host, grant) ->
            when (grant.level) {
                AgentLevel.ReadOnly -> verdicts[host.id] = "su ${host.label} hai solo la lettura"
                AgentLevel.Free -> verdicts[host.id] = null
                AgentLevel.Confirm -> ask += host to grant
            }
        }
        if (ask.isNotEmpty()) {
            approvalAsked = true
            val where = if (ask.size == 1) ask.single().first.label else "${ask.size} host"
            val answer = approvals.ask(
                AgentApproval(
                    client.displayName, where, title,
                    detail + if (ask.size > 1) "\n\nSu: " + ask.joinToString(", ") { it.first.label } else "",
                    strong = ask.any { it.second.strongConfirm },
                ),
            )
            ask.forEach { (host, _) ->
                verdicts[host.id] = if (answer.approved) null else if (answer.timedOut) "nessuna conferma in tempo" else "rifiutato: ${answer.reason}"
            }
            approvedBy = answer.approvedBy
        }
        return verdicts
    }

    // ---- Links ----

    private class Held(val fs: RemoteFileSystem) {
        var users = 0
        var lastUse = TimeSource.Monotonic.markNow()
    }

    private val heldMutex = Mutex()
    private val held = mutableMapOf<String, Held>()

    /** Held ones replaced while in use, let go once nobody uses them. */
    private val retired = mutableListOf<Held>()

    private val mutableLoggingIn = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Host labels the AI is waiting to log in to, with the client's name: the login prompts say who asked. */
    val loggingIn: StateFlow<Map<String, String>> = mutableLoggingIn.asStateFlow()

    init {
        scope.launch {
            while (true) {
                delay(10.seconds)
                reap(all = false)
            }
        }
    }

    /**
     * Runs [block] with [host]'s files over a share of its link that the AI keeps for [linkIdle]
     * after the last use, so a series of commands doesn't log in every time.
     */
    private suspend fun <T> withHost(call: Call, host: Host, block: suspend (RemoteFileSystem, SshConnection) -> T): T {
        val entry = heldMutex.withLock {
            val current = held[host.id]
            val usable = current?.takeIf { it.fs.host.linkKey() == host.linkKey() && it.fs.link.state.value !is LinkState.Down }
            (usable ?: Held(sessions.connections.files(host)).also { fresh ->
                current?.let { retired += it }
                held[host.id] = fresh
            }).also { it.users++ }
        }
        try {
            val connection = connectionOf(call, entry.fs)
            return block(entry.fs, connection)
        } finally {
            heldMutex.withLock {
                entry.users--
                entry.lastUse = TimeSource.Monotonic.markNow()
            }
        }
    }

    private suspend fun connectionOf(call: Call, fs: RemoteFileSystem): SshConnection {
        val label = fs.host.label
        (fs.link.state.value as? LinkState.Up)?.let { return it.connection }
        mutableLoggingIn.update { it + (label to call.client.displayName) }
        val state = try {
            withTimeoutOrNull(loginWait) { fs.link.state.first { it is LinkState.Up || it is LinkState.Down } }
        } finally {
            mutableLoggingIn.update { it - label }
        }
        return when (state) {
            is LinkState.Up -> state.connection
            is LinkState.Down -> throw AgentFailure("$label: ${state.message}")
            else -> throw AgentFailure("La connessione a $label non è arrivata in tempo: forse El Termino aspetta una password o un codice dall'utente")
        }
    }

    private suspend fun reap(all: Boolean) {
        val idle = heldMutex.withLock {
            val going = held.filterValues { it.users == 0 && (all || it.lastUse.elapsedNow() > linkIdle) }
            going.keys.forEach(held::remove)
            val done = retired.filter { it.users == 0 }
            retired.removeAll(done)
            going.values + done
        }
        idle.forEach { runCatching { it.fs.release() } }
    }

    /** Lets go of every link the AI holds, as when its access is turned off. */
    fun releaseLinks() {
        scope.launch { reap(all = true) }
    }

    // ---- Commands ----

    private suspend fun runCommand(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val command = args.string("command")
        val timeout = (args.int("timeout_seconds") ?: 60).coerceIn(1, 900)
        if (isReadOnlyCommand(command, access().readOnlyCommands)) call.read(host, command)
        else call.write(host, grant, command, "Eseguire un comando", command)
        val result = call.work(host, command) { withHost(call, host) { _, connection -> exec(connection, command, timeout) } }
        call.exitCode = result.exitCode
        call.bytes = result.bytes
        return result.toJson(host)
    }

    private class CommandResult(val exitCode: Int?, val stdout: String, val stderr: String, val truncated: Boolean, val timedOut: Boolean, val millis: Long) {
        val bytes: Long get() = (stdout.length + stderr.length).toLong()

        fun toJson(host: Host) = buildJsonObject {
            put("host", host.label)
            put("exit_code", exitCode)
            put("stdout", stdout)
            put("stderr", stderr)
            if (truncated) put("note", "Output oltre ${OUTPUT_LIMIT / 1024} KB: il comando è stato fermato. Restringilo con head, tail o grep.")
            if (timedOut) put("note", "Il comando non è finito in tempo ed è stato fermato.")
            put("duration_ms", millis)
        }
    }

    private suspend fun exec(connection: SshConnection, command: String, timeoutSeconds: Int): CommandResult {
        val started = TimeSource.Monotonic.markNow()
        val result = withTimeoutOrNull(timeoutSeconds.seconds) { connection.execLimited(command, OUTPUT_LIMIT) }
            ?: return CommandResult(null, "", "", truncated = false, timedOut = true, millis = started.elapsedNow().inWholeMilliseconds)
        return CommandResult(
            result.exitCode, result.stdout.decodeToString(), result.stderr.decodeToString(),
            result.truncated, timedOut = false, millis = started.elapsedNow().inWholeMilliseconds,
        )
    }

    private suspend fun runOnHosts(call: Call, args: JsonObject): JsonElement {
        val targets = targets(args)
        val command = args.string("command")
        val timeout = (args.int("timeout_seconds") ?: 60).coerceIn(1, 900)
        val readOnly = isReadOnlyCommand(command, access().readOnlyCommands)
        call.summary = command
        val verdicts = if (readOnly) targets.associate { it.first.id to null }.also { call.approvedBy = "rule" }
        else call.writeMany(targets, "Eseguire un comando su più host", command)
        val gate = Semaphore(8)
        val results = coroutineScope {
            targets.map { (host, _) ->
                async {
                    val started = TimeSource.Monotonic.markNow()
                    val reason = verdicts[host.id]
                    val outcome: Pair<JsonElement, AgentLogEntry> = if (reason != null) {
                        buildJsonObject { put("host", host.label); put("error", "Non eseguito: $reason") } to
                            entry(call, host, command, if (reason.startsWith("rifiutato")) "refused" else if (reason.startsWith("nessuna")) "timeout" else "denied", reason, 0)
                    } else try {
                        val result = gate.withPermit { call.work(host, command) { withHost(call, host) { _, connection -> exec(connection, command, timeout) } } }
                        result.toJson(host) to entry(call, host, command, "done", null, result.millis, result.exitCode, result.bytes)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val message = (e as? AgentFailure)?.message ?: failureMessage(e)
                        buildJsonObject { put("host", host.label); put("error", message) } to
                            entry(call, host, command, "error", message, started.elapsedNow().inWholeMilliseconds)
                    }
                    outcome
                }
            }.awaitAll()
        }
        call.perHost += results.map { it.second }
        return JsonArray(results.map { it.first })
    }

    private fun entry(call: Call, host: Host, summary: String, outcome: String, message: String?, millis: Long, exitCode: Int? = null, bytes: Long? = null) =
        AgentLogEntry(
            now(), call.client.name, call.tool, host.id, host.label, summary, outcome, message,
            call.approvedBy.takeIf { outcome == "done" || outcome == "error" }, millis, exitCode, bytes,
        )

    // ---- Terminals ----

    private fun kindOf(tab: Tab): String? = when (tab) {
        is SessionTab -> "terminal"
        is FilesTab -> "files"
        is EditorTab -> "editor"
        is RequestsTab -> "requests"
        is MonitorTab -> "monitor"
        is DockerTab -> "docker"
        is ReplayTab -> null
    }

    private fun statusOf(tab: SessionTab): String = when (val status = tab.status.value) {
        TabStatus.Connecting -> "in connessione"
        is TabStatus.Open -> "aperto"
        is TabStatus.Reconnecting -> "in riconnessione"
        is TabStatus.Failed -> "errore: ${status.message}"
        is TabStatus.Closed -> "chiuso: ${status.message}"
    }

    private fun listSessions(): JsonElement {
        val hosts = visible().associate { it.first.id to it.first }
        val mine = activity.agentTabs.value
        return buildJsonArray {
            sessions.tabs.value.forEach { tab ->
                val host = tab.hostId?.let(hosts::get) ?: return@forEach
                val kind = kindOf(tab) ?: return@forEach
                addJsonObject {
                    put("id", tab.id)
                    put("kind", kind)
                    put("host", host.label)
                    put("title", tab.label)
                    if (tab is SessionTab) put("status", statusOf(tab))
                    if (tab is FilesTab) tab.browser.path.value?.let { put("path", it) }
                    if (tab is EditorTab) put("path", tab.path)
                    put("opened_by_ai", tab.id in mine)
                }
            }
        }
    }

    private suspend fun openTerminal(call: Call, args: JsonObject): JsonElement {
        val (host, _) = host(args.string("host"))
        call.read(host, "nuovo terminale")
        val tab = sessions.connectBehind(host)
        activity.openedTab(tab.id)
        val status = withTimeoutOrNull(loginWait) { tab.status.first { it !is TabStatus.Connecting } }
        return buildJsonObject {
            put("session", tab.id)
            put("host", host.label)
            put("status", if (status == null) "in connessione: forse El Termino aspetta una password o un codice dall'utente" else statusOf(tab))
        }
    }

    /** A terminal on a host the AI may see. */
    private fun terminal(ref: String): Triple<SessionTab, Host, AgentGrant> {
        val tab = sessions.tabs.value.firstOrNull { it.id == ref } as? SessionTab
            ?: throw AgentFailure("Terminale non trovato: $ref. Usa list_sessions.")
        val (host, grant) = visible().firstOrNull { it.first.id == tab.hostId }
            ?: throw AgentFailure("Terminale non trovato: $ref. Usa list_sessions.")
        return Triple(tab, host, grant)
    }

    private fun screen(tab: SessionTab, lines: Int): String {
        val text = tab.terminal.value?.snapshotText() ?: return ""
        return text.trimEnd().split('\n').takeLast(lines).joinToString("\n")
    }

    private fun readTerminal(call: Call, args: JsonObject): JsonElement {
        val (tab, host, _) = terminal(args.string("session"))
        call.read(host, "schermo di ${tab.label}")
        val lines = (args.int("lines") ?: 200).coerceIn(1, 2000)
        return buildJsonObject {
            put("session", tab.id)
            put("host", host.label)
            put("status", statusOf(tab))
            put("screen", screen(tab, lines))
        }
    }

    private suspend fun sendToTerminal(call: Call, args: JsonObject): JsonElement {
        val (tab, host, grant) = terminal(args.string("session"))
        val text = args.optString("text").orEmpty()
        val enter = args.bool("enter") ?: true
        val keys = args.strings("keys").orEmpty().map { name -> name to (KEYS[name.lowercase()] ?: throw AgentFailure("Tasto sconosciuto: $name")) }
        if (text.isEmpty() && keys.isEmpty()) throw AgentFailure("Niente da mandare: indica text o keys")
        val terminal = tab.terminal.value ?: throw AgentFailure("${tab.label} non ha ancora un terminale aperto")
        val shown = buildString {
            append(text)
            if (text.isNotEmpty() && enter) append(" ⏎")
            if (keys.isNotEmpty()) append(if (isEmpty()) "" else "  ").append(keys.joinToString(" ") { "[${it.first}]" })
        }
        val why = when {
            tab.id !in activity.agentTabs.value -> "È un terminale aperto dall'utente."
            host.agentForwarding -> "${host.label} usa l'SSH agent di questo computer: dal terminale si raggiungono altri host."
            else -> null
        }
        call.write(host, grant, shown, "Scrivere in un terminale", "${tab.label}\n\n$shown", alwaysAsk = why)
        call.work(host, shown) {
            activity.typing(tab.id, true)
            // Not mirrored: a terminal in broadcast mustn't carry the AI's input to other hosts.
            if (text.isNotEmpty()) {
                terminal.receive(TerminalInput.Paste(text))
                if (enter) terminal.receive(TerminalInput.Key(TerminalKey.Enter))
            }
            keys.forEach { terminal.receive(it.second) }
            delay(TERMINAL_SETTLE)
        }
        scope.launch {
            delay(TYPING_MARK)
            activity.typing(tab.id, false)
        }
        return buildJsonObject {
            put("session", tab.id)
            put("screen", screen(tab, 40))
        }
    }

    // ---- Files ----

    /** What read_file saw of each file, by host and path: write_file refuses if it changed since. */
    private val seen = MutableStateFlow<Map<Pair<String, String>, RemoteFile>>(emptyMap())

    @OptIn(ExperimentalTime::class)
    private fun fileJson(file: RemoteFile) = buildJsonObject {
        put("name", file.name)
        put("path", file.path)
        put("type", when (file.type) {
            RemoteFile.Type.File -> "file"
            RemoteFile.Type.Directory -> "dir"
            RemoteFile.Type.Symlink -> "link"
            RemoteFile.Type.Other -> "other"
        })
        put("size", file.size)
        put("mode", (file.permissions and 0xFFF).toString(8).padStart(4, '0'))
        put("permissions", formatPermissions(file.permissions and 0x1FF))
        put("modified", Instant.fromEpochSeconds(file.modifiedEpochSeconds).toString())
        file.linkTarget?.let { put("link_target", it) }
    }

    private fun absolute(path: String): String {
        val trimmed = path.trim()
        if (!trimmed.startsWith("/")) throw AgentFailure("Serve un percorso assoluto, che inizi con /: $path")
        return trimmed
    }

    private suspend fun listFiles(call: Call, args: JsonObject): JsonElement {
        val (host, _) = host(args.string("host"))
        val asked = args.optString("path")?.let(::absolute)
        call.read(host, asked ?: "~")
        return call.work(host, asked ?: "~") {
            withHost(call, host) { fs, _ ->
                val path = asked ?: fs.home()
                val entries = fs.list(path).sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                buildJsonObject {
                    put("host", host.label)
                    put("path", path)
                    putJsonArray("entries") { entries.take(MAX_ENTRIES).forEach { add(fileJson(it)) } }
                    if (entries.size > MAX_ENTRIES) put("note", "Mostrati $MAX_ENTRIES file su ${entries.size}")
                }
            }
        }
    }

    private suspend fun statFile(call: Call, args: JsonObject): JsonElement {
        val (host, _) = host(args.string("host"))
        val path = absolute(args.string("path"))
        call.read(host, path)
        return call.work(host, path) {
            withHost(call, host) { fs, _ ->
                val file = fs.stat(path) ?: return@withHost buildJsonObject { put("path", path); put("exists", false) }
                if (file.type != RemoteFile.Type.Symlink) return@withHost fileJson(file)
                // A link is described as itself, with the file it ends up at.
                val target = fs.followLinks(path)
                JsonObject(fileJson(file) + ("points_to" to (fs.stat(target)?.let(::fileJson) ?: buildJsonObject { put("path", target); put("exists", false) })))
            }
        }
    }

    private suspend fun readFile(call: Call, args: JsonObject): JsonElement {
        val (host, _) = host(args.string("host"))
        val path = absolute(args.string("path"))
        val offset = (args.long("offset") ?: 0L).coerceAtLeast(0)
        val max = (args.int("max_bytes") ?: READ_DEFAULT).coerceIn(1, READ_MAX)
        call.read(host, path)
        return call.work(host, path) {
            withHost(call, host) { fs, _ ->
                // Through a link, the size and date are those of the file it points to.
                val target = fs.followLinks(path)
                val file = fs.stat(target) ?: throw AgentFailure(
                    if (target == path) "$path non esiste su ${host.label}" else "$path è un link a $target, che non esiste su ${host.label}",
                )
                if (file.isDirectory) throw AgentFailure("$path è una cartella: usa list_files")
                val bytes = readBytes(fs, path, offset, max)
                if (bytes.take(8192).any { it == 0.toByte() }) throw AgentFailure("$path sembra un file binario")
                seen.update { it + ((host.id to path) to file) }
                call.bytes = bytes.size.toLong()
                buildJsonObject {
                    put("host", host.label)
                    put("path", path)
                    if (target != path) put("link_to", target)
                    put("size", file.size)
                    put("modified", fileJson(file)["modified"]!!)
                    put("offset", offset)
                    put("bytes_read", bytes.size)
                    if (offset + bytes.size < file.size) put("note", "Il file continua: leggi il resto con offset ${offset + bytes.size}")
                    put("text", bytes.decodeToString())
                }
            }
        }
    }

    private suspend fun readBytes(fs: RemoteFileSystem, path: String, offset: Long, max: Int): ByteArray {
        val source = fs.openRead(path, offset)
        try {
            val out = ByteArray(max)
            var length = 0
            while (length < max) {
                val chunk = ByteArray(minOf(64 * 1024, max - length))
                val n = source.read(chunk)
                if (n < 0) break
                chunk.copyInto(out, length, 0, n)
                length += n
            }
            return out.copyOf(length)
        } finally {
            source.close()
        }
    }

    private suspend fun writeFile(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val path = absolute(args.string("path"))
        val content = args.string("content")
        val bytes = content.encodeToByteArray()
        if (bytes.size > READ_MAX) throw AgentFailure("Il contenuto supera 1 MB: per file grandi usa transfer")
        return withHost(call, host) { fs, _ ->
            // Through a link the file it points to changes, and the link stays: RemoteEditor does the same.
            val target = fs.followLinks(path)
            val current = fs.stat(target)
            val known = seen.value[host.id to path]
            if (current != null) {
                if (current.isDirectory) throw AgentFailure("$path è una cartella")
                if (known == null) throw AgentFailure("$path esiste già: leggilo prima con read_file, così una modifica fatta da altri non va persa")
                if (known.modifiedEpochSeconds != current.modifiedEpochSeconds || known.size != current.size) {
                    throw AgentFailure("$path è cambiato su ${host.label} dopo che l'hai letto: rileggilo con read_file")
                }
            }
            val before = if (current != null && current.size <= READ_MAX) readBytes(fs, path, 0, READ_MAX).takeIf { b -> b.take(8192).none { it == 0.toByte() } }?.decodeToString() else null
            val diff = when {
                current == null -> lineDiff("", content)
                before != null -> lineDiff(before, content)
                else -> "(il file attuale non si può confrontare)"
            }
            val what = if (target == path) "$path · ${bytes.size} byte" else "$path · ${bytes.size} byte\nÈ un link: cambia $target, il link resta"
            call.write(host, grant, path, if (current == null) "Creare un file" else "Modificare un file", what, diff.take(DIFF_LIMIT))
            call.work(host, path) {
                val editor = RemoteEditor(Endpoint.Remote(host.id), path, fs, READ_MAX.toLong())
                when (val saved = editor.saveIfUnchanged(bytes, current)) {
                    RemoteEditor.SaveResult.Saved -> Unit
                    is RemoteEditor.SaveResult.ChangedOnServer -> throw AgentFailure("$path è cambiato su ${host.label} mentre aspettavi la conferma: rileggilo con read_file")
                }
                fs.stat(target)?.let { after -> seen.update { it + ((host.id to path) to after) } }
                call.bytes = bytes.size.toLong()
                buildJsonObject {
                    put("host", host.label)
                    put("path", path)
                    put("bytes", bytes.size)
                    put("created", current == null)
                }
            }
        }
    }

    private suspend fun makeDirectory(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val path = absolute(args.string("path"))
        call.write(host, grant, path, "Creare una cartella", path)
        return call.work(host, path) {
            withHost(call, host) { fs, _ ->
                fs.mkdir(path)
                buildJsonObject { put("host", host.label); put("path", path); put("created", true) }
            }
        }
    }

    private suspend fun moveFile(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val from = absolute(args.string("from"))
        val to = absolute(args.string("to"))
        return withHost(call, host) { fs, _ ->
            fs.stat(from) ?: throw AgentFailure("$from non esiste su ${host.label}")
            if (fs.stat(to) != null) throw AgentFailure("$to esiste già su ${host.label}")
            call.write(host, grant, "$from → $to", "Spostare o rinominare", "$from\n→ $to")
            call.work(host, "$from → $to") {
                fs.rename(from, to, overwrite = false)
                buildJsonObject { put("host", host.label); put("from", from); put("to", to) }
            }
        }
    }

    private suspend fun deleteFile(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val path = absolute(args.string("path"))
        val recursive = args.bool("recursive") ?: false
        if (path.trimEnd('/').isEmpty()) throw AgentFailure("La radice non si elimina")
        return withHost(call, host) { fs, _ ->
            val file = fs.stat(path) ?: throw AgentFailure("$path non esiste su ${host.label}")
            if (file.isDirectory && !recursive) throw AgentFailure("$path è una cartella: per eliminarla con il contenuto serve recursive true")
            val warning = when {
                file.isDirectory -> "La cartella con tutto il contenuto. Non si può annullare."
                file.type == RemoteFile.Type.Symlink -> "È un link: si elimina il link, non il file a cui porta."
                else -> "Non si può annullare."
            }
            call.write(host, grant, path, "Eliminare", "$path\n\n$warning")
            call.work(host, path) {
                fs.delete(path, recursive = file.isDirectory)
                buildJsonObject { put("host", host.label); put("path", path); put("deleted", true) }
            }
        }
    }

    private suspend fun chmodFile(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val path = absolute(args.string("path"))
        val text = args.string("mode").trim()
        val mode = text.toIntOrNull(8)?.takeIf { it in 0..0x0FFF } ?: throw AgentFailure("Permessi non validi: $text. Scrivili in ottale, come 0644")
        call.write(host, grant, "$path $text", "Cambiare i permessi", "$path → ${formatPermissions(mode)} ($text)")
        return call.work(host, path) {
            withHost(call, host) { fs, _ ->
                fs.chmod(path, mode)
                buildJsonObject { put("host", host.label); put("path", path); put("mode", mode.toString(8).padStart(4, '0')) }
            }
        }
    }

    // ---- Transfers ----

    private suspend fun transfer(call: Call, args: JsonObject): JsonElement {
        val (from, _) = host(args.string("from_host"))
        val (to, grant) = host(args.string("to_host"))
        val fromPath = absolute(args.string("from_path"))
        val toDir = absolute(args.string("to_dir"))
        val policy = when (args.optString("conflict") ?: "skip") {
            "skip" -> ConflictPolicy.Skip
            "overwrite" -> ConflictPolicy.Overwrite
            "rename" -> ConflictPolicy.Rename
            "resume" -> ConflictPolicy.Resume
            else -> throw AgentFailure("conflict può essere skip, overwrite, rename o resume")
        }
        val file = withHost(call, from) { fs, _ -> fs.stat(fromPath) } ?: throw AgentFailure("$fromPath non esiste su ${from.label}")
        val target = withHost(call, to) { fs, _ -> fs.stat(toDir) }
        if (target == null || !target.isDirectory) throw AgentFailure("$toDir non è una cartella su ${to.label}")
        val summary = "${from.label}:$fromPath → ${to.label}:$toDir"
        call.write(to, grant, summary, "Copiare su ${to.label}", "${from.label}:$fromPath\n→ ${to.label}:$toDir\n\nSe c'è già: ${args.optString("conflict") ?: "skip"}")
        val queued = transfers.enqueue(Endpoint.Remote(from.id), listOf(file), Location(Endpoint.Remote(to.id), toDir), policy, byAgent = true).single()
        activity.queuedTransfer(queued.id)
        return buildJsonObject {
            put("transfer", queued.id)
            put("name", queued.name)
            put("from", "${from.label}:$fromPath")
            put("to", "${to.label}:$toDir")
            put("state", "in coda")
        }
    }

    private fun stateText(state: TransferState): String = when (state) {
        TransferState.Queued -> "in coda"
        TransferState.Running -> "in corso"
        is TransferState.Waiting -> "in attesa: ${state.message}"
        TransferState.Paused -> "in pausa"
        TransferState.Done -> "finito"
        is TransferState.Failed -> "errore: ${state.message}"
        TransferState.Cancelled -> "annullato"
    }

    private fun listTransfers(): JsonElement {
        val hosts = visible().associate { it.first.id to it.first.label }
        fun label(endpoint: Endpoint) = (endpoint as? Endpoint.Remote)?.hostId?.let(hosts::get)
        return buildJsonArray {
            transfers.transfers.value.forEach { transfer ->
                val from = label(transfer.source.endpoint) ?: return@forEach
                val to = label(transfer.targetDir.endpoint) ?: return@forEach
                val progress = transfer.progress.value
                addJsonObject {
                    put("id", transfer.id)
                    put("name", transfer.name)
                    put("from", "$from:${transfer.source.path}")
                    put("to", "$to:${transfer.targetPath}")
                    put("state", stateText(transfer.state.value))
                    put("bytes_done", progress.bytesDone)
                    put("bytes_total", progress.bytesTotal)
                    if (transfer.isDirectory) {
                        put("files_done", progress.filesDone)
                        put("files_total", progress.filesTotal)
                    }
                    put("by_ai", transfer.byAgent)
                }
            }
        }
    }

    private fun cancelTransfer(call: Call, args: JsonObject): JsonElement {
        val id = args.string("transfer")
        val transfer = transfers.transfers.value.firstOrNull { it.id == id } ?: throw AgentFailure("Trasferimento non trovato: $id")
        if (!transfer.byAgent) throw AgentFailure("Puoi annullare solo i trasferimenti che hai messo in coda tu")
        call.summary = transfer.name
        call.approvedBy = "rule"
        ws().host((transfer.targetDir.endpoint as? Endpoint.Remote)?.hostId)?.let { call.host = it }
        transfers.cancel(transfer)
        return buildJsonObject { put("transfer", id); put("state", "annullato") }
    }

    // ---- HTTP ----

    private fun listCollections(): JsonElement = buildJsonArray {
        ws().httpCollections.forEach { collection ->
            addJsonObject {
                put("id", collection.id)
                put("name", collection.name)
                // Names only: values can be tokens, and they're for the app to fill in.
                val names = (collection.variables.keys + collection.hostVariables.values.flatMap { it.keys }).toSortedSet()
                putJsonArray("variables") { names.forEach { add(it) } }
                putJsonArray("requests") {
                    collection.requests.forEach { request ->
                        addJsonObject {
                            put("id", request.id)
                            put("name", request.name)
                            put("method", request.method)
                            put("url", request.url)
                            if (request.auth.type != "none") put("auth", request.auth.type)
                            if (request.viaCurl) put("via_curl", true)
                            if (request.checks.isNotEmpty()) putJsonArray("checks") { request.checks.forEach { add(it.describeForAgent()) } }
                        }
                    }
                }
            }
        }
    }

    private fun isReading(method: String) = method.uppercase() in setOf("GET", "HEAD", "OPTIONS")

    private suspend fun sendHttp(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val method = (args.optString("method") ?: "GET").uppercase()
        val url = args.string("url")
        val body = args.optString("body")
        val headers = args.stringMap("headers").map { (name, value) -> HttpHeader(name, value) }
        val bodyType = when {
            body == null -> "none"
            headers.none { it.name.equals("Content-Type", ignoreCase = true) } && body.trimStart().let { it.startsWith("{") || it.startsWith("[") } -> "json"
            else -> "text"
        }
        val request = HttpRequest(
            newId(), "Richiesta dell'IA", method, url, headers, bodyType, body.orEmpty(),
            viaCurl = args.bool("via_curl") ?: false, followRedirects = args.bool("follow_redirects") ?: false,
        )
        val summary = "$method $url"
        if (isReading(method)) call.read(host, summary)
        else call.write(host, grant, summary, "Mandare una richiesta HTTP", summary + (body?.let { "\n\n" + it.take(2000) } ?: ""))
        return call.work(host, summary) {
            withHost(call, host) { _, connection ->
                // No vault here: a request the AI writes can't reach the saved secrets.
                val response = sendRequest(connection, request, null, host.id, { null }, trustedCerts = ws().trustedHttpCerts)
                call.bytes = response.body.size.toLong()
                responseJson(host, response, emptyList())
            }
        }
    }

    private fun collection(ref: String): HttpCollection {
        val all = ws().httpCollections
        all.firstOrNull { it.id == ref }?.let { return it }
        val named = all.filter { it.name.equals(ref.trim(), ignoreCase = true) }
        return when (named.size) {
            1 -> named.single()
            0 -> throw AgentFailure("Collezione non trovata: $ref. Usa list_collections.")
            else -> throw AgentFailure("Ci sono più collezioni chiamate $ref: usa l'id")
        }
    }

    private suspend fun runSavedRequest(call: Call, args: JsonObject): JsonElement {
        val (host, grant) = host(args.string("host"))
        val collection = collection(args.string("collection"))
        val ref = args.string("request")
        val request = collection.requests.firstOrNull { it.id == ref }
            ?: collection.requests.filter { it.name.equals(ref.trim(), ignoreCase = true) }.singleOrNull()
            ?: throw AgentFailure("Richiesta non trovata in ${collection.name}: $ref")
        val summary = "${request.method} ${collection.name} / ${request.name}"
        if (isReading(request.method)) call.read(host, summary)
        else call.write(host, grant, summary, "Mandare una richiesta salvata", "$summary\n${request.url}")
        return call.work(host, summary) {
            withHost(call, host) { _, connection ->
                val secrets = secretsOf(request, collection, host.id)
                val response = sendRequest(connection, request, collection, host.id, ::vaultSecret, readFile = services.platform::readLocalFile, trustedCerts = ws().trustedHttpCerts)
                call.bytes = response.body.size.toLong()
                val checks = request.checks.map { it.evaluate(response) }
                buildJsonObject {
                    responseJson(host, response, secrets).forEach { (key, value) -> put(key, value) }
                    if (checks.isNotEmpty()) putJsonArray("checks") {
                        checks.forEach { check ->
                            addJsonObject {
                                put("check", check.check.describeForAgent())
                                put("passed", check.passed)
                                put("actual", scrub(check.actual, secrets))
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun runCollection(call: Call, args: JsonObject): JsonElement {
        val collection = collection(args.string("collection"))
        if (collection.requests.isEmpty()) throw AgentFailure("${collection.name} non ha richieste")
        val targets = targets(args)
        val writes = collection.requests.filterNot { isReading(it.method) }
        call.summary = collection.name
        val verdicts = if (writes.isEmpty()) targets.associate { it.first.id to null }.also { call.approvedBy = "rule" }
        else call.writeMany(targets, "Eseguire una collezione", "${collection.name}: " + writes.joinToString(", ") { "${it.method} ${it.name}" })
        val allowed = targets.filter { verdicts[it.first.id] == null }.map { it.first }
        val run = requests.run(collection, allowed)
        call.work(null, "${collection.name} su ${allowed.size} host") { run.job?.join() }
        val cells = run.cells.value
        val result = buildJsonArray {
            targets.forEach { (host, _) ->
                val reason = verdicts[host.id]
                addJsonObject {
                    put("host", host.label)
                    if (reason != null) {
                        put("error", "Non eseguita: $reason")
                        return@addJsonObject
                    }
                    putJsonArray("requests") {
                        collection.requests.forEach { request ->
                            val secrets = secretsOf(request, collection, host.id)
                            addJsonObject {
                                put("request", request.name)
                                when (val outcome = (cells[host.id to request.id] as? RunCell.Done)?.outcome) {
                                    is HttpOutcome.Answered -> {
                                        put("status", outcome.response.status)
                                        put("passed", outcome.passed)
                                        if (outcome.checks.isNotEmpty()) putJsonArray("checks") {
                                            outcome.checks.forEach { check ->
                                                addJsonObject {
                                                    put("check", check.check.describeForAgent())
                                                    put("passed", check.passed)
                                                    put("actual", scrub(check.actual, secrets))
                                                }
                                            }
                                        }
                                    }
                                    is HttpOutcome.Failed -> put("error", scrub(outcome.message, secrets))
                                    null -> put("error", "Non arrivata")
                                }
                            }
                        }
                    }
                }
            }
        }
        call.perHost += targets.map { (host, _) ->
            val reason = verdicts[host.id]
            val outcome = when {
                reason == null -> "done"
                reason.startsWith("rifiutato") -> "refused"
                reason.startsWith("nessuna") -> "timeout"
                else -> "denied"
            }
            entry(call, host, collection.name, outcome, reason, 0)
        }
        return result
    }

    private suspend fun discoverApis(call: Call, args: JsonObject): JsonElement {
        val (host, _) = host(args.string("host"))
        call.read(host, "ricerca delle API")
        return call.work(host, "ricerca delle API") {
            withHost(call, host) { _, connection ->
                val found = requests.discoverApis(host.id, host.label, connection)
                buildJsonArray {
                    found.apis.forEach { api ->
                        addJsonObject {
                            put("port", api.port)
                            put("base_url", api.baseUrl)
                            api.descriptionUrl?.let { put("openapi", it) }
                            api.title?.let { put("title", it) }
                            if (api.requests > 0) put("operations", api.requests)
                            api.program?.let { put("program", it) }
                            api.note?.let { put("note", it) }
                        }
                    }
                }
            }
        }
    }

    private suspend fun vaultSecret(id: String): ByteArray? = services.vault.get(id)

    /**
     * Every form [request]'s secret takes on the wire: the value from the vault and the header
     * built from it. They're blanked out of anything the AI gets back, so a server that echoes
     * the request doesn't hand them over.
     */
    private suspend fun secretsOf(request: HttpRequest, collection: HttpCollection, hostId: String): List<String> {
        if (request.auth.type == "none") return emptyList()
        val raw = request.auth.secretId?.let { services.vault.get(it) }?.let { bytes -> bytes.decodeToString().also { bytes.fill(0) } }
        val prepared = runCatching { prepare(request, collection, hostId, ::vaultSecret) }.getOrNull()
        val header = if (request.auth.type == "apikey") request.auth.headerName else "Authorization"
        val values = prepared?.headers.orEmpty().filter { it.first.equals(header, ignoreCase = true) }.map { it.second }
        return (listOfNotNull(raw) + values + values.map { it.substringAfter(' ', "") })
            .filter { it.length >= 4 }.distinct().sortedByDescending { it.length }
    }

    private fun responseJson(host: Host, response: HttpResponse, secrets: List<String>) = buildJsonObject {
        put("host", host.label)
        put("status", response.status)
        put("reason", response.reason)
        putJsonArray("headers") {
            response.headers.forEach { (name, value) -> add(buildJsonArray { add(name); add(scrub(value, secrets)) }) }
        }
        if (response.body.take(8192).any { it == 0.toByte() }) {
            put("body", "[${response.body.size} byte binari]")
        } else {
            val text = scrub(response.text, secrets)
            put("body", text.take(BODY_LIMIT))
            if (text.length > BODY_LIMIT) put("note", "Corpo troncato a ${BODY_LIMIT / 1024} KB su ${response.body.size} byte")
        }
        put("time_ms", response.timings.totalMs)
        response.redirectNotFollowed?.let { put("redirect_not_followed", it) }
    }

    private companion object {
        const val OUTPUT_LIMIT = 128 * 1024
        const val READ_DEFAULT = 256 * 1024
        const val READ_MAX = 1024 * 1024
        const val BODY_LIMIT = 64 * 1024
        const val DIFF_LIMIT = 64 * 1024
        const val MAX_ENTRIES = 1000
        const val OUTPUT_PREVIEW = 4000
        const val REFUSED_DEFAULT = "Rifiutato in El Termino"
        val TERMINAL_SETTLE = 800.milliseconds
        val TYPING_MARK = 3.seconds
        val pretty = Json { prettyPrint = true }

        val KEYS: Map<String, TerminalInput> = mapOf<String, TerminalInput>(
            "enter" to TerminalInput.Key(TerminalKey.Enter),
            "tab" to TerminalInput.Key(TerminalKey.Tab),
            "escape" to TerminalInput.Key(TerminalKey.Escape),
            "esc" to TerminalInput.Key(TerminalKey.Escape),
            "backspace" to TerminalInput.Key(TerminalKey.Backspace),
            "up" to TerminalInput.Key(TerminalKey.Up),
            "down" to TerminalInput.Key(TerminalKey.Down),
            "left" to TerminalInput.Key(TerminalKey.Left),
            "right" to TerminalInput.Key(TerminalKey.Right),
            "home" to TerminalInput.Key(TerminalKey.Home),
            "end" to TerminalInput.Key(TerminalKey.End),
            "pageup" to TerminalInput.Key(TerminalKey.PageUp),
            "pagedown" to TerminalInput.Key(TerminalKey.PageDown),
            "delete" to TerminalInput.Key(TerminalKey.Delete),
        ) + ('a'..'z').associate { "ctrl-$it" to TerminalInput.Char(it.code, KeyModifiers.Ctrl) }
    }
}

/** [text] with every one of [secrets] blanked out. */
internal fun scrub(text: String, secrets: List<String>): String =
    secrets.fold(text) { acc, secret -> if (secret.isEmpty()) acc else acc.replace(secret, "«segreto»") }

private fun dev.eltermino.core.data.HttpCheck.describeForAgent(): String = when (kind) {
    "status" -> "stato = $expected"
    "contains" -> "il corpo contiene \"$expected\""
    "json" -> "$path = $expected"
    "time" -> "tempo sotto $expected ms"
    else -> kind
}

// ---- Arguments ----

private fun JsonObject.optString(name: String): String? = when (val value = this[name]) {
    null, is JsonNull -> null
    is JsonPrimitive -> value.contentOrNull
    else -> throw AgentFailure("$name deve essere un testo")
}

private fun JsonObject.string(name: String): String =
    optString(name)?.takeIf { it.isNotEmpty() } ?: throw AgentFailure("Manca il parametro $name")

private fun JsonObject.int(name: String): Int? = (this[name] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }

private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

private fun JsonObject.bool(name: String): Boolean? = (this[name] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }

private fun JsonObject.strings(name: String): List<String>? = when (val value = this[name]) {
    null, is JsonNull -> null
    is JsonArray -> value.map { (it as? JsonPrimitive)?.contentOrNull ?: throw AgentFailure("$name deve essere un elenco di testi") }
    is JsonPrimitive -> listOfNotNull(value.contentOrNull)
    else -> throw AgentFailure("$name deve essere un elenco di testi")
}

private fun JsonObject.stringMap(name: String): Map<String, String> = when (val value = this[name]) {
    null, is JsonNull -> emptyMap()
    is JsonObject -> value.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull ?: throw AgentFailure("I valori di $name devono essere testi") }
    else -> throw AgentFailure("$name deve essere un oggetto nome → valore")
}
