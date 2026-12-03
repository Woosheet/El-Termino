package dev.eltermino.app

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Editing a file through a symbolic link, as the sites in /etc/nginx/sites-enabled on Debian. */
class LinkedFileEditTest {
    private val dir = Files.createTempDirectory("links").toFile().apply { deleteOnExit() }
    private val fs = LocalFileSystem(dir)
    private val available = File(dir, "sites-available").apply { mkdirs() }
    private val enabled = File(dir, "sites-enabled").apply { mkdirs() }
    private val real = File(available, "app").apply { writeText("listen 80;\n") }
    private val link = File(enabled, "app").also { Files.createSymbolicLink(it.toPath(), Paths.get("../sites-available/app")) }

    @Test
    fun savingThroughALinkChangesTheFileAndKeepsTheLink(): Unit = runBlocking {
        val editor = RemoteEditor(Endpoint.Local, link.path, fs)
        assertEquals("listen 80;\n", editor.load())
        assertIs<RemoteEditor.SaveResult.Saved>(editor.save("listen 443 ssl;\n"))
        assertTrue(Files.isSymbolicLink(link.toPath()), "il link è stato sostituito da un file")
        assertEquals("../sites-available/app", Files.readSymbolicLink(link.toPath()).toString())
        assertEquals("listen 443 ssl;\n", real.readText())
        // What it saved is what it knows: a second save isn't mistaken for someone else's change.
        assertIs<RemoteEditor.SaveResult.Saved>(editor.save("listen 8443 ssl;\n"))
        assertEquals("listen 8443 ssl;\n", real.readText())
        // A change to the real file is still noticed through the link.
        real.writeText("di qualcun altro, più lungo\n")
        assertIs<RemoteEditor.SaveResult.ChangedOnServer>(editor.save("mio\n"))
    }

    @Test
    fun theSizeLimitIsTheRealFiles(): Unit = runBlocking {
        real.writeText("x".repeat(4096))
        val editor = RemoteEditor(Endpoint.Local, link.path, fs, maxBytes = 1024)
        val refused = assertFailsWith<IllegalStateException> { editor.load() }
        assertTrue("troppo grande" in refused.message!!, refused.message)
    }

    @Test
    fun linksAreFollowedToTheEnd(): Unit = runBlocking {
        val second = File(dir, "secondo").also { Files.createSymbolicLink(it.toPath(), link.toPath().toAbsolutePath()) }
        assertEquals(real.canonicalFile, File(fs.followLinks(second.path)).canonicalFile)
        // A plain file and a missing one are where they are.
        assertEquals(real.path, fs.followLinks(real.path))
        assertEquals(File(dir, "nuovo").path, fs.followLinks(File(dir, "nuovo").path))
        // A link to nothing points where a save would create the file.
        val dangling = File(dir, "orfano").also { Files.createSymbolicLink(it.toPath(), Paths.get("sites-available/creato")) }
        val editor = RemoteEditor(Endpoint.Local, dangling.path, fs)
        assertIs<RemoteEditor.SaveResult.Saved>(editor.save("nuovo\n"))
        assertTrue(Files.isSymbolicLink(dangling.toPath()))
        assertEquals("nuovo\n", File(available, "creato").readText())
    }

    @Test
    fun aLoopOfLinksIsAnErrorNotAHang(): Unit = runBlocking {
        val a = File(dir, "a")
        val b = File(dir, "b")
        Files.createSymbolicLink(a.toPath(), Paths.get("b"))
        Files.createSymbolicLink(b.toPath(), Paths.get("a"))
        val loop = assertFailsWith<IllegalStateException> { fs.followLinks(a.path) }
        assertTrue("troppi link" in loop.message!!, loop.message)
    }
}
