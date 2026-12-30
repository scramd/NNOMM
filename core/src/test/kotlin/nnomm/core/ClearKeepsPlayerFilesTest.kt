package nnomm.core

import java.nio.file.*
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.settings.defaultSettings

/** Clear removes replaceable files only. It never removes the last copy of a player's file. */
class ClearKeepsPlayerFilesTest {
    private val root = Files.createTempDirectory("clear-")
    private val home = root.resolve("home")
    private val game =
        root.resolve("game").also {
            it.resolve("BepInEx/plugins").createDirectories()
            it.resolve("NuclearOption.exe").writeText("")
        }
    private val foo = game.resolve("BepInEx/plugins/Foo")

    private val catalog =
        listOf(
            CatalogMod(
                "foo",
                "Foo",
                versions =
                    listOf(
                        ModVersion("2", downloadUrl = "https://example.org/foo2.zip"),
                        ModVersion("1", downloadUrl = "https://example.org/foo1.zip"),
                    ),
            )
        )
    private val noNet =
        object : Downloader {
            override suspend fun download(
                mod: CatalogMod,
                version: ModVersion,
                progress: (Int) -> Unit,
            ): DownloadedFile = error("No network")
        }
    private val store = RealModStore(home, null) { catalog }
    private val folder =
        RealGameFolder(home, store, noNet, catalog = { catalog }, running = { false })

    @AfterTest fun cleanup() = deleteTree(root)

    private fun plan(versions: Map<String, String>) =
        GamePlan(game.toString(), "default", versions, false)

    /** A mod folder as NOMM leaves it: NNOMM recognizes it, but cannot prove its files. */
    private fun existingFoo(dll: String) {
        foo.createDirectories()
        foo.resolve("meta.json").writeText("""{"id":"foo","artifact":{"version":"1"}}""")
        foo.resolve("Foo.dll").writeText(dll)
    }

    private fun containsText(folder: Path, text: String) =
        folder.exists() &&
            Files.walk(folder).use { files ->
                files.anyMatch {
                    it.isRegularFile() && runCatching { it.readText() }.getOrNull() == text
                }
            }

    /** A verified registry download that no profile uses, so Clear must remove it. */
    private suspend fun addReplaceableVersion(): Path {
        val archive = root.resolve("replaceable.zip")
        ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry("replaceable.dll"))
            zip.write("replaceable".toByteArray())
            zip.closeEntry()
        }
        store.put(
            "replaceable",
            "1",
            DownloadedFile(archive.toString(), PayloadOrigin.REGISTRY_DOWNLOAD, digest(archive)),
        )
        return store.version("replaceable", "1")
    }

    /** Clear leaves recent recovery copies alone. Make every copy old instead of waiting. */
    private fun ageRecoveryCopies() {
        for (recovery in listOf(home.resolve("recovery"), game.resolve(".nnomm/recovery"))) {
            if (!recovery.exists()) continue
            Files.walk(recovery)
                .use { paths -> paths.filter { it.isDirectory() }.toList() }
                .forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(1000)) }
        }
    }

    /** A new store has no Undo protection in memory, as after a restart of NNOMM. */
    private suspend fun clearAfterRestart(state: AppState) {
        val replaceable = addReplaceableVersion()
        ageRecoveryCopies()
        assertTrue(replaceable.exists())
        RealModStore(home, null) { catalog }.clearUnused(state)
        assertFalse(replaceable.exists(), "Clear did not remove a replaceable version")
    }

    private fun assertPlayerDataKept() =
        assertTrue(
            containsText(home.resolve("player-files"), "NEW PLAYER DATA") ||
                containsText(home.resolve("player-edits"), "NEW PLAYER DATA"),
            "Clear deleted the only copy of a player file from a taken-over mod",
        )

    @Test
    fun playerFileOfTakenOverModSurvivesUpdateAndClear() = runBlocking {
        existingFoo("foo one")
        foo.resolve("data.json").writeText("PLAYER DATA")
        folder.takeOver(game.toString())
        foo.resolve("data.json").writeText("NEW PLAYER DATA")
        val source = root.resolve("foo2").createDirectories()
        source.resolve("Foo.dll").writeText("foo two")
        store.put("foo", "2", DownloadedFile(source.toString()))
        folder.apply(plan(mapOf("foo" to "2")))
        assertTrue(folder.applySucceeded, folder.applyProblems.value.toString())
        assertEquals("foo two", foo.resolve("Foo.dll").readText())
        val settings = defaultSettings()
        clearAfterRestart(
            AppState(
                settings =
                    settings.copy(
                        general = settings.general + ("keepOld" to JsonPrimitive("None"))
                    ),
                catalog = catalog,
                game = GameInfo(game.toString()),
                installed =
                    mapOf(
                        "foo" to
                            InstalledMod(
                                "foo",
                                versions = setOf("1", "2"),
                                defaultVersion = "2",
                                profiles = mapOf("default" to ProfileMod(true, "2")),
                            )
                    ),
            )
        )
        assertPlayerDataKept()
    }

    @Test
    fun playerFileOfTakenOverModSurvivesUninstallAndClear() = runBlocking {
        existingFoo("foo one")
        foo.resolve("data.json").writeText("PLAYER DATA")
        folder.takeOver(game.toString())
        foo.resolve("data.json").writeText("NEW PLAYER DATA")
        folder.apply(plan(emptyMap()))
        assertTrue(folder.applySucceeded, folder.applyProblems.value.toString())
        assertFalse(foo.exists())
        clearAfterRestart(
            AppState(
                settings = defaultSettings(),
                catalog = catalog,
                game = GameInfo(game.toString()),
            )
        )
        assertPlayerDataKept()
    }

    @Test
    fun modFileChangedBeforeTakeoverSurvivesUninstallAndClear() = runBlocking {
        existingFoo("PERSONALIZED TAKEN OVER DLL")
        folder.takeOver(game.toString())
        folder.apply(plan(emptyMap()))
        assertTrue(folder.applySucceeded, folder.applyProblems.value.toString())
        assertFalse(foo.exists())
        clearAfterRestart(AppState(catalog = catalog, game = GameInfo(game.toString())))
        assertTrue(
            containsText(home, "PERSONALIZED TAKEN OVER DLL"),
            "Clear deleted the last copy of a recognized takeover",
        )
    }

    @Test
    fun recoveryCopiesDoNotCountAsDuplicatesOfEachOther() = runBlocking {
        fun recoveryCopy(name: String, text: String): Path {
            val copy = game.resolve(".nnomm/recovery/$name.txn/old-1")
            copy.resolve("m").createDirectories().resolve("save").writeText(text)
            atomic(
                home.resolve("recovery/$name.txn.json"),
                buildJsonObject { put("copies", JsonPrimitive(copy.toString())) }.toString(),
            )
            return copy
        }
        val first = recoveryCopy("x", "UNIQUE GAME RECOVERY")
        val second = recoveryCopy("y", "UNIQUE GAME RECOVERY")
        val duplicate = recoveryCopy("z", "ALSO IN THE GAME")
        game.resolve("BepInEx/plugins/save").writeText("ALSO IN THE GAME")
        clearAfterRestart(AppState(settings = defaultSettings(), game = GameInfo(game.toString())))
        assertEquals("UNIQUE GAME RECOVERY", first.resolve("m/save").readText())
        assertEquals("UNIQUE GAME RECOVERY", second.resolve("m/save").readText())
        assertFalse(duplicate.exists(), "A copy whose bytes are in the game folder can go")
    }
}
