package dev.eltermino.app.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/**
 * Where the app listens for AIs: a Unix socket in a folder only this user can open, so no
 * port is open and no other user or computer can reach it.
 */
fun agentSocketPath(dataDir: File): Path = File(File(dataDir, "mcp"), "eltermino.sock").toPath()

/**
 * Lines of text over a socket, one message each. Reads and writes go straight to the channel,
 * which allows one reader and one writer at the same time.
 */
class LineChannel(val channel: SocketChannel, private val maxLine: Int = 16 * 1024 * 1024) {
    private val buffer = ByteBuffer.allocate(64 * 1024)
    private val pending = ByteArrayOutputStream()
    private val lines = ArrayDeque<String>()
    private val writeLock = Any()

    /** The next line without its newline; null at the end. Blocks. */
    fun readLine(): String? {
        while (lines.isEmpty()) {
            buffer.clear()
            val n = channel.read(buffer)
            if (n < 0) {
                if (pending.size() == 0) return null
                return pending.toString(Charsets.UTF_8).also { pending.reset() }
            }
            val bytes = buffer.array()
            var start = 0
            for (i in 0 until n) {
                if (bytes[i] == '\n'.code.toByte()) {
                    pending.write(bytes, start, i - start)
                    lines.addLast(pending.toString(Charsets.UTF_8).trimEnd('\r'))
                    pending.reset()
                    start = i + 1
                }
            }
            pending.write(bytes, start, n - start)
            if (pending.size() > maxLine) throw IOException("Messaggio troppo lungo")
        }
        return lines.removeFirst()
    }

    /** Writes [line] and a newline, whole, even from several threads. */
    fun writeLine(line: String) {
        val data = ByteBuffer.wrap((line + "\n").toByteArray(Charsets.UTF_8))
        synchronized(writeLock) {
            while (data.hasRemaining()) channel.write(data)
        }
    }

    fun close() {
        runCatching { channel.close() }
    }

    companion object {
        /** Connects to the app at [path]; throws when nothing listens there. */
        fun connect(path: Path): LineChannel = LineChannel(SocketChannel.open(UnixDomainSocketAddress.of(path)))
    }
}

/** Listens at [path] and hands each client to [agent] as an MCP session. */
class AgentSocketServer(private val path: Path, private val agent: AgentService, private val scope: CoroutineScope) {
    private val lock = Any()
    private var server: ServerSocketChannel? = null
    private var acceptJob: Job? = null
    private val clients = mutableSetOf<LineChannel>()

    val isListening: Boolean get() = synchronized(lock) { server != null }

    /** Starts listening; returns what went wrong, or null. */
    fun start(): String? = synchronized(lock) {
        if (server != null) return null
        try {
            val dir = path.parent.toFile()
            dir.mkdirs()
            restrict(dir.toPath(), "rwx------")
            if (Files.exists(path)) {
                // Left by an app that crashed, or another El Termino listening already.
                val alive = runCatching { LineChannel.connect(path).close() }.isSuccess
                if (alive) return "Un'altra El Termino aperta ha già l'accesso per le IA"
                Files.deleteIfExists(path)
            }
            val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            channel.bind(UnixDomainSocketAddress.of(path))
            restrict(path, "rw-------")
            server = channel
            acceptJob = scope.launch(Dispatchers.IO) { accept(channel) }
            null
        } catch (e: Exception) {
            "Non riesco ad aprire $path: ${e.message}"
        }
    }

    private suspend fun accept(channel: ServerSocketChannel) {
        while (listening()) {
            val client = try {
                runInterruptible { channel.accept() }
            } catch (e: IOException) {
                break
            }
            val lines = LineChannel(client)
            synchronized(lock) { clients += lines }
            scope.launch(Dispatchers.IO) { serve(lines) }
        }
    }

    private fun listening() = synchronized(lock) { server != null }

    private suspend fun serve(lines: LineChannel) {
        val writing = Mutex()
        // Not interruptible: a call cancelled while its answer goes out must not close the socket.
        val session = agent.session { line -> writing.withLock { withContext(Dispatchers.IO) { lines.writeLine(line) } } }
        try {
            while (true) {
                val line = runInterruptible { lines.readLine() } ?: break
                session.receive(line)
            }
        } catch (e: IOException) {
            // The client went away.
        } finally {
            session.close()
            synchronized(lock) { clients -= lines }
            lines.close()
        }
    }

    /** Stops listening and lets every client go. */
    fun stop() {
        val (channel, connected) = synchronized(lock) {
            val current = server to clients.toList()
            server = null
            clients.clear()
            acceptJob?.cancel()
            acceptJob = null
            current
        }
        runCatching { channel?.close() }
        connected.forEach { it.close() }
        runCatching { Files.deleteIfExists(path) }
    }

    private fun restrict(target: Path, permissions: String) {
        runCatching { Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(permissions)) }
    }
}

/**
 * Listens at [path] while the AI access is on and the settings are read, and stops as soon as
 * it goes off. The flow says what's wrong, if anything.
 */
fun AgentService.serveOnSocket(path: Path, scope: CoroutineScope): StateFlow<String?> {
    val problem = MutableStateFlow<String?>(null)
    val server = AgentSocketServer(path, this, scope)
    scope.launch(Dispatchers.IO) {
        combine(settings, loaded) { access, ready -> ready && access.enabled }
            .distinctUntilChanged()
            .collect { on -> problem.value = if (on) server.start() else server.stop().let { null } }
    }
    scope.coroutineContext[Job]?.invokeOnCompletion { server.stop() }
    return problem.asStateFlow()
}
