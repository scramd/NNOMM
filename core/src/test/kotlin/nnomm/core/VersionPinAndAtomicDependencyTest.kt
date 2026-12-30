package nnomm.core

import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import nnomm.core.demo.Demo
import nnomm.core.io.*
import nnomm.core.model.*
import nnomm.core.rules.*
import nnomm.core.store.AppStore

@OptIn(ExperimentalCoroutinesApi::class)
class VersionPinAndAtomicDependencyTest {
    private fun modWithVersions(
        id: String,
        name: String,
        vararg versions: ModVersion,
    ) = CatalogMod(id = id, name = name, versions = versions.toList())

    private fun fakeIo(
        failingIds: Set<String> = emptySet(),
        delayMs: Long = 0L,
    ): AppIo {
        val base = Demo.io()
        val stored = mutableMapOf<Pair<String, String>, Boolean>()
        val downloader =
            object : Downloader {
                override suspend fun download(
                    mod: CatalogMod,
                    version: ModVersion,
                    progress: (Int) -> Unit,
                ): DownloadedFile {
                    if (delayMs > 0) delay(delayMs)
                    if (mod.id in failingIds) error("Simulated network failure for ${mod.id}")
                    progress(50)
                    progress(100)
                    val tmp = Files.createTempFile("nnomm-test-", ".dll")
                    return DownloadedFile(tmp.toString()) { Files.deleteIfExists(tmp) }
                }
            }
        val modStore =
            object : ModStore by base.modStore {
                override suspend fun put(id: String, version: String, file: DownloadedFile) {
                    stored[id to version] = true
                }

                override suspend fun hasVersion(id: String, version: String): Boolean =
                    stored[id to version] == true || base.modStore.hasVersion(id, version)
            }
        return base.copy(downloader = downloader, modStore = modStore)
    }

    @Test
    fun pinIsPerProfileAndSkipsUpdateAllAndAutoUpdate() = runTest {
        val mod =
            modWithVersions(
                "alpha",
                "Alpha",
                ModVersion("1.0.0"),
                ModVersion("2.0.0"),
            )
        val initial =
            AppState(
                catalog = listOf(mod),
                profiles = listOf(Profile("default", "Default"), Profile("server", "Server")),
                profileId = "server",
                installed =
                    mapOf(
                        "alpha" to
                            InstalledMod(
                                id = "alpha",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles =
                                    mapOf(
                                        "default" to ProfileMod(true, "1.0.0"),
                                        "server" to ProfileMod(true, "1.0.0"),
                                    ),
                            )
                    ),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )
        val store = AppStore(initial, fakeIo(), backgroundScope)

        assertTrue(hasUpdate(store.state.value, "alpha", "server"))
        assertTrue(hasUpdate(store.state.value, "alpha", "default"))

        // Pin in "server" only.
        store.setPinned("alpha", true, "server")
        runCurrent()
        assertTrue(isPinned(store.state.value, "alpha", "server"))
        assertFalse(isPinned(store.state.value, "alpha", "default"))
        assertFalse(hasUpdate(store.state.value, "alpha", "server"))
        assertTrue(hasNewerVersion(store.state.value, "alpha", "server"))
        assertTrue(hasUpdate(store.state.value, "alpha", "default"))

        // updateAll in "server" must skip the pinned mod.
        store.updateAll()
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("1.0.0", verOf(store.state.value, "alpha", "server"))

        // Explicit single-mod update overrides the pin and unpins it.
        store.update("alpha")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("2.0.0", verOf(store.state.value, "alpha", "server"))
        assertFalse(isPinned(store.state.value, "alpha", "server"))

        // Switching to an older version automatically pins it in that profile.
        store.changeVersion("alpha", "1.0.0", "server")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("1.0.0", verOf(store.state.value, "alpha", "server"))
        assertTrue(isPinned(store.state.value, "alpha", "server"))
        assertFalse(hasUpdate(store.state.value, "alpha", "server"))

        // Unpinning restores update eligibility.
        store.setPinned("alpha", false, "server")
        runCurrent()
        assertTrue(hasUpdate(store.state.value, "alpha", "server"))

        // In "default" profile (unpinned), updateAll updates alpha to 2.0.0.
        store.useProfile("default")
        runCurrent()
        store.updateAll()
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("2.0.0", verOf(store.state.value, "alpha", "default"))
    }

    @Test
    fun installAbortsAtomicallyWhenDependencyFails() = runTest {
        val depMissing = modWithVersions("dep-missing", "Missing Dep", ModVersion("1.0.0"))
        val depExisting = modWithVersions("dep-existing", "Existing Dep", ModVersion("1.0.0"))
        val parent =
            modWithVersions(
                "parent",
                "Parent Mod",
                ModVersion(
                    "1.0.0",
                    dependencies =
                        listOf(PackageReference("dep-missing"), PackageReference("dep-existing")),
                ),
            )
        val initial =
            AppState(
                catalog = listOf(depMissing, depExisting, parent),
                profiles = listOf(Profile("default", "Default")),
                profileId = "default",
                installed =
                    mapOf(
                        "dep-existing" to
                            InstalledMod(
                                id = "dep-existing",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                            )
                    ),
                settings =
                    SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )
        val store = AppStore(initial, fakeIo(failingIds = setOf("dep-missing")), backgroundScope)

        store.install("parent")
        advanceTimeBy(2000)
        runCurrent()

        // Parent must NOT be installed; existing dep must remain OFF.
        assertNull(store.state.value.installed["parent"])
        assertNull(store.state.value.installed["dep-missing"])
        assertFalse(isOn(store.state.value, "dep-existing"))
        assertTrue(
            store.state.value.toasts.any {
                it.text.contains("Could not install Parent Mod") &&
                    it.text.contains("Missing Dep")
            }
        )
    }

    @Test
    fun updateInstallsNewDependencyAtomicallyAndKeepsOldVersionOnDepFailure() = runTest {
        val newDep = modWithVersions("new-dep", "New Dependency", ModVersion("1.0.0"))
        val mod =
            modWithVersions(
                "main",
                "Main Mod",
                ModVersion("1.0.0"),
                ModVersion("2.0.0", dependencies = listOf(PackageReference("new-dep"))),
            )
        val baseState =
            AppState(
                catalog = listOf(newDep, mod),
                profiles = listOf(Profile("default", "Default")),
                profileId = "default",
                installed =
                    mapOf(
                        "main" to
                            InstalledMod(
                                id = "main",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                            )
                    ),
                settings =
                    SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )

        // Case 1: New dependency fails -> old version 1.0.0 stays intact.
        val failingStore =
            AppStore(baseState, fakeIo(failingIds = setOf("new-dep")), backgroundScope)
        failingStore.update("main")
        advanceTimeBy(2000)
        runCurrent()
        assertEquals("1.0.0", verOf(failingStore.state.value, "main"))
        assertNull(failingStore.state.value.installed["new-dep"])
        assertTrue(
            failingStore.state.value.toasts.any {
                it.text.contains("Kept Main Mod on 1.0.0") && it.text.contains("New Dependency")
            }
        )

        // Case 2: Both succeed -> new dependency installed and enabled, main updated to 2.0.0.
        val okStore = AppStore(baseState, fakeIo(), backgroundScope)
        okStore.update("main")
        advanceTimeBy(2000)
        runCurrent()
        assertEquals("2.0.0", verOf(okStore.state.value, "main"))
        assertNotNull(okStore.state.value.installed["new-dep"])
        assertTrue(isOn(okStore.state.value, "new-dep"))
        assertEquals("1.0.0", verOf(okStore.state.value, "new-dep"))
    }
}
