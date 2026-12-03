package dev.eltermino.app.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * A tool as MCP lists it. The list is fixed, so the bridge can show it even while the app is
 * closed; what a call may do is decided in the app, by [AgentGateway].
 */
class AgentToolSpec(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    /** Never changes anything anywhere. */
    val readOnly: Boolean,
    /** May delete or overwrite. */
    val destructive: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("title", title)
        put("description", description)
        put("inputSchema", inputSchema)
        putJsonObject("annotations") {
            put("title", title)
            put("readOnlyHint", readOnly)
            put("destructiveHint", destructive)
            put("openWorldHint", true)
        }
    }
}

private class Param(val name: String, val schema: JsonObject, val required: Boolean)

private fun string(name: String, description: String, required: Boolean = true) =
    Param(name, buildJsonObject { put("type", "string"); put("description", description) }, required)

private fun integer(name: String, description: String) =
    Param(name, buildJsonObject { put("type", "integer"); put("description", description) }, false)

private fun boolean(name: String, description: String) =
    Param(name, buildJsonObject { put("type", "boolean"); put("description", description) }, false)

private fun strings(name: String, description: String, required: Boolean = false) = Param(
    name,
    buildJsonObject {
        put("type", "array")
        putJsonObject("items") { put("type", "string") }
        put("description", description)
    },
    required,
)

private fun choice(name: String, description: String, values: List<String>) = Param(
    name,
    buildJsonObject {
        put("type", "string")
        put("enum", buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
        put("description", description)
    },
    false,
)

private fun schema(vararg params: Param) = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") { params.forEach { put(it.name, it.schema) } }
    put("required", buildJsonArray { params.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } })
    put("additionalProperties", false)
}

private val HOST = "Host: id o nome, come li dà list_hosts."
private val SESSION = "Id della scheda, come lo dà list_sessions o open_terminal."
private val TIMEOUT = "Secondi prima di fermare il comando: 60 se non indicato, al massimo 900."

object AgentTools {
    val all: List<AgentToolSpec> = listOf(
        AgentToolSpec(
            "list_hosts", "Host",
            "Gli host di El Termino che puoi usare, con indirizzo, utente, gruppo, tag, se sono collegati e cosa puoi farci: " +
                "\"sola lettura\", \"con conferma\" (le azioni che cambiano qualcosa aspettano un clic dell'utente) o \"senza conferma\". " +
                "Gli altri host non sono visibili. Password e chiavi restano nell'app e non sono mai disponibili.",
            schema(string("query", "Filtra per nome, indirizzo, gruppo o tag.", required = false)),
            readOnly = true,
        ),
        AgentToolSpec(
            "list_groups", "Gruppi",
            "I gruppi di host che puoi usare, con il percorso e quanti host hanno. Un gruppo vale anche per i suoi sottogruppi.",
            schema(),
            readOnly = true,
        ),
        AgentToolSpec(
            "run_command", "Esegui un comando",
            "Esegue un comando sull'host, senza terminale, e ne restituisce exit code, stdout e stderr. Lo stdin è vuoto; sudo con password non funziona. " +
                "L'output oltre 128 KB ferma il comando: restringilo con head, tail o grep. I comandi di sola lettura configurati nell'app (ls, cat, df, " +
                "systemctl status, journalctl...) partono subito; gli altri, sugli host \"con conferma\", aspettano che l'utente li approvi, e possono essere rifiutati con un motivo.",
            schema(string("host", HOST), string("command", "Il comando, per la shell dell'utente sull'host."), integer("timeout_seconds", TIMEOUT)),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "run_on_hosts", "Esegui su più host",
            "Esegue lo stesso comando su più host o su un gruppo, in parallelo, con l'esito di ognuno. Per gli host \"con conferma\" l'utente approva una volta sola, vedendo l'elenco.",
            schema(
                strings("hosts", "Host, per id o nome."),
                string("group", "In alternativa, un gruppo per id o nome: vale con i sottogruppi.", required = false),
                string("command", "Il comando."),
                integer("timeout_seconds", TIMEOUT),
            ),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "list_sessions", "Schede aperte",
            "Le schede aperte nell'app sugli host che puoi usare: terminali, file, richieste. Dice quali hai aperto tu.",
            schema(),
            readOnly = true,
        ),
        AgentToolSpec(
            "open_terminal", "Apri un terminale",
            "Apre nell'app una scheda terminale sull'host, segnata come tua, e ne restituisce l'id. Serve per programmi interattivi o per lavorare davanti all'utente; per un comando con il suo output usa run_command.",
            schema(string("host", HOST)),
            readOnly = true,
        ),
        AgentToolSpec(
            "read_terminal", "Leggi un terminale",
            "Il testo dello schermo di una scheda terminale e delle righe prima, dalla più vecchia.",
            schema(string("session", SESSION), integer("lines", "Quante righe in fondo: 200 se non indicato, al massimo 2000.")),
            readOnly = true,
        ),
        AgentToolSpec(
            "send_to_terminal", "Scrivi in un terminale",
            "Incolla del testo in una scheda terminale, poi Invio se enter non è false; oppure manda dei tasti. Nelle schede che non hai aperto tu chiede sempre conferma all'utente. " +
                "Tasti: enter, tab, escape, backspace, up, down, left, right, home, end, pageup, pagedown, delete, ctrl-c, ctrl-d, ctrl-z, ctrl-l.",
            schema(
                string("session", SESSION),
                string("text", "Il testo da incollare.", required = false),
                boolean("enter", "Invio dopo il testo; true se non indicato."),
                strings("keys", "Tasti da mandare dopo il testo, in ordine."),
            ),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "list_files", "Elenca file",
            "Il contenuto di una cartella sull'host, via SFTP: nome, tipo, dimensione, permessi, data. Senza path, la cartella di login.",
            schema(string("host", HOST), string("path", "Percorso assoluto della cartella.", required = false)),
            readOnly = true,
        ),
        AgentToolSpec(
            "stat_file", "Dettagli di un file",
            "Tipo, dimensione, permessi e data di un percorso sull'host, o che non esiste. Un link simbolico è descritto com'è, con in points_to il file a cui porta.",
            schema(string("host", HOST), string("path", "Percorso assoluto.")),
            readOnly = true,
        ),
        AgentToolSpec(
            "read_file", "Leggi un file",
            "Legge un file di testo sull'host via SFTP. I file binari sono rifiutati. Prima di modificare un file con write_file va letto qui. Un link simbolico si segue: dimensione e data sono del file a cui porta, indicato in link_to.",
            schema(
                string("host", HOST),
                string("path", "Percorso assoluto."),
                integer("offset", "Da quale byte partire; 0 se non indicato."),
                integer("max_bytes", "Quanti byte leggere: 262144 se non indicato, al massimo 1048576."),
            ),
            readOnly = true,
        ),
        AgentToolSpec(
            "write_file", "Scrivi un file",
            "Scrive un file di testo sull'host in modo atomico (file temporaneo poi rinominato), tenendo i permessi. Un file che esiste va prima letto con read_file: " +
                "se nel frattempo è cambiato sul server la scrittura si ferma. Attraverso un link simbolico cambia il file a cui porta e il link resta. Sugli host \"con conferma\" l'utente vede le differenze e approva.",
            schema(string("host", HOST), string("path", "Percorso assoluto."), string("content", "Il contenuto completo del file.")),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "make_directory", "Crea una cartella",
            "Crea una cartella sull'host.",
            schema(string("host", HOST), string("path", "Percorso assoluto della nuova cartella.")),
            readOnly = false,
        ),
        AgentToolSpec(
            "move_file", "Sposta o rinomina",
            "Sposta o rinomina un file o una cartella sullo stesso host. Si ferma se la destinazione esiste già.",
            schema(string("host", HOST), string("from", "Percorso attuale."), string("to", "Nuovo percorso completo.")),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "delete_file", "Elimina",
            "Elimina un file, o una cartella con tutto il contenuto se recursive è true.",
            schema(string("host", HOST), string("path", "Percorso assoluto."), boolean("recursive", "Necessario per una cartella.")),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "chmod_file", "Permessi",
            "Cambia i permessi di un file sull'host.",
            schema(string("host", HOST), string("path", "Percorso assoluto."), string("mode", "In ottale, come 0644 o 755.")),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "transfer", "Trasferisci",
            "Mette in coda nell'app la copia di un file o di una cartella da un host a una cartella di un altro host (o dello stesso), in streaming e senza copie temporanee. " +
                "Restituisce l'id del trasferimento; segui il progresso con list_transfers.",
            schema(
                string("from_host", "Host di partenza."),
                string("from_path", "File o cartella da copiare."),
                string("to_host", "Host di arrivo."),
                string("to_dir", "Cartella in cui copiare."),
                choice("conflict", "Se all'arrivo c'è già lo stesso nome: skip (predefinito), overwrite, rename o resume.", listOf("skip", "overwrite", "rename", "resume")),
            ),
            readOnly = false, destructive = true,
        ),
        AgentToolSpec(
            "list_transfers", "Trasferimenti",
            "I trasferimenti in coda nell'app tra host che puoi usare, con stato e progresso.",
            schema(),
            readOnly = true,
        ),
        AgentToolSpec(
            "cancel_transfer", "Annulla un trasferimento",
            "Annulla un trasferimento che hai messo in coda tu; il file a metà viene tolto.",
            schema(string("transfer", "Id del trasferimento.")),
            readOnly = false,
        ),
        AgentToolSpec(
            "list_collections", "Collezioni HTTP",
            "Le collezioni di richieste HTTP salvate nell'app, con le richieste (metodo, URL, verifiche) e i nomi delle variabili. Valori delle variabili e segreti non sono disponibili.",
            schema(),
            readOnly = true,
        ),
        AgentToolSpec(
            "send_http", "Richiesta HTTP",
            "Manda una richiesta HTTP partendo dall'host, dentro la connessione SSH: l'URL è come lo vede il server, quindi http://localhost:8080 è un servizio sull'host stesso. " +
                "GET, HEAD e OPTIONS sono letture; gli altri metodi, sugli host \"con conferma\", aspettano l'approvazione. Con via_curl usa curl sul server.",
            schema(
                string("host", HOST),
                string("method", "GET se non indicato.", required = false),
                string("url", "URL come lo vede il server."),
                Param(
                    "headers",
                    buildJsonObject {
                        put("type", "object")
                        putJsonObject("additionalProperties") { put("type", "string") }
                        put("description", "Header da mandare, nome → valore.")
                    },
                    false,
                ),
                string("body", "Il corpo, come testo.", required = false),
                boolean("via_curl", "Usa curl sul server invece del tunnel."),
                boolean("follow_redirects", "Segue i redirect che restano sullo stesso host e porta."),
            ),
            readOnly = false,
        ),
        AgentToolSpec(
            "run_saved_request", "Richiesta salvata",
            "Manda una richiesta salvata in una collezione, con le variabili dell'host e l'autenticazione presa dal vault, che non vedrai mai. Restituisce la risposta e l'esito delle verifiche.",
            schema(string("host", HOST), string("collection", "Collezione, per id o nome."), string("request", "Richiesta, per id o nome.")),
            readOnly = false,
        ),
        AgentToolSpec(
            "run_collection", "Esegui una collezione",
            "Esegue tutte le richieste di una collezione su più host o su un gruppo: gli host in parallelo, le richieste in ordine. Restituisce stato e verifiche per host e richiesta.",
            schema(
                string("collection", "Collezione, per id o nome."),
                strings("hosts", "Host, per id o nome."),
                string("group", "In alternativa, un gruppo per id o nome.", required = false),
            ),
            readOnly = false,
        ),
        AgentToolSpec(
            "discover_apis", "Cerca le API",
            "Cerca le API HTTP in ascolto sull'host: le porte aperte, cosa risponde e dove c'è una descrizione OpenAPI. Solo richieste GET.",
            schema(string("host", HOST)),
            readOnly = true,
        ),
    )

    fun named(name: String): AgentToolSpec? = all.firstOrNull { it.name == name }
}

/** What the app tells an AI about itself when it connects. */
const val AGENT_INSTRUCTIONS =
    "El Termino è il client SSH e SFTP dell'utente. Attraverso questi strumenti usi i suoi host, le sue connessioni e le sue richieste HTTP " +
        "senza mai vedere password, chiavi o token: restano nel vault dell'app. Vedi solo gli host che l'utente ti ha concesso, ognuno con un livello: " +
        "\"sola lettura\", \"con conferma\" o \"senza conferma\". Sugli host con conferma, quello che cambia qualcosa aspetta un clic dell'utente nell'app, " +
        "che può rifiutare dicendoti perché: tienine conto invece di riprovare uguale. Se un login chiede una password o un codice, lo chiede l'app all'utente. " +
        "Preferisci i comandi che leggono, restringi l'output, e spiega all'utente cosa stai per cambiare prima di farlo. Ogni azione resta nel registro dell'app."
