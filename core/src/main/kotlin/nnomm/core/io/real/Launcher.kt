package nnomm.core.io.real

import java.net.URLEncoder
import java.nio.file.*
import kotlin.io.path.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.*
import nnomm.core.io.*
import nnomm.core.model.*

internal fun isGameExecutableName(name: String): Boolean =
    name.equals(WINDOWS_GAME_EXE, true) ||
        name == "NuclearOption" ||
        name == LINUX_GAME_EXE

private fun isGameProcess(p: ProcessHandle): Boolean =
    p.info().command().orElse("").substringAfterLast('/').substringAfterLast('\\').let {
        isGameExecutableName(it) ||
            p.info().arguments().orElse(emptyArray()).any { arg ->
                arg.substringAfterLast('/')
                    .substringAfterLast('\\')
                    .let { base ->
                        base.equals(WINDOWS_GAME_EXE, true) || base == LINUX_GAME_EXE
                    }
            }
    }

internal fun gameProcessRunning(): Boolean =
    ProcessHandle.allProcesses().use { all -> all.anyMatch(::isGameProcess) }

/**
 * Closes Nuclear Option like Stop in Steam: first ask its windows to close (taskkill without /F on
 * Windows, SIGTERM elsewhere), then end it after [graceMs].
 */
/**
 * Only the game itself may be stopped: its own executable, or Wine/Proton running it. Detection
 * above also accepts any process that names NuclearOption.exe or NuclearOption.x86_64 as an
 * argument (an editor, a tool), which must never be killed.
 */
internal fun isGameToStop(command: String?, arguments: List<String>?): Boolean {
    val exe = command.orEmpty().substringAfterLast('/').substringAfterLast('\\')
    if (isGameExecutableName(exe)) return true
    return exe.startsWith("wine", true) &&
        arguments?.firstOrNull()
            ?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.equals(WINDOWS_GAME_EXE, true) == true
}

private fun isGameToStop(p: ProcessHandle): Boolean =
    p.info().let { isGameToStop(it.command().orElse(null), it.arguments().orElse(null)?.asList()) }

private fun gameProcesses() = ProcessHandle.allProcesses().use { all -> all.filter { isGameToStop(it) }.toList() }

internal suspend fun stopGameProcesses(extra: ProcessHandle? = null, graceMs: Long = 10_000): Boolean =
    stopTargets((gameProcesses() + listOfNotNull(extra)).distinctBy { it.pid() }.filter { it.isAlive }, graceMs)

private suspend fun stopTargets(targets: List<ProcessHandle>, graceMs: Long): Boolean =
    withContext(Dispatchers.IO) {
        val windows = System.getProperty("os.name").startsWith("Windows")
        targets.forEach { p ->
            if (windows) runCatching { ProcessBuilder("taskkill", "/PID", p.pid().toString()).start().waitFor() }
            else p.destroy()
        }
        withTimeoutOrNull(graceMs) { while (targets.any { it.isAlive }) delay(250) }
        targets.filter { it.isAlive }.forEach { it.destroyForcibly() }
        withTimeoutOrNull(5_000) { while (targets.any { it.isAlive }) delay(250) }
        targets.none { it.isAlive }
    }

private fun canonicalKey(path: Path): Path =
    runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }

private fun steamLibraries(steam: Path): List<Path> {
    val vdf =
        listOf(
                steam.resolve("steamapps/libraryfolders.vdf"),
                steam.resolve("config/libraryfolders.vdf"),
            )
            .firstOrNull { it.isRegularFile() }
    val libs =
        vdf?.let {
                runCatching { it.readText() }.getOrNull()
            }
            ?.let {
                Regex("\"path\"\\s+\"(.+?)\"")
                    .findAll(it)
                    .map { m -> Path.of(m.groupValues[1].replace("\\\\", "/")) }
                    .toList()
            }
            .orEmpty() + steam
    return libs.distinctBy(::canonicalKey)
}

internal fun defaultLinuxSteamRoots(userHome: String = System.getProperty("user.home")): List<Path> =
    listOf(
        Path.of(userHome, ".steam/steam"),
        Path.of(userHome, ".local/share/Steam"),
        Path.of(userHome, ".var/app/com.valvesoftware.Steam/.local/share/Steam"),
        Path.of(userHome, "snap/steam/common/.local/share/Steam"),
    )

/**
 * Steam-library search on Windows (from NOMM's Paths.kt, MIT, 3dacae5) and standard Linux Steam
 * installs (native, Flatpak, Snap).
 */
suspend fun findGameFolder(
    settings: SettingsValues,
    osName: String = System.getProperty("os.name"),
    linuxSteamRoots: List<Path> = defaultLinuxSteamRoots(),
): String? =
    withContext(Dispatchers.IO) {
        settings.general["gamePath"]
            ?.content
            ?.takeIf { it.isNotBlank() && hasGameExecutable(Path.of(it)) }
            ?.let {
                return@withContext it
            }
        if (osName.startsWith("Windows", true)) {
            val process =
                ProcessBuilder("reg", "query", "HKCU\\Software\\Valve\\Steam", "/v", "SteamPath")
                    .start()
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return@withContext null
            }
            val text = process.inputStream.bufferedReader().use { it.readText() }
            val steam =
                Regex("SteamPath\\s+REG_SZ\\s+(.*)").find(text)?.groupValues?.get(1)?.trim()?.let {
                    Path.of(it)
                } ?: return@withContext null
            return@withContext steamLibraries(steam)
                .map { it.resolve("steamapps/common/Nuclear Option") }
                .firstOrNull { hasGameExecutable(it) }
                ?.toString()
        }
        if (osName.startsWith("Linux", true)) {
            val roots = linuxSteamRoots.filter { it.isDirectory() }.distinctBy(::canonicalKey)
            return@withContext roots
                .flatMap(::steamLibraries)
                .distinctBy(::canonicalKey)
                .map { it.resolve("steamapps/common/Nuclear Option") }
                .firstOrNull { hasGameExecutable(it) }
                ?.toString()
        }
        null
    }

class RealGameLauncher(
    private val home: Path,
    private val scope: CoroutineScope,
    private val fakeCommand: List<String>? = null,
    private val detect: () -> Boolean = ::gameProcessRunning,
    private val notice: (String) -> Unit = {},
    private val readDoorstop: (Path) -> ByteArray = { Files.readAllBytes(it) },
    private val writeDoorstop: (Path, ByteArray) -> Unit = { path, bytes ->
        atomic(path, String(bytes, DoorstopIni.charset), DoorstopIni.charset, createParents = false)
    },
) : GameLauncher {
    private val flow = MutableStateFlow(detect())
    override val running = flow.asStateFlow()
    private val mutex = Mutex()
    private var launched: Process? = null
    @Volatile private var observedGame: Pair<String, ProcessHandle>? = null
    private var pending = false
    // Folders whose failed restore was announced; a folder leaves the set when it restores.
    private val announcedRestoreFailures = mutableSetOf<String>()

    init {
        if (!flow.value) tryRestoreDoorstop()
        scope.launch {
            while (isActive) {
                mutex.withLock {
                    if (!pending) {
                        val now = detect() || launched?.isAlive == true
                        if (!now) tryRestoreDoorstop()
                        flow.value = now
                    }
                }
                delay(3000)
            }
        }
    }

    private val restores
        get() = DoorstopRestores(home)

    // Each folder can recover even if another library is absent or locked.
    private fun tryRestoreDoorstop(launchGame: Path? = null): Exception? {
        var failure: Exception? = null
        val failedFolders = mutableListOf<Path>()
        try {
            for (record in restores.records()) {
                val game = Path.of(record.getValue("path")).parent
                DoorstopLocks.locked(game) {
                    val current = restores.read(game)
                    if (current.isNotEmpty()) {
                        try {
                            restoreDoorstop(game, current)
                        } catch (e: Exception) {
                            if (
                                launchGame == null ||
                                    DoorstopLocks.key(game) == DoorstopLocks.key(launchGame)
                            )
                                failure = e
                            // A refused atomic edit may not even allow a comparison read.
                            // Do not claim mods were disabled without evidence of a change.
                            if (restores.read(game)["changed"] != "false")
                                failedFolders += listOf(game)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            failure = e
        }
        // Keys come from the recorded path, so a folder that is absent for a while keeps its key.
        fun noticeKey(game: Path) = game.toAbsolutePath().normalize().toString()
        val failedKeys = failedFolders.associateBy { noticeKey(it) }
        // A folder stays announced until its restore record is gone, also while it is absent.
        val pendingKeys =
            runCatching {
                    restores
                        .records()
                        .map { noticeKey(Path.of(it.getValue("path")).parent) }
                        .toSet()
                }
                .getOrElse { announcedRestoreFailures.toSet() }
        announcedRestoreFailures.retainAll(pendingKeys)
        val newlyFailed = failedKeys.filterKeys { it !in announcedRestoreFailures }.values
        if (newlyFailed.isNotEmpty()) {
            announcedRestoreFailures += failedKeys.keys
            val folders = if (newlyFailed.size == 1) "that game folder" else "those game folders"
            val configLabel =
                newlyFailed
                    .mapNotNull { runCatching { restores.read(it)["path"] }.getOrNull() }
                    .map { Path.of(it).fileName.toString() }
                    .distinct()
                    .singleOrNull() ?: "doorstop_config.ini"
            notice(
                "NNOMM could not turn the mods back on in $configLabel in ${newlyFailed.joinToString()}. Close programs that use $folders; NNOMM tries again."
            )
        }
        return failure
    }

    private fun restoreDoorstop(game: Path, restore: Map<String, String>) {
        val path = Path.of(restore.getValue("path"))
        if (Files.notExists(game)) return
        val bytes =
            restore["bytes"]?.let { java.util.Base64.getDecoder().decode(it) }
                ?: restore.getValue("text").toByteArray(DoorstopIni.charset)
        if (!Files.exists(path) || !readDoorstop(path).contentEquals(bytes)) {
            if (restore["changed"] == "false") restores.write(game, restore + ("changed" to "true"))
            writeDoorstop(path, bytes)
        }
        if (path.fileName?.toString() == "run_bepinex.sh") ensureExecutable(path)
        restores.clear(game)
    }

    /** A scoped stop may only reach the process observed for that launch. */
    internal suspend fun stopForAgent(profile: String?, checkAccess: () -> Unit): Boolean {
        val observed = observedGame
        val process = if (profile == null) gameProcesses().singleOrNull() else
            observed?.takeIf { it.first == profile }?.second
        if (process == null || !process.isAlive || !running.value) return false
        checkAccess()
        return stopTargets(listOf(process), 10_000)
    }

    override suspend fun stop(): Boolean {
        val stopped = stopGameProcesses(launched?.toHandle())
        mutex.withLock { if (!pending) flow.value = detect() || launched?.isAlive == true }
        return stopped
    }

    override suspend fun start(state: AppState, withoutMods: Boolean) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                require(!detect() && !flow.value) { "Nuclear Option is already running." }
                val game = Path.of(requireNotNull(state.game.folder)).toRealPath()
                val (_, platform) =
                    requireNotNull(detectGameExecutable(game)) {
                        "$WINDOWS_GAME_EXE or $LINUX_GAME_EXE was not found in $game"
                    }
                // Recover an interrupted vanilla launch before deriving this launch mode.
                tryRestoreDoorstop(game)?.let { throw DoorstopSettingsFailure(it) }
                val configFile = safe(game, loaderConfigName(platform))
                try {
                    DoorstopLocks.locked(game) {
                        if (withoutMods && configFile.exists()) {
                            try {
                                val bytes =
                                    try {
                                        readDoorstop(configFile)
                                    } catch (e: java.io.IOException) {
                                        throw DoorstopSettingsFailure(e)
                                    }
                                val disabled =
                                    if (platform == GamePlatform.LINUX_NATIVE)
                                        RunBepInExScript.read(bytes).setEnabled(false)
                                    else
                                        DoorstopIni.read(bytes)
                                            .setEnabled(false, includeLegacy = true)
                                restores.write(
                                    game,
                                    mapOf(
                                        "path" to configFile.toString(),
                                        "bytes" to
                                            java.util.Base64.getEncoder().encodeToString(bytes),
                                        "changed" to "false",
                                    ),
                                )
                                writeDoorstop(configFile, disabled)
                                if (platform == GamePlatform.LINUX_NATIVE)
                                    ensureExecutable(configFile)
                                restores.write(
                                    game,
                                    restores.read(game) +
                                        ("changed" to (!bytes.contentEquals(disabled)).toString()),
                                )
                            } catch (e: Exception) {
                                if (e is DoorstopSettingsFailure) throw e
                                throw DoorstopSettingsFailure(e)
                            }
                        }
                    }
                    val args =
                        state.settings.value("launchArgs", state.profileId)?.content.orEmpty()
                    val uri =
                        if (args.isBlank()) "steam://rungameid/2168680"
                        else
                            "steam://run/2168680//" +
                                URLEncoder.encode(args, Charsets.UTF_8).replace("+", "%20")
                    val os = System.getProperty("os.name")
                    val command =
                        fakeCommand
                            ?: when {
                                os.startsWith("Windows", true) ->
                                    listOf("cmd.exe", "/d", "/c", "start", "", uri)
                                os.startsWith("Mac", true) -> listOf("open", uri)
                                else -> listOf("xdg-open", uri)
                            }
                    launched = ProcessBuilder(command).directory(game.toFile()).start()
                    flow.value = fakeCommand != null
                    pending = true
                    scope.launch {
                        var exited = false
                        var seen = fakeCommand != null
                        try {
                            val deadline = System.nanoTime() + 60_000_000_000L
                            while (!seen && System.nanoTime() < deadline) {
                                seen = detect()
                                if (!seen) delay(500)
                            }
                            if (seen) {
                                val process = if (fakeCommand != null) launched?.toHandle()
                                    else gameProcesses().singleOrNull()
                                if (!withoutMods && process != null) observedGame = state.profileId to process
                                flow.value = true
                            }
                            if (seen)
                                while (
                                    detect() || (fakeCommand != null && launched?.isAlive == true)
                                ) delay(500)
                            exited = seen
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) {
                                if (
                                    withoutMods &&
                                        (exited || !seen) &&
                                        !detect() &&
                                        (fakeCommand == null || launched?.isAlive != true)
                                )
                                    tryRestoreDoorstop()
                                pending = false
                                observedGame = null
                                flow.value = false
                                launched = null
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (withoutMods) tryRestoreDoorstop()?.let { e.addSuppressed(it) }
                    pending = false
                    flow.value = false
                    throw e
                }
                Unit
            }
        }
}
