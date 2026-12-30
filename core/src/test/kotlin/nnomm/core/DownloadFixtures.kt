package nnomm.core

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonPrimitive
import nnomm.core.demo.Demo
import nnomm.core.io.*
import nnomm.core.model.*
import nnomm.core.store.AppStore

internal fun testMod(id: String, vararg versions: ModVersion, name: String = id) =
    CatalogMod(id = id, name = name, versions = versions.toList())

internal fun needing(version: String, vararg dependencies: PackageReference) =
    ModVersion(version, dependencies = dependencies.toList())

/** An installed mod with the same version and switch in each of [profiles]. */
internal fun installedMod(
    id: String,
    version: String = "1.0.0",
    on: Boolean = true,
    pinned: Boolean = false,
    fileMissing: Boolean = false,
    profiles: List<String> = listOf("default"),
) =
    InstalledMod(
        id,
        versions = setOf(version),
        defaultVersion = version,
        profiles = profiles.associateWith { ProfileMod(on, version, pinned) },
        fileMissing = fileMissing,
    )

/** Online, without a game folder, and with automatic dependencies on. */
internal fun readyState(
    catalog: List<CatalogMod>,
    vararg installed: InstalledMod,
    profiles: List<String> = listOf("default"),
    active: String = profiles.first(),
) =
    AppState(
        catalog = catalog,
        profiles = profiles.map { Profile(it, it) },
        profileId = active,
        installed = installed.associateBy { it.id },
        settings = SettingsValues(general = mapOf("autoDeps" to JsonPrimitive("true"))),
        connection = CatalogConnection(ConnectionKind.READY, 1L),
    )

/**
 * Transfers that end only when the test says so. A key is "id/version"; [finish] and [fail] act on
 * the newest transfer of that key. Use it from the test scheduler only.
 */
internal class GatedDownloads : Downloader {
    val started = mutableListOf<String>()
    val cancelled = mutableListOf<String>()

    /** Downloaded files that the store has not closed yet. */
    var openFiles = 0
        private set

    private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

    override suspend fun download(
        mod: CatalogMod,
        version: ModVersion,
        progress: (Int) -> Unit,
    ): DownloadedFile {
        val key = "${mod.id}/${version.version}"
        val gate = CompletableDeferred<Unit>()
        started += key
        gates[key] = gate
        progress(25)
        try {
            gate.await()
        } catch (e: CancellationException) {
            cancelled += key
            throw e
        }
        openFiles++
        return DownloadedFile("fixture:$key") { openFiles-- }
    }

    fun finish(vararg keys: String) =
        keys.forEach { check(gates.getValue(it).complete(Unit)) { "$it already ended" } }

    fun fail(key: String) =
        check(gates.getValue(key).completeExceptionally(IOException("No connection"))) {
            "$key already ended"
        }
}

/** A store on the test scheduler; [onPut] replaces the disk write of a finished download. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.testStore(
    state: AppState,
    downloads: Downloader,
    onPut: suspend (key: String) -> Unit = {},
): AppStore {
    val io = Demo.io()
    val modStore =
        object : ModStore by io.modStore {
            override suspend fun put(id: String, version: String, file: DownloadedFile) =
                onPut("$id/$version")
        }
    return AppStore(state, io.copy(downloader = downloads, modStore = modStore), backgroundScope)
}
