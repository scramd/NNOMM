package nnomm.core

import java.nio.file.*
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import nnomm.core.demo.Demo
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.settings.defaultSettings
import nnomm.core.store.AppStore

/** Takeover, player files and blocked entries, with a real store and game folder. */
class Review5ProbeTest {
    private val roots = mutableListOf<Path>()

    private fun temp(p: String = "r5-") = Files.createTempDirectory(p).also { roots.add(it) }

    @AfterTest
    fun cleanup() {
        roots.asReversed().forEach { deleteTree(it) }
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

    private fun plan(g: Path, versions: Map<String, String>, profile: String = "default") =
        GamePlan(g.toString(), profile, versions, false)

    private fun where(root: Path, text: String): List<String> =
        if (!root.exists()) emptyList()
        else
            Files.walk(root).use { s ->
                s.filter { it.isRegularFile() && runCatching { it.readText() }.getOrNull() == text }
                    .map { root.relativize(it).toString() }
                    .toList()
            }

    private fun copyDir(from: Path, to: Path) {
        Files.walk(from).use { s ->
            s.forEach { p ->
                val t = to.resolve(from.relativize(p).toString())
                if (p.isDirectory()) t.createDirectories() else Files.copy(p, t)
            }
        }
    }

    // The player moved the game folder, for example to another Steam library.
    @Test
    fun movedGameFolderTakeoverRecognisesOwnMods() = runBlocking {
        val home = temp()
        val g1 = game()
        val store = RealModStore(home)
        payload(store, "moda", "1", mapOf("a.dll" to "a"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        f.apply(plan(g1, mapOf("moda" to "1")))
        val g2 = temp("moved-")
        copyDir(g1, g2)
        f.apply(plan(g2, mapOf("moda" to "1")))
        assertFalse(f.applySucceeded, "A folder that was not taken over must not be changed")
        val found = f.takeOver(g2.toString())
        assertEquals(
            listOf("moda" to "1"),
            found.map { it.first.id to it.second.defaultVersion },
            "own registry mod re-adopted as a local copy",
        )
        f.apply(plan(g2, mapOf("moda" to "1")))
        assertTrue(f.applySucceeded, f.applyProblems.value.toString())
        // No adopted duplicate keeps the mod in the game after the player turns it off.
        f.apply(plan(g2, emptyMap()))
        assertTrue(f.applySucceeded, f.applyProblems.value.toString())
        assertFalse(g2.resolve("BepInEx/plugins/moda").exists())
        assertEquals("a", g1.resolve("BepInEx/plugins/moda/a.dll").readText())
    }

    // Home A applied; home B took over and applied; Take over must give A a way forward.
    @Test
    fun foreignApplyAfterOwnApplyLeavesTakeOverAWayForward() = runBlocking {
        val g = game()
        val ha = temp("ha-")
        val sa = RealModStore(ha)
        payload(sa, "moda", "1", mapOf("a.dll" to "a"))
        payload(sa, "modb", "1", mapOf("b.dll" to "b"))
        val fa = RealGameFolder(ha, sa, noNet, running = { false })
        fa.apply(plan(g, mapOf("moda" to "1")))
        val hb = temp("hb-")
        val fb = RealGameFolder(hb, RealModStore(hb), noNet, running = { false })
        val foundB = fb.takeOver(g.toString())
        fb.apply(plan(g, foundB.associate { it.first.id to it.second.defaultVersion }))
        fa.apply(plan(g, mapOf("moda" to "1", "modb" to "1")))
        assertFalse(fa.applySucceeded, "The other home owns the game folder now")
        assertFalse(g.resolve("BepInEx/plugins/modb").exists())
        fa.takeOver(g.toString())
        fa.apply(plan(g, mapOf("moda" to "1", "modb" to "1")))
        assertTrue(fa.applySucceeded, fa.applyProblems.value.toString())
        assertEquals("a", g.resolve("BepInEx/plugins/moda/a.dll").readText())
        assertEquals("b", g.resolve("BepInEx/plugins/modb/b.dll").readText())
    }

    // A player file next to a mod; the next version ships a file with the same name.
    @Test
    fun playerFileReplacedByNewShippedFileReturnsWithOldVersion() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "m", "1", mapOf("m.dll" to "one"))
        payload(store, "m", "2", mapOf("m.dll" to "two", "config.json" to "DEFAULT"))
        val f = RealGameFolder(home, store, noNet, running = { false })
        f.apply(plan(g, mapOf("m" to "1")))
        val cfg = g.resolve("BepInEx/plugins/m/config.json")
        cfg.writeText("PLAYER CONFIG")
        f.apply(plan(g, mapOf("m" to "2")))
        assertTrue(f.applySucceeded, f.applyProblems.value.toString())
        assertEquals("DEFAULT", cfg.readText())
        assertTrue(
            where(home.resolve("player-edits"), "PLAYER CONFIG").isNotEmpty(),
            "The replaced player file must be saved outside historical recovery",
        )
        f.apply(plan(g, mapOf("m" to "1")))
        assertEquals(
            "PLAYER CONFIG",
            cfg.readText(),
            "Returning to the old version must restore its saved player file",
        )
    }

    @Test
    fun pendingJournalBlocksOnlyItsEntry() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        payload(store, "a", "1", mapOf("a.dll" to "a"))
        payload(store, "b", "1", mapOf("b.dll" to "b"))
        val target = g.resolve("BepInEx/plugins/a")
        val batch =
            TransactionBatch(
                listOf(
                    DiskTransaction(
                        target.toString(),
                        null,
                        home.resolve("missing/old").toString(),
                        existed = true,
                        gameTarget = true,
                        phase = "old-moved",
                    )
                )
            )
        atomic(
            home.resolve("game-transactions/pending.txn"),
            json.encodeToString(TransactionBatch.serializer(), batch),
        )
        val f = RealGameFolder(home, store, noNet, running = { false })
        f.apply(plan(g, mapOf("a" to "1", "b" to "1")))
        assertFalse(target.exists())
        assertTrue(g.resolve("BepInEx/plugins/b/b.dll").exists())
        assertEquals(setOf("a"), f.applyProblems.value.keys)
        assertFalse(f.applySucceeded)
        assertTrue(home.resolve("game-transactions/pending.txn").exists(), "The journal is kept")
    }

    @Test
    fun takeoverUsesOnlyVerifiedShippedHashes() = runBlocking {
        val home = temp()
        val store = RealModStore(home)
        val src = temp()
        src.resolve("mod.dll").writeText("shipped")
        src.resolve("save.json").writeText("player")
        store.put("m", "1", DownloadedFile(src.toString(), PayloadOrigin.TAKEOVER))
        assertTrue(store.shippedHashes("m", "1").isEmpty())
        val proof =
            PayloadProvenance(
                PayloadOrigin.REGISTRY_DOWNLOAD,
                "verified-archive-hash",
                mapOf("mod.dll" to digest(src.resolve("mod.dll"))),
            )
        atomic(
            home.resolve("registry-payloads/m/1.json"),
            json.encodeToString(PayloadProvenance.serializer(), proof),
        )
        assertEquals(setOf("mod.dll"), store.shippedHashes("m", "1").keys)
    }

    private fun launcherWith(running: MutableStateFlow<Boolean>) =
        object : GameLauncher {
            override val running = running

            override suspend fun start(state: AppState, withoutMods: Boolean) {}
        }

    private fun stateWith(g: Path, loader: Boolean, vararg on: String) =
        AppState(
            game = GameInfo(g.toString(), loaderPresent = loader),
            settings = defaultSettings(),
            catalog = listOf(CatalogMod("moda", "moda", versions = listOf(ModVersion("1")))),
            installed =
                mapOf(
                    "moda" to
                        InstalledMod(
                            "moda",
                            versions = setOf("1"),
                            defaultVersion = "1",
                            profiles = mapOf("default" to ProfileMod("moda" in on, "1")),
                        )
                ),
        )

    // The "Take over" action must not reopen first start.
    @Test
    fun takeOverActionKeepsFirstStartComplete() = runBlocking {
        val home = temp()
        val g = game()
        g.resolve("BepInEx/plugins/Other.dll").writeText("other")
        val store = RealModStore(home)
        val f = RealGameFolder(home, store, noNet, running = { false })
        val a =
            AppStore(
                stateWith(g, true),
                Demo.io()
                    .copy(
                        modStore = store,
                        gameFolder = f,
                        launcher = launcherWith(MutableStateFlow(false)),
                        persistence = null,
                    ),
            )
        assertTrue(a.state.value.firstStart.complete)
        a.takeOverExistingMods(g.toString())
        withTimeout(10_000) { a.state.first { it.installed.size == 2 } }
        val complete = a.state.value.firstStart.complete
        a.shutdown()
        assertTrue(
            complete,
            "Take over put the app back into first start (overlays blocked, dialog on next start)",
        )
    }

    // Copied game folder with an old record, fresh home, explicit takeover.
    @Test
    fun staleRecordFromCopiedFolderDoesNotBlockSwitchingOff() = runBlocking {
        val g = game()
        val old = temp("old-")
        val os = RealModStore(old)
        payload(os, "acr", "1.2.0", mapOf("acr.dll" to "acr"))
        payload(os, "hud", "1", mapOf("hud.dll" to "hud"))
        RealGameFolder(old, os, noNet, running = { false })
            .apply(plan(g, mapOf("acr" to "1.2.0", "hud" to "1")))
        val home = temp()
        val f = RealGameFolder(home, RealModStore(home), noNet, running = { false })
        val found = f.takeOver(g.toString())
        val on = found.associate { it.first.id to it.second.defaultVersion }
        val hud = found.single { it.first.name == "hud" }.first.id
        f.apply(plan(g, on - hud))
        assertTrue(f.applySucceeded, f.applyProblems.value.toString())
        assertFalse(g.resolve("BepInEx/plugins/hud").exists())
        assertEquals("acr", g.resolve("BepInEx/plugins/acr/acr.dll").readText())
    }

    // Profile change of a loose taken-over file with an edit: edit must follow its profile.
    @Test
    fun looseEditReturnsWithItsProfile() = runBlocking {
        val home = temp()
        val g = game()
        val file = g.resolve("BepInEx/plugins/Mine.dll")
        file.writeText("original")
        val store = RealModStore(home)
        val f = RealGameFolder(home, store, noNet, running = { false })
        val id = f.takeOver(g.toString()).single().first.id
        file.writeText("EDIT IN DEFAULT")
        f.apply(plan(g, mapOf(id to "takeover"), "other"))
        assertEquals("original", file.readText(), "The edit belongs to the other profile")
        f.apply(plan(g, mapOf(id to "takeover"), "default"))
        assertEquals("EDIT IN DEFAULT", file.readText())
    }

    // Play refused because one entry failed: the player must learn why and how to go on.
    @Test
    fun playBlockedByFailedEntryExplainsWhy() = runBlocking {
        val home = temp()
        val g = game()
        val store = RealModStore(home)
        val f = RealGameFolder(home, store, noNet, running = { false })
        var started = false
        val launcher =
            object : GameLauncher {
                override val running = MutableStateFlow(false)

                override suspend fun start(state: AppState, withoutMods: Boolean) {
                    started = true
                }
            }
        val a =
            AppStore(
                stateWith(g, true, "moda"),
                Demo.io()
                    .copy(modStore = store, gameFolder = f, launcher = launcher, persistence = null),
            )
        a.play()
        withTimeout(10_000) { a.state.first { s -> s.toasts.any { it.action == "Turn off" } } }
        val toasts = a.state.value.toasts.map { it.text + " [" + it.action + "]" }
        assertFalse(started)
        assertTrue(toasts.any { it.contains("stored files are missing") && it.contains("Retry") })
        val turnOff = a.state.value.toasts.single { it.action == "Turn off" }
        a.runToast(turnOff.id)
        a.awaitDiskIdle()
        assertFalse(a.state.value.installed.getValue("moda").profiles.getValue("default").on)
        assertTrue(f.applySucceeded, "Turning off the failed mod must unblock the profile")
        a.shutdown()
    }
}
