package dev.eltermino.app.agent

import dev.eltermino.core.data.AgentLogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The key that chains the log's lines, kept in the vault. */
interface AgentLogKey {
    /** Null until the first line is written. */
    suspend fun existing(): ByteArray?

    suspend fun create(): ByteArray
}

/**
 * The log as JSON lines in [file], each with an HMAC over the line before it and itself; [file]
 * with `.head` next to it holds how many lines there are and the last HMAC, signed too. A line
 * changed or removed breaks the chain, the last ones cut off disagree with the head, a log
 * deleted while the vault has its key shows up too. What isn't caught: putting back an older
 * copy of both files.
 */
class FileAgentLog(private val file: File, private val key: AgentLogKey) : AgentLog {
    private val head = File(file.parentFile, "${file.name}.head")
    private val mutex = Mutex()

    /** The chain's end, once read from disk. */
    private var last: Pair<Int, String>? = null

    override suspend fun append(entry: AgentLogEntry) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val secret = key.existing() ?: key.create()
            val (count, previous) = last ?: scan(secret).let { it.lines.size to (it.lines.lastOrNull()?.mac ?: GENESIS) }
            val encoded = json.encodeToString(AgentLogEntry.serializer(), entry)
            val mac = hmac(secret, previous + encoded)
            file.parentFile?.mkdirs()
            file.appendText("{\"mac\":\"$mac\",\"entry\":$encoded}\n")
            writeHead(secret, count + 1, mac)
            last = count + 1 to mac
        }
    }

    override suspend fun read(): AgentLogContents = mutex.withLock {
        withContext(Dispatchers.IO) {
            val secret = key.existing()
            if (secret == null) return@withContext AgentLogContents(scanUnchecked(), if (file.exists()) "Il registro non ha la sua chiave nel vault" else null)
            val scan = scan(secret)
            AgentLogContents(scan.lines.mapNotNull { it.entry }, scan.problem)
        }
    }

    override suspend fun prune(days: Int, nowEpochMillis: Long) {
        if (days <= 0) return
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val secret = key.existing() ?: return@withContext
                val scan = scan(secret)
                // A log someone touched stays as it is, for whoever wants to look into it.
                if (scan.problem != null) return@withContext
                val cutoff = nowEpochMillis - days * DAY_MILLIS
                val kept = scan.lines.mapNotNull { it.entry }.filter { it.atEpochMillis >= cutoff }
                if (kept.size == scan.lines.size) return@withContext
                var previous = GENESIS
                val text = buildString {
                    kept.forEach { entry ->
                        val encoded = json.encodeToString(AgentLogEntry.serializer(), entry)
                        previous = hmac(secret, previous + encoded)
                        append("{\"mac\":\"$previous\",\"entry\":$encoded}\n")
                    }
                }
                replace(file, text)
                writeHead(secret, kept.size, previous)
                last = kept.size to previous
            }
        }
    }

    private class Line(val entry: AgentLogEntry?, val mac: String)

    private class Scan(val lines: List<Line>, val problem: String?)

    private fun scan(secret: ByteArray): Scan {
        val headParts = head.takeIf { it.exists() }?.readText()?.trim()?.split(' ')
        if (!file.exists()) {
            return Scan(emptyList(), if (headParts != null) "Il registro è stato cancellato" else null)
        }
        val lines = mutableListOf<Line>()
        var problem: String? = null
        var previous = GENESIS
        file.readLines().filter { it.isNotBlank() }.forEachIndexed { index, text ->
            val parsed = runCatching {
                val obj = json.parseToJsonElement(text).jsonObject
                val entry = json.decodeFromJsonElement(AgentLogEntry.serializer(), obj.getValue("entry"))
                Line(entry, obj.getValue("mac").jsonPrimitive.content)
            }.getOrNull()
            if (parsed == null) {
                if (problem == null) problem = "La riga ${index + 1} del registro non si legge"
                lines += Line(null, "")
                return@forEachIndexed
            }
            val expected = hmac(secret, previous + json.encodeToString(AgentLogEntry.serializer(), parsed.entry!!))
            if (problem == null && expected != parsed.mac) problem = "La riga ${index + 1} del registro è stata cambiata, o manca una riga prima di lei"
            lines += parsed
            previous = parsed.mac
        }
        if (problem == null) problem = when {
            headParts == null || headParts.size != 3 -> if (lines.isEmpty()) null else "Manca l'indice del registro: le ultime righe potrebbero essere state tolte"
            hmac(secret, "head:${headParts[0]}:${headParts[1]}") != headParts[2] -> "L'indice del registro è stato cambiato"
            headParts[0].toIntOrNull() != lines.size -> {
                val expected = headParts[0].toIntOrNull() ?: 0
                if (expected > lines.size) "Mancano le ultime ${expected - lines.size} righe del registro" else "Il registro ha righe in più che non ha scritto El Termino"
            }
            headParts[1] != (lines.lastOrNull()?.mac ?: GENESIS) -> "Le ultime righe del registro sono state cambiate"
            else -> null
        }
        return Scan(lines, problem)
    }

    /** The entries without checking anything, for a log whose key is gone. */
    private fun scanUnchecked(): List<AgentLogEntry> = if (!file.exists()) emptyList() else file.readLines().mapNotNull { text ->
        runCatching { json.decodeFromJsonElement(AgentLogEntry.serializer(), json.parseToJsonElement(text).jsonObject.getValue("entry")) }.getOrNull()
    }

    private fun writeHead(secret: ByteArray, count: Int, mac: String) {
        replace(head, "$count $mac ${hmac(secret, "head:$count:$mac")}\n")
    }

    private fun replace(target: File, text: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(text)
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        const val GENESIS = "eltermino-ai-log"
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        fun hmac(key: ByteArray, text: String): String =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
                .doFinal(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** The log's key in the vault, made at the first line. */
class VaultAgentLogKey(private val vault: dev.eltermino.core.vault.Vault) : AgentLogKey {
    override suspend fun existing(): ByteArray? = vault.get(AGENT_LOG_KEY_SECRET)

    override suspend fun create(): ByteArray {
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        vault.restore(mapOf(AGENT_LOG_KEY_SECRET to key.copyOf()), replace = false)
        return key
    }
}
