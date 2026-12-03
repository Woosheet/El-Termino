# 0019. Accesso per le IA con MCP

Data: 3 dicembre 2026. Stato: accettata.

## Il problema

Claude Code, Claude Desktop e le altre IA devono poter usare quello che El Termino sa fare (host, sessioni, comandi, file, trasferimenti, richieste HTTP) invece di arrivarci da sole con `ssh`. Gli host sono di lavoro, alcuni di produzione, e le credenziali stanno nel vault: l'IA deve poterle usare senza mai vederle.

## Decisione

**Il collegamento.** L'app desktop è un server MCP. Con l'interruttore acceso ascolta su un socket Unix nella sua cartella dati, `mcp/eltermino.sock`. La cartella `mcp/` ha permessi 0700 prima che il socket esista, il socket 0600. Non c'è nessuna porta TCP: niente pagine web, niente altri utenti o computer. Su Windows 10 e successivi il JDK usa AF_UNIX allo stesso modo.

**Il ponte.** Claude lancia El Termino come un normale server stdio: lo stesso eseguibile dell'app con `--mcp`. In quel modo `main()` non apre finestre, non tocca il portachiavi e non scrive su stdout nient'altro che il protocollo. Il ponte risponde da solo a `initialize`, `ping` e `tools/list`, che sono fissi, e passa le chiamate degli strumenti all'app. Si collega alla prima chiamata e di nuovo dopo che l'app è stata chiusa e riaperta. Ad app chiusa o con l'accesso spento, ogni chiamata torna con un errore che dice cosa fare, e non serve riavviare Claude. All'app ripete l'`initialize` di Claude, così l'app sa chi è collegato. Per una build lanciata da Gradle, `./gradlew :app-desktop:mcpBridgeScript` scrive uno script che fa lo stesso con le classi della build.

**Il protocollo.** È JSON-RPC 2.0, un messaggio per riga, scritto da noi in `McpProtocol` e `McpSession`, comune all'app e al ponte. Copre `initialize` con le versioni dalla 2024-11-05 alla 2025-11-25, `ping`, `tools/list`, `tools/call` e `notifications/cancelled`: un'annullata ferma la chiamata, conferma in attesa compresa. Il piano partiva dall'SDK ufficiale per Kotlin (`io.modelcontextprotocol:kotlin-sdk-server` 0.16.0), ma il ponte deve rispondere da solo ad app chiusa e una parte del protocollo andava scritta comunque. Con la stessa piccola implementazione sui due lati evitiamo nel DMG Ktor server, SSE, kotlinx-io e kotlin-logging, e un'API ancora alla 0.x.

**Gli strumenti.** Sono 24, elencati in `AgentTools`. Si appoggiano a quello che c'è già:
- host e gruppi: `list_hosts`, `list_groups`;
- comandi via exec sul link condiviso: `run_command`, `run_on_hosts`. Lo stdin è vuoto, l'output è limitato a 128 KB e oltre il comando si ferma, il timeout è di 60 secondi (fino a 900). In `core/ssh` c'è per questo `execLimited`;
- schede: `list_sessions`, `open_terminal`, `read_terminal`, `send_to_terminal`;
- file via SFTP: `list_files`, `stat_file`, `read_file`, `write_file`, `make_directory`, `move_file`, `delete_file`, `chmod_file`;
- trasferimenti nella coda dell'app: `transfer`, `list_transfers`, `cancel_transfer`;
- richieste HTTP: `list_collections`, `send_http`, `run_saved_request`, `run_collection`, `discover_apis`.

I link simbolici si seguono come fa la shell: `read_file` dà dimensione e data del file a cui il link porta, `write_file` cambia quel file e lascia il link, e la conferma dice che è un link e dove porta. `delete_file` toglie il link e non il file. Lo stesso vale per l'editor dell'app, che prima del 3 dicembre 2026 salvava sopra il link un file normale (trovato provando l'accesso con Claude Code).

L'IA tiene il link di un host per 2 minuti dopo l'ultima azione, così una serie di comandi non rifà il login. Restano fuori: le modifiche a host, identità, chiavi, collezioni e impostazioni; il port forwarding, che aprirebbe porte su questo computer; il broadcast; i file di questo computer. Docker e il monitor delle risorse si aggiungono più avanti, in sola lettura.

## Sicurezza

**Interruttore.** «Accesso per le IA» nelle Impostazioni, spento di default. Da spento il socket non esiste. Spegnerlo chiude i client, annulla le chiamate e le conferme in corso e lascia i link.

**Host e gruppi.** L'IA vede solo gli host raggiunti da una regola: un host, oppure un gruppo con i suoi sottogruppi e con gli host aggiunti dopo. Gli altri per lei non esistono: non compaiono e chiamarli dà «host non trovato». Ogni regola ha un livello e, se più regole raggiungono un host, vale la più stretta:
- *sola lettura*: file, richieste GET, HEAD e OPTIONS, schermi dei terminali e i soli comandi di sola lettura;
- *con conferma*, il predefinito: le letture passano, il resto aspetta un clic;
- *senza conferma*: passa tutto e resta nel registro. L'app avvisa di non usarlo sulla produzione.

Un jump host fa da passaggio anche se non è nell'elenco, ma l'IA non ci esegue niente.

**Comandi di sola lettura.** Sono un elenco modificabile di inizi di comando, confrontati parola per parola; in una pipe deve valere per ogni pezzo. Con `;`, `&`, `>`, `<`, `` ` ``, `$(`, `||` o un a capo il comando chiede sempre, e così con le opzioni che scrivono o eseguono altro (`--vacuum`, `-delete`, `-exec`, `-K`…). L'elenco predefinito lascia fuori i comandi che un argomento trasforma in scritture: `sort -o`, `uniq in out`, `env cmd`, `find`, `date -s`, `hostname nome`. Nel dubbio chiede: costa un clic.

**Conferme.** Una alla volta, in un dialogo che mostra chi chiede, l'host, il comando esatto, il percorso con le differenze o il metodo con l'URL. Il dialogo ha «Consenti» e «Rifiuta», con un motivo facoltativo che torna all'IA. Senza risposta in due minuti è un no. Con l'app in un'altra finestra parte una notifica di sistema. Per ogni regola si può chiedere Touch ID, così nemmeno un'IA che pilota lo schermo conferma da sola. Scrivere in un terminale aperto dall'utente, o di un host con l'agent forwarding, chiede sempre, anche senza conferme: da lì l'IA raggiungerebbe altri host. Il testo che l'IA manda a un terminale non passa al broadcast. Con l'app bloccata ogni chiamata è rifiutata.

**Nessun segreto all'IA.** Le risposte hanno solo campi scelti uno per uno. Restano fuori identità, chiavi, passphrase, riferimenti al vault, known_hosts, CA, note degli host e valori delle variabili delle collezioni. I login restano all'app: host key, password non salvate e OTP li chiede a te, con scritto chi li ha causati. Le richieste salvate usano i segreti del vault senza mostrarli, e il segreto e l'header costruito con lui vengono tolti dalla risposta: un server che rimanda indietro gli header non li restituisce. Le richieste scritte dall'IA non raggiungono il vault. Le sessioni exec dell'IA non chiedono l'agent forwarding.

**Impostazioni nel vault.** Interruttore, regole ed elenco dei comandi stanno nel vault, non in `workspace.json`. Un'IA con una shell su questo computer può riscrivere il JSON, ma non può darsi da sola altri host o togliere le conferme.

**Registro.** `ai-log.jsonl` nella cartella dati tiene una riga per azione, per ogni host di una chiamata su più host: ora, client, strumento, host, cosa, esito, chi ha confermato, durata, exit code, byte. L'output non si salva, perché può contenere dati dei server; quello recente resta in memoria per la scheda Attività. Ogni riga porta un HMAC-SHA256 concatenato con quella prima, con la chiave nel vault, e `ai-log.jsonl.head` tiene il numero di righe e l'ultimo HMAC, firmati anche loro. Così si scoprono:
- una riga cambiata o tolta;
- le ultime righe tagliate;
- l'indice falsificato;
- il registro cancellato.

Non si scopre la sostituzione di entrambi i file con una loro copia precedente. Le righe più vecchie dei giorni scelti (90 di base) vanno via all'avvio, e solo da un registro intatto.

## Come si vede

- **Barra in basso.** Il nome del client collegato; mentre lavora, un punto che pulsa e cosa sta facendo e dove; «aspetta la tua conferma» in rosso. Il menu apre l'attività, ferma tutto o porta alle impostazioni.
- **Schede, host e trasferimenti.** Il segno dell'IA, una scintilla, sta sulle schede che ha aperto, sugli host su cui sta lavorando e sui trasferimenti che ha messo in coda. La scheda in cui scrive ha anche il bordo del colore d'accento. Le schede dell'IA si aprono in fondo, senza togliere la tastiera alla scheda in uso.
- **Attività IA.** Nella barra laterale: client collegati, azioni in corso, quelle della sessione con il loro output e il registro con la ricerca e l'avviso se è stato toccato.

## Alternative scartate

- **Streamable HTTP su 127.0.0.1.** Claude Code lo userebbe direttamente, ma la porta la raggiunge ogni processo e ogni pagina web: servirebbero un token e il controllo dell'Origin contro il DNS rebinding, più un motore HTTP nell'app. Claude Desktop non la raggiungerebbe comunque, perché i suoi connettori remoti partono dai server di Anthropic. Il ponte sarebbe servito lo stesso.
- **Un server MCP separato, senza finestra.** Avrebbe dovuto avere la chiave del vault e aprire connessioni sue, con doppio login e OTP chiesti dove nessuno guarda. Due processi avrebbero scritto `workspace.json` e nell'app non si sarebbe visto niente.
- **Una riga di comando per il Bash di Claude Code.** Claude Desktop resterebbe fuori, gli strumenti non sarebbero strutturati e i permessi starebbero nelle regole di Claude Code invece che nell'app.
- **L'SDK MCP per Kotlin.** Vedi sopra, al protocollo.

## Verifica

- **`AgentPolicyTest`.** Regole, gruppi annidati e cicli, il livello più stretto, i comandi di sola lettura con i casi cattivi, le differenze e l'oscuramento.
- **`AgentApprovalsTest`.** Il tempo scaduto, una domanda alla volta, Touch ID.
- **`AgentLogTest`.** La catena con una riga cambiata o tolta, le ultime tagliate, l'indice falsificato, il registro cancellato e la pulizia.
- **`AgentSocketTest`.** Il ponte e il socket veri: app chiusa, accesa, spenta e riaccesa senza riavviare il ponte; i permessi; un socket rimasto da un crash; una seconda app sugli stessi dati; un'annullata che toglie la conferma.
- **`AgentFlowTest`.** I server di `testenv/`:
  - livelli e conferme accettate e rifiutate con il motivo;
  - un host dietro il bastion e il bastion invisibile;
  - un host con la password del vault;
  - output troncato, file scritti in modo atomico con le differenze e il conflitto;
  - un trasferimento da basic a internal nella coda;
  - GET e POST, e una richiesta salvata con token verso un server che rimanda gli header;
  - comandi su più host con una sola conferma, terminali dell'IA e dell'utente, l'annullamento;
  - il canarino: password, token e chiave privata non compaiono in nessuna risposta né nel registro.
- **`AgentSnapshotTest`.** Le Impostazioni, il dialogo di conferma con le differenze e la scheda Attività, in `shared/build/snapshots/`.

## Restano fuori

- Il ponte nell'app firmata non è stato provato con Claude Code e Claude Desktop veri. Va controllato a mano anche che lanciare l'eseguibile del bundle con `--mcp` non faccia comparire l'icona nel Dock.
- Il segno dell'IA sta sulla scheda e non anche sul riquadro del terminale: `SessionsPane.kt` aveva modifiche in corso di un altro lavoro.
- Su Windows e Linux il socket non è stato provato.
