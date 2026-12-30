package nnomm.core

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import nnomm.core.io.real.RealModStore
import nnomm.core.io.real.deleteTree
import nnomm.core.model.*

class InstalledStorageTest {
    @Test
    fun countsOnlyCanonicalPayloadsReferencedByTheLibraryAndItsProfiles() = runBlocking {
        val home = Files.createTempDirectory("nnomm-installed-storage")
        try {
            val store = RealModStore(home)
            fun file(root: Path, relative: String, size: Int) {
                val target = root.resolve(relative)
                Files.createDirectories(target.parent)
                Files.write(target, ByteArray(size))
            }

            val game = home.resolve("game")
            file(store.version("parent", "1"), "parent.dll", 7)
            file(store.version("parent", "2"), "parent.dll", 11)
            file(store.version("parent", "cached"), "parent.dll", 100)
            file(store.version("child", "1"), "aircraft.nobp", 13)
            file(store.version("missing", "1"), "stale.dll", 100)
            file(store.version("uninstalled", "1"), "cached.dll", 100)
            file(home.resolve("downloads"), "child.part", 100)
            file(game.resolve("BepInEx/plugins"), "parent/parent.dll", 7)
            file(game.resolve("BepInEx/plugins"), "parent/addons/child/aircraft.nobp", 13)

            val state = AppState(
                game = GameInfo(game.toString()),
                profiles = listOf(Profile("default", "Default"), Profile("other", "Other")),
                installed = listOf(
                    InstalledMod(
                        "parent",
                        versions = setOf("1", "2", "cached"),
                        defaultVersion = "1",
                        profiles = mapOf(
                            "default" to ProfileMod(true, "1"),
                            "other" to ProfileMod(false, "2"),
                            "removed-profile" to ProfileMod(true, "cached"),
                        ),
                    ),
                    InstalledMod("child", versions = setOf("1"), defaultVersion = "1"),
                    InstalledMod("absent", versions = setOf("1"), defaultVersion = "1"),
                    InstalledMod(
                        "missing",
                        versions = setOf("1"),
                        defaultVersion = "1",
                        fileMissing = true,
                    ),
                ).associateBy { it.id },
            )

            // The store sees every payload, so the smaller totals below come from the references.
            assertEquals(331L, store.usedBytes())
            assertEquals(mapOf("parent" to 18L, "child" to 13L), store.installedBytesByMod(state))
            assertEquals(31L, store.installedBytes(state))
        } finally {
            deleteTree(home)
        }
    }
}
