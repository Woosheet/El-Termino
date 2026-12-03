package dev.eltermino.core.data

import kotlinx.serialization.Serializable

/**
 * What an AI connected through MCP may do. Kept in the vault, not in the workspace: an
 * agent with a shell on this computer can rewrite `workspace.json`, and must not be able to
 * give itself more hosts that way.
 */
@Serializable
data class AgentAccess(
    /** Off, the app doesn't even listen. */
    val enabled: Boolean = false,
    val rules: List<AgentRule> = emptyList(),
    /** Command beginnings that only read, run without asking; see `AgentPolicy`. */
    val readOnlyCommands: List<String> = DEFAULT_READ_ONLY_COMMANDS,
    /** Log entries older than this many days go at startup; 0 keeps them. */
    val logDays: Int = 90,
)

/** A host, or a group with its subgroups and the hosts added to them later, and what the AI may do there. */
@Serializable
data class AgentRule(
    /** "host" or "group". */
    val kind: String,
    val id: String,
    /** An [AgentLevel] id. */
    val level: String = AgentLevel.Confirm.id,
    /** Confirmations on these hosts need Touch ID or the system password, not just a click. */
    val strongConfirm: Boolean = false,
)

/** From the strictest to the most open; a host under several rules gets the strictest. */
enum class AgentLevel(val id: String) {
    /** Files, GET requests, screens, and only the read-only commands. */
    ReadOnly("read"),

    /** Reads go; anything that changes something waits for a click in the app. */
    Confirm("confirm"),

    /** Everything goes, and is logged. */
    Free("free"),
    ;

    companion object {
        fun of(id: String): AgentLevel = entries.firstOrNull { it.id == id } ?: Confirm
    }
}

/**
 * Only commands that no further argument turns into a write or into running something else:
 * `sort -o`, `uniq in out`, `env cmd`, `find -delete`, `date -s`, `hostname name` stay out.
 */
val DEFAULT_READ_ONLY_COMMANDS = listOf(
    "ls", "pwd", "cat", "head", "tail", "wc", "stat", "grep", "egrep", "fgrep", "zgrep", "cut", "md5sum", "sha256sum",
    "readlink", "realpath", "df", "du", "free", "uptime", "w", "who", "whoami", "id", "uname", "nproc", "lscpu",
    "lsb_release", "ps", "pgrep", "top -b -n 1", "vmstat", "iostat", "lsblk", "findmnt", "ip addr show", "ip route show",
    "ip -br addr", "netstat -tln", "netstat -tlnp", "netstat -an", "systemctl status", "systemctl list-units",
    "systemctl is-active", "systemctl show", "systemctl cat", "journalctl", "docker ps", "docker logs", "docker images",
    "docker inspect", "docker stats --no-stream", "docker compose ps", "which", "printenv", "echo",
)

/** One thing an AI did or tried, as the log keeps it: what and where, never the output. */
@Serializable
data class AgentLogEntry(
    val atEpochMillis: Long,
    /** The name the client gave itself, like "claude-code". */
    val client: String,
    val tool: String,
    val hostId: String? = null,
    val hostLabel: String? = null,
    /** The command, path or request, secrets left out. */
    val summary: String,
    /** "done", "error", "refused", "denied" (by the rules) or "timeout" (nobody answered). */
    val outcome: String,
    /** Why it failed or was refused. */
    val message: String? = null,
    /** "click", "touchid", "rule" (read, or a host without confirmations) or null when it didn't run. */
    val approvedBy: String? = null,
    val durationMillis: Long = 0,
    val exitCode: Int? = null,
    val bytes: Long? = null,
)
