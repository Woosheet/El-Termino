package dev.eltermino.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.eltermino.app.AppState
import dev.eltermino.app.agent.AgentApproval
import dev.eltermino.app.agent.AgentEvent
import dev.eltermino.app.agent.AgentLogContents
import dev.eltermino.app.formatFileTime
import dev.eltermino.core.data.AgentLevel
import dev.eltermino.core.data.AgentLogEntry
import dev.eltermino.core.data.AgentRule
import dev.eltermino.core.data.DEFAULT_READ_ONLY_COMMANDS
import dev.eltermino.core.data.Workspace
import dev.eltermino.core.data.groupPath
import dev.eltermino.ui.components.Badge
import dev.eltermino.ui.components.Button
import dev.eltermino.ui.components.ButtonKind
import dev.eltermino.ui.components.CartaIcons
import dev.eltermino.ui.components.Checkbox
import dev.eltermino.ui.components.Dialog
import dev.eltermino.ui.components.Field
import dev.eltermino.ui.components.Icon
import dev.eltermino.ui.components.IconButton
import dev.eltermino.ui.components.Menu
import dev.eltermino.ui.components.MenuDivider
import dev.eltermino.ui.components.MenuItem
import dev.eltermino.ui.components.MenuLabel
import dev.eltermino.ui.components.Picker
import dev.eltermino.ui.components.Pressable
import dev.eltermino.ui.components.SearchField
import dev.eltermino.ui.components.Text
import dev.eltermino.ui.theme.Carta
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/** The AI's mark: the spark, in the accent colour, next to whatever it touches. */
@Composable
internal fun AgentMark(modifier: Modifier = Modifier, size: Int = 12, description: String? = "Aperto dall'IA") {
    Icon(CartaIcons.Spark, contentDescription = description, tint = Carta.colors.accent, size = size.dp, modifier = modifier)
}

/** A dot that breathes while the AI works. */
@Composable
private fun WorkingDot(color: Color) {
    val transition = rememberInfiniteTransition()
    val alpha by transition.animateFloat(0.3f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse))
    Box(Modifier.alpha(alpha)) { dev.eltermino.ui.components.StatusDot(color) }
}

/**
 * In the status bar while the AI access is on: who is connected, what it's doing, or that it's
 * waiting for an answer. A click opens the activity, stops everything or the settings.
 */
@Composable
internal fun AgentStatus(state: AppState, onActivity: () -> Unit, onSettings: () -> Unit) {
    val access by state.agent.settings.collectAsState()
    if (!access.enabled) return
    val clients by state.agent.activity.clients.collectAsState()
    val running by state.agent.activity.running.collectAsState()
    val pending by state.agent.approvals.pending.collectAsState()
    val problem by state.agent.listenProblem.collectAsState()
    val colors = Carta.colors
    var menu by remember { mutableStateOf(false) }
    val names = clients.map { it.displayName }.distinct()
    val (text, color) = when {
        problem != null -> "IA: non in ascolto" to colors.danger
        pending != null -> "${pending!!.client} aspetta la tua conferma" to colors.danger
        running.isNotEmpty() -> running.first().let { op ->
            val where = op.hostLabel?.let { " su $it" }.orEmpty()
            val more = if (running.size > 1) " e altre ${running.size - 1}" else ""
            "${op.client}: ${op.summary.lineSequence().first().take(60)}$where$more"
        } to colors.accent
        names.isNotEmpty() -> "${names.joinToString(", ")} ${if (names.size == 1) "collegato" else "collegati"}" to colors.accent
        else -> "Accesso IA acceso" to colors.textDim
    }
    Box {
        Pressable(onClick = { menu = true }, shape = RoundedCornerShape(4.dp)) {
            Row(Modifier.padding(horizontal = 4.dp, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                if (running.isNotEmpty() || pending != null) WorkingDot(color) else Icon(CartaIcons.Spark, contentDescription = null, tint = color, size = 14.dp)
                Text(text, style = Carta.type.label, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 5.dp).widthIn(max = 420.dp))
            }
        }
        Menu(expanded = menu, onDismiss = { menu = false }) {
            problem?.let { MenuLabel(it) }
            MenuItem("Attività dell'IA", onClick = { menu = false; onActivity() }, icon = CartaIcons.Spark)
            if (running.isNotEmpty() || pending != null) {
                MenuItem("Interrompi tutto", onClick = { menu = false; state.agent.stopAll() }, danger = true)
            }
            MenuDivider()
            MenuItem("Impostazioni dell'accesso", onClick = { menu = false; onSettings() }, icon = CartaIcons.Settings)
        }
    }
}

/** What the AI wants to do, waiting for a yes or a no; one at a time. */
@Composable
internal fun AgentApprovalDialog(state: AppState) {
    val pending by state.agent.approvals.pending.collectAsState()
    val approval = pending ?: return
    key(approval) { ApprovalDialog(state, approval) }
}

@Composable
private fun ApprovalDialog(state: AppState, approval: AgentApproval) {
    val colors = Carta.colors
    val scope = rememberCoroutineScope()
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    val strong = approval.strong && state.services.platform.biometricAvailable
    Dialog(
        onDismiss = { state.agent.approvals.refuse(approval, reason) },
        title = "${approval.title} su ${approval.where}",
        icon = CartaIcons.Spark,
        width = 680.dp,
        actions = {
            Button("Rifiuta", onClick = { state.agent.approvals.refuse(approval, reason) }, kind = ButtonKind.Ghost)
            Button(
                if (strong) "Consenti con Touch ID" else "Consenti",
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        if (!state.agent.approvals.approve(approval)) failed = "Non confermato: riprova o rifiuta."
                        busy = false
                    }
                },
            )
        },
    ) {
        Text("Lo chiede ${approval.client}. Senza risposta entro due minuti, l'azione non parte.", style = Carta.type.small, color = colors.textDim)
        approval.note?.let { Text(it, style = Carta.type.small, color = colors.danger, modifier = Modifier.padding(top = 6.dp)) }
        CodeBox(approval.detail, Modifier.padding(top = 12.dp))
        approval.diff?.let { diff ->
            Text("Cosa cambia", style = Carta.type.label, color = colors.textDim, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            DiffBox(diff)
        }
        Field(
            "Motivo, se rifiuti: lo legge l'IA",
            reason,
            { reason = it },
            placeholder = "Per esempio: usa /srv, non /var/www",
            modifier = Modifier.padding(top = 14.dp),
        )
        failed?.let { Text(it, style = Carta.type.small, color = colors.danger) }
    }
}

@Composable
private fun CodeBox(text: String, modifier: Modifier = Modifier) {
    val colors = Carta.colors
    val shape = RoundedCornerShape(6.dp)
    SelectionContainer(modifier.fillMaxWidth().background(colors.chrome, shape).border(1.dp, colors.line, shape)) {
        Text(text, fontFamily = Carta.monospace, style = Carta.type.small, modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(10.dp))
    }
}

/** `+` lines in green, `-` lines in red, the rest muted. */
@Composable
private fun DiffBox(diff: String) {
    val colors = Carta.colors
    val shape = RoundedCornerShape(6.dp)
    Column(
        Modifier.fillMaxWidth().heightIn(max = 300.dp).background(colors.chrome, shape).border(1.dp, colors.line, shape)
            .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(10.dp),
    ) {
        diff.lines().take(600).forEach { line ->
            val color = when {
                line.startsWith("+") -> colors.online
                line.startsWith("-") -> colors.danger
                line.startsWith("@@") -> colors.accent
                else -> colors.textDim
            }
            Text(line.ifEmpty { " " }, fontFamily = Carta.monospace, style = Carta.type.small, color = color, maxLines = 1)
        }
    }
}

private fun outcomeLabel(entry: AgentLogEntry): String = when (entry.outcome) {
    "done" -> when (entry.approvedBy) {
        "click" -> "confermato"
        "touchid" -> "confermato con Touch ID"
        else -> "fatto"
    }
    "error" -> "errore"
    "refused" -> "rifiutato"
    "denied" -> "non permesso"
    "timeout" -> "senza risposta"
    else -> entry.outcome
}

@Composable
private fun OutcomeBadge(entry: AgentLogEntry) {
    val colors = Carta.colors
    val bad = entry.outcome != "done"
    Badge(outcomeLabel(entry), color = if (bad) colors.danger else colors.accent, background = if (bad) colors.dangerBackground else colors.accentBackground)
}

/** Who is connected, what's running, what was done in this session and what the log keeps. */
@Composable
internal fun AgentActivityScreen(state: AppState, modifier: Modifier = Modifier) {
    val access by state.agent.settings.collectAsState()
    val clients by state.agent.activity.clients.collectAsState()
    val running by state.agent.activity.running.collectAsState()
    val recent by state.agent.activity.recent.collectAsState()
    val colors = Carta.colors
    var log by remember { mutableStateOf<AgentLogContents?>(null) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(recent.size) { log = runCatching { state.agent.log.read() }.getOrNull() }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ScreenTitle("Attività dell'IA", Modifier.weight(1f))
            if (running.isNotEmpty()) Button("Interrompi tutto", onClick = { state.agent.stopAll() }, kind = ButtonKind.Danger)
        }
        Hint("Quello che le IA collegate stanno facendo e hanno fatto. L'output resta solo finché l'app è aperta; il registro tiene cosa, dove e com'è andata.")
        if (!access.enabled) Text("L'accesso per le IA è spento: si accende nelle Impostazioni.", color = colors.textDim, modifier = Modifier.padding(bottom = 12.dp))
        if (clients.isNotEmpty()) {
            SectionLabel("Collegate ora")
            clients.forEach { client ->
                Row(Modifier.padding(horizontal = 6.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    AgentMark(size = 14, description = null)
                    Text(client.displayName, modifier = Modifier.padding(start = 8.dp))
                    client.version?.let { Text("  $it", style = Carta.type.small, color = colors.textDim) }
                }
            }
        }
        if (running.isNotEmpty()) {
            SectionLabel("In corso")
            running.forEach { op ->
                Row(Modifier.padding(horizontal = 6.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    WorkingDot(colors.accent)
                    Text(op.hostLabel ?: "", style = Carta.type.bodyStrong, modifier = Modifier.padding(start = 8.dp))
                    Text(op.summary.lineSequence().first(), fontFamily = Carta.monospace, style = Carta.type.small, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp))
                }
            }
        }
        if (recent.isNotEmpty()) {
            SectionLabel("In questa sessione")
            recent.take(50).forEach { event -> key(event) { EventRow(event) } }
        }
        SectionLabel("Registro")
        log?.problem?.let {
            Text("Attenzione: $it. Qualcuno ha toccato il file del registro fuori da El Termino.", color = colors.danger, style = Carta.type.small, modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp))
        }
        SearchField(query, { query = it }, "Cerca per host, comando o percorso")
        val entries = log?.entries.orEmpty().asReversed().filter { entry ->
            query.isBlank() || listOfNotNull(entry.hostLabel, entry.summary, entry.tool, entry.message).any { query.trim().lowercase() in it.lowercase() }
        }
        if (entries.isEmpty()) Hint("Ancora niente.", Modifier.padding(horizontal = 6.dp))
        entries.take(500).forEach { entry -> LogLine(entry) }
    }
}

@Composable
private fun EventRow(event: AgentEvent) {
    var open by remember { mutableStateOf(false) }
    Column {
        Pressable(onClick = { open = !open }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(4.dp)) { LogLine(event.entry) }
        if (open) event.output?.let { CodeBox(it, Modifier.padding(start = 6.dp, end = 6.dp, bottom = 8.dp)) }
    }
}

@Composable
private fun LogLine(entry: AgentLogEntry) {
    val colors = Carta.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(formatFileTime(entry.atEpochMillis / 1000), style = Carta.type.small, color = colors.textDim, modifier = Modifier.width(80.dp), maxLines = 1)
        // Fixed widths, so commands and paths line up whatever the outcome says.
        Box(Modifier.width(170.dp)) { OutcomeBadge(entry) }
        Text(entry.hostLabel ?: "—", style = Carta.type.small, modifier = Modifier.width(120.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Column(Modifier.weight(1f)) {
            Text(entry.summary.lineSequence().firstOrNull().orEmpty(), fontFamily = Carta.monospace, style = Carta.type.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
            entry.message?.let { Text(it, style = Carta.type.caption, color = colors.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        Text(entry.tool, style = Carta.type.caption, color = colors.textDim)
    }
}

private fun levelName(level: AgentLevel) = when (level) {
    AgentLevel.ReadOnly -> "Sola lettura"
    AgentLevel.Confirm -> "Con conferma"
    AgentLevel.Free -> "Senza conferma"
}

private fun ruleName(workspace: Workspace, rule: AgentRule): String? = when (rule.kind) {
    "host" -> workspace.host(rule.id)?.label
    "group" -> workspace.group(rule.id)?.let { "Gruppo " + workspace.groupPath(it.id).joinToString(" / ") }
    else -> null
}

/** A path or a command as a shell reads it: quoted when it has spaces. */
private fun shellWord(text: String) = if (text.any { it.isWhitespace() || it in "\"'\\$`" }) "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else text

/** The switch, how to connect Claude, which hosts and how, which commands only read. */
@Composable
internal fun AgentSettingsSection(state: AppState) {
    val access by state.agent.settings.collectAsState()
    val loaded by state.agent.loaded.collectAsState()
    val problem by state.agent.problem.collectAsState()
    val listening by state.agent.listenProblem.collectAsState()
    val clients by state.agent.activity.clients.collectAsState()
    val workspace by state.services.workspace.workspace.collectAsState()
    val colors = Carta.colors
    val scope = rememberCoroutineScope()
    fun update(transform: (dev.eltermino.core.data.AgentAccess) -> dev.eltermino.core.data.AgentAccess) {
        scope.launch { state.agent.update(transform) }
    }
    SettingsSection(
        "Accesso per le IA",
        "Claude Code, Claude Desktop e le altre IA con MCP usano host, comandi, file e richieste di El Termino. Password e chiavi restano nel vault: l'IA non le vede mai.",
    ) {
        Checkbox(access.enabled, { on -> update { it.copy(enabled = on) } }, "Permetti alle IA di collegarsi a El Termino")
        val status = when {
            !loaded -> "Leggo le impostazioni dal vault…"
            problem != null -> problem
            !access.enabled -> "Spento: nessuna IA può collegarsi."
            listening != null -> listening
            clients.isNotEmpty() -> "In ascolto. Collegate ora: ${clients.joinToString(", ") { it.displayName }}."
            else -> "In ascolto su questo computer, solo per il tuo utente."
        }
        Text(status ?: "", style = Carta.type.small, color = if (problem != null || (access.enabled && listening != null)) colors.danger else colors.textDim, modifier = Modifier.padding(bottom = 12.dp))

        Text("Collegare Claude", style = Carta.type.bodyStrong, modifier = Modifier.padding(top = 4.dp, bottom = 6.dp))
        val command = state.agent.command
        if (command == null) {
            Text(
                "Nell'app installata qui compaiono le righe da copiare. In una build lanciata da Gradle si usa lo script di ./gradlew :app-desktop:mcpBridgeScript, come spiega il README.",
                style = Carta.type.small, color = colors.textDim, modifier = Modifier.padding(bottom = 12.dp),
            )
        } else {
            CopyBox("Claude Code, nel terminale", "claude mcp add --scope user eltermino -- " + command.joinToString(" ") { shellWord(it) })
            val json = buildString {
                append("{\n  \"mcpServers\": {\n    \"eltermino\": {\n")
                append("      \"command\": ").append(JsonPrimitive(command.first())).append(",\n")
                append("      \"args\": [").append(command.drop(1).joinToString(", ") { JsonPrimitive(it).toString() }).append("]\n")
                append("    }\n  }\n}")
            }
            CopyBox("Claude Desktop, in claude_desktop_config.json", json)
        }

        Text("Host e gruppi", style = Carta.type.bodyStrong, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
        Text(
            "L'IA vede solo questi. Un gruppo vale anche per i sottogruppi e per gli host aggiunti dopo; se un host sta in più voci vale la più stretta. " +
                "Con conferma, quello che cambia qualcosa aspetta un tuo clic.",
            style = Carta.type.small, color = colors.textDim, modifier = Modifier.padding(bottom = 8.dp),
        )
        if (access.rules.isEmpty()) Text("Nessuno: per ora l'IA non vede nessun host.", style = Carta.type.small, color = colors.textDim, modifier = Modifier.padding(bottom = 8.dp))
        access.rules.forEachIndexed { index, rule ->
            val name = ruleName(workspace, rule) ?: return@forEachIndexed
            RuleRow(
                name = name,
                rule = rule,
                strongAvailable = state.services.platform.biometricAvailable,
                onChange = { changed -> update { a -> a.copy(rules = a.rules.mapIndexed { i, r -> if (i == index) changed else r }) } },
                onRemove = { update { a -> a.copy(rules = a.rules.filterIndexed { i, _ -> i != index }) } },
            )
        }
        AddRuleButton(workspace, access.rules) { rule -> update { a -> a.copy(rules = a.rules + rule) } }

        Text("Comandi di sola lettura", style = Carta.type.bodyStrong, modifier = Modifier.padding(top = 16.dp, bottom = 2.dp))
        Text(
            "Partono senza chiedere, e sono gli unici permessi sugli host in sola lettura. Valgono parola per parola dall'inizio, anche in una pipe; " +
                "con ; & > < \$( o backtick, o con opzioni che scrivono, il comando chiede comunque.",
            style = Carta.type.small, color = colors.textDim, modifier = Modifier.padding(bottom = 8.dp),
        )
        var commands by remember(loaded) { mutableStateOf(access.readOnlyCommands.joinToString("\n")) }
        LaunchedEffect(commands) {
            delay(600)
            val list = commands.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (list != state.agent.settings.value.readOnlyCommands) state.agent.update { it.copy(readOnlyCommands = list) }
        }
        Field(null, commands, { commands = it }, singleLine = false, monospace = true, fieldModifier = Modifier.heightIn(min = 120.dp, max = 240.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button("Ripristina i predefiniti", onClick = { commands = DEFAULT_READ_ONLY_COMMANDS.joinToString("\n") }, kind = ButtonKind.Ghost)
        }

        Picker(
            "Registro di quello che fa l'IA",
            listOf(30, 90, 365, 0),
            access.logDays,
            { if (it == 0) "Tienilo per sempre" else "Tieni gli ultimi $it giorni" },
            { days -> update { it.copy(logDays = days) } },
            modifier = Modifier.padding(top = 16.dp).width(280.dp),
        )
    }
}

@Composable
private fun RuleRow(name: String, rule: AgentRule, strongAvailable: Boolean, onChange: (AgentRule) -> Unit, onRemove: () -> Unit) {
    val colors = Carta.colors
    val level = AgentLevel.of(rule.level)
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Picker(
                "Livello",
                AgentLevel.entries,
                level,
                ::levelName,
                { onChange(rule.copy(level = it.id)) },
                modifier = Modifier.width(190.dp),
            )
            if (strongAvailable) Checkbox(rule.strongConfirm, { onChange(rule.copy(strongConfirm = it)) }, "Touch ID")
            IconButton(Icons.Default.Close, "Togli $name", onClick = onRemove)
        }
        if (level == AgentLevel.Free) {
            Text("Senza conferma l'IA esegue tutto senza chiedere. Non usarlo sui server di produzione.", style = Carta.type.caption, color = colors.danger)
        }
    }
}

@Composable
private fun AddRuleButton(workspace: Workspace, rules: List<AgentRule>, onAdd: (AgentRule) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val groups = workspace.groups.filter { g -> rules.none { it.kind == "group" && it.id == g.id } }
        .sortedBy { workspace.groupPath(it.id).joinToString(" / ").lowercase() }
    val hosts = workspace.hosts.filter { h -> rules.none { it.kind == "host" && it.id == h.id } }.sortedBy { it.label.lowercase() }
    Box(Modifier.padding(top = 4.dp)) {
        Button("Aggiungi host o gruppo", onClick = { open = true }, kind = ButtonKind.Secondary, enabled = groups.isNotEmpty() || hosts.isNotEmpty())
        Menu(expanded = open, onDismiss = { open = false }, width = 320.dp) {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                if (groups.isNotEmpty()) MenuLabel("Gruppi")
                groups.forEach { group ->
                    MenuItem(workspace.groupPath(group.id).joinToString(" / "), onClick = { open = false; onAdd(AgentRule("group", group.id)) }, icon = CartaIcons.Folder)
                }
                if (groups.isNotEmpty() && hosts.isNotEmpty()) MenuDivider()
                if (hosts.isNotEmpty()) MenuLabel("Host")
                hosts.forEach { host ->
                    MenuItem(host.label, onClick = { open = false; onAdd(AgentRule("host", host.id)) }, detail = host.address)
                }
            }
        }
    }
}

@Composable
private fun CopyBox(label: String, text: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(text) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = Carta.type.label, color = Carta.colors.textDim, modifier = Modifier.weight(1f))
            Button(if (copied) "Copiato" else "Copia", onClick = {
                clipboard.setText(AnnotatedString(text))
                copied = true
            }, kind = ButtonKind.Ghost)
        }
        CodeBox(text)
    }
}
