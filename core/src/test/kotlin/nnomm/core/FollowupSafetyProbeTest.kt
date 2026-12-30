package nnomm.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonPrimitive
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*

class FollowupSafetyProbeTest {
    private val temporary = mutableListOf<Path>()

    private fun temp() =
        Files.createTempDirectory("nnomm-followup-").also { temporary += listOf(it) }

    @AfterTest
    fun cleanup() {
        temporary.asReversed().forEach(::deleteTree)
    }

    private val noNet =
        object : Downloader {
            override suspend fun download(
                mod: CatalogMod,
                version: ModVersion,
                progress: (Int) -> Unit,
            ): DownloadedFile = error("network forbidden")
        }

    private suspend fun payload(s: RealModStore, h: Path, id: String) {
        val d = Files.createTempDirectory(h, "input-")
        d.resolve("mod.dll").writeText("good")
        s.put(id, "1", DownloadedFile(d.toString()))
    }

    @Test
    fun collidingFolderNamesCannotShareAdoptionAuthority() = runBlocking {
        val h = temp()
        val base = temp()
        val a = base.resolve("Aa").createDirectories()
        val b = base.resolve("BB")
        a.resolve("NuclearOption.exe").writeText("")
        val store = RealModStore(h)
        payload(store, h, "m")
        val folder = RealGameFolder(h, store, noNet, running = { false })
        folder.apply(GamePlan(a.toString(), "default", mapOf("m" to "1"), false))
        copyTree(a, b)
        assertEquals(a.toString().hashCode(), b.toString().hashCode())
        folder.apply(GamePlan(b.toString(), "default", emptyMap(), false))
        assertTrue(b.resolve("BepInEx/plugins/m/mod.dll").exists())
    }

    @Test
    fun recoveryMustPreserveFilesWrittenAfterInterruptedPromotion() {
        val h = temp()
        val target = h.resolve("game/BepInEx").createDirectories()
        target.resolve("old").writeText("old")
        val src = h.resolve("input").createDirectories()
        src.resolve("new").writeText("new")
        DiskFaults.step = { if (it == "promoted") throw DiskCrash() }
        try {
            assertFails { replaceTree(target, src, h.resolve("transactions")) }
        } finally {
            DiskFaults.step = {}
        }
        target.resolve("player-save").writeText("unique-player-data")
        recoverTransactions(h.resolve("transactions"))
        assertTrue(
            Files.walk(h).use {
                it.filter { p -> p.isRegularFile() }
                    .anyMatch { p -> p.readText() == "unique-player-data" }
            },
            "Recovery permanently deleted the player's only copy",
        )
    }

    @Test
    fun inspectWhileRunningMustNotRollBackGameTree() = runBlocking {
        val h = temp()
        // Inspect matches journals against the real path, and Windows can hand out a short one.
        val g = temp().toRealPath()
        g.resolve("NuclearOption.exe").writeText("")
        val target = g.resolve("BepInEx").createDirectories()
        target.resolve("old").writeText("old")
        val src = h.resolve("input").createDirectories()
        src.resolve("new").writeText("new")
        val journals = h.resolve("game-transactions")
        // Recovery rolls this stage back. After "promoted" it would keep the new files, so a
        // forbidden recovery would leave the game tree looking untouched.
        interruptDisk({ it == "old-moved" }) { replaceTree(target, src, journals) }
        assertTrue(hasJournal(journals, target), "The crash must leave its journal")
        assertFalse(target.exists(), "The crash must leave the old tree moved away")

        val gameBefore = recoverySnapshot(g)
        val journalsBefore = recoverySnapshot(journals)
        var running = true
        val folder = RealGameFolder(h, RealModStore(h), noNet, running = { running })

        assertTrue(folder.inspect(g.toString()).loaderRecoveryPending)
        assertEquals(gameBefore, recoverySnapshot(g), "Inspect changed game files while running")
        assertEquals(journalsBefore, recoverySnapshot(journals), "Inspect changed the journal")
        folder.recoverPending()
        assertEquals(gameBefore, recoverySnapshot(g), "Recovery changed game files while running")
        assertEquals(journalsBefore, recoverySnapshot(journals), "Recovery ran while the game runs")

        // The same journal does roll back once the game has exited.
        running = false
        folder.recoverPending()
        assertEquals("old", target.resolve("old").readText())
        assertFalse(target.resolve("new").exists())
        assertFalse(hasJournal(journals), "Recovery must finish after the game exits")
        assertFalse(folder.inspect(g.toString()).loaderRecoveryPending)
    }

    @Test
    fun addonPlayerFilesMustReturnWithProfile() = runBlocking {
        val h = temp()
        val g = temp()
        g.resolve("NuclearOption.exe").writeText("")
        val s = RealModStore(h)
        payload(s, h, "parent")
        payload(s, h, "child")
        val cat =
            listOf(
                CatalogMod("parent", "Parent", versions = listOf(ModVersion("1"))),
                CatalogMod(
                    "child",
                    "Child",
                    versions = listOf(ModVersion("1", extends = PackageReference("parent", "1"))),
                ),
            )
        val f =
            RealGameFolder(
                h,
                s,
                noNet,
                catalog = { cat },
                running = { false },
                notice = { println(it) },
            )
        val on =
            GamePlan(
                g.toString(),
                "default",
                mapOf("parent" to "1", "child" to "1"),
                false,
                setOf("parent", "child"),
            )
        f.apply(on)
        val extra = g.resolve("BepInEx/plugins/parent/addons/child/save.dat")
        extra.writeText("player")
        f.apply(on.copy(profileId = "other", versions = emptyMap()))
        f.apply(on)
        assertTrue(
            extra.exists(),
            "Child extras vanished because parent was removed before child capture",
        )
    }

    @Test
    fun staleOwnershipWithUnrelatedSavedStateMustNotAuthorizeRemoval() = runBlocking {
        val h = temp()
        val g = temp()
        g.resolve("NuclearOption.exe").writeText("")
        val s = RealModStore(h)
        payload(s, h, "m")
        RealGameFolder(h, s, noNet, running = { false })
            .apply(GamePlan(g.toString(), "default", mapOf("m" to "1"), false, setOf("m")))
        val fresh = temp()
        val other = RealModStore(fresh)
        payload(other, fresh, "b")
        RealPersistence(fresh)
            .save(
                AppState(
                    installed =
                        mapOf("b" to InstalledMod("b", versions = setOf("1"), defaultVersion = "1"))
                )
            )
        RealGameFolder(fresh, other, noNet, running = { false })
            .apply(GamePlan(g.toString(), "default", mapOf("b" to "1"), false, setOf("b")))
        assertTrue(
            g.resolve("BepInEx/plugins/m/mod.dll").exists(),
            "Unrelated home state authorized deletion of foreign managed mod",
        )
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun pendingVanillaRestoreMustRunAfterAlreadyRunningGameExits() =
        kotlinx.coroutines.test.runTest {
            val h = temp()
            val ini = h.resolve("doorstop_config.ini")
            ini.writeText("enabled = false")
            atomic(
                h.resolve("doorstop-restore.json"),
                """{"path":${JsonPrimitive(ini.toString())},"text":"enabled = true"}""",
            )
            var running = true
            RealGameLauncher(h, backgroundScope, detect = { running })
            runCurrent()
            assertEquals("enabled = false", ini.readText())
            assertTrue(DoorstopRestores(h).read(h).isNotEmpty())
            running = false
            advanceTimeBy(3001)
            runCurrent()
            assertEquals(
                "enabled = true",
                ini.readText(),
                "Reopening during vanilla game leaves pending restore ignored after exit",
            )
            assertTrue(DoorstopRestores(h).read(h).isEmpty())
        }

    @Test
    fun redirectsMustKeepHttpsPolicy() = runBlocking {
        val h = temp()
        val body = byteArrayOf(77, 90)
        val redirects = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        fun redirect(path: String, location: String) {
            server.createContext(path) { ex ->
                redirects.incrementAndGet()
                ex.responseHeaders.add("Location", location)
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
        }
        redirect("/allowed", "http://127.0.0.1:$port/end")
        // The policy allows plain HTTP for 127.0.0.1 but not for this other loopback address.
        // A request that got past the policy would still stay on this machine.
        redirect("/forbidden", "http://127.0.0.2:$port/end")
        server.createContext("/end") { ex ->
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()
        val client = networkClient("test")
        try {
            suspend fun download(path: String) =
                RealDownloader(client, h).download(
                    CatalogMod("m", "M"),
                    ModVersion("1", downloadUrl = "http://127.0.0.1:$port$path", fileName = "m.dll"),
                ) {}

            val allowed = download("/allowed")
            try {
                assertContentEquals(body, Path.of(allowed.path).readBytes())
            } finally {
                allowed.close()
            }
            assertEquals(1, redirects.getAndSet(0))

            val failure = runCatching { download("/forbidden").close() }.exceptionOrNull()
            assertNotNull(failure, "Redirect bypassed address policy")
            assertTrue(redirects.get() > 0, "The download never reached the redirect")
            assertTrue(
                generateSequence(failure) { it.cause }
                    .any { it is IllegalArgumentException && it.message == "Use an HTTPS address" },
                "Failed for another reason than the address policy: $failure",
            )
        } finally {
            client.close()
            server.stop(0)
        }
    }
}
