package nnomm.core

import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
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
        failingIds: MutableSet<String> = mutableSetOf(),
        delayMs: Long = 0L,
        downloadCalls: AtomicInteger = AtomicInteger(0),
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
                    downloadCalls.incrementAndGet()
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
    fun pinIsPerProfileSurvivesNewProfileAndSkipsUpdateAll() = runTest {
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

        store.setPinned("alpha", true, "server")
        runCurrent()
        assertTrue(isPinned(store.state.value, "alpha", "server"))
        assertFalse(isPinned(store.state.value, "alpha", "default"))
        assertFalse(hasUpdate(store.state.value, "alpha", "server"))
        assertTrue(hasNewerVersion(store.state.value, "alpha", "server"))

        // newProfile(copyCurrent = true) preserves pin state.
        val cloned = store.newProfile("Server Clone", copyCurrent = true, activate = false)
        runCurrent()
        assertTrue(isPinned(store.state.value, "alpha", cloned))

        // updateAll in "server" skips the pinned mod.
        store.updateAll()
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("1.0.0", verOf(store.state.value, "alpha", "server"))

        // Explicit single-mod update overrides the pin and clears it.
        store.update("alpha")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("2.0.0", verOf(store.state.value, "alpha", "server"))
        assertFalse(isPinned(store.state.value, "alpha", "server"))

        // Switching to an older version pins it in that profile.
        store.changeVersion("alpha", "1.0.0", "server")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("1.0.0", verOf(store.state.value, "alpha", "server"))
        assertTrue(isPinned(store.state.value, "alpha", "server"))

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
    fun installAbortsAtomicallyClearsStuckDownloadsAndRetriesAtomically() = runTest {
        val depMissing = modWithVersions("dep-missing", "Missing Dep", ModVersion("1.0.0"))
        val depOk = modWithVersions("dep-ok", "Ok Dep", ModVersion("1.0.0"))
        val depExisting = modWithVersions("dep-existing", "Existing Dep", ModVersion("1.0.0"))
        val parent =
            modWithVersions(
                "parent",
                "Parent Mod",
                ModVersion(
                    "1.0.0",
                    dependencies =
                        listOf(
                            PackageReference("dep-missing"),
                            PackageReference("dep-ok"),
                            PackageReference("dep-existing"),
                        ),
                ),
            )
        val initial =
            AppState(
                catalog = listOf(depMissing, depOk, depExisting, parent),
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
                settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )
        val failing = mutableSetOf("dep-missing")
        val store = AppStore(initial, fakeIo(failingIds = failing), backgroundScope)

        store.install("parent")
        advanceTimeBy(2000)
        runCurrent()

        // Parent must NOT be installed; existing dep stays OFF; NO active downloads stuck!
        assertNull(store.state.value.installed["parent"])
        assertNull(store.state.value.installed["dep-missing"])
        assertNull(store.state.value.installed["dep-ok"])
        assertFalse(isOn(store.state.value, "dep-existing"))
        assertTrue(store.state.value.downloads.none { it.status == DownloadStatus.ACTIVE })
        assertTrue(
            store.state.value.toasts.any {
                it.text.contains("Could not install Parent Mod") &&
                    it.text.contains("Missing Dep")
            }
        )

        // Retrying the failed parent while dependency still fails must NOT bypass atomicity.
        val failedParent = store.state.value.downloads.first { it.id == "parent" && it.error != null }
        store.retryDownload(failedParent)
        advanceTimeBy(2000)
        runCurrent()
        assertNull(store.state.value.installed["parent"])

        // Once dependency recovers, retrying the failed dependency row resumes the parent batch!
        failing.clear()
        val failedDep =
            store.state.value.downloads.first { it.id == "dep-missing" && it.error != null }
        store.retryDownload(failedDep)
        advanceTimeBy(2000)
        runCurrent()
        assertNotNull(store.state.value.installed["parent"])
        assertNotNull(store.state.value.installed["dep-missing"])
        assertNotNull(store.state.value.installed["dep-ok"])
        assertTrue(isOn(store.state.value, "parent"))
        assertTrue(isOn(store.state.value, "dep-existing"))
    }

    @Test
    fun concurrentInstallsAndUpdateAllShareDependencyWithoutDroppingEitherMod() = runTest {
        val shared = modWithVersions("shared", "Shared Framework", ModVersion("1.0.0"))
        val modA =
            modWithVersions(
                "mod-a",
                "Mod A",
                ModVersion("1.0.0", dependencies = listOf(PackageReference("shared"))),
            )
        val modB =
            modWithVersions(
                "mod-b",
                "Mod B",
                ModVersion("1.0.0", dependencies = listOf(PackageReference("shared"))),
            )
        val initial =
            AppState(
                catalog = listOf(shared, modA, modB),
                profiles = listOf(Profile("default", "Default")),
                profileId = "default",
                settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )
        val calls = AtomicInteger(0)
        val store = AppStore(initial, fakeIo(delayMs = 200, downloadCalls = calls), backgroundScope)

        store.install("mod-a")
        store.install("mod-b")
        advanceTimeBy(2000)
        runCurrent()

        assertNotNull(store.state.value.installed["shared"])
        assertNotNull(store.state.value.installed["mod-a"])
        assertNotNull(store.state.value.installed["mod-b"])
        assertTrue(isOn(store.state.value, "mod-a"))
        assertTrue(isOn(store.state.value, "mod-b"))
        // Shared dependency downloaded once, not twice.
        assertEquals(3, calls.get())
    }

    @Test
    fun updateRespectsPinnedAndPackDependenciesAndPreservesOffDependencies() = runTest {
        val pinnedDep =
            modWithVersions("pinned-dep", "Pinned Dep", ModVersion("1.0.0"), ModVersion("2.0.0"))
        val offDep = modWithVersions("off-dep", "Off Dep", ModVersion("1.0.0"))
        val newDep = modWithVersions("new-dep", "New Dep", ModVersion("1.0.0"))
        val blockedParent =
            modWithVersions(
                "blocked",
                "Blocked Parent",
                ModVersion("1.0.0"),
                ModVersion(
                    "2.0.0",
                    dependencies = listOf(PackageReference("pinned-dep", "2.0.0")),
                ),
            )
        val okParent =
            modWithVersions(
                "ok-parent",
                "Ok Parent",
                ModVersion("1.0.0", dependencies = listOf(PackageReference("off-dep"))),
                ModVersion(
                    "2.0.0",
                    dependencies =
                        listOf(PackageReference("off-dep"), PackageReference("new-dep")),
                ),
            )
        val initial =
            AppState(
                catalog = listOf(pinnedDep, offDep, newDep, blockedParent, okParent),
                profiles = listOf(Profile("default", "Default")),
                profileId = "default",
                installed =
                    mapOf(
                        "pinned-dep" to
                            InstalledMod(
                                "pinned-dep",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(true, "1.0.0", pinned = true)),
                            ),
                        "off-dep" to
                            InstalledMod(
                                "off-dep",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                            ),
                        "blocked" to
                            InstalledMod(
                                "blocked",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                            ),
                        "ok-parent" to
                            InstalledMod(
                                "ok-parent",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                            ),
                    ),
                settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )
        val store = AppStore(initial, fakeIo(), backgroundScope)

        // Updating blockedParent must refuse rather than override pinned-dep.
        store.update("blocked")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("1.0.0", verOf(store.state.value, "blocked"))
        assertEquals("1.0.0", verOf(store.state.value, "pinned-dep"))
        assertTrue(isPinned(store.state.value, "pinned-dep"))
        assertTrue(store.state.value.toasts.any { it.text.contains("you keep 1.0.0") })

        // Updating okParent installs and enables new-dep, but keeps pre-existing off-dep OFF.
        store.update("ok-parent")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("2.0.0", verOf(store.state.value, "ok-parent"))
        assertTrue(isOn(store.state.value, "new-dep"))
        assertFalse(isOn(store.state.value, "off-dep"))
    }

    @Test
    fun updateRepairsMissingFileDependencyAndCancelCleansBatch() = runTest {
        val missingDep = modWithVersions("dep-file", "Dep File", ModVersion("1.0.0"))
        val mod =
            modWithVersions(
                "main",
                "Main Mod",
                ModVersion("1.0.0"),
                ModVersion("2.0.0", dependencies = listOf(PackageReference("dep-file"))),
            )
        val initial =
            AppState(
                catalog = listOf(missingDep, mod),
                profiles = listOf(Profile("default", "Default")),
                profileId = "default",
                installed =
                    mapOf(
                        "dep-file" to
                            InstalledMod(
                                "dep-file",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                                fileMissing = true,
                            ),
                        "main" to
                            InstalledMod(
                                "main",
                                versions = setOf("1.0.0"),
                                defaultVersion = "1.0.0",
                                profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                            ),
                    ),
                settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )
        val store = AppStore(initial, fakeIo(delayMs = 200), backgroundScope)

        // Start update, then cancel mid-flight -> nothing committed, no stuck downloads.
        store.update("main")
        runCurrent()
        store.cancelDownload("main")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("1.0.0", verOf(store.state.value, "main"))
        assertTrue(store.state.value.installed["dep-file"]!!.fileMissing)
        assertTrue(store.state.value.downloads.isEmpty())

        // Start update again and let it complete -> dep-file repaired and main updated to 2.0.0.
        store.update("main")
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("2.0.0", verOf(store.state.value, "main"))
        assertFalse(store.state.value.installed["dep-file"]!!.fileMissing)
    }

    @Test
    fun offlineChangeVersionDoesNotShowFalseChangingToast() = runTest {
        val mod = modWithVersions("alpha", "Alpha", ModVersion("1.0.0"), ModVersion("2.0.0"))
        val initial =
            AppState(
                catalog = listOf(mod),
                profiles = listOf(Profile("default", "Default")),
                profileId = "default",
                installed =
                    mapOf(
                        "alpha" to
                            InstalledMod(
                                "alpha",
                                versions = setOf("2.0.0"),
                                defaultVersion = "2.0.0",
                                profiles = mapOf("default" to ProfileMod(true, "2.0.0")),
                            )
                    ),
                connection = CatalogConnection(ConnectionKind.OFFLINE, 1L),
            )
        val store = AppStore(initial, fakeIo(), backgroundScope)
        store.changeVersion("alpha", "1.0.0")
        runCurrent()
        assertTrue(store.state.value.toasts.none { it.text.startsWith("Changing") })
        assertEquals("2.0.0", verOf(store.state.value, "alpha"))
    }

    @Test
    fun repairMissingDependencyKeepsPinnedVersionInsteadOfDowngradingToMinimum() = runTest {
        val dep = modWithVersions("dep", "Dep", ModVersion("1.0.0"), ModVersion("1.5.0"))
        val parent =
            modWithVersions(
                "parent",
                "Parent",
                ModVersion("1.0.0", dependencies = listOf(PackageReference("dep", "1.0.0"))),
            )
        val initial =
            AppState(
                catalog = listOf(dep, parent),
                profiles = listOf(Profile("default", "Default")),
                profileId = "default",
                installed =
                    mapOf(
                        "dep" to
                            InstalledMod(
                                "dep",
                                versions = setOf("1.5.0"),
                                defaultVersion = "1.5.0",
                                profiles = mapOf("default" to ProfileMod(true, "1.5.0", pinned = true)),
                                fileMissing = true,
                            )
                    ),
                settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                connection = CatalogConnection(ConnectionKind.READY, 1L),
            )
        val store = AppStore(initial, fakeIo(), backgroundScope)

        store.install("parent")
        advanceTimeBy(1000)
        runCurrent()

        assertEquals("1.5.0", verOf(store.state.value, "dep"))
        assertTrue(isPinned(store.state.value, "dep"))
        assertFalse(store.state.value.installed["dep"]!!.fileMissing)
        assertNotNull(store.state.value.installed["parent"])
    }

    @Test
    fun slowerBatchDoesNotDowngradeNewerSharedDependencyAndUndoPreservesSameProfileUsers() =
        runTest {
            val dep =
                modWithVersions(
                    "dep",
                    "Dep",
                    ModVersion("1.0.0"),
                    ModVersion("1.2.0"),
                    ModVersion("1.5.0"),
                )
            val modA =
                modWithVersions(
                    "mod-a",
                    "Mod A",
                    ModVersion("1.0.0"),
                    ModVersion("2.0.0", dependencies = listOf(PackageReference("dep", "1.2.0"))),
                )
            val modB =
                modWithVersions(
                    "mod-b",
                    "Mod B",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("dep", "1.2.0"))),
                )
            val initial =
                AppState(
                    catalog = listOf(dep, modA, modB),
                    profiles = listOf(Profile("default", "Default")),
                    profileId = "default",
                    installed =
                        mapOf(
                            "dep" to
                                InstalledMod(
                                    "dep",
                                    versions = setOf("1.0.0"),
                                    defaultVersion = "1.0.0",
                                    profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                                ),
                            "mod-a" to
                                InstalledMod(
                                    "mod-a",
                                    versions = setOf("1.0.0"),
                                    defaultVersion = "1.0.0",
                                    profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                                ),
                        ),
                    settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                    connection = CatalogConnection(ConnectionKind.READY, 1L),
                )
            val base = Demo.io()
            val stored = mutableMapOf<Pair<String, String>, Boolean>()
            val downloader =
                object : Downloader {
                    override suspend fun download(
                        mod: CatalogMod,
                        version: ModVersion,
                        progress: (Int) -> Unit,
                    ): DownloadedFile {
                        // Make mod-a slower than dep@1.5.0 so dep finishes first.
                        delay(if (mod.id == "mod-a") 300L else 50L)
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
            val store =
                AppStore(initial, base.copy(downloader = downloader, modStore = modStore), backgroundScope)

            // Update dep to 1.5.0 and mod-a to 2.0.0 (needs dep >= 1.2.0) concurrently.
            store.updateAll()
            advanceTimeBy(1000)
            runCurrent()

            assertEquals("2.0.0", verOf(store.state.value, "mod-a"))
            assertEquals("1.5.0", verOf(store.state.value, "dep"))

            // Now test Undo when two mods in the same profile share a newly installed dependency.
            val freshDep = modWithVersions("fresh-dep", "Fresh Dep", ModVersion("1.0.0"))
            val p1 =
                modWithVersions(
                    "p1",
                    "P1",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("fresh-dep"))),
                )
            val p2 =
                modWithVersions(
                    "p2",
                    "P2",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("fresh-dep"))),
                )
            val undoStore =
                AppStore(
                    AppState(
                        catalog = listOf(freshDep, p1, p2),
                        profiles = listOf(Profile("default", "Default")),
                        profileId = "default",
                        settings =
                            SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                        connection = CatalogConnection(ConnectionKind.READY, 1L),
                    ),
                    fakeIo(),
                    backgroundScope,
                )
            undoStore.install("p1")
            advanceTimeBy(500)
            runCurrent()
            val p1UndoToast = undoStore.state.value.toasts.last { it.action == "Undo" }
            undoStore.install("p2")
            advanceTimeBy(500)
            runCurrent()

            // Undo p1 after p2 is installed and enabled: p1 leaves, fresh-dep stays ON for p2!
            undoStore.runToast(p1UndoToast.id)
            advanceTimeBy(500)
            runCurrent()
            assertNull(undoStore.state.value.installed["p1"])
            assertNotNull(undoStore.state.value.installed["fresh-dep"])
            assertTrue(isOn(undoStore.state.value, "fresh-dep"))
            assertTrue(isOn(undoStore.state.value, "p2"))

            // Undo of p1 when p1 turned on a pre-existing OFF dep and p2 now uses it keeps dep ON.
            val existingDep = modWithVersions("ex-dep", "Existing Dep", ModVersion("1.0.0"))
            val a1 =
                modWithVersions(
                    "a1",
                    "A1",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("ex-dep"))),
                )
            val a2 =
                modWithVersions(
                    "a2",
                    "A2",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("ex-dep"))),
                )
            val prevDepStore =
                AppStore(
                    AppState(
                        catalog = listOf(existingDep, a1, a2),
                        profiles = listOf(Profile("default", "Default")),
                        profileId = "default",
                        installed =
                            mapOf(
                                "ex-dep" to
                                    InstalledMod(
                                        "ex-dep",
                                        versions = setOf("1.0.0"),
                                        defaultVersion = "1.0.0",
                                        profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                                    )
                            ),
                        settings =
                            SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                        connection = CatalogConnection(ConnectionKind.READY, 1L),
                    ),
                    fakeIo(),
                    backgroundScope,
                )
            prevDepStore.install("a1")
            advanceTimeBy(500)
            runCurrent()
            val a1Undo = prevDepStore.state.value.toasts.last { it.action == "Undo" }
            prevDepStore.install("a2")
            advanceTimeBy(500)
            runCurrent()
            prevDepStore.runToast(a1Undo.id)
            advanceTimeBy(500)
            runCurrent()
            assertNull(prevDepStore.state.value.installed["a1"])
            assertTrue(isOn(prevDepStore.state.value, "ex-dep"))
            assertTrue(isOn(prevDepStore.state.value, "a2"))

            // Undo of p1 while p2 is still downloading (already needing fresh-dep) keeps fresh-dep.
            val inflightStore =
                AppStore(
                    AppState(
                        catalog = listOf(freshDep, p1, p2),
                        profiles = listOf(Profile("default", "Default")),
                        profileId = "default",
                        settings =
                            SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                        connection = CatalogConnection(ConnectionKind.READY, 1L),
                    ),
                    fakeIo(delayMs = 200),
                    backgroundScope,
                )
            inflightStore.install("p1")
            advanceTimeBy(1000)
            runCurrent()
            val inflightUndo = inflightStore.state.value.toasts.last { it.action == "Undo" }
            inflightStore.install("p2")
            runCurrent()
            // Undo p1 while p2 is actively downloading.
            inflightStore.runToast(inflightUndo.id)
            advanceTimeBy(1000)
            runCurrent()
            assertNull(inflightStore.state.value.installed["p1"])
            assertNotNull(inflightStore.state.value.installed["fresh-dep"])
            assertTrue(isOn(inflightStore.state.value, "fresh-dep"))
            assertTrue(isOn(inflightStore.state.value, "p2"))

            // Undo of a transitive dependency chain (P -> A -> B, A & B pre-installed OFF) turns BOTH off.
            val depB = modWithVersions("chain-b", "Chain B", ModVersion("1.0.0"))
            val depA =
                modWithVersions(
                    "chain-a",
                    "Chain A",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("chain-b"))),
                )
            val topP =
                modWithVersions(
                    "chain-p",
                    "Chain P",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("chain-a"))),
                )
            val chainStore =
                AppStore(
                    AppState(
                        catalog = listOf(depB, depA, topP),
                        profiles = listOf(Profile("default", "Default")),
                        profileId = "default",
                        installed =
                            mapOf(
                                "chain-b" to
                                    InstalledMod(
                                        "chain-b",
                                        versions = setOf("1.0.0"),
                                        defaultVersion = "1.0.0",
                                        profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                                    ),
                                "chain-a" to
                                    InstalledMod(
                                        "chain-a",
                                        versions = setOf("1.0.0"),
                                        defaultVersion = "1.0.0",
                                        profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                                    ),
                            ),
                        settings =
                            SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                        connection = CatalogConnection(ConnectionKind.READY, 1L),
                    ),
                    fakeIo(),
                    backgroundScope,
                )
            chainStore.install("chain-p")
            advanceTimeBy(500)
            runCurrent()
            assertTrue(isOn(chainStore.state.value, "chain-p"))
            assertTrue(isOn(chainStore.state.value, "chain-a"))
            assertTrue(isOn(chainStore.state.value, "chain-b"))
            chainStore.undo()
            advanceTimeBy(500)
            runCurrent()
            assertNull(chainStore.state.value.installed["chain-p"])
            assertFalse(isOn(chainStore.state.value, "chain-a"))
            assertFalse(isOn(chainStore.state.value, "chain-b"))

            // Undo of P -> pre-existing OFF A -> newly installed B removes B and turns A off.
            val newLeafB = modWithVersions("leaf-b", "Leaf B", ModVersion("1.0.0"))
            val offMidA =
                modWithVersions(
                    "mid-a",
                    "Mid A",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("leaf-b"))),
                )
            val rootP =
                modWithVersions(
                    "root-p",
                    "Root P",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("mid-a"))),
                )
            val mixedNewStore =
                AppStore(
                    AppState(
                        catalog = listOf(newLeafB, offMidA, rootP),
                        profiles = listOf(Profile("default", "Default")),
                        profileId = "default",
                        installed =
                            mapOf(
                                "mid-a" to
                                    InstalledMod(
                                        "mid-a",
                                        versions = setOf("1.0.0"),
                                        defaultVersion = "1.0.0",
                                        profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                                    )
                            ),
                        settings =
                            SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                        connection = CatalogConnection(ConnectionKind.READY, 1L),
                    ),
                    fakeIo(),
                    backgroundScope,
                )
            mixedNewStore.install("root-p")
            advanceTimeBy(500)
            runCurrent()
            assertTrue(isOn(mixedNewStore.state.value, "root-p"))
            assertTrue(isOn(mixedNewStore.state.value, "mid-a"))
            assertTrue(isOn(mixedNewStore.state.value, "leaf-b"))
            mixedNewStore.undo()
            advanceTimeBy(500)
            runCurrent()
            assertNull(mixedNewStore.state.value.installed["root-p"])
            assertFalse(isOn(mixedNewStore.state.value, "mid-a"))
            assertNull(mixedNewStore.state.value.installed["leaf-b"])

            // Undo of P -> upgraded OFF A (1.0 -> 2.0) -> pre-existing OFF B restores BOTH.
            val upB = modWithVersions("up-b", "Up B", ModVersion("1.0.0"))
            val upA =
                modWithVersions(
                    "up-a",
                    "Up A",
                    ModVersion("1.0.0"),
                    ModVersion("2.0.0", dependencies = listOf(PackageReference("up-b"))),
                )
            val upP =
                modWithVersions(
                    "up-p",
                    "Up P",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("up-a", "2.0.0"))),
                )
            val mixedUpgradeStore =
                AppStore(
                    AppState(
                        catalog = listOf(upB, upA, upP),
                        profiles = listOf(Profile("default", "Default")),
                        profileId = "default",
                        installed =
                            mapOf(
                                "up-a" to
                                    InstalledMod(
                                        "up-a",
                                        versions = setOf("1.0.0"),
                                        defaultVersion = "1.0.0",
                                        profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                                    ),
                                "up-b" to
                                    InstalledMod(
                                        "up-b",
                                        versions = setOf("1.0.0"),
                                        defaultVersion = "1.0.0",
                                        profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                                    ),
                            ),
                        settings =
                            SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                        connection = CatalogConnection(ConnectionKind.READY, 1L),
                    ),
                    fakeIo(),
                    backgroundScope,
                )
            mixedUpgradeStore.install("up-p")
            advanceTimeBy(500)
            runCurrent()
            assertEquals("2.0.0", verOf(mixedUpgradeStore.state.value, "up-a"))
            assertTrue(isOn(mixedUpgradeStore.state.value, "up-b"))
            mixedUpgradeStore.undo()
            advanceTimeBy(500)
            runCurrent()
            assertNull(mixedUpgradeStore.state.value.installed["up-p"])
            assertEquals("1.0.0", verOf(mixedUpgradeStore.state.value, "up-a"))
            assertFalse(isOn(mixedUpgradeStore.state.value, "up-a"))
            assertFalse(isOn(mixedUpgradeStore.state.value, "up-b"))

            // Undo of cyclic newly installed dependencies (P -> A -> B -> A) removes all three.
            val cycA =
                modWithVersions(
                    "cyc-a",
                    "Cyc A",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("cyc-b"))),
                )
            val cycB =
                modWithVersions(
                    "cyc-b",
                    "Cyc B",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("cyc-a"))),
                )
            val cycP =
                modWithVersions(
                    "cyc-p",
                    "Cyc P",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("cyc-a"))),
                )
            val cycleStore =
                AppStore(
                    AppState(
                        catalog = listOf(cycA, cycB, cycP),
                        profiles = listOf(Profile("default", "Default")),
                        profileId = "default",
                        settings =
                            SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                        connection = CatalogConnection(ConnectionKind.READY, 1L),
                    ),
                    fakeIo(),
                    backgroundScope,
                )
            cycleStore.install("cyc-p")
            advanceTimeBy(500)
            runCurrent()
            assertTrue(isOn(cycleStore.state.value, "cyc-p"))
            assertTrue(isOn(cycleStore.state.value, "cyc-a"))
            assertTrue(isOn(cycleStore.state.value, "cyc-b"))
            cycleStore.undo()
            advanceTimeBy(500)
            runCurrent()
            assertNull(cycleStore.state.value.installed["cyc-p"])
            assertNull(cycleStore.state.value.installed["cyc-a"])
            assertNull(cycleStore.state.value.installed["cyc-b"])

            // External pre-existing mod X -> A (unversioned). A 1.0 has no deps; B 1.0 is OFF.
            // Install P -> A 2.0 -> B 2.0.
            // Case 1: Undo P immediately -> A returns to 1.0 ON (still needed by X), B returns to 1.0 OFF.
            val extB = modWithVersions("ext-b", "Ext B", ModVersion("1.0.0"), ModVersion("2.0.0"))
            val extA =
                modWithVersions(
                    "ext-a",
                    "Ext A",
                    ModVersion("1.0.0"),
                    ModVersion("2.0.0", dependencies = listOf(PackageReference("ext-b", "2.0.0"))),
                )
            val extX =
                modWithVersions(
                    "ext-x",
                    "Ext X",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("ext-a"))),
                )
            val extP =
                modWithVersions(
                    "ext-p",
                    "Ext P",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("ext-a", "2.0.0"))),
                )
            val extY =
                modWithVersions(
                    "ext-y",
                    "Ext Y",
                    ModVersion("1.0.0", dependencies = listOf(PackageReference("ext-a", "2.0.0"))),
                )
            val extInitial =
                AppState(
                    catalog = listOf(extB, extA, extX, extP, extY),
                    profiles = listOf(Profile("default", "Default")),
                    profileId = "default",
                    installed =
                        mapOf(
                            "ext-x" to
                                InstalledMod(
                                    "ext-x",
                                    versions = setOf("1.0.0"),
                                    defaultVersion = "1.0.0",
                                    profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                                ),
                            "ext-a" to
                                InstalledMod(
                                    "ext-a",
                                    versions = setOf("1.0.0"),
                                    defaultVersion = "1.0.0",
                                    profiles = mapOf("default" to ProfileMod(true, "1.0.0")),
                                ),
                            "ext-b" to
                                InstalledMod(
                                    "ext-b",
                                    versions = setOf("1.0.0"),
                                    defaultVersion = "1.0.0",
                                    profiles = mapOf("default" to ProfileMod(false, "1.0.0")),
                                ),
                        ),
                    settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
                    connection = CatalogConnection(ConnectionKind.READY, 1L),
                )
            val extStore1 = AppStore(extInitial, fakeIo(), backgroundScope)
            extStore1.install("ext-p")
            advanceTimeBy(500)
            runCurrent()
            assertEquals("2.0.0", verOf(extStore1.state.value, "ext-a"))
            assertEquals("2.0.0", verOf(extStore1.state.value, "ext-b"))
            assertTrue(isOn(extStore1.state.value, "ext-b"))
            extStore1.undo()
            advanceTimeBy(500)
            runCurrent()
            assertNull(extStore1.state.value.installed["ext-p"])
            assertEquals("1.0.0", verOf(extStore1.state.value, "ext-a"))
            assertTrue(isOn(extStore1.state.value, "ext-a"))
            assertEquals("1.0.0", verOf(extStore1.state.value, "ext-b"))
            assertFalse(isOn(extStore1.state.value, "ext-b"))

            // Case 2: Later mod Y installs and needs A 2.0, then Undo P -> BOTH A 2.0 and B 2.0 stay ON.
            val extStore2 = AppStore(extInitial, fakeIo(), backgroundScope)
            extStore2.install("ext-p")
            advanceTimeBy(500)
            runCurrent()
            val pUndoToast = extStore2.state.value.toasts.last { it.action == "Undo" }
            extStore2.install("ext-y")
            advanceTimeBy(500)
            runCurrent()
            extStore2.runToast(pUndoToast.id)
            advanceTimeBy(500)
            runCurrent()
            assertNull(extStore2.state.value.installed["ext-p"])
            assertEquals("2.0.0", verOf(extStore2.state.value, "ext-a"))
            assertTrue(isOn(extStore2.state.value, "ext-a"))
            assertEquals("2.0.0", verOf(extStore2.state.value, "ext-b"))
            assertTrue(isOn(extStore2.state.value, "ext-b"))
        }
}
