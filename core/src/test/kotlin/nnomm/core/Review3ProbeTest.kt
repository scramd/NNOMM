package nnomm.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.*
import java.nio.file.attribute.FileTime
import java.util.zip.*
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import nnomm.core.demo.*
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.settings.*
import nnomm.core.store.AppStore

/** Regression scenarios from the independent round-three review. */
class Review3ProbeTest {
    private val temporary = mutableListOf<Path>()

    private fun temp(p: String = "nnomm-r3-") =
        Files.createTempDirectory(p).also { temporary += listOf(it) }

    @AfterTest
    fun cleanup() {
        temporary.asReversed().forEach { root ->
            if (root.exists())
                Files.walk(root).use { files ->
                    files.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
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
        temp("nnomm-g-").also {
            it.resolve("NuclearOption.exe").writeText("")
            it.resolve("BepInEx/plugins").createDirectories()
        }

    private suspend fun payload(
        store: RealModStore,
        id: String,
        v: String,
        files: Map<String, String>,
    ) {
        val src = temp("nnomm-src-")
        files.forEach { (k, value) ->
            src.resolve(k).also { it.parent.createDirectories() }.writeText(value)
        }
        store.put(id, v, DownloadedFile(src.toString()))
    }

    private fun plan(game: Path, vararg ids: String) =
        GamePlan(game.toString(), "default", ids.associateWith { "1" }, false)

    private fun bytes(root: Path): Long =
        if (!root.exists()) 0
        else
            Files.walk(root).use { s ->
                s.filter { it.isRegularFile() }.mapToLong { it.fileSize() }.sum()
            }

    private fun installed(vararg ids: String) =
        ids.associateWith {
            InstalledMod(
                it,
                versions = setOf("1"),
                defaultVersion = "1",
                profiles = mapOf("default" to ProfileMod(true, "1")),
            )
        }

    private fun containsText(root: Path, text: String) =
        root.exists() &&
            Files.walk(root).use { s ->
                s.anyMatch {
                    it.isRegularFile() && runCatching { it.readText() }.getOrNull() == text
                }
            }

    @Test
    fun applyingModsDoesNotBackUpTheWholeCache() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        g.resolve("BepInEx/cache").createDirectories()
        g.resolve("BepInEx/cache/big.bin").writeBytes(ByteArray(1_000_000) { it.toByte() })
        val folder = RealGameFolder(home, store, noNet, running = { false })

        val plans =
            listOf(
                arrayOf("moda"),
                arrayOf("moda", "modb"),
                arrayOf("moda"),
                arrayOf("moda", "modb"),
            )
        for ((i, ids) in plans.withIndex()) {
            g.resolve("BepInEx/LogOutput.log").writeText("game run $i")
            folder.apply(plan(g, *ids))
            assertTrue(folder.applySucceeded, folder.applyProblems.value.toString())
            assertTrue(bytes(home.resolve("recovery")) < 1_000_000, "Cache copied on apply $i")
        }
        Files.list(home.resolve("recovery"))
            .use { it.toList() }
            .forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(0)) }
        store.clearUnused(
            AppState(
                game = GameInfo(g.toString()),
                installed = installed("moda", "modb"),
                settings = defaultSettings(),
            )
        )
        val after = bytes(home.resolve("recovery"))
        assertTrue(after < 1_000_000)
    }

    @Test
    fun unrelatedApplyPreservesAnEditedShippedFile() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a", "settings.json" to "default"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val folder = RealGameFolder(home, store, noNet, running = { false })
        folder.apply(plan(g, "moda"))
        val cfg = g.resolve("BepInEx/plugins/moda/settings.json")
        cfg.writeText("player choice")
        folder.apply(plan(g, "moda", "modb"))
        assertEquals("player choice", cfg.readText())
        assertFalse(containsText(home.resolve("player-files"), "player choice"))
        assertFalse(containsText(home.resolve("recovery"), "player choice"))
    }

    @Test
    fun deletedPlayerFileStaysDeleted() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val folder = RealGameFolder(home, store, noNet, running = { false })
        folder.apply(plan(g, "moda"))
        val extra = g.resolve("BepInEx/plugins/moda/cache.dat")
        extra.writeText("stale cache")
        folder.apply(plan(g, "moda", "modb"))
        assertTrue(extra.exists())
        extra.deleteExisting()
        folder.apply(plan(g, "moda"))
        assertFalse(extra.exists())
    }

    @Test
    fun missingStoreCopyDoesNotRemoveAWantedMod() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val notes = mutableListOf<String>()
        val folder =
            RealGameFolder(home, store, noNet, running = { false }, notice = { notes += it })
        folder.apply(plan(g, "moda", "modb"))
        deleteTree(store.version("moda", "1"))
        folder.apply(plan(g, "moda"))
        assertEquals("a", g.resolve("BepInEx/plugins/moda/a.dll").readText(), notes.toString())
    }

    @Test
    fun gameExitDoesNotReplaceThePlayersDeletedPluginsFolder() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        val running = MutableStateFlow(false)
        val launcher =
            object : GameLauncher {
                override val running = running

                override suspend fun start(state: AppState, withoutMods: Boolean) {}
            }
        val real = RealGameFolder(home, store, noNet, running = { running.value })
        val exitHandled = CompletableDeferred<Unit>()
        val folder =
            object : GameFolder by real {
                override suspend fun recoverPending() {
                    real.recoverPending()
                    exitHandled.complete(Unit)
                }
            }
        val initial =
            AppState(
                game = GameInfo(g.toString(), loaderPresent = true),
                settings = defaultSettings(),
                catalog = listOf(CatalogMod("moda", "A", versions = listOf(ModVersion("1")))),
                installed =
                    installed("moda").mapValues {
                        it.value.copy(profiles = mapOf("default" to ProfileMod(false, "1")))
                    },
            )
        val a =
            AppStore(
                initial,
                Demo.io()
                    .copy(
                        modStore = store,
                        gameFolder = folder,
                        launcher = launcher,
                        persistence = null,
                    ),
            )
        try {
            a.setOn(listOf("moda"), true)
            a.awaitDiskIdle()
            assertTrue(g.resolve("BepInEx/plugins/moda/a.dll").exists())
            deleteTree(g.resolve("BepInEx/plugins"))
            running.value = true
            withTimeout(5000) { while (!a.state.value.gameRunning) delay(20) }
            running.value = false
            withTimeout(5000) { exitHandled.await() }
            a.awaitDiskIdle()
            assertFalse(a.state.value.gameRunning)
            assertFalse(g.resolve("BepInEx/plugins/moda/a.dll").exists())
        } finally {
            a.shutdown()
        }
    }

    @Test
    fun unrelatedSymlinkAndLongPathDoNotBlockApply() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val folder = RealGameFolder(home, store, noNet, running = { false })
        folder.apply(plan(g, "moda"))
        Files.createSymbolicLink(g.resolve("BepInEx/cache-link"), temp())
        folder.apply(plan(g, "moda", "modb"))
        assertTrue(g.resolve("BepInEx/plugins/modb").exists())

        val g2 = game()
        val base = g2.resolve("BepInEx/config")
        var dir = base
        while (dir.toString().length < 170) dir = dir.resolve("d".repeat(40))
        dir.createDirectories()
        val file = dir.resolve("x".repeat(220 - dir.toString().length) + ".cfg")
        file.writeText("player config")
        assertTrue(file.toString().length < 240)
        folder.apply(plan(g2, "moda"))
        assertEquals("player config", file.readText())
        assertTrue(g2.resolve("BepInEx/plugins/moda").exists())
    }

    @Test
    fun packImportPreservesAnExistingLocalPayload() = runBlocking {
        val home = temp()
        val store = RealModStore(home)
        payload(store, "local-mine-dll-1234", "takeover", mapOf("Mine.dll" to "player bytes"))
        val zip = temp().resolve("friendly.nnommpack")
        ZipOutputStream(Files.newOutputStream(zip)).use { z ->
            z.putNextEntry(ZipEntry("pack.json"))
            z.write(
                """{"format":"NNOMM/1","pack":{"name":"p","by":"x","version":"takeover","items":[{"kind":"local","id":"local-mine-dll-1234"}]}}"""
                    .toByteArray()
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("mods/local-mine-dll-1234/Mine.dll"))
            z.write("stranger bytes".toByteArray())
            z.closeEntry()
        }
        val client = networkClient("probe")
        try {
            val packs = RealPacks(home, store, client)
            packs.read(zip).use { preview ->
                packs.selectedLocals(preview, preview.localFiles.keys)
            }
        } finally {
            client.close()
        }
        val now = store.version("local-mine-dll-1234", "takeover").resolve("Mine.dll").readText()
        assertEquals("player bytes", now)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun takeoverKeepsOtherProfileAndVersions() = runTest {
        val io = Demo.io()
        val folder =
            object : GameFolder by io.gameFolder {
                override suspend fun inspect(folder: String) = GameInfo(folder)

                override suspend fun takeOver(folder: String) =
                    listOf(
                        CatalogMod("m", "M", versions = listOf(ModVersion("1"))) to
                            InstalledMod(
                                "m",
                                versions = setOf("1"),
                                defaultVersion = "1",
                                profiles = mapOf("default" to ProfileMod(true, "1")),
                            )
                    )
            }
        val initial =
            AppState(
                settings = defaultSettings(),
                profiles = listOf(Profile("default", "Default"), Profile("p2", "Two")),
                catalog =
                    listOf(
                        CatalogMod("m", "M", versions = listOf(ModVersion("1"), ModVersion("2")))
                    ),
                installed =
                    mapOf(
                        "m" to
                            InstalledMod(
                                "m",
                                versions = setOf("1", "2"),
                                defaultVersion = "2",
                                profiles =
                                    mapOf(
                                        "default" to ProfileMod(true, "2"),
                                        "p2" to ProfileMod(true, "2"),
                                    ),
                            )
                    ),
            )
        val a = AppStore(initial, io.copy(gameFolder = folder, persistence = null), backgroundScope)
        a.takeOverExistingMods("/second/game")
        runCurrent()
        advanceUntilIdle()
        val m = a.state.value.installed.getValue("m")
        assertEquals(ProfileMod(true, "2"), m.profiles["p2"])
        assertEquals(setOf("1", "2"), m.versions)
        a.close()
    }

    @Test
    fun recoveryKeepsBothSettingsAndSavesWrittenAfterPromotion() = runBlocking {
        val home = temp()
        val g = game().toRealPath()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        payload(store, "modb", "1", mapOf("b.dll" to "b"))
        val folder = RealGameFolder(home, store, noNet, running = { false })
        folder.apply(plan(g, "moda"))
        val journals = home.resolve("game-transactions")
        val target = g.resolve("BepInEx/plugins/modb")
        interruptDisk({ it == "promoted" && hasJournal(journals, target) }) {
            folder.apply(plan(g, "moda", "modb"))
        }
        assertTrue(hasJournal(journals, target))
        assertEquals("b", target.resolve("b.dll").readText())
        // The player starts the game from Steam before NNOMM runs again.
        g.resolve("BepInEx/config").createDirectories()
        g.resolve("BepInEx/config/changed-in-game.cfg").writeText("player setting 42")
        g.resolve("BepInEx/plugins/modb/save.dat").writeText("player save 42")
        RealModStore(home) // any startup path runs recoverTransactions
        folder.recoverPending()
        assertFalse(hasJournal(journals))
        assertEquals(
            "player setting 42",
            g.resolve("BepInEx/config/changed-in-game.cfg").readText(),
        )
        val placement =
            json.decodeFromString<Placement>(
                g.resolve("BepInEx/plugins/.nnomm-state.json").readText()
            )
        assertTrue(placement.entries.values.any { it.id == "modb" })
        assertEquals("player save 42", g.resolve("BepInEx/plugins/modb/save.dat").readText())
    }

    private suspend fun openWhileRunning(home: Path, g: Path, state: AppState) {
        val settings = defaultSettings()
        val general =
            settings.general +
                mapOf(
                    "gamePath" to JsonPrimitive(g.toString()),
                    "sources" to JsonPrimitive("http://127.0.0.1:9/none"),
                    "checkUpdates" to JsonPrimitive("Only when I ask"),
                )
        RealPersistence(home)
            .save(
                state.copy(
                    settings = settings.copy(general = general),
                    game = GameInfo(g.toString()),
                )
            )
        withFakeGame {
            detectedGame(temp("nnomm-proc-")) {
                val runtime = RealRuntime.open(home)
                try {
                    assertTrue(runtime.store.state.value.gameRunning)
                    assertEquals(state.installed.keys, runtime.store.state.value.installed.keys)
                } finally {
                    runtime.shutdown()
                }
            }
        }
    }

    @Test
    fun startupDoesNotTakeOverLooseModsWhileGameRuns() = runBlocking {
        val g = game()
        val mod = g.resolve("BepInEx/plugins/Mod.dll").apply { writeText("mod") }
        openWhileRunning(temp(), g, AppState(firstStart = FirstStart(true)))
        assertEquals("mod", mod.readText())
    }

    @Test
    fun trailingSpaceInRegistryNameDoesNotBlockDownload() = runBlocking {
        val home = temp()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok.dll") { ex ->
            val body = "MZ fake".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()
        val client = networkClient("probe")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val mod =
                decodeRegistry(
                        """[{"id":"byt0rpilot.MissileScreen","displayName":"M","artifacts":[{"fileName":"MissileScreen-v1.2.0.dll ","version":"1.2.0","downloadUrl":"$base/ok.dll"}]}]"""
                    )
                    .single()
            val d = RealDownloader(client, home)
            d.download(mod, mod.versions.single()) {}
                .use { assertEquals("MZ fake", Path.of(it.path).readText()) }
        } finally {
            server.stop(0)
            client.close()
        }
    }

    @Test
    fun failedMetadataIsRetriedOnlyAfterTheCooldown() = runBlocking {
        val home = temp()
        var heads = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/m.dll") { ex ->
            heads++
            if (heads == 1) ex.sendResponseHeaders(503, -1)
            else {
                ex.responseHeaders.add("Content-Length", "4096")
                ex.sendResponseHeaders(200, -1)
            }
            ex.close()
        }
        server.start()
        val client = networkClient("probe")
        try {
            val v = ModVersion("1", downloadUrl = "http://127.0.0.1:${server.address.port}/m.dll")
            val mod = CatalogMod("m", "M", versions = listOf(v))
            val firstCache = RealMetaSource(client, home)
            firstCache.metadata(mod, v)
            firstCache.shutdown()
            val secondCache = RealMetaSource(client, home)
            val second = secondCache.metadata(mod, v)
            secondCache.shutdown()
            assertNull(second.sizeKb)
            assertEquals(1, heads)
            home
                .resolve("head.json")
                .writeText(
                    home
                        .resolve("head.json")
                        .readText()
                        .replace(Regex("\"retryAfter\"\\s*:\\s*\\d+"), "\"retryAfter\":1")
                )
            val retried = RealMetaSource(client, home)
            assertEquals(4, retried.metadata(mod, v).sizeKb)
            retried.shutdown()
            assertEquals(2, heads)
        } finally {
            server.stop(0)
            client.close()
        }
    }

    @Test
    fun installingAddonFirstDoesNotBlockItsParent() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "parent", "1", mapOf("parent.dll" to "p"))
        payload(store, "child", "1", mapOf("child.nobp" to "c"))
        val catalog =
            listOf(
                CatalogMod("parent", "Parent", versions = listOf(ModVersion("1"))),
                CatalogMod(
                    "child",
                    "Child",
                    versions =
                        listOf(
                            ModVersion(
                                "1",
                                type = ModType.ADDON,
                                extends = PackageReference("parent", "1"),
                            )
                        ),
                ),
            )
        val notes = mutableListOf<String>()
        val folder =
            RealGameFolder(
                home,
                store,
                noNet,
                catalog = { catalog },
                running = { false },
                notice = { notes += it },
            )
        folder.apply(plan(g, "child")) // the smaller add-on download finishes first
        folder.apply(plan(g, "parent", "child"))
        val placed = g.resolve("BepInEx/plugins/parent/parent.dll").exists()
        folder.apply(plan(g)) // turn both off
        folder.apply(plan(g, "parent"))
        val later = g.resolve("BepInEx/plugins/parent/parent.dll").exists()
        assertTrue(placed, notes.toString())
        assertTrue(later, notes.toString())
    }

    @Test
    fun startupLeavesThePendingRollbackUntouchedWhileTheGameRuns() = runBlocking {
        val home = temp()
        val g = game().toRealPath()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        val folder = RealGameFolder(home, store, noNet, running = { false })
        folder.apply(plan(g, "moda"))
        val target = g.resolve("BepInEx/plugins/moda")
        val journals = home.resolve("game-transactions")
        assertEquals("a", target.resolve("a.dll").readText())
        interruptDisk({ it == "old-moved" && hasJournal(journals, target) }) {
            folder.apply(plan(g))
        }
        assertFalse(target.exists())
        assertTrue(hasJournal(journals, target))
        val before = recoverySnapshot(g)
        val pending = recoverySnapshot(journals)
        openWhileRunning(home, g, AppState(installed = installed("moda")))
        assertEquals(before, recoverySnapshot(g), "Startup changed game files while running")
        assertEquals(pending, recoverySnapshot(journals), "Startup replayed the journal early")

        // Positive control: the same journal can be replayed after the fake game exits.
        folder.recoverPending()
        assertEquals("a", target.resolve("a.dll").readText())
        assertFalse(hasJournal(journals))
    }
}
