package nnomm.core

import java.nio.file.*
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*

/** One entry that cannot be changed, and what a retry or the other entries do then. */
class Round3ReviewTest {
    private val root = Files.createTempDirectory("nnomm-round3-")
    private val noNet =
        object : Downloader {
            override suspend fun download(
                mod: CatalogMod,
                version: ModVersion,
                progress: (Int) -> Unit,
            ): DownloadedFile = error("no network")
        }

    private fun game() =
        root.resolve("game").createDirectories().also {
            it.resolve("NuclearOption.exe").writeText("")
        }

    private suspend fun put(s: RealModStore) {
        val p = root.resolve("payload").createDirectories()
        p.resolve("m.dll").writeText("shipped")
        s.put("m", "1", DownloadedFile(p.toString()))
    }

    private fun plan(g: Path) = GamePlan(g.toString(), "default", mapOf("m" to "1"), false)

    @AfterTest
    fun reset() {
        DiskFaults.step = {}
        deleteTree(root)
    }

    @Test
    fun failedApplyMustNotOverwriteArchivedProfileExtrasOnRetry() = runBlocking {
        val h = root.resolve("home")
        val g = game()
        val s = RealModStore(h)
        put(s)
        val f = RealGameFolder(h, s, noNet, running = { false })
        val p = plan(g)
        f.apply(p)
        g.resolve("BepInEx/plugins/m/save").writeText("A")
        f.apply(p.copy(profileId = "b"))
        g.resolve("BepInEx/plugins/m/save").writeText("B")
        var fired = false
        DiskFaults.step = {
            if (it == "prepared" && pendingTransactions(h.resolve("game-transactions")) && !fired) {
                fired = true
                throw java.io.IOException("injected")
            }
        }
        f.apply(p)
        DiskFaults.step = {}
        assertTrue(fired, "The disk fault was not injected")
        assertFalse(f.applySucceeded)
        assertEquals(setOf("m"), f.applyProblems.value.keys)
        assertEquals("B", g.resolve("BepInEx/plugins/m/save").readText())
        f.apply(p)
        assertTrue(f.applySucceeded, f.applyProblems.value.toString())
        assertEquals("A", g.resolve("BepInEx/plugins/m/save").readText())
        f.apply(p.copy(profileId = "b"))
        assertEquals("B", g.resolve("BepInEx/plugins/m/save").readText())
    }

    @Test
    fun retryMustClearRemovedEntryFailure() = runBlocking {
        val h = root.resolve("home")
        val g = game()
        val s = RealModStore(h)
        put(s)
        val f = RealGameFolder(h, s, noNet, running = { false })
        val p = plan(g)
        f.apply(p)
        val link = g.resolve("BepInEx/plugins/m/link")
        Files.createSymbolicLink(link, root.resolve("payload"))
        f.apply(p.copy(versions = emptyMap()))
        assertFalse(f.applySucceeded)
        assertEquals(setOf("m"), f.applyProblems.value.keys)
        assertEquals("shipped", g.resolve("BepInEx/plugins/m/m.dll").readText())
        Files.delete(link)
        f.apply(p.copy(versions = emptyMap()))
        assertTrue(f.applySucceeded)
        assertEquals(emptyMap(), f.applyProblems.value)
        assertFalse(g.resolve("BepInEx/plugins/m").exists())
        assertEquals("shipped", root.resolve("payload/m.dll").readText())
    }

    @Test
    fun disabledTakeoverCanBeEnabledDirectly() = runBlocking {
        val h = root.resolve("home")
        val g = game()
        g.resolve("BepInEx/disabledPlugins/Foo")
            .createDirectories()
            .resolve("Foo.dll")
            .writeText("original")
        val s = RealModStore(h)
        val f = RealGameFolder(h, s, noNet, running = { false })
        val adopted = f.takeOver(g.toString()).single()
        f.apply(GamePlan(g.toString(), "default", mapOf(adopted.first.id to "takeover"), false))
        assertEquals("original", g.resolve("BepInEx/plugins/Foo/Foo.dll").readText())
    }

    @Test
    fun rootLinkRefusalMustNotBlockIndependentEntries() = runBlocking {
        val h = root.resolve("home")
        val g = game()
        val s = RealModStore(h)
        put(s)
        val f = RealGameFolder(h, s, noNet, running = { false })
        val p = plan(g)
        f.apply(p)
        s.put("good", "1", DownloadedFile(root.resolve("payload").toString()))
        deleteTree(g.resolve("BepInEx/plugins/m"))
        val link = g.resolve("BepInEx/plugins/m")
        Files.createSymbolicLink(link, root.resolve("payload"))
        f.apply(p.copy(versions = mapOf("m" to "1", "good" to "1")))
        assertFalse(f.applySucceeded)
        assertEquals(setOf("m"), f.applyProblems.value.keys)
        assertTrue(link.isSymbolicLink(), "A link that the player made must stay")
        assertEquals("shipped", root.resolve("payload/m.dll").readText())
        assertTrue(
            g.resolve("BepInEx/plugins/good/m.dll").exists(),
            "Root symlink prevented an unrelated safe entry from applying",
        )
    }
}
