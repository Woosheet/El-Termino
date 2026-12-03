package dev.eltermino.app.agent

import dev.eltermino.app.AppServices
import dev.eltermino.app.HttpRunner
import dev.eltermino.app.SessionsController
import dev.eltermino.app.TransferManager
import dev.eltermino.core.data.AgentAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/** Where the AI's settings live in the vault. */
const val AGENT_ACCESS_SECRET = "agent-access"

/** The key that chains the AI log's lines. */
const val AGENT_LOG_KEY_SECRET = "agent-log-key"

/**
 * Everything about AIs reaching the app through MCP: the settings, kept in the vault, the
 * [gateway] that carries out their calls, the [approvals] waiting on the user, the [activity]
 * the window shows and the [log]. Off until the user turns it on.
 */
class AgentService internal constructor(
    private val services: AppServices,
    sessions: SessionsController,
    transfers: TransferManager,
    requests: HttpRunner,
    locked: () -> Boolean,
    parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private val mutableSettings = MutableStateFlow(AgentAccess())
    val settings: StateFlow<AgentAccess> = mutableSettings.asStateFlow()

    private val mutableLoaded = MutableStateFlow(false)

    /** False until the settings were read from the vault; until then the AI stays off. */
    val loaded: StateFlow<Boolean> = mutableLoaded.asStateFlow()

    private val mutableProblem = MutableStateFlow<String?>(null)

    /** Why the settings couldn't be read or saved. */
    val problem: StateFlow<String?> = mutableProblem.asStateFlow()

    val activity = AgentActivity()

    val approvals = AgentApprovals(
        authenticate = { reason -> services.platform.authenticate(reason) },
        strongAvailable = { services.platform.biometricAvailable },
        announce = { approval ->
            if (!services.platform.isInForeground) {
                services.platform.notify("${approval.client} aspetta una conferma", "${approval.title} su ${approval.where}")
            }
        },
    )

    val log: AgentLog = services.agentLog ?: MemoryAgentLog()

    val gateway = AgentGateway(services, sessions, transfers, requests, { settings.value }, locked, approvals, activity, log, scope)

    val appVersion: String? get() = services.platform.appVersion

    /** Why the app can't listen for AIs, set by whoever runs the listener; null when it can or nobody does. */
    var listenProblem: StateFlow<String?> = MutableStateFlow(null)

    /** What Claude has to run to reach this app, where it can be said; see [dev.eltermino.app.Platform.agentCommand]. */
    val command: List<String>? get() = services.platform.agentCommand

    private val updateMutex = Mutex()
    private val callsMutex = Mutex()
    private val calls = mutableSetOf<Job>()

    init {
        scope.launch { load() }
        // Off means off: whatever the AI was doing stops, and its links go.
        scope.launch {
            settings.map { it.enabled }.distinctUntilChanged().drop(1).collect { on ->
                if (!on) {
                    stopAll("L'accesso per le IA è stato spento")
                    gateway.releaseLinks()
                }
            }
        }
    }

    private suspend fun load() {
        try {
            val bytes = services.vault.get(AGENT_ACCESS_SECRET)
            if (bytes != null) {
                try {
                    mutableSettings.value = json.decodeFromString(AgentAccess.serializer(), bytes.decodeToString())
                } finally {
                    bytes.fill(0)
                }
            }
            runCatching { log.prune(settings.value.logDays, now()) }
        } catch (e: Exception) {
            mutableProblem.value = "Non riesco a leggere le impostazioni per le IA dal vault: ${e.message}"
        } finally {
            mutableLoaded.value = true
        }
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private fun now() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    /** Changes the settings and keeps them in the vault before they take effect. */
    suspend fun update(transform: (AgentAccess) -> AgentAccess) = updateMutex.withLock {
        val updated = transform(settings.value)
        if (updated == settings.value) return@withLock
        try {
            services.vault.restore(mapOf(AGENT_ACCESS_SECRET to json.encodeToString(AgentAccess.serializer(), updated).encodeToByteArray()), replace = false)
            mutableSettings.value = updated
            mutableProblem.value = null
        } catch (e: Exception) {
            mutableProblem.value = "Non riesco a salvare le impostazioni per le IA nel vault: ${e.message}"
        }
    }

    /** A new client on the socket; [send] writes one line to it. */
    fun session(send: suspend (String) -> Unit): McpSession = McpSession(this, scope, send)

    internal suspend fun track(job: Job) {
        callsMutex.withLock { calls += job }
        job.invokeOnCompletion { scope.launch { callsMutex.withLock { calls -= job } } }
    }

    /** Stops everything the AI is doing and refuses what it's waiting for. */
    fun stopAll(reason: String = "Interrotto dall'utente in El Termino") {
        approvals.refuseAll(reason)
        scope.launch {
            val running = callsMutex.withLock { calls.toList() }
            running.forEach { it.cancel() }
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
