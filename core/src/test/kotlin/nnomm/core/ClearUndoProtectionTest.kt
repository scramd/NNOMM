package nnomm.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import nnomm.core.io.DownloadedFile
import nnomm.core.io.PayloadOrigin
import nnomm.core.io.real.*
import nnomm.core.model.AppState
import nnomm.core.model.CatalogMod
import nnomm.core.model.ModVersion

/** What Clear may delete, and when. No installed mod or profile refers to any stored version. */
class ClearUndoProtectionTest {
    private val root = Files.createTempDirectory("clear-undo-")
    private val home = root.resolve("home")
    private val nothingInstalled = AppState()

    @AfterTest fun cleanup() = deleteTree(root)

    private fun archive(name: String, text: String): Path =
        root.resolve("$name.zip").also { file ->
            ZipOutputStream(Files.newOutputStream(file)).use {
                it.putNextEntry(ZipEntry("mod.dll"))
                it.write(text.toByteArray())
                it.closeEntry()
            }
        }

    /** Store a version that Clear may delete, because the registry can deliver it again. */
    private suspend fun RealModStore.putDownload(id: String): Path {
        val file = archive(id, "bytes of $id")
        put(id, "1", DownloadedFile(file.toString(), PayloadOrigin.REGISTRY_DOWNLOAD, digest(file)))
        return version(id, "1")
    }

    private fun filesUnder(folder: Path): Map<String, String> =
        Files.walk(folder).use { paths ->
            paths
                .filter { it.isRegularFile() }
                .toList()
                .associate { folder.relativize(it).invariantSeparatorsPathString to it.readText() }
        }

    @Test
    fun verifiedUnusedVersionSurvivesUndoAndIsClearedAfterExpiry() = runBlocking {
        var now = 1_000_000L
        val store = RealModStore(home, null, { now }) { emptyList() }
        val version = store.version("mod", "1")
        for (action in listOf("install", "uninstall", "protect")) {
            // Each action must protect a version that Clear could delete a moment before.
            store.putDownload("mod")
            now += 9_001
            assertEquals(listOf(version), store.unused(nothingInstalled), "$action: before")

            when (action) {
                "install" -> store.putDownload("mod")
                "uninstall" -> store.remove(listOf("mod"))
                "protect" -> store.protect(setOf("mod"))
            }
            // The Undo button shows for 8 seconds. Protection lasts 9 seconds, end included.
            for (elapsed in listOf(0L, 8_000L, 1_000L)) {
                now += elapsed
                assertEquals(emptyList(), store.unused(nothingInstalled), "$action: during Undo")
                store.clearUnused(nothingInstalled)
                assertEquals("bytes of mod", version.resolve("mod.dll").readText(), action)
            }

            now += 1
            assertEquals(listOf(version), store.unused(nothingInstalled), "$action: after expiry")
            store.clearUnused(nothingInstalled)
            assertFalse(version.exists(), "$action: Clear must delete it after Undo expires")
        }
    }

    @Test
    fun undoProtectionOfOneModDoesNotKeepAnother() = runBlocking {
        var now = 1_000_000L
        val store = RealModStore(home, null, { now }) { emptyList() }
        val expired = store.putDownload("expired")
        val renewed = store.putDownload("renewed")
        now += 9_000
        store.protect(setOf("renewed"))
        now += 1

        store.clearUnused(nothingInstalled)
        assertFalse(expired.exists())
        assertEquals("bytes of renewed", renewed.resolve("mod.dll").readText())

        now += 9_000
        store.clearUnused(nothingInstalled)
        assertFalse(renewed.exists())
    }

    @Test
    fun clearKeepsVersionsTheRegistryCannotDeliverAgain() = runBlocking {
        // The registry lists these IDs. That does not prove that it can deliver the stored bytes.
        val catalog =
            listOf("unverified", "edited", "taken").map {
                CatalogMod(
                    it,
                    it,
                    versions = listOf(ModVersion("1", downloadUrl = "https://example.org/$it.zip")),
                )
            }
        val session = RealModStore(home) { catalog }
        val download = session.putDownload("download")
        session.putDownload("edited").resolve("mod.dll").writeText("player edit")
        session.put(
            "unverified",
            "1",
            DownloadedFile(archive("unverified", "unverified bytes").toString()),
        )
        val folder = root.resolve("taken").createDirectories()
        folder.resolve("mod.dll").writeText("taken-over bytes")
        session.put("taken", "1", DownloadedFile(folder.toString(), PayloadOrigin.TAKEOVER))
        val local =
            session.addLocal(archive("local", "local bytes").toString()).second.let {
                "${it.id}/${it.defaultVersion}/mod.dll"
            }
        val lastCopies =
            mapOf(
                "edited/1/mod.dll" to "player edit",
                "unverified/1/mod.dll" to "unverified bytes",
                "taken/1/mod.dll" to "taken-over bytes",
                local to "local bytes",
            )
        val mods = home.resolve("mods")
        assertEquals(lastCopies + ("download/1/mod.dll" to "bytes of download"), filesUnder(mods))

        // Undo protection lasts for one session, so a reopened store has none.
        val reopened = RealModStore(home) { catalog }
        assertEquals(listOf(download), reopened.unused(nothingInstalled))
        reopened.clearUnused(nothingInstalled)

        // The missing download proves that Clear ran. All other bytes are the last copies.
        assertEquals(lastCopies, filesUnder(mods))
    }

    @Test
    fun externalStoreRecoveryCannotCountItselfAsDuplicate() = runBlocking {
        val external = root.resolve("external-store")
        fun recoveryCopy(name: String, text: String): Path {
            val copy = external.resolve("mod/.nnomm/recovery/$name").createDirectories()
            copy.resolve("save.dat").writeText(text)
            Files.setLastModifiedTime(copy, FileTime.fromMillis(1000)) // Older than Undo.
            return copy
        }
        val unique = recoveryCopy("unique", "only copy")
        val duplicate = recoveryCopy("duplicate", "also saved")
        val saved = home.resolve("player-files/default/mod").createDirectories()
        saved.resolve("save.dat").writeText("also saved")
        atomic(
            home.resolve("recovery/copies.json"),
            buildJsonObject { put("copies", JsonPrimitive("$unique\n$duplicate")) }.toString(),
        )
        val store = RealModStore(home, external.toString())
        // Each recovery copy lies inside the store and counts once: 9 + 10, and 10 saved bytes.
        assertEquals(29L, store.usedBytes())

        store.clearUnused(nothingInstalled)

        assertFalse(duplicate.exists(), "A recovery copy with a real duplicate must be cleared")
        assertEquals("only copy", unique.resolve("save.dat").readText())
        assertEquals("also saved", saved.resolve("save.dat").readText())
        assertEquals(19L, store.usedBytes())
    }
}
