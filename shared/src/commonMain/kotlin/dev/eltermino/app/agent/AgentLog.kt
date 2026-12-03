package dev.eltermino.app.agent

import dev.eltermino.core.data.AgentLogEntry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the log holds, oldest first, and what's wrong with it if someone touched it. */
class AgentLogContents(val entries: List<AgentLogEntry>, val problem: String? = null)

/**
 * Everything an AI did, kept on this device. Each line is chained to the one before with a key
 * from the vault, so a line removed or changed by hand shows up as [AgentLogContents.problem].
 */
interface AgentLog {
    suspend fun append(entry: AgentLogEntry)

    suspend fun read(): AgentLogContents

    /** Drops the entries older than [days] days; 0 keeps everything. */
    suspend fun prune(days: Int, nowEpochMillis: Long)
}

/** A log that forgets everything, where there's no disk to keep it on. */
class MemoryAgentLog : AgentLog {
    private val mutex = Mutex()
    private val entries = mutableListOf<AgentLogEntry>()

    override suspend fun append(entry: AgentLogEntry) {
        mutex.withLock { entries.add(entry) }
    }

    override suspend fun read(): AgentLogContents = mutex.withLock { AgentLogContents(entries.toList()) }

    override suspend fun prune(days: Int, nowEpochMillis: Long) {
        if (days <= 0) return
        mutex.withLock { entries.removeAll { it.atEpochMillis < nowEpochMillis - days * DAY_MILLIS } }
    }
}

internal const val DAY_MILLIS = 24L * 60 * 60 * 1000
