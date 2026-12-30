package nnomm.core.store

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.rules.hasProblem

/** Only these fixed diagnostics may be forwarded to the command-line client. */
internal class AgentBatchError(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

internal inline fun batchCheck(valid: Boolean, message: () -> String) {
    if (!valid) throw AgentBatchError(message())
}

private inline fun <T : Any> batchValue(value: T?, message: () -> String): T =
    value ?: throw AgentBatchError(message())

@Serializable data class AgentFile(val path: String, val sha256: String, val on: Boolean = false)

@Serializable data class AgentVersion(val id: String, val version: String)

@Serializable
data class AgentBatch(
    val imports: List<AgentFile> = emptyList(),
    val installs: List<AgentVersion> = emptyList(),
    val versions: List<AgentVersion> = emptyList(),
    val enable: List<String> = emptyList(),
    val disable: List<String> = emptyList(),
)

internal fun AppStore.checkAgentReady(s: AppState, profileId: String) {
    batchCheck(s.profileId == profileId && s.profiles.any { it.id == profileId }) {
        "The requested profile is not active."
    }
    batchCheck(!s.gameRunning && !s.gameStarting && !io.launcher.running.value) {
        "The game is running or starting."
    }
    batchCheck(
        s.firstStart.complete &&
            !s.game.folderMissing &&
            s.game.folder != null &&
            !s.gameIoPending &&
            !s.deferredModChange &&
            s.trouble == null &&
            s.applyProblems.isEmpty() &&
            s.placementConflicts.isEmpty() &&
            s.downloads.none { it.status == DownloadStatus.ACTIVE }
    ) {
        "Finish pending operations and resolve any problems in NNOMM first."
    }
}

// Loading sizes and release dates does not change an installation plan.
internal fun AppState.sameAgentInputs(before: AppState): Boolean =
    profiles == before.profiles &&
        installed == before.installed &&
        settings == before.settings &&
        game == before.game &&
        catalog.size == before.catalog.size &&
        catalog.indices.all { i ->
            val old = before.catalog[i]
            val now = catalog[i]
            old === now ||
                (old.id == now.id &&
                    old.versions.size == now.versions.size &&
                    old.versions.indices.all { j ->
                        val v = old.versions[j]
                        now.versions[j].copy(sizeKb = v.sizeKb, dateMillis = v.dateMillis) == v
                    })
        }

private val sha256Pattern = Regex("[0-9a-f]{64}")

/**
 * Snapshot bytes before checking the digest. The caller cannot swap the source after validation.
 */
private fun AgentFile.stage(directory: Path): DownloadedFile {
    val input = Path.of(path)
    batchCheck(
        input.isAbsolute &&
            !path.startsWith("\\\\") &&
            !path.startsWith("//") &&
            input.extension.equals("dll", true) &&
            input.isRegularFile() &&
            !isLink(input)
    ) {
        "Choose an absolute local DLL path."
    }
    val expected = sha256.lowercase()
    batchCheck(expected.matches(sha256Pattern)) { "Supply a SHA-256 digest." }
    val file = safe(Files.createTempDirectory(directory, "build-"), input.name)
    Files.copy(input, file)
    batchCheck(digest(file) == expected) { "A DLL does not match the supplied SHA-256 digest." }
    batchCheck(Files.newInputStream(file).use { it.read() == 77 && it.read() == 90 }) {
        "Only DLLs can be imported."
    }
    return DownloadedFile(file.toString(), PayloadOrigin.LOCAL_FILE, expected)
}

private suspend fun ModStore.addAgentFile(key: AgentVersion, file: DownloadedFile) {
    val (id, version) = key
    if (this is RealModStore && hasVersion(id, version)) {
        batchCheck(matchesAgentPayload(id, version, file)) { "A stored version would be replaced." }
    } else {
        put(id, version, file)
        if (this is RealModStore)
            batchCheck(matchesAgentPayload(id, version, file)) {
                "The stored mod did not pass verification."
            }
    }
}

/**
 * Only this profile's switches and version choices are edited. A registry install makes an artifact
 * available, selecting it only if the mod is new. No implicit dependency changes.
 */
internal suspend fun AppStore.agentBatch(
    profileId: String,
    batch: AgentBatch,
    checkAccess: () -> Unit,
): List<String> =
    withContext(Dispatchers.IO) {
        checkAccess()
        val before = state.value
        checkAgentReady(before, profileId)
        batchCheck(batch != AgentBatch()) { "Supply at least one mod change." }
        val installed = before.installed.toMutableMap()
        val local = mutableListOf<CatalogMod>()
        val transfers = mutableMapOf<AgentVersion, DownloadedFile>()
        val staging =
            if (batch.imports.isEmpty()) null else Files.createTempDirectory("nnomm-import-")
        try {
            for (request in batch.imports) {
                checkAccess()
                val file = request.stage(checkNotNull(staging))
                val path = Path.of(file.path)
                val hash = checkNotNull(file.verifiedHash)
                val id = localModId(path, hash)
                val version = hash.take(12)
                batchCheck(id !in installed && before.catalog.none { it.id == id }) {
                    "This local build already exists. Use its installed ID."
                }
                transfers[AgentVersion(id, version)] = file
                local +=
                    CatalogMod(
                        id,
                        path.nameWithoutExtension,
                        versions = listOf(ModVersion(version)),
                        localFile = path.name,
                    )
                installed[id] =
                    InstalledMod(
                        id,
                        ModSource.LOCAL,
                        path.name,
                        setOf(version),
                        version,
                        mapOf(profileId to ProfileMod(request.on, version)),
                    )
            }
            val registry =
                batch.installs.associateWith { key ->
                    val (id, version) = key
                    val mod = before.mod(id)
                    val artifact =
                        batchValue(mod.versions.singleOrNull { it.version == version }) {
                            "Unknown registry version."
                        }
                    batchCheck(
                        mod.localFile == null &&
                            artifact.unavailableReason == null &&
                            normalizedHash(artifact.hash)?.matches(sha256Pattern) == true
                    ) {
                        "Choose a registry version with a SHA-256 digest."
                    }
                    val old = installed[id]
                    batchCheck(
                        old == null ||
                            (old.source == ModSource.REGISTRY &&
                                !old.fileMissing &&
                                version !in old.versions)
                    ) {
                        "This version is already installed or conflicts with a local mod."
                    }
                    installed[id] =
                        old?.copy(versions = old.versions + version)
                            ?: InstalledMod(
                                id,
                                versions = setOf(version),
                                defaultVersion = version,
                                profiles = mapOf(profileId to ProfileMod(false, version)),
                            )
                    mod to artifact
                }
            val switches = batch.enable + batch.disable
            val versions = batch.versions.associate { it.id to it.version }
            batchCheck(
                switches.distinct().size == switches.size && versions.size == batch.versions.size
            ) {
                "Select each switch and version only once."
            }
            val changed = switches.toSet() + versions.keys
            for (id in changed) {
                batchCheck(local.none { it.id == id }) { "Use on in the import entry." }
                val mod = batchValue(installed[id]) { "Unknown mod." }
                val current = mod.profiles[profileId] ?: ProfileMod(false, mod.defaultVersion)
                val version = versions[id] ?: current.version
                batchCheck(!mod.fileMissing && version in mod.versions) {
                    "The requested version is missing."
                }
                val on = if (id in switches) id in batch.enable else current.on
                installed[id] =
                    mod.copy(
                        profiles = mod.profiles + (profileId to current.copy(on = on, version = version))
                    )
            }
            val next = before.copy(installed = installed, catalog = before.catalog + local)
            val active = gamePlan(next).versions
            batchCheck(active.keys.none { hasProblem(next, it) }) {
                "Check for missing dependencies, files or conflicting mods."
            }
            for ((key, pair) in registry) {
                checkAccess()
                val (mod, artifact) = pair
                val file = io.downloader.download(mod, artifact) {}
                transfers[key] = file
                batchCheck(
                    file.origin == PayloadOrigin.REGISTRY_DOWNLOAD &&
                        file.verifiedHash == normalizedHash(artifact.hash) &&
                        digest(Path.of(file.path)) == file.verifiedHash
                ) {
                    "A registry download failed verification."
                }
            }
            commitAgentBatch(before, next, changed + local.map { it.id }, checkAccess) {
                for ((id, version) in active + versions) {
                    if (AgentVersion(id, version) !in transfers)
                        batchCheck(io.modStore.hasVersion(id, version)) {
                            "A required version is missing."
                        }
                }
                for ((key, file) in transfers) {
                    checkAccess()
                    io.modStore.addAgentFile(key, file)
                }
            }
            local.map { it.id }
        } finally {
            transfers.values.forEach { it.close() }
            staging?.let(::deleteTree)
        }
    }
