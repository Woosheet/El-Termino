package dev.eltermino.app

import dev.eltermino.app.agent.AgentLogKey
import dev.eltermino.app.agent.FileAgentLog
import dev.eltermino.core.data.AgentLogEntry
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentLogTest {
    private class Key : AgentLogKey {
        var value: ByteArray? = null
        override suspend fun existing() = value?.copyOf()
        override suspend fun create() = Random.nextBytes(32).also { value = it.copyOf() }
    }

    private val dir = Files.createTempDirectory("ai-log").toFile().apply { deleteOnExit() }
    private val file = File(dir, "ai-log.jsonl")
    private val head = File(dir, "ai-log.jsonl.head")
    private val key = Key()

    private fun entry(at: Long, summary: String) = AgentLogEntry(at, "claude-code", "run_command", "h1", "web-01", summary, "done", approvedBy = "rule")

    private fun filled(): FileAgentLog = FileAgentLog(file, key).also { log ->
        runBlocking { (1..5).forEach { log.append(entry(it * 1000L, "comando $it")) } }
    }

    @Test
    fun keepsWhatWasDoneInOrder() = runBlocking {
        val log = filled()
        val read = log.read()
        assertNull(read.problem)
        assertEquals((1..5).map { "comando $it" }, read.entries.map { it.summary })
        // A new instance, as after a restart, carries on the same chain.
        FileAgentLog(file, key).append(entry(6000, "comando 6"))
        assertNull(FileAgentLog(file, key).read().problem)
    }

    @Test
    fun aChangedLineShowsUp() = runBlocking {
        filled()
        file.writeText(file.readText().replace("comando 3", "comando innocuo"))
        val problem = FileAgentLog(file, key).read().problem
        assertNotNull(problem)
        assertTrue("riga 3" in problem, problem)
    }

    @Test
    fun aRemovedLineShowsUp() = runBlocking {
        filled()
        file.writeText(file.readLines().filterIndexed { i, _ -> i != 1 }.joinToString("\n", postfix = "\n"))
        assertTrue("riga 2" in FileAgentLog(file, key).read().problem!!)
    }

    @Test
    fun cuttingTheLastLinesShowsUp() = runBlocking {
        filled()
        file.writeText(file.readLines().take(3).joinToString("\n", postfix = "\n"))
        assertEquals("Mancano le ultime 2 righe del registro", FileAgentLog(file, key).read().problem)
    }

    @Test
    fun deletingTheWholeLogShowsUp() = runBlocking {
        filled()
        file.delete()
        assertEquals("Il registro è stato cancellato", FileAgentLog(file, key).read().problem)
        filled()
        head.delete()
        assertTrue(FileAgentLog(file, key).read().problem!!.startsWith("Manca l'indice"))
    }

    @Test
    fun aForgedHeadShowsUp() = runBlocking {
        filled()
        val parts = head.readText().trim().split(' ')
        head.writeText("3 ${parts[1]} ${parts[2]}\n")
        assertEquals("L'indice del registro è stato cambiato", FileAgentLog(file, key).read().problem)
    }

    @Test
    fun oldEntriesGoAndTheChainStaysGood() = runBlocking {
        val log = filled()
        val day = 24L * 60 * 60 * 1000
        log.prune(days = 1, nowEpochMillis = day + 3500)
        val read = FileAgentLog(file, key).read()
        assertNull(read.problem)
        assertEquals(listOf("comando 4", "comando 5"), read.entries.map { it.summary })
    }
}
