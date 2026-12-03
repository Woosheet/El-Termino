package dev.eltermino.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import dev.eltermino.app.agent.AgentApproval
import dev.eltermino.app.agent.AgentClient
import dev.eltermino.app.agent.AgentEvent
import dev.eltermino.app.agent.AgentOperation
import dev.eltermino.app.agent.lineDiff
import dev.eltermino.core.data.AgentLevel
import dev.eltermino.core.data.AgentLogEntry
import dev.eltermino.core.data.AgentRule
import dev.eltermino.core.data.Host
import dev.eltermino.core.data.newId
import dev.eltermino.ui.AgentActivityScreen
import dev.eltermino.ui.App
import dev.eltermino.ui.SettingsScreen
import dev.eltermino.ui.theme.Carta
import dev.eltermino.ui.theme.CartaTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test

/** The AI's side of the window, rendered to build/snapshots/ to check by eye. */
class AgentSnapshotTest {
    private val platform = object : TestPlatform() {
        override val agentCommand = listOf("/Applications/El Termino.app/Contents/MacOS/El Termino", "--mcp")
        override val biometricAvailable = true
    }

    private fun state() = AppState(testServices(platform = platform)).also { state ->
        runBlocking {
            state.services.workspace.update { it.copy(ui = it.ui.copy(theme = "carta", welcomeDone = true)) }
            state.agent.loaded.first { it }
        }
    }

    private suspend fun seed(state: AppState): List<Host> {
        val production = state.actions.ensureGroupPath(listOf("Produzione"))!!
        val staging = state.actions.ensureGroupPath(listOf("Staging"))!!
        val hosts = listOf(
            Host(newId(), "web-01", "10.0.0.11", groupId = production, username = "deploy", favorite = true),
            Host(newId(), "web-02", "10.0.0.12", groupId = production, username = "deploy"),
            Host(newId(), "db-01", "10.0.0.20", groupId = production, username = "postgres"),
            Host(newId(), "stage-01", "10.1.0.5", groupId = staging, username = "deploy"),
        )
        hosts.forEach { state.actions.saveHost(it) }
        state.agent.update {
            it.copy(
                enabled = true,
                rules = listOf(
                    AgentRule("group", staging, AgentLevel.Free.id),
                    AgentRule("group", production, AgentLevel.Confirm.id, strongConfirm = true),
                    AgentRule("host", hosts[2].id, AgentLevel.ReadOnly.id),
                ),
            )
        }
        return hosts
    }

    private fun render(name: String, width: Int, height: Int, content: @Composable () -> Unit) {
        ImageComposeScene(width, height, Density(2f)) { content() }.use { scene ->
            repeat(6) {
                scene.render(System.nanoTime())
                Thread.sleep(120)
            }
            File("build/snapshots/$name.png").apply { parentFile.mkdirs(); writeBytes(scene.render(System.nanoTime()).encodeToData(EncodedImageFormat.PNG)!!.bytes) }
        }
    }

    @Test
    fun settingsForTheAiAccess(): Unit = runBlocking {
        val state = state()
        try {
            seed(state)
            render("agent-settings", 2000, 6200) {
                CartaTheme {
                    Box(Modifier.fillMaxSize().background(Carta.colors.background)) { SettingsScreen(state, Modifier.fillMaxSize()) }
                }
            }
        } finally {
            state.scope.cancel()
        }
    }

    @Test
    fun anApprovalWithItsDiffOverTheWindow(): Unit = runBlocking {
        val state = state()
        try {
            val hosts = seed(state)
            val client = AgentClient("c1", "claude-code", "2.1", 0)
            state.agent.activity.connected(client)
            val terminal = state.sessions.openFiles(null)
            state.agent.activity.openedTab(terminal.id)
            state.agent.activity.started(AgentOperation(newId(), "Claude Code", "run_command", hosts[3].id, "stage-01", "df -h", 0))
            val before = "server {\n    listen 80;\n    server_name example.org;\n    root /var/www/html;\n    location / {\n        try_files \$uri \$uri/ =404;\n    }\n}\n"
            val after = before.replace("listen 80;", "listen 80;\n    listen 443 ssl;").replace("/var/www/html", "/srv/app/public")
            val asking = launch {
                state.agent.approvals.ask(
                    AgentApproval(
                        "Claude Code", "web-01", "Modificare un file",
                        "/etc/nginx/sites-available/app · ${after.length} byte",
                        diff = lineDiff(before, after), strong = true,
                    ),
                )
            }
            withTimeout(5_000) { state.agent.approvals.pending.filterNotNull().first() }
            render("agent-approval", 2400, 1520) { App(state) }
            asking.cancel()
            state.sessions.closeAll()
        } finally {
            state.scope.cancel()
        }
    }

    @Test
    fun theActivityScreen(): Unit = runBlocking {
        val state = state()
        try {
            seed(state)
            state.agent.activity.connected(AgentClient("c1", "claude-code", "2.1", 0))
            val base = System.currentTimeMillis() - 30 * 60_000
            val entries = listOf(
                AgentLogEntry(base, "claude-code", "list_hosts", summary = "", outcome = "done", approvedBy = "rule"),
                AgentLogEntry(base + 60_000, "claude-code", "run_command", "h", "web-01", "systemctl status nginx", "done", approvedBy = "rule", durationMillis = 220, exitCode = 0),
                AgentLogEntry(base + 120_000, "claude-code", "write_file", "h", "web-01", "/etc/nginx/sites-available/app", "done", approvedBy = "touchid", bytes = 412),
                AgentLogEntry(base + 180_000, "claude-code", "run_command", "h", "web-01", "systemctl reload nginx", "refused", "prima fai nginx -t"),
                AgentLogEntry(base + 240_000, "claude-code", "delete_file", "d", "db-01", "/var/lib/postgresql/old.dump", "denied", "Su db-01 hai solo la lettura"),
                AgentLogEntry(base + 300_000, "claude-code", "run_command", "s", "stage-01", "docker compose pull && docker compose up -d", "done", approvedBy = "rule", exitCode = 0),
            )
            entries.forEach { entry ->
                state.agent.log.append(entry)
                state.agent.activity.record(AgentEvent(entry, "{\n  \"exit_code\": 0,\n  \"stdout\": \"● nginx.service - A high performance web server\\n   Active: active (running)\"\n}"))
            }
            state.agent.activity.started(AgentOperation(newId(), "Claude Code", "run_command", "s", "stage-01", "docker compose logs --tail 200 api", 0))
            render("agent-activity", 2200, 1700) {
                CartaTheme {
                    Box(Modifier.fillMaxSize().background(Carta.colors.background)) { AgentActivityScreen(state, Modifier.fillMaxSize()) }
                }
            }
        } finally {
            state.scope.cancel()
        }
    }
}
