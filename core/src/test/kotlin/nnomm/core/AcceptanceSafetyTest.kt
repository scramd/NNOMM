package nnomm.core

import java.nio.file.*
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import nnomm.core.demo.Demo
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.rules.*
import nnomm.core.settings.defaultSettings
import nnomm.core.store.AppStore

class AcceptanceSafetyTest {
    private val root = Files.createTempDirectory("safety-acceptance-")
    private val noNet =
        object : Downloader {
            override suspend fun download(
                mod: CatalogMod,
                version: ModVersion,
                progress: (Int) -> Unit,
            ): DownloadedFile = error("no network")
        }

    @AfterTest
    fun cleanup() {
        DiskFaults.step = {}
        deleteTree(root)
    }

    private fun game() =
        root.resolve("game").createDirectories().also {
            it.resolve("NuclearOption.exe").writeText("")
        }

    private fun settings() =
        defaultSettings().let {
            it.copy(
                general =
                    it.general +
                        mapOf(
                            "sources" to JsonPrimitive(""),
                            "checkUpdates" to JsonPrimitive("Only when I ask"),
                        )
            )
        }

    private suspend fun RealModStore.putFile(id: String, version: String, text: String) {
        val payload = Files.createTempDirectory(root, "payload-")
        payload.resolve("mod.dll").writeText(text)
        put(id, version, DownloadedFile(payload.toString()))
    }

    private fun folder(home: Path, store: RealModStore = RealModStore(home)) =
        RealGameFolder(home, store, noNet, running = { false })

    private fun plan(game: Path, vararg versions: Pair<String, String>) =
        GamePlan(game.toString(), "default", versions.toMap(), false)

    @Test
    fun editedShippedFileReturnsAfterVersionRoundTrip() = runBlocking {
        val g = game()
        val home = root.resolve("home")
        val store = RealModStore(home)
        store.putFile("a", "1", "version-one")
        store.putFile("a", "2", "version-two")
        val f = folder(home, store)
        f.apply(plan(g, "a" to "1"))
        val file = g.resolve("BepInEx/plugins/a/mod.dll")
        assertEquals("version-one", file.readText())
        file.writeText("PLAYER EDIT OF ONE")
        f.apply(plan(g, "a" to "2"))
        assertEquals("version-two", file.readText())
        f.apply(plan(g, "a" to "1"))
        assertEquals("PLAYER EDIT OF ONE", file.readText())
    }

    @Test
    fun firstApplyOwnershipSurvivesCrashBeforeAdoptionPublication() = runBlocking {
        val g = game()
        val home = root.resolve("home")
        val store = RealModStore(home)
        store.putFile("a", "1", "payload")
        val f = folder(home, store)
        val journals = home.resolve("game-transactions")
        DiskFaults.step = {
            if (it == "promoted" && pendingTransactions(journals)) throw DiskCrash()
        }
        assertFailsWith<DiskCrash> { f.apply(plan(g, "a" to "1")) }
        DiskFaults.step = {}
        assertTrue(pendingTransactions(journals), "The crash must leave a journal")
        f.recoverPending()
        assertFalse(pendingTransactions(journals))
        assertEquals("payload", g.resolve("BepInEx/plugins/a/mod.dll").readText())
        // Only a recovered ownership record lets NNOMM remove the placed files.
        f.apply(plan(g))
        assertTrue(f.applySucceeded)
        assertFalse(g.resolve("BepInEx/plugins/a").exists())
    }

    @Test
    fun explicitForeignTakeoverSupersedesForeignIdentities() = runBlocking {
        val g = game()
        val a = root.resolve("home-a")
        val b = root.resolve("home-b")
        val store = RealModStore(a)
        store.putFile("registry-id", "1", "original")
        folder(a, store).apply(plan(g, "registry-id" to "1"))
        val placed = g.resolve("BepInEx/plugins/registry-id")
        val freshStore = RealModStore(b)
        val fresh = folder(b, freshStore)
        fresh.apply(plan(g))
        assertFalse(fresh.applySucceeded)
        assertEquals("original", placed.resolve("mod.dll").readText())
        val adopted = fresh.takeOver(g.toString()).single().second
        assertTrue(adopted.id.startsWith("local-"))
        fresh.apply(plan(g))
        assertTrue(fresh.applySucceeded)
        assertFalse(placed.exists())
        assertEquals(
            "original",
            freshStore.version(adopted.id, adopted.defaultVersion).resolve("mod.dll").readText(),
        )
    }

    @Test
    fun guidedTestSessionSurvivesNormalClose() = runBlocking {
        val p = RealPersistence(root)
        val original = Demo.state().copy(settings = settings())
        val app = AppStore(original, Demo.io().copy(persistence = p, settingsFile = p))
        app.startBrokenModTest()
        app.shutdown()
        val loaded = p.load()!!
        assertNotNull(loaded.trouble)
        assertEquals(
            original.installed.keys.filter { isOn(original, it) }.toSet(),
            loaded.trouble!!.saved.toSet(),
        )
        val resumed = AppStore(loaded, Demo.io().copy(persistence = p, settingsFile = p))
        resumed.stopBrokenModTest()
        resumed.shutdown()
        assertEquals(
            original.installed.mapValues { it.value.profiles },
            p.load()!!.installed.mapValues { it.value.profiles },
        )
    }

    @Test
    fun persistedGuidedTestSurvivesProcessHalt() = runBlocking {
        val process =
            ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin/java").toString(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    "nnomm.core.GuidedCrashWorker",
                    root.toString(),
                )
                .redirectErrorStream(true)
                .redirectOutput(root.resolve("worker.log").toFile())
                .start()
        try {
            // Process termination is the completion signal; allow for JVM startup under load.
            assertTrue(
                process.waitFor(180, java.util.concurrent.TimeUnit.SECONDS),
                "Guided crash worker did not terminate; log: " +
                    root.resolve("worker.log").readText(),
            )
            assertEquals(23, process.exitValue(), root.resolve("worker.log").readText())
            assertEquals("saved", root.resolve("worker-persisted").readText())
            val loaded = RealPersistence(root).load()!!
            assertNotNull(loaded.trouble)
            assertEquals(
                loaded.trouble!!.saved.toSet(),
                restoreTrouble(loaded)
                    .installed
                    .keys
                    .filter { isOn(restoreTrouble(loaded), it) }
                    .toSet(),
            )
        } finally {
            // Never let a timed-out child race @AfterTest's directory cleanup.
            if (process.isAlive) process.destroyForcibly()
            check(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
                "Guided crash worker is still alive after forced termination"
            }
        }
    }

    @Test
    fun runtimeHomeLockRejectsSecondOpenAndReleasesAfterShutdown() = runBlocking {
        RealPersistence(root).save(AppState(settings = settings()))
        val first = RealRuntime.open(root)
        try {
            assertFails { RealRuntime.open(root) }
        } finally {
            first.shutdown()
        }
        RealRuntime.open(root).shutdown()
    }

    @Test
    fun brokenHomeJournalIsSetAsideWithoutBlockingOtherRecoveryOrStartup() = runBlocking {
        val journals = root.resolve("transactions").createDirectories()
        journals.resolve("broken.txn").writeText("not json")
        val target = root.resolve("target").createDirectories()
        target.resolve("old").writeText("old")
        val source = root.resolve("source").createDirectories()
        source.resolve("new").writeText("new")
        DiskFaults.step = { if (it == "promoted") throw DiskCrash() }
        assertFailsWith<DiskCrash> { replaceTree(target, source, journals) }
        DiskFaults.step = {}
        val notes = mutableListOf<String>()
        recoverTransactions(journals, notice = { notes += it })
        assertEquals("new", target.resolve("new").readText())
        assertTrue(notes.isNotEmpty())
        RealPersistence(root).save(AppState(settings = settings()))
        val app = RealRuntime.open(root, notice = { notes += it })
        try {
            assertFalse(app.store.state.value.gameIoPending)
            assertFalse(journals.resolve("broken.txn").exists())
            assertEquals(
                "not json",
                journals.resolve("damaged-records").listDirectoryEntries().single().readText(),
            )
        } finally {
            app.shutdown()
        }
    }
}

object GuidedCrashWorker {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val p = RealPersistence(Path.of(args[0]))
        val next = startTrouble(Demo.state())
        p.save(next)
        // A small signal proves save returned before the deliberate process halt.
        Path.of(args[0]).resolve("worker-persisted").writeText("saved")
        Runtime.getRuntime().halt(23)
    }
}
