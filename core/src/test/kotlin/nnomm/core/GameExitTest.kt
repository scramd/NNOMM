package nnomm.core

import java.nio.file.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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

/** The player can start and close the game without NNOMM. That alone must not change the game. */
class GameExitTest {
    private val root = Files.createTempDirectory("game-exit-")

    @AfterTest fun cleanup() = deleteTree(root)

    /** Records what NNOMM asks of the game folder, and when it has handled the game exit. */
    private class RecordingFolder(private val real: GameFolder) : GameFolder by real {
        val exitHandled = CompletableDeferred<Unit>()
        val applied = CopyOnWriteArrayList<GamePlan>()
        val loaderInstalls = AtomicInteger()

        override suspend fun recoverPending() {
            real.recoverPending()
            exitHandled.complete(Unit)
        }

        override suspend fun apply(plan: GamePlan) {
            applied += plan
            real.apply(plan)
        }

        override suspend fun installLoader(folder: String) {
            loaderInstalls.incrementAndGet()
            real.installLoader(folder)
        }
    }

    /**
     * The mod "moda" is on in the profile, but the player removed its folder from the game by hand.
     * The player then plays and closes the game.
     */
    private suspend fun playWithRemovedMod(loaderPresent: Boolean, runningAtStart: Boolean) {
        val case = Files.createTempDirectory(root, "case-")
        val home = case.resolve("home")
        val game = case.resolve("game").createDirectories()
        game.resolve("NuclearOption.exe").writeText("")
        val source = case.resolve("source").createDirectories()
        source.resolve("a.dll").writeText("a")
        val store = RealModStore(home)
        store.put("moda", "1", DownloadedFile(source.toString()))
        val noNet =
            object : Downloader {
                override suspend fun download(
                    mod: CatalogMod,
                    version: ModVersion,
                    progress: (Int) -> Unit,
                ): DownloadedFile = error("No network")
            }
        val real = RealGameFolder(home, store, noNet, running = { false })
        real.apply(GamePlan(game.toString(), "default", mapOf("moda" to "1"), false))
        val placed = game.resolve("BepInEx/plugins/moda")
        assertTrue(real.applySucceeded, real.applyProblems.value.toString())
        assertTrue(placed.exists())
        deleteTree(placed)

        val folder = RecordingFolder(real)
        val gameRunning = MutableStateFlow(runningAtStart)
        val app =
            AppStore(
                AppState(
                    game = GameInfo(game.toString(), loaderPresent = loaderPresent),
                    gameRunning = runningAtStart,
                    settings = defaultSettings(),
                    catalog =
                        listOf(CatalogMod("moda", "moda", versions = listOf(ModVersion("1")))),
                    installed =
                        mapOf(
                            "moda" to
                                InstalledMod(
                                    "moda",
                                    versions = setOf("1"),
                                    defaultVersion = "1",
                                    profiles = mapOf("default" to ProfileMod(true, "1")),
                                )
                        ),
                ),
                Demo.io()
                    .copy(
                        modStore = store,
                        gameFolder = folder,
                        launcher =
                            object : GameLauncher {
                                override val running = gameRunning

                                override suspend fun start(state: AppState, withoutMods: Boolean) {}
                            },
                        persistence = null,
                    ),
            )
        try {
            withTimeout(30_000) {
                gameRunning.value = true
                app.state.first { it.gameRunning }
                gameRunning.value = false
                folder.exitHandled.await()
                app.awaitDiskIdle()
            }
            assertFalse(app.state.value.gameRunning)
        } finally {
            app.shutdown()
        }
        assertEquals(emptyList(), folder.applied.toList(), "Game exit alone applied a plan")
        assertEquals(0, folder.loaderInstalls.get(), "Game exit alone installed the mod loader")
        assertFalse(placed.exists(), "Game exit alone installed the stored mod")
    }

    @Test
    fun exitAfterStartFromSteamDoesNotChangeTheGame() = runBlocking {
        playWithRemovedMod(loaderPresent = true, runningAtStart = false)
    }

    @Test
    fun exitOfGameThatRanBeforeNnommDoesNotChangeTheGame() = runBlocking {
        playWithRemovedMod(loaderPresent = true, runningAtStart = true)
    }

    @Test
    fun exitDoesNotInstallMissingLoader() = runBlocking {
        playWithRemovedMod(loaderPresent = false, runningAtStart = false)
    }
}
