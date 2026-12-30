package nnomm.core

import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nnomm.core.io.*
import nnomm.core.model.*
import nnomm.core.rules.*
import nnomm.core.store.AppStore

@OptIn(ExperimentalCoroutinesApi::class)
class VersionPinAndAtomicDependencyTest {
    /** Every transfer ends at once; mods in [failing] fail. */
    private class InstantDownloads(val failing: MutableSet<String> = mutableSetOf()) : Downloader {
        override suspend fun download(
            mod: CatalogMod,
            version: ModVersion,
            progress: (Int) -> Unit,
        ): DownloadedFile {
            if (mod.id in failing) error("Simulated network failure for ${mod.id}")
            return DownloadedFile("fixture")
        }
    }

    private fun TestScope.instantStore(state: AppState) = testStore(state, InstantDownloads())

    /** Virtual time only. Shorter than the life of an Undo toast. */
    private fun TestScope.settle() {
        advanceTimeBy(500)
        runCurrent()
    }

    private fun AppStore.version(id: String, profile: String = "default") =
        verOf(state.value, id, profile)

    private fun AppStore.on(id: String) = isOn(state.value, id)

    private fun AppStore.has(id: String) = id in state.value.installed

    private fun AppStore.lastUndo() = state.value.toasts.last { it.action == "Undo" }.id

    @Test
    fun pinIsPerProfileSurvivesNewProfileAndSkipsUpdateAll() = runTest {
        val both = listOf("default", "server")
        val store =
            instantStore(
                readyState(
                    listOf(testMod("alpha", ModVersion("1.0.0"), ModVersion("2.0.0"))),
                    installedMod("alpha", profiles = both),
                    profiles = both,
                    active = "server",
                )
            )

        store.setPinned("alpha", true, "server")
        runCurrent()
        assertTrue(isPinned(store.state.value, "alpha", "server"))
        assertFalse(isPinned(store.state.value, "alpha", "default"))
        assertFalse(hasUpdate(store.state.value, "alpha", "server"))
        assertTrue(hasNewerVersion(store.state.value, "alpha", "server"))

        // A copy of the profile keeps the pin.
        val cloned = store.newProfile("Server Clone", copyCurrent = true, activate = false)
        runCurrent()
        assertTrue(isPinned(store.state.value, "alpha", cloned))

        store.updateAll()
        settle()
        assertEquals("1.0.0", store.version("alpha", "server"))

        // An explicit update of this mod overrides the pin and clears it.
        store.update("alpha")
        settle()
        assertEquals("2.0.0", store.version("alpha", "server"))
        assertFalse(isPinned(store.state.value, "alpha", "server"))

        // A change to an older version pins it in that profile.
        store.changeVersion("alpha", "1.0.0", "server")
        settle()
        assertEquals("1.0.0", store.version("alpha", "server"))
        assertTrue(isPinned(store.state.value, "alpha", "server"))

        store.setPinned("alpha", false, "server")
        runCurrent()
        assertTrue(hasUpdate(store.state.value, "alpha", "server"))

        store.useProfile("default")
        runCurrent()
        store.updateAll()
        settle()
        assertEquals("2.0.0", store.version("alpha", "default"))
        assertEquals("1.0.0", store.version("alpha", "server"))
    }

    @Test
    fun failedDowngradeChangesNothingAndItsRetryPinsTheOriginalProfile() = runTest {
        val both = listOf("default", "server")
        val downloads = GatedDownloads()
        val before = installedMod("alpha", "2.0.0", profiles = both)
        val store =
            testStore(
                readyState(
                    listOf(testMod("alpha", ModVersion("1.0.0"), ModVersion("2.0.0"))),
                    before,
                    profiles = both,
                    active = "server",
                ),
                downloads,
            )
        store.changeVersion("alpha", "1.0.0")
        runCurrent()
        downloads.fail("alpha/1.0.0")
        runCurrent()
        assertEquals(before, store.state.value.installed["alpha"])

        // The player looks at another profile before the retry.
        store.useProfile("default")
        runCurrent()
        store.retryDownload(store.state.value.downloads.single { it.error != null })
        runCurrent()
        downloads.finish("alpha/1.0.0")
        runCurrent()
        val after = store.state.value.installed.getValue("alpha").profiles
        assertEquals(ProfileMod(true, "1.0.0", pinned = true), after["server"])
        assertEquals(ProfileMod(true, "2.0.0"), after["default"])
        assertTrue(store.state.value.downloads.none { it.error != null })
    }

    @Test
    fun dependencyPinnedDuringTheTransferIsNotReplaced() = runTest {
        val downloads = GatedDownloads()
        val store =
            testStore(
                readyState(
                    listOf(
                        testMod("dep", ModVersion("1.0.0"), ModVersion("2.0.0")),
                        testMod("parent", needing("1.0.0", PackageReference("dep", "2.0.0"))),
                    ),
                    installedMod("dep"),
                ),
                downloads,
            )
        store.install("parent")
        runCurrent()
        assertEquals(setOf("dep/2.0.0", "parent/1.0.0"), downloads.started.toSet())
        store.setPinned("dep", true)
        downloads.finish("dep/2.0.0", "parent/1.0.0")
        runCurrent()

        assertEquals(
            mapOf("dep" to installedMod("dep", pinned = true)),
            store.state.value.installed,
            "The pin wins and the install commits nothing",
        )
        assertTrue(store.state.value.downloads.isEmpty())
        assertTrue(store.state.value.toasts.any { it.text.contains("you keep 1.0.0") })
        assertTrue(store.state.value.toasts.none { it.text.startsWith("Installed") })
    }

    @Test
    fun installAbortsAtomicallyClearsStuckDownloadsAndRetriesAtomically() = runTest {
        val downloads = InstantDownloads(mutableSetOf("dep-missing"))
        val store =
            testStore(
                readyState(
                    listOf(
                        testMod("dep-missing", ModVersion("1.0.0"), name = "Missing Dep"),
                        testMod("dep-ok", ModVersion("1.0.0")),
                        testMod("dep-existing", ModVersion("1.0.0")),
                        testMod(
                            "parent",
                            needing(
                                "1.0.0",
                                PackageReference("dep-missing"),
                                PackageReference("dep-ok"),
                                PackageReference("dep-existing"),
                            ),
                            name = "Parent Mod",
                        ),
                    ),
                    installedMod("dep-existing", on = false),
                ),
                downloads,
            )
        val before = store.state.value.installed

        store.install("parent")
        settle()
        assertEquals(before, store.state.value.installed)
        assertTrue(store.state.value.downloads.none { it.status == DownloadStatus.ACTIVE })
        assertTrue(
            store.state.value.toasts.any {
                it.text.contains("Could not install Parent Mod") && it.text.contains("Missing Dep")
            }
        )

        // A retry of the parent must not skip the dependency that still fails.
        store.retryDownload(
            store.state.value.downloads.first { it.id == "parent" && it.error != null }
        )
        settle()
        assertEquals(before, store.state.value.installed)

        // A retry of the dependency row resumes the whole install.
        downloads.failing.clear()
        store.retryDownload(
            store.state.value.downloads.first { it.id == "dep-missing" && it.error != null }
        )
        settle()
        for (id in listOf("parent", "dep-missing", "dep-ok", "dep-existing")) assertTrue(
            store.on(id),
            id,
        )
        assertTrue(store.state.value.downloads.none { it.error != null })
    }

    @Test
    fun failedUpdateKeepsTheOldVersionAndRetryOfTheParentRowCommitsBoth() = runTest {
        val downloads = GatedDownloads()
        val before = installedMod("main")
        val store =
            testStore(
                readyState(
                    listOf(
                        testMod("dep", ModVersion("1.0.0")),
                        testMod(
                            "main",
                            ModVersion("1.0.0"),
                            needing("2.0.0", PackageReference("dep")),
                        ),
                    ),
                    before,
                ),
                downloads,
            )
        store.update("main")
        runCurrent()
        downloads.finish("main/2.0.0")
        downloads.fail("dep/1.0.0")
        runCurrent()
        assertEquals(mapOf("main" to before), store.state.value.installed)
        assertTrue(store.state.value.toasts.any { it.text.startsWith("Kept main on 1.0.0") })

        store.retryDownload(store.state.value.downloads.single { it.id == "main" })
        runCurrent()
        downloads.finish("main/2.0.0", "dep/1.0.0")
        runCurrent()
        assertEquals("2.0.0", store.version("main"))
        assertTrue(store.on("dep"))
        assertTrue(
            store.state.value.downloads.all { it.status == DownloadStatus.COMPLETE },
            "The retry also replaces the failed dependency row",
        )
    }

    @Test
    fun updateRespectsPinnedDependenciesAndPreservesOffDependencies() = runTest {
        val store =
            instantStore(
                readyState(
                    listOf(
                        testMod("pinned-dep", ModVersion("1.0.0"), ModVersion("2.0.0")),
                        testMod("off-dep", ModVersion("1.0.0")),
                        testMod("new-dep", ModVersion("1.0.0")),
                        testMod(
                            "blocked",
                            ModVersion("1.0.0"),
                            needing("2.0.0", PackageReference("pinned-dep", "2.0.0")),
                        ),
                        testMod(
                            "ok-parent",
                            needing("1.0.0", PackageReference("off-dep")),
                            needing(
                                "2.0.0",
                                PackageReference("off-dep"),
                                PackageReference("new-dep"),
                            ),
                        ),
                    ),
                    installedMod("pinned-dep", pinned = true),
                    installedMod("off-dep", on = false),
                    installedMod("blocked"),
                    installedMod("ok-parent"),
                )
            )

        store.update("blocked")
        settle()
        assertEquals("1.0.0", store.version("blocked"))
        assertEquals("1.0.0", store.version("pinned-dep"))
        assertTrue(isPinned(store.state.value, "pinned-dep"))
        assertTrue(store.state.value.toasts.any { it.text.contains("you keep 1.0.0") })

        store.update("ok-parent")
        settle()
        assertEquals("2.0.0", store.version("ok-parent"))
        assertTrue(store.on("new-dep"))
        assertFalse(store.on("off-dep"), "An update does not turn on what the player turned off")
    }

    @Test
    fun cancelledUpdateLeavesMissingDependencyAndTheNextUpdateRepairsIt() = runTest {
        val downloads = GatedDownloads()
        val store =
            testStore(
                readyState(
                    listOf(
                        testMod("dep-file", ModVersion("1.0.0")),
                        testMod(
                            "main",
                            ModVersion("1.0.0"),
                            needing("2.0.0", PackageReference("dep-file")),
                        ),
                    ),
                    installedMod("dep-file", fileMissing = true),
                    installedMod("main"),
                ),
                downloads,
            )
        val before = store.state.value.installed

        store.update("main")
        runCurrent()
        // The dependency has arrived; only the mod itself is still on its way.
        downloads.finish("dep-file/1.0.0")
        runCurrent()
        store.cancelDownload("main")
        runCurrent()
        assertEquals(before, store.state.value.installed)
        assertTrue(store.state.value.downloads.isEmpty())
        assertEquals(listOf("main/2.0.0"), downloads.cancelled)

        store.update("main")
        runCurrent()
        downloads.finish("dep-file/1.0.0", "main/2.0.0")
        runCurrent()
        assertEquals("2.0.0", store.version("main"))
        assertFalse(store.state.value.installed.getValue("dep-file").fileMissing)
    }

    @Test
    fun offlineChangeVersionDoesNotShowFalseChangingToast() = runTest {
        val store =
            instantStore(
                readyState(
                        listOf(testMod("alpha", ModVersion("1.0.0"), ModVersion("2.0.0"))),
                        installedMod("alpha", "2.0.0"),
                    )
                    .copy(connection = CatalogConnection(ConnectionKind.OFFLINE, 1L))
            )
        store.changeVersion("alpha", "1.0.0")
        settle()
        assertTrue(store.state.value.toasts.none { it.text.startsWith("Changing") })
        assertEquals("2.0.0", store.version("alpha"))
    }

    @Test
    fun repairMissingDependencyKeepsPinnedVersionInsteadOfDowngradingToMinimum() = runTest {
        val store =
            instantStore(
                readyState(
                    listOf(
                        testMod("dep", ModVersion("1.0.0"), ModVersion("1.5.0")),
                        testMod("parent", needing("1.0.0", PackageReference("dep", "1.0.0"))),
                    ),
                    installedMod("dep", "1.5.0", pinned = true, fileMissing = true),
                )
            )
        store.install("parent")
        settle()
        assertEquals(
            installedMod("dep", "1.5.0", pinned = true),
            store.state.value.installed["dep"],
        )
        assertTrue(store.on("parent"))
    }

    @Test
    fun slowerBatchDoesNotDowngradeNewerSharedDependency() = runTest {
        val downloads = GatedDownloads()
        val store =
            testStore(
                readyState(
                    listOf(
                        testMod(
                            "dep",
                            ModVersion("1.0.0"),
                            ModVersion("1.2.0"),
                            ModVersion("1.5.0"),
                        ),
                        testMod(
                            "mod-a",
                            ModVersion("1.0.0"),
                            needing("2.0.0", PackageReference("dep", "1.2.0")),
                        ),
                    ),
                    installedMod("dep"),
                    installedMod("mod-a"),
                ),
                downloads,
            )
        store.updateAll()
        runCurrent()
        downloads.finish("dep/1.5.0")
        runCurrent()
        assertEquals("1.5.0", store.version("dep"))
        assertEquals("1.0.0", store.version("mod-a"))

        downloads.finish("dep/1.2.0", "mod-a/2.0.0")
        runCurrent()
        assertEquals("2.0.0", store.version("mod-a"))
        assertEquals("1.5.0", store.version("dep"))
    }

    private val dependency = PackageReference("dep")

    /** "first" and "second" both need "dep". */
    private val twoUsers =
        listOf(
            testMod("dep", ModVersion("1.0.0")),
            testMod("first", needing("1.0.0", dependency)),
            testMod("second", needing("1.0.0", dependency)),
        )

    private fun TestScope.checkUndoKeepsDependencyOfSecond(vararg installed: InstalledMod) {
        val store = instantStore(readyState(twoUsers, *installed))
        store.install("first")
        settle()
        val undoFirst = store.lastUndo()
        store.install("second")
        settle()
        store.runToast(undoFirst)
        settle()
        assertFalse(store.has("first"))
        assertTrue(store.on("dep"))
        assertTrue(store.on("second"))
    }

    @Test
    fun undoKeepsNewDependencyThatAnotherModUses() = runTest { checkUndoKeepsDependencyOfSecond() }

    @Test
    fun undoKeepsTurnedOnDependencyThatAnotherModUses() = runTest {
        checkUndoKeepsDependencyOfSecond(installedMod("dep", on = false))
    }

    @Test
    fun undoKeepsDependencyOfAnInstallThatIsStillDownloading() = runTest {
        val downloads = GatedDownloads()
        val store = testStore(readyState(twoUsers), downloads)
        store.install("first")
        runCurrent()
        downloads.finish("dep/1.0.0", "first/1.0.0")
        runCurrent()
        val undoFirst = store.lastUndo()
        store.install("second")
        runCurrent()
        store.runToast(undoFirst)
        runCurrent()
        assertFalse(store.has("first"))
        assertFalse(store.has("second"), "The second install is still downloading")

        downloads.finish("second/1.0.0")
        runCurrent()
        assertTrue(store.on("dep"))
        assertTrue(store.on("second"))
    }

    /** Undo of the install of "top" must restore exactly what was there before. */
    private fun TestScope.checkUndoRestores(
        catalog: List<CatalogMod>,
        vararg installed: InstalledMod,
        upgraded: Set<String> = emptySet(),
    ) {
        val store = instantStore(readyState(catalog, *installed))
        fun profiles() = store.state.value.installed.mapValues { it.value.profiles }
        val before = profiles()
        store.install("top")
        settle()
        for (mod in catalog) assertTrue(store.on(mod.id), "${mod.id} is on after the install")
        for (id in upgraded) assertEquals("2.0.0", store.version(id), "Before Undo: $id")
        store.undo()
        settle()
        assertEquals(before, profiles())
    }

    @Test
    fun undoTurnsWholeDependencyChainOffAgain() = runTest {
        checkUndoRestores(
            listOf(
                testMod("leaf", ModVersion("1.0.0")),
                testMod("middle", needing("1.0.0", PackageReference("leaf"))),
                testMod("top", needing("1.0.0", PackageReference("middle"))),
            ),
            installedMod("leaf", on = false),
            installedMod("middle", on = false),
        )
    }

    @Test
    fun undoRemovesNewLeafBelowDependencyThatWasOff() = runTest {
        checkUndoRestores(
            listOf(
                testMod("leaf", ModVersion("1.0.0")),
                testMod("middle", needing("1.0.0", PackageReference("leaf"))),
                testMod("top", needing("1.0.0", PackageReference("middle"))),
            ),
            installedMod("middle", on = false),
        )
    }

    @Test
    fun undoRestoresVersionAndSwitchOfUpgradedDependency() = runTest {
        checkUndoRestores(
            listOf(
                testMod("leaf", ModVersion("1.0.0")),
                testMod("middle", ModVersion("1.0.0"), needing("2.0.0", PackageReference("leaf"))),
                testMod("top", needing("1.0.0", PackageReference("middle", "2.0.0"))),
            ),
            installedMod("leaf", on = false),
            installedMod("middle", on = false),
            upgraded = setOf("middle"),
        )
    }

    @Test
    fun undoRemovesNewDependenciesThatNeedEachOther() = runTest {
        checkUndoRestores(
            listOf(
                testMod("a", needing("1.0.0", PackageReference("b"))),
                testMod("b", needing("1.0.0", PackageReference("a"))),
                testMod("top", needing("1.0.0", PackageReference("a"))),
            )
        )
    }

    /** "user" already needs "a" in any version; "top" and "later" need a 2.0.0, which needs b. */
    private val upgradedByTop =
        listOf(
            testMod("b", ModVersion("1.0.0"), ModVersion("2.0.0")),
            testMod("a", ModVersion("1.0.0"), needing("2.0.0", PackageReference("b", "2.0.0"))),
            testMod("user", needing("1.0.0", PackageReference("a"))),
            testMod("top", needing("1.0.0", PackageReference("a", "2.0.0"))),
            testMod("later", needing("1.0.0", PackageReference("a", "2.0.0"))),
        )
    private val beforeTop =
        arrayOf(installedMod("user"), installedMod("a"), installedMod("b", on = false))

    @Test
    fun undoRestoresOldVersionForAnEarlierUserOfTheDependency() = runTest {
        checkUndoRestores(
            upgradedByTop.filter { it.id != "later" },
            *beforeTop,
            upgraded = setOf("a", "b"),
        )
    }

    @Test
    fun undoKeepsUpgradeThatALaterInstallNeeds() = runTest {
        val store = instantStore(readyState(upgradedByTop, *beforeTop))
        store.install("top")
        settle()
        val undoTop = store.lastUndo()
        store.install("later")
        settle()
        store.runToast(undoTop)
        settle()
        assertFalse(store.has("top"))
        for (id in listOf("a", "b")) {
            assertEquals("2.0.0", store.version(id), id)
            assertTrue(store.on(id), id)
        }
    }
}
