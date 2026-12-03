package dev.eltermino.app.agent

import dev.eltermino.core.data.AgentAccess
import dev.eltermino.core.data.AgentLevel
import dev.eltermino.core.data.Host
import dev.eltermino.core.data.HostGroup
import dev.eltermino.core.data.Workspace

/** What the AI may do on one host: the strictest of the rules that reach it. */
data class AgentGrant(val level: AgentLevel, val strongConfirm: Boolean)

/** The groups [group] sits in, itself first, up to the root. Stops at cycles. */
internal fun Workspace.groupAncestry(groupId: String?): List<HostGroup> {
    val chain = mutableListOf<HostGroup>()
    var current = group(groupId)
    while (current != null) {
        val here = current
        if (chain.any { it.id == here.id }) break
        chain += here
        current = group(here.parentId)
    }
    return chain
}

/** Null when no rule reaches [host]: for the AI the host doesn't exist. */
fun Workspace.agentGrant(access: AgentAccess, host: Host): AgentGrant? {
    val groups = groupAncestry(host.groupId).map { it.id }.toSet()
    val matching = access.rules.filter { rule ->
        (rule.kind == "host" && rule.id == host.id) || (rule.kind == "group" && rule.id in groups)
    }
    if (matching.isEmpty()) return null
    val level = matching.map { AgentLevel.of(it.level) }.minBy { it.ordinal }
    return AgentGrant(level, matching.any { it.strongConfirm })
}

/** The hosts the AI can see, with what it may do on each, in the workspace's order. */
fun Workspace.agentHosts(access: AgentAccess): List<Pair<Host, AgentGrant>> =
    hosts.mapNotNull { host -> agentGrant(access, host)?.let { host to it } }

/** [groupId] and every group under it. */
internal fun Workspace.groupAndBelow(groupId: String): Set<String> {
    val found = mutableSetOf(groupId)
    var grew = true
    while (grew) {
        grew = false
        groups.forEach { if (it.parentId in found && found.add(it.id)) grew = true }
    }
    return found
}

/**
 * Whether [command] only reads, by the beginnings in [allowed]: each stage of a pipe has to start
 * with one of them, word by word. Anything that could chain, redirect or substitute a command
 * makes it a write, and so do the options that turn a reading command into a writing one. In doubt
 * it's a write: that only costs a click.
 */
fun isReadOnlyCommand(command: String, allowed: List<String>): Boolean {
    val text = command.trim()
    if (text.isEmpty()) return false
    if (FORBIDDEN.any { it in text }) return false
    val prefixes = allowed.map { words(it) }.filter { it.isNotEmpty() }
    val stages = text.split('|').map { words(it) }
    if (stages.any { it.isEmpty() }) return false
    return stages.all { stage ->
        stage.drop(1).none { word -> FORBIDDEN_OPTIONS.any { word.startsWith(it) } } &&
            prefixes.any { prefix -> stage.size >= prefix.size && stage.subList(0, prefix.size) == prefix }
    }
}

private fun words(text: String) = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

/** `||` and `&&` are caught by `|` stages and `&`. */
private val FORBIDDEN = listOf(";", "&", ">", "<", "`", "$(", "\n", "\r", "||")

/** Options that write or run something else, should a command with them end up in the list. */
private val FORBIDDEN_OPTIONS = listOf(
    "--vacuum", "--rotate", "--flush", "--sync", "--setup-keys", "--update-catalog", "--relinquish-var",
    "-exec", "-execdir", "-ok", "-delete", "-fprint", "--output", "-K", "--kill",
)
