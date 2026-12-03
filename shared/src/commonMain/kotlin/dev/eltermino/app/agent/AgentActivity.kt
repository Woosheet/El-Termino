package dev.eltermino.app.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** An AI connected through MCP, by the name it gave itself. */
data class AgentClient(val id: String, val name: String, val version: String?, val sinceEpochMillis: Long) {
    /** "Claude Code" for "claude-code", the name as given otherwise. */
    val displayName: String
        get() = KNOWN_CLIENTS[name.lowercase()] ?: name.ifBlank { "Un'IA" }
}

private val KNOWN_CLIENTS = mapOf(
    "claude-code" to "Claude Code",
    "claude-ai" to "Claude",
    "claude desktop" to "Claude Desktop",
    "claude-desktop" to "Claude Desktop",
)

/** Something an AI is doing right now. */
data class AgentOperation(
    val id: String,
    val client: String,
    val tool: String,
    val hostId: String?,
    val hostLabel: String?,
    /** "df -h", "/etc/nginx/nginx.conf"... */
    val summary: String,
    val startedEpochMillis: Long,
)

/** Something an AI did, kept in memory for the Activity tab with a taste of its output. */
data class AgentEvent(
    val entry: dev.eltermino.core.data.AgentLogEntry,
    /** The first lines of what came back; never saved to disk. */
    val output: String?,
)

/** What the window shows of the AI: who is connected, what it's doing, where it has been. */
class AgentActivity(private val keepEvents: Int = 200) {
    private val mutableClients = MutableStateFlow<List<AgentClient>>(emptyList())
    val clients: StateFlow<List<AgentClient>> = mutableClients.asStateFlow()

    private val mutableRunning = MutableStateFlow<List<AgentOperation>>(emptyList())
    val running: StateFlow<List<AgentOperation>> = mutableRunning.asStateFlow()

    private val mutableRecent = MutableStateFlow<List<AgentEvent>>(emptyList())

    /** Newest first. */
    val recent: StateFlow<List<AgentEvent>> = mutableRecent.asStateFlow()

    private val mutableTabs = MutableStateFlow<Set<String>>(emptySet())

    /** Tabs the AI opened, which carry its mark. */
    val agentTabs: StateFlow<Set<String>> = mutableTabs.asStateFlow()

    private val mutableTyping = MutableStateFlow<Set<String>>(emptySet())

    /** Terminals the AI is typing into right now, framed in its colour. */
    val typing: StateFlow<Set<String>> = mutableTyping.asStateFlow()

    private val mutableTransfers = MutableStateFlow<Set<String>>(emptySet())

    /** Transfers the AI queued. */
    val agentTransfers: StateFlow<Set<String>> = mutableTransfers.asStateFlow()

    internal fun connected(client: AgentClient) = mutableClients.update { list -> list.filterNot { it.id == client.id } + client }

    internal fun disconnected(clientId: String) = mutableClients.update { list -> list.filterNot { it.id == clientId } }

    internal fun started(operation: AgentOperation) = mutableRunning.update { it + operation }

    internal fun finished(operationId: String) = mutableRunning.update { list -> list.filterNot { it.id == operationId } }

    internal fun record(event: AgentEvent) = mutableRecent.update { (listOf(event) + it).take(keepEvents) }

    internal fun openedTab(tabId: String) = mutableTabs.update { it + tabId }

    internal fun typing(tabId: String, on: Boolean) = mutableTyping.update { if (on) it + tabId else it - tabId }

    internal fun queuedTransfer(transferId: String) = mutableTransfers.update { it + transferId }
}
