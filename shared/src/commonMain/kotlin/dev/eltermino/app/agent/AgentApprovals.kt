package dev.eltermino.app.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Something the AI wants to do that waits for the user, shown as a dialog. */
class AgentApproval internal constructor(
    /** The name the client gave itself. */
    val client: String,
    /** "web-01", or "3 host" for a command on several. */
    val where: String,
    /** "Eseguire un comando", "Modificare un file"... */
    val title: String,
    /** The command, the path or the request, exactly as it will go. */
    val detail: String,
    /** The lines that change, for a file. */
    val diff: String? = null,
    /** Touch ID or the system password, not just a click. */
    val strong: Boolean = false,
    /** Why this one asks even on a host without confirmations, like typing in the user's own terminal. */
    val note: String? = null,
) {
    internal val reply = CompletableDeferred<ApprovalAnswer>()
}

/** [approvedBy] is "click" or "touchid" when approved; [timedOut] when nobody answered. */
data class ApprovalAnswer(val approved: Boolean, val reason: String? = null, val approvedBy: String? = null, val timedOut: Boolean = false)

/**
 * One question at a time, like the login prompts. Unanswered within [timeout] it's a no: if
 * nobody is at the computer, nothing that changes a server happens.
 */
class AgentApprovals(
    private val timeout: Duration = 2.minutes,
    /** Asks the system for the owner's fingerprint or password; true when it's them. */
    private val authenticate: suspend (String) -> Boolean = { false },
    /** Whether [authenticate] can do anything here; without it a strong confirmation is a click. */
    private val strongAvailable: () -> Boolean = { false },
    /** Called when a question comes up, to reach a user who's in another window. */
    private val announce: (AgentApproval) -> Unit = {},
) {
    private val mutex = Mutex()
    private val current = MutableStateFlow<AgentApproval?>(null)
    val pending: StateFlow<AgentApproval?> = current.asStateFlow()

    private val mutableWaiting = MutableStateFlow(0)

    /** Questions in line, the one shown included. */
    val waiting: StateFlow<Int> = mutableWaiting.asStateFlow()

    /** Suspends until the user answers [approval] or the time runs out. */
    suspend fun ask(approval: AgentApproval): ApprovalAnswer {
        mutableWaiting.update { it + 1 }
        try {
            return mutex.withLock {
                current.value = approval
                announce(approval)
                try {
                    withTimeoutOrNull(timeout) { approval.reply.await() }
                        ?: ApprovalAnswer(false, "Nessuna risposta in El Termino entro ${timeout.inWholeSeconds} secondi", timedOut = true)
                } finally {
                    current.value = null
                }
            }
        } finally {
            mutableWaiting.update { it - 1 }
        }
    }

    /** Approves [approval], first asking for the fingerprint when it needs it; false if that failed. */
    suspend fun approve(approval: AgentApproval): Boolean {
        val strong = approval.strong && strongAvailable()
        if (strong && !authenticate("Conferma l'azione di ${approval.client} su ${approval.where}")) return false
        approval.reply.complete(ApprovalAnswer(true, approvedBy = if (strong) "touchid" else "click"))
        return true
    }

    /** [reason], when given, goes back to the AI. */
    fun refuse(approval: AgentApproval, reason: String? = null) {
        approval.reply.complete(ApprovalAnswer(false, reason?.trim()?.takeIf { it.isNotEmpty() } ?: "Rifiutato in El Termino"))
    }

    /** Refuses whatever is shown, as when the user stops everything. */
    fun refuseAll(reason: String) {
        current.value?.reply?.complete(ApprovalAnswer(false, reason))
    }
}
