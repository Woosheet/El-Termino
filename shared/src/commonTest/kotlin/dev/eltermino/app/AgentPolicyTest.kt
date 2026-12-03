package dev.eltermino.app

import dev.eltermino.app.agent.agentGrant
import dev.eltermino.app.agent.agentHosts
import dev.eltermino.app.agent.isReadOnlyCommand
import dev.eltermino.app.agent.lineDiff
import dev.eltermino.app.agent.scrub
import dev.eltermino.core.data.AgentAccess
import dev.eltermino.core.data.AgentLevel
import dev.eltermino.core.data.AgentRule
import dev.eltermino.core.data.DEFAULT_READ_ONLY_COMMANDS
import dev.eltermino.core.data.Host
import dev.eltermino.core.data.HostGroup
import dev.eltermino.core.data.Workspace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentPolicyTest {
    private val prod = HostGroup("prod", "Produzione")
    private val web = HostGroup("web", "Web", parentId = "prod")
    private val test = HostGroup("test", "Collaudo")
    private val web1 = Host("w1", "web-01", "10.0.0.1", groupId = "web")
    private val db = Host("db", "db-01", "10.0.0.2", groupId = "prod")
    private val staging = Host("st", "staging", "10.0.1.1", groupId = "test")
    private val loose = Host("lo", "laptop", "10.0.2.1")
    private val workspace = Workspace(hosts = listOf(web1, db, staging, loose), groups = listOf(prod, web, test))

    @Test
    fun hostsWithoutARuleDontExistForTheAi() {
        val access = AgentAccess(enabled = true, rules = listOf(AgentRule("group", "test", AgentLevel.Free.id)))
        assertEquals(listOf("staging"), workspace.agentHosts(access).map { it.first.label })
        assertNull(workspace.agentGrant(access, web1))
        assertNull(workspace.agentGrant(access, loose))
    }

    @Test
    fun aGroupReachesItsSubgroupsAndTheStrictestRuleWins() {
        val access = AgentAccess(
            enabled = true,
            rules = listOf(
                AgentRule("group", "prod", AgentLevel.Confirm.id),
                AgentRule("host", "w1", AgentLevel.Free.id),
                AgentRule("host", "db", AgentLevel.ReadOnly.id, strongConfirm = true),
            ),
        )
        // web-01 sits in Web, under Produzione: the group's "confirm" beats the host's "free".
        assertEquals(AgentLevel.Confirm, workspace.agentGrant(access, web1)?.level)
        val grant = workspace.agentGrant(access, db)!!
        assertEquals(AgentLevel.ReadOnly, grant.level)
        assertTrue(grant.strongConfirm)
        assertEquals(listOf("web-01", "db-01"), workspace.agentHosts(access).map { it.first.label })
    }

    @Test
    fun groupCyclesDontHang() {
        val looped = workspace.copy(groups = listOf(HostGroup("a", "A", parentId = "b"), HostGroup("b", "B", parentId = "a")), hosts = listOf(loose.copy(groupId = "a")))
        val access = AgentAccess(enabled = true, rules = listOf(AgentRule("group", "b")))
        assertEquals(AgentLevel.Confirm, looped.agentGrant(access, looped.hosts.single())?.level)
    }

    @Test
    fun readOnlyCommandsAreRecognisedWordByWord() {
        val list = DEFAULT_READ_ONLY_COMMANDS
        listOf(
            "df -h", "ls -la /var/www", "systemctl status nginx", "journalctl -u app --since today", "ps aux | grep java | head -5",
            "docker ps -a", "tail -n 200 /var/log/syslog", "cat /etc/os-release", "  uptime  ",
        ).forEach { assertTrue(isReadOnlyCommand(it, list), it) }
    }

    @Test
    fun anythingThatCouldWriteOrChainAsks() {
        val list = DEFAULT_READ_ONLY_COMMANDS
        listOf(
            "rm -rf /", "ls; rm -rf /", "ls && rm -rf /", "ls || reboot", "cat $(echo /etc/passwd)", "cat `id`", "ls > /tmp/out",
            "cat < /etc/passwd", "tail -f log | sh", "echo hi\nrm x", "lsof", "sudo cat /etc/shadow", "FOO=1 ls", "systemctl restart nginx",
            "journalctl --vacuum-size=1M", "docker rm web", "ls &", "sort -o /etc/passwd x", "env rm -rf /", "find / -delete", "",
            "ls |", "docker compose down", "ip addr add 1.2.3.4 dev eth0",
        ).forEach { assertFalse(isReadOnlyCommand(it, list), it) }
    }

    @Test
    fun theUsersOwnListIsUsed() {
        assertTrue(isReadOnlyCommand("kubectl get pods -A", listOf("kubectl get")))
        assertFalse(isReadOnlyCommand("kubectl delete pod x", listOf("kubectl get")))
        assertFalse(isReadOnlyCommand("ls", emptyList()))
    }

    @Test
    fun diffShowsOnlyWhatChangesWithContext() {
        val before = (1..20).joinToString("\n") { "riga $it" }
        val after = before.replace("riga 10", "riga dieci") + "\nriga 21"
        val diff = lineDiff(before, after, context = 1)
        assertEquals(
            """
            @@ riga 9 @@
             riga 9
            -riga 10
            +riga dieci
             riga 11
            @@ riga 20 @@
             riga 20
            +riga 21
            """.trimIndent(),
            diff,
        )
        assertEquals("(nessuna modifica)", lineDiff("a", "a"))
        assertEquals("@@ riga 1 @@\n-\n+nuovo", lineDiff("", "nuovo"))
    }

    @Test
    fun secretsAreBlankedOut() {
        val text = "Authorization: Bearer abc123token\n{\"echo\":\"abc123token\"}"
        assertEquals("Authorization: «segreto»\n{\"echo\":\"«segreto»\"}", scrub(text, listOf("Bearer abc123token", "abc123token")))
    }
}
