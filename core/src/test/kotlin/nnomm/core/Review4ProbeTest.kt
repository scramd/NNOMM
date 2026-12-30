package nnomm.core

import java.nio.file.*
import java.nio.file.attribute.FileTime
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import nnomm.core.demo.*
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.settings.*
import nnomm.core.store.AppStore

/** Review round 4 probes. Each asserts the GOOD behaviour; a failure demonstrates a finding. */
class Review4ProbeTest {
    private val roots = mutableListOf<Path>()
    private val base =
        Path.of(System.getProperty("user.home"), "nnomm-sandbox/review4/tmp")
            .createDirectories()
            .toRealPath()

    private fun temp(p: String = "r4-") = Files.createTempDirectory(base, p).also { roots.add(it) }

    private fun otherVolume() =
        Files.createTempDirectory(requireOtherVolume(base), "r4-").toRealPath().also {
            roots.add(it)
        }

    @AfterTest
    fun cleanup() {
        DiskFaults.step = {}
        DiskFaults.beforeMove = {}
        roots.asReversed().forEach { root ->
            if (root.exists())
                Files.walk(root).use { files ->
                    files.sorted(Comparator.reverseOrder()).forEach {
                        it.toFile().setWritable(true)
                        Files.deleteIfExists(it)
                    }
                }
        }
    }

    private val noNet =
        object : Downloader {
            override suspend fun download(
                mod: CatalogMod,
                version: ModVersion,
                progress: (Int) -> Unit,
            ): DownloadedFile = error("No network")
        }

    private fun game(): Path =
        temp("g-").also {
            it.resolve("NuclearOption.exe").writeText("")
            it.resolve("BepInEx/plugins").createDirectories()
        }

    private suspend fun payload(
        store: RealModStore,
        id: String,
        v: String,
        files: Map<String, String>,
    ) {
        val src = temp("src-")
        files.forEach { (k, value) ->
            src.resolve(k).also { it.parent.createDirectories() }.writeText(value)
        }
        store.put(id, v, DownloadedFile(src.toString()))
    }

    private fun plan(game: Path, profile: String, own: Boolean, vararg ids: String) =
        GamePlan(game.toString(), profile, ids.associateWith { "1" }, own)

    private fun containsText(root: Path, text: String) =
        root.exists() &&
            Files.walk(root).use { s ->
                s.anyMatch {
                    it.isRegularFile() && runCatching { it.readText() }.getOrNull() == text
                }
            }

    private fun record(g: Path) =
        json.decodeFromString<Placement>(g.resolve("BepInEx/plugins/.nnomm-state.json").readText())

    // N1: home and game on different file systems (AppData on C:, Steam library on D:).
    @Test
    fun crossDeviceCrashRecoveryMustComplete() = runBlocking {
        val home = otherVolume()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        f.apply(plan(g, "default", false, "moda"))
        val moda = g.resolve("BepInEx/plugins/moda")
        assertTrue(moda.exists())
        val journals = home.resolve("game-transactions")
        interruptDisk({ it == "promoted" && hasJournal(journals, moda) }) {
            f.apply(plan(g, "default", false))
        }
        assertTrue(hasJournal(journals, moda), "The crash must leave its journal")
        val notes = mutableListOf<String>()
        val f2 =
            RealGameFolder(
                home,
                RealModStore(home),
                noNet,
                running = { false },
                notice = { notes += it },
            )
        // Recovery reports a failure as a notice, not as an exception, so check its result.
        f2.recoverPending()
        assertFalse(f2.recoveryPending, "Cross-device recovery did not finish: $notes")
        assertFalse(moda.exists())
        assertTrue(record(g).entries.isEmpty())
        assertTrue(containsText(g.resolve(".nnomm/recovery"), "a"), "The removed copy is lost")
        f2.apply(plan(g, "default", false, "modb"))
        assertEquals("b", g.resolve("BepInEx/plugins/modb/b.dll").readText())
        assertEquals(setOf("modb"), record(g).entries.keys)
        assertFalse(f2.recoveryPending)
    }

    // N2: an interrupted config swap; the per-entry commit already recorded the new profile.
    @Test
    fun interruptedConfigSwapMustFinishOnRetry() = runBlocking {
        // Recovery puts the old config back before the new one is in place, and keeps it after.
        for ((stage, swapped) in
            listOf(
                "prepared" to false,
                "old-moved" to false,
                "new-rename-before-journal" to true,
                "promoted" to true,
            )) {
            val home = temp()
            val g = game()
            val store = RealModStore(home)
            payload(store, "moda", "1", mapOf("a.dll" to "a"))
            payload(store, "modb", "1", mapOf("b.dll" to "b"))
            val cfg = g.resolve("BepInEx/config/x.cfg").also { it.parent.createDirectories() }
            cfg.writeText("shared")
            val f = RealGameFolder(home, store, noNet, running = { false })
            f.apply(plan(g, "a", true, "moda"))
            cfg.writeText("A")
            f.apply(plan(g, "b", true, "modb"))
            cfg.writeText("B")
            f.apply(plan(g, "a", true, "moda"))
            assertEquals("A", cfg.readText(), stage)
            val journals = home.resolve("game-transactions")
            interruptDisk({ it == stage && hasJournal(journals, cfg.parent) }) {
                f.apply(plan(g, "b", true, "modb"))
            }
            assertTrue(hasJournal(journals, cfg.parent), "$stage: the crash left no journal")
            val f2 = RealGameFolder(home, RealModStore(home), noNet, running = { false })
            f2.recoverPending()
            assertFalse(f2.recoveryPending, stage)
            assertEquals(if (swapped) "B" else "A", cfg.readText(), stage)
            assertEquals(if (swapped) "b" else "a", record(g).profileId, stage)
            f2.apply(plan(g, "b", true, "modb"))
            assertEquals("B", cfg.readText(), stage)
            assertEquals("b", record(g).profileId, stage)
            assertEquals(setOf("modb"), record(g).entries.keys, stage)
            f2.apply(plan(g, "a", true, "moda"))
            assertEquals("A", cfg.readText(), stage)
            assertTrue(containsText(home.resolve("profiles/b"), "B"), stage)
        }
    }

    // N3: an edited shipped file; notice says the kept files return with this profile.
    @Test
    fun editedShippedFileMustReturnWhenNoticeSaysSo() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a", "settings.json" to "default"))
        val notes = mutableListOf<String>()
        val f = RealGameFolder(home, store, noNet, running = { false }, notice = { notes += it })
        f.apply(plan(g, "default", false, "moda"))
        val s = g.resolve("BepInEx/plugins/moda/settings.json")
        s.writeText("player choice")
        f.apply(plan(g, "default", false))
        f.apply(plan(g, "default", false, "moda"))
        println("PROBE N3 notices $notes; settings.json after off/on: ${s.readText()}")
        assertTrue(notes.any { it.contains("return with this profile") })
        assertEquals("player choice", s.readText())
    }

    // N4: player files saved for profile A never return when both profiles use the same version,
    // and the next capture overwrites them.
    @Test
    fun savedProfileFilesMustNotBeOverwritten() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        f.apply(plan(g, "a", false, "moda"))
        g.resolve("BepInEx/plugins/moda/saveA.dat").writeText("save from A")
        f.apply(plan(g, "b", false)) // B has moda off: A's save is kept in player-files/a
        f.apply(plan(g, "b", false, "moda")) // turned on in B
        g.resolve("BepInEx/plugins/moda/saveB.dat").writeText("save from B")
        f.apply(plan(g, "a", false, "moda")) // back to A: entry unchanged
        val returned = g.resolve("BepInEx/plugins/moda/saveA.dat").exists()
        f.apply(plan(g, "a", false)) // turned off in A: capture replaces A's saved set
        val inPlayerFiles = containsText(home.resolve("player-files"), "save from A")
        val inRecovery = containsText(home.resolve("recovery"), "save from A")
        println(
            "PROBE N4 A's save back in A: $returned; in player-files: $inPlayerFiles; only in recovery: $inRecovery"
        )
        assertTrue(inPlayerFiles || returned)
    }

    private fun launcherWith(
        running: MutableStateFlow<Boolean>,
        started: CompletableDeferred<Unit>,
    ) =
        object : GameLauncher {
            override val running = running

            override suspend fun start(state: AppState, withoutMods: Boolean) {
                started.complete(Unit)
            }
        }

    private fun stateWith(g: Path, vararg on: String) =
        AppState(
            game = GameInfo(g.toString(), loaderPresent = true),
            settings = defaultSettings(),
            catalog =
                listOf("moda", "modb").map {
                    CatalogMod(it, it, versions = listOf(ModVersion("1")))
                },
            installed =
                listOf("moda", "modb").associateWith {
                    InstalledMod(
                        it,
                        versions = setOf("1"),
                        defaultVersion = "1",
                        profiles = mapOf("default" to ProfileMod(it in on, "1")),
                    )
                },
        )

    // N5: changes saved in an earlier session (made while the game ran) never reach the game.
    @Test
    fun pendingChangeFromEarlierSessionMustApplyBeforePlay() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        val started = CompletableDeferred<Unit>()
        // Saved state says moda is on; the game folder has nothing yet.
        val a =
            AppStore(
                stateWith(g, "moda"),
                Demo.io()
                    .copy(
                        modStore = store,
                        gameFolder = f,
                        launcher = launcherWith(MutableStateFlow(false), started),
                        persistence = null,
                    ),
            )
        a.play()
        withTimeout(5000) { started.await() }
        val placed = g.resolve("BepInEx/plugins/moda/a.dll").exists()
        println("PROBE N5 moda placed before launch: $placed")
        a.shutdown()
        assertTrue(placed)
    }

    private fun storeWith(
        store: RealModStore,
        f: GameFolder,
        g: Path,
        started: CompletableDeferred<Unit>,
    ) =
        AppStore(
            stateWith(g),
            Demo.io()
                .copy(
                    modStore = store,
                    gameFolder = f,
                    launcher = launcherWith(MutableStateFlow(false), started),
                    persistence = null,
                ),
        )

    // N6a: the game was started outside NNOMM and the 3 s watcher has not seen it yet:
    // RealGameFolder.apply returns silently, AppStore records the plan as applied.
    @Test
    fun applySkippedForRunningGameMustBeRetried() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        var folderSeesGame = true
        val f = RealGameFolder(home, store, noNet, running = { folderSeesGame })
        val started = CompletableDeferred<Unit>()
        val a = storeWith(store, f, g, started)
        a.setOn(listOf("moda"), true)
        a.awaitDiskIdle()
        assertFalse(g.resolve("BepInEx/plugins/moda").exists(), "The first apply was not skipped")
        folderSeesGame = false // game closed again
        a.play()
        withTimeout(5000) { started.await() }
        val moda = g.resolve("BepInEx/plugins/moda/a.dll").exists()
        println("PROBE N6a at next launch moda placed: $moda")
        a.shutdown()
        assertTrue(moda)
    }

    // N6b: one entry fails once (transient read error); nothing retries it.
    @Test
    fun failedEntryMustBeRetried() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        val started = CompletableDeferred<Unit>()
        val a = storeWith(store, f, g, started)
        val target = g.resolve("BepInEx/plugins/modb")
        var refused = false
        DiskFaults.beforeMove = {
            if (it == target) {
                refused = true
                throw AccessDeniedException(it.toString())
            }
        }
        try {
            a.setOn(listOf("moda", "modb"), true)
            a.awaitDiskIdle()
        } finally {
            DiskFaults.beforeMove = {}
        }
        assertTrue(refused, "The first apply must reach the injected failure")
        assertTrue("modb" in a.state.value.applyProblems)
        assertFalse(target.exists())
        a.play()
        withTimeout(5000) { started.await() }
        val moda = g.resolve("BepInEx/plugins/moda/a.dll").exists()
        val modb = g.resolve("BepInEx/plugins/modb/b.dll").exists()
        println("PROBE N6b at launch moda $moda modb $modb problems ${a.state.value.applyProblems}")
        a.shutdown()
        assertTrue(moda && modb)
    }

    // N1b: same cross-device crash; the next NNOMM start.
    @Test
    fun crossDeviceCrashMustNotBlockStartup() = runBlocking {
        val home = otherVolume()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        f.apply(plan(g, "default", false, "moda"))
        val moda = g.resolve("BepInEx/plugins/moda")
        val journals = home.resolve("game-transactions")
        interruptDisk({ it == "promoted" && hasJournal(journals, moda) }) {
            f.apply(plan(g, "default", false))
        }
        assertTrue(hasJournal(journals, moda), "The crash must leave its journal")
        val settings =
            defaultSettings().let {
                it.copy(
                    general =
                        it.general +
                            mapOf(
                                "gamePath" to JsonPrimitive(g.toString()),
                                "sources" to JsonPrimitive("http://127.0.0.1:9/none"),
                                "checkUpdates" to JsonPrimitive("Only when I ask"),
                            )
                )
            }
        RealPersistence(home)
            .save(
                AppState(
                    settings = settings,
                    firstStart = FirstStart(true),
                    game = GameInfo(g.toString()),
                )
            )
        val runtime = RealRuntime.open(home)
        try {
            assertFalse(runtime.store.state.value.gameIoPending)
        } finally {
            runtime.shutdown()
        }
        assertFalse(hasJournal(journals), "Startup did not finish the cross-device recovery")
        assertFalse(moda.exists())
    }

    // N7: a second takeover adopts NNOMM's own placed mods again as new local mods.
    @Test
    fun secondTakeoverMustNotDuplicateManagedMods() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "foo", "1", mapOf("Foo.dll" to "foo"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        f.apply(plan(g, "default", false, "foo"))
        val found = f.takeOver(g.toString())
        println("PROBE N7 second takeover returns ${found.map { it.first.id }}")
        assertTrue(found.none { it.first.id.startsWith("local-") })
    }

    // N7b: player uninstalled every mod while the game ran and closed NNOMM first; next start
    // with an empty library takes the uninstalled mods over again and turns them on.
    @Test
    fun startupMustNotReadoptModsThePlayerUninstalled() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "foo", "1", mapOf("Foo.dll" to "foo"))
        RealGameFolder(home, store, noNet, running = { false })
            .apply(plan(g, "default", false, "foo"))
        val settings =
            defaultSettings().let {
                it.copy(
                    general =
                        it.general +
                            mapOf(
                                "gamePath" to JsonPrimitive(g.toString()),
                                "sources" to JsonPrimitive("http://127.0.0.1:9/none"),
                                "checkUpdates" to JsonPrimitive("Only when I ask"),
                            )
                )
            }
        RealPersistence(home)
            .save(
                AppState(
                    settings = settings,
                    firstStart = FirstStart(true),
                    game = GameInfo(g.toString()),
                )
            )
        val runtime = RealRuntime.open(home)
        val installed = runtime.store.state.value.installed
        runtime.shutdown()
        println("PROBE N7b library after restart: ${installed.mapValues { it.value.profiles }}")
        assertTrue(installed.isEmpty())
    }

    // N8: a symbolic-link folder inside a managed mod folder during removal.
    @Test
    fun removalWithLinkInsideModMustStayConsistent() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        val notes = mutableListOf<String>()
        val f = RealGameFolder(home, store, noNet, running = { false }, notice = { notes += it })
        f.apply(plan(g, "default", false, "moda"))
        val outside = temp("outside-")
        outside.resolve("keep.txt").writeText("outside data")
        Files.createSymbolicLink(g.resolve("BepInEx/plugins/moda/linked"), outside)
        val r = runCatching { f.apply(plan(g, "default", false)) }
        val present = g.resolve("BepInEx/plugins/moda").exists()
        val recorded = record(g).entries.keys
        val leftovers =
            g.resolve(".nnomm-staging").let { s ->
                if (s.exists()) Files.list(s).use { it.map { p -> p.name }.toList() }
                else emptyList()
            }
        println(
            "PROBE N8 apply ${r.exceptionOrNull()}; moda in game: $present; record entries $recorded; staging leftovers $leftovers; outside kept ${outside.resolve("keep.txt").exists()}; notices $notes"
        )
        assertTrue(outside.resolve("keep.txt").exists())
        assertEquals(present, "moda" in recorded, "record disagrees with the game folder")
        assertTrue(leftovers.isEmpty(), "entry copy left in the game folder")
    }

    // N9: a failing home write (store put) while the game runs replays a deferred game journal.
    @Test
    fun failedStoreWriteMustNotReplayGameJournalWhileRunning() = runBlocking {
        val home = temp()
        val g = game()
        val config = g.resolve("BepInEx/config").also { it.createDirectories() }
        config.resolve("x.cfg").writeText("player")
        val src = temp("cfg-")
        src.resolve("x.cfg").writeText("profile")
        val journals = home.resolve("transactions")
        interruptDisk({ it == "old-moved" }) { replaceTree(config, src, journals) }
        assertFalse(config.exists())
        val store = RealModStore(home) // startup during play: game journal deferred
        assertTrue(hasJournal(journals, config))
        DiskFaults.step = {
            if (it == "old-moved") throw java.io.IOException("simulated write failure")
        }
        try {
            val failure =
                assertFailsWith<java.io.IOException> {
                    payload(store, "m", "1", mapOf("m.dll" to "m"))
                }
            assertEquals("simulated write failure", failure.message)
        } finally {
            DiskFaults.step = {}
        }
        assertFalse(config.exists(), "game folder changed by a store write during play")
        assertTrue(hasJournal(journals, config), "The game journal must wait for the game")
        val closed = RealGameFolder(home, store, noNet, running = { false })
        closed.recoverPending()
        assertFalse(closed.recoveryPending)
        assertEquals("player", config.resolve("x.cfg").readText())
    }

    // N11: apply-time trimming deletes recovery copies whose bytes exist nowhere else.
    @Test
    fun recoveryTrimMustKeepUniqueCopies() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        val unique = home.resolve("recovery/displaced-x.txn/moda/save.dat")
        unique.parent.createDirectories()
        unique.writeText("only copy")
        Files.setLastModifiedTime(
            home.resolve("recovery/displaced-x.txn"),
            FileTime.fromMillis(1000),
        )
        repeat(100) { home.resolve("recovery/dup-$it").createDirectories() }
        val notes = mutableListOf<String>()
        RealGameFolder(home, store, noNet, running = { false }, notice = { notes += it })
            .apply(plan(g, "default", false, "moda"))
        println("PROBE N11 unique recovery kept: ${unique.exists()}; notices $notes")
        assertTrue(unique.exists())
    }

    // N13: ownership record deleted (player removed the plugins folder): no path forward.
    @Test
    fun missingOwnershipMustNotBlockForever() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val notes = mutableListOf<String>()
        val f = RealGameFolder(home, store, noNet, running = { false }, notice = { notes += it })
        f.apply(plan(g, "default", false, "moda"))
        deleteTree(g.resolve("BepInEx/plugins"))
        f.apply(plan(g, "default", false, "moda", "modb"))
        // Missing ownership requires explicit takeover; repeated apply alone must not adopt.
        f.takeOver(g.toString())
        f.apply(plan(g, "default", false, "modb"))
        println(
            "PROBE N13 modb placed: ${g.resolve("BepInEx/plugins/modb").exists()}; notices $notes"
        )
        assertTrue(g.resolve("BepInEx/plugins/modb").exists())
    }

    // N14: first-start takeover of a mod that NOMM had disabled (BepInEx/disabledPlugins).
    @Test
    fun adoptedDisabledModMustBePlacedWhenTurnedOn() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        g.resolve("BepInEx/disabledPlugins/Foo").createDirectories()
        g.resolve("BepInEx/disabledPlugins/Foo/Foo.dll").writeText("foo")
        val f = RealGameFolder(home, store, noNet, running = { false })
        val found = f.takeOver(g.toString())
        val id = found.single().first.id
        println("PROBE N14 adopted ${found.map { it.first.id to it.second.profiles }}")
        f.apply(GamePlan(g.toString(), "default", emptyMap(), false))
        f.apply(GamePlan(g.toString(), "default", mapOf(id to "takeover"), false))
        val placed = g.resolve("BepInEx/plugins/Foo/Foo.dll").exists()
        println("PROBE N14 turned on; placed in plugins: $placed; record ${record(g).entries}")
        assertTrue(placed)
    }
}
