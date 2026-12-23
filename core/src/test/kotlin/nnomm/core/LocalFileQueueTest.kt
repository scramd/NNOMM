package nnomm.core

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import nnomm.core.demo.Demo
import nnomm.core.io.*
import nnomm.core.model.*
import nnomm.core.store.AppStore

@OptIn(ExperimentalCoroutinesApi::class)
class LocalFileQueueTest {
    @Test
    fun replacementPreemptsTheEstimateAndItRestartsWithTheNewVersion() = runTest {
        val seed = Demo.state()
        val local = seed.installed.values.first { it.source == ModSource.LOCAL }
        val events = mutableListOf<String>()
        val mods = object : ModStore by Demo.io().modStore {
            override suspend fun unusedBytes(state: AppState): Long {
                if (state.installed.getValue(local.id).defaultVersion == local.defaultVersion) {
                    events += "scanning"
                    try {
                        awaitCancellation()
                    } finally {
                        events += "closed"
                    }
                }
                events += "recounted"
                return 4096
            }

            override suspend fun put(id: String, version: String, file: DownloadedFile) {
                events += "stored"
            }
        }
        AppStore(seed, Demo.io().copy(modStore = mods), backgroundScope).use { app ->
            app.refreshStoreUsage()
            runCurrent()
            assertEquals(listOf("scanning"), events)
            app.replaceLocal(local.id, "/sandbox/new.dll")
            assertTrue(app.state.value.replacing(local.id))
            app.replaceLocal(local.id, "/sandbox/other.dll")
            app.replaceLocal(local.id, "/sandbox/./new.dll")
            runCurrent()
            assertEquals(listOf("scanning", "closed", "stored", "recounted"), events)
            val state = app.state.value
            assertEquals(seed.installed.keys, state.installed.keys)
            assertEquals("new.dll", state.installed.getValue(local.id).fileName)
            assertEquals(LoadStatus.READY, state.storeScanStatus)
            assertEquals(4L, state.storeUnusedKb)
            assertTrue(state.localChanges.isEmpty())
        }
    }

    @Test
    fun dropsInterruptTheAutomaticCountAndRetryAfterFailure() = runTest {
        val demo = Demo.io()
        val files = mutableListOf<String>()
        var counting = false
        val mods = object : ModStore by demo.modStore {
            override suspend fun usedBytes(): Long {
                counting = true
                try {
                    awaitCancellation()
                } finally {
                    counting = false
                }
            }

            override suspend fun addLocal(path: String): Pair<CatalogMod, InstalledMod> {
                assertFalse(counting)
                files += path
                if (files.size == 1) error("Could not read the file")
                return demo.modStore.addLocal(path)
            }
        }
        val io = demo.copy(modStore = mods, logger = Logger { _, _ -> })
        AppStore(Demo.state(), io, backgroundScope).use { app ->
            val first = "/sandbox/First.dll"
            val second = "/sandbox/Second.dll"
            app.addLocal(first)
            runCurrent()
            assertTrue(app.state.value.localChanges.isEmpty())
            assertTrue(counting)
            app.addLocal(first)
            app.addLocal("/sandbox/./First.dll")
            app.addLocal(second)
            assertEquals(listOf("First.dll", "Second.dll"), app.state.value.localChanges.map { it.file.name })
            runCurrent()
            assertEquals(listOf(first, first, second), files)
            assertTrue(app.state.value.localChanges.isEmpty())
            assertTrue("local-first" in app.state.value.installed)
            assertTrue("local-second" in app.state.value.installed)
        }
    }

    @Test
    fun replacingAndAddingTheSameSourceAreDistinctActions() = runTest {
        val seed = Demo.state()
        val local = seed.installed.values.first { it.source == ModSource.LOCAL }
        AppStore(seed, Demo.io(), backgroundScope).use { app ->
            app.replaceLocal(local.id, "/sandbox/new.dll")
            app.addLocal("/sandbox/new.dll")
            assertEquals(2, app.state.value.localChanges.size)
            runCurrent()
            assertEquals("new.dll", app.state.value.installed.getValue(local.id).fileName)
            assertTrue("local-new" in app.state.value.installed)
        }
    }

    @Test
    fun uninstallDuringCopyDoesNotReportAReplacement() = runTest {
        val seed = Demo.state()
        val local = seed.installed.values.first { it.source == ModSource.LOCAL }
        val copying = CompletableDeferred<Unit>()
        val mods = object : ModStore by Demo.io().modStore {
            override suspend fun put(id: String, version: String, file: DownloadedFile) {
                copying.await()
            }
        }
        AppStore(seed, Demo.io().copy(modStore = mods), backgroundScope).use { app ->
            app.replaceLocal(local.id, "/sandbox/new.dll")
            runCurrent()
            app.uninstall(listOf(local.id))
            copying.complete(Unit)
            runCurrent()
            assertFalse(app.state.value.replacing(local.id))
            assertFalse(local.id in app.state.value.installed)
            assertTrue(app.state.value.toasts.none { it.text.startsWith("Replaced") })
            app.undo()
            runCurrent()
            assertEquals(local, app.state.value.installed[local.id])
        }
    }

    @Test
    fun placementRemainsVisibleAfterTheCopyUntilTheGameFolderIsReady() = runTest {
        val demo = Demo.io()
        val placement = CompletableDeferred<Unit>()
        val folder = object : GameFolder by demo.gameFolder {
            override suspend fun apply(plan: GamePlan) {
                placement.await()
            }
        }
        val state = AppState(game = GameInfo(folder = "/sandbox", loaderPresent = true))
        AppStore(state, demo.copy(gameFolder = folder), backgroundScope).use { app ->
            app.addLocal("/sandbox/Test.dll")
            runCurrent()
            assertTrue(app.state.value.localChanges.isEmpty())
            assertTrue(app.state.value.updatingGameFolder)
            placement.complete(Unit)
            runCurrent()
            assertFalse(app.state.value.updatingGameFolder)
        }
    }
}
