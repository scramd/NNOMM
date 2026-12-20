package nnomm.core.agent

import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import nnomm.core.io.real.settingsHome
import nnomm.core.store.AppStore

private fun rejected(message: String) = buildJsonObject {
    put("ok", false)
    put("error", message)
}

enum class Permission(val label: String) {
    READ("Read profiles and installed mods"),
    TOGGLE("Enable and disable mods"),
    VERSION("Change mod versions"),
    INSTALL("Install registry mods"),
    IMPORT("Import local mods"),
    UNINSTALL("Uninstall mods globally"),
    SWITCH("Switch active profile"),
    CREATE("Create profiles"),
    RENAME("Rename profiles"),
    DELETE("Delete inactive profiles"),
    READ_SETTINGS("Read settings"),
    WRITE_SETTINGS("Change settings"),
    LAUNCH("Launch game"),
    STOP("Stop game"),
}

data class AgentStatus(
    val active: Boolean = false,
    val profileId: String? = null,
    val permissions: Set<Permission> = emptySet(),
    val remainingSeconds: Long = 0,
    val activity: List<String> = emptyList(),
    val instructions: String = "",
)

/** Window owned. No listener, timer or persisted grant before Start. */
class AgentAccess(
    private val store: AppStore,
    private val home: Path = settingsHome(),
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val mutable = MutableStateFlow(AgentStatus())
    val status = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closed = false
    private var current: Session? = null

    private inner class Session(val grant: Grant, val until: Long, val deadline: Long) {
        val transport = AgentTransport(home, ::handle)
        var timer: Job? = null

        fun remaining() = minOf(until - now(), (deadline - System.nanoTime()) / 1_000_000)

        suspend fun handle(command: String, args: JsonObject): JsonObject {
            val before = store.state.value
            val result =
                try {
                    val checkAccess = {
                        synchronized(this@AgentAccess) {
                            if (current !== this || remaining() <= 0) deny("Access ended.")
                        }
                    }
                    checkAccess()
                    dispatch(store, grant, command, args, checkAccess)
                } catch (e: AgentError) {
                    rejected(e.message!!)
                } catch (e: nnomm.core.store.AgentBatchError) {
                    rejected(e.message!!)
                } catch (_: Exception) {
                    rejected("Request failed. Inspect the current state before retrying.")
                }
            synchronized(this@AgentAccess) {
                if (current === this) {
                    val action = command.takeIf { it in commands } ?: "Unknown command"
                    val target = (args["profile"] as? JsonPrimitive)?.content ?: grant.profileId
                    val name = before.profiles.find { it.id == target }?.name
                    val label = if (name == null) action else "$action ($name)"
                    val line = if (result["ok"] != JsonPrimitive(true)) "Denied or failed  $label"
                    else if (command == "batch") {
                        val counts = args.entries.mapNotNull { (field, values) ->
                            (values as? JsonArray)?.let { "${it.size} $field" }
                        }
                        "OK  $label  ${counts.joinToString()}"
                    } else "OK  $label"
                    mutable.update { it.copy(activity = (listOf(line) + it.activity).take(30)) }
                    if (grant.profileId != null && store.state.value.profiles.none { it.id == grant.profileId }) stop()
                }
            }
            return result
        }
    }

    suspend fun start(profileId: String?, permissions: Set<Permission>, minutes: Int) =
        withContext(Dispatchers.IO + NonCancellable) {
            synchronized(this@AgentAccess) {
                check(!closed && current == null) { "Close the current session first." }
                require(minutes in 1..1440 && permissions.isNotEmpty()) {
                    "Select permissions and a duration of 1 to 1440 minutes."
                }
                require(
                    profileId == null || store.state.value.profiles.any { it.id == profileId }
                ) {
                    "Choose an existing profile."
                }
                require(
                    profileId == null ||
                        permissions.none { it == Permission.CREATE || it == Permission.UNINSTALL }
                ) {
                    "Creating profiles and uninstalling mods require All profiles."
                }
                val duration = minutes * 60_000L
                val until = now() + duration
                val session =
                    Session(
                        Grant(profileId, permissions.toSet(), until),
                        until,
                        System.nanoTime() + duration * 1_000_000,
                    )
                val instructions = instructions(session.until)
                try {
                    session.transport.start()
                } catch (_: Exception) {
                    session.transport.close()
                    error(
                        "Could not start private local access. Check that the settings folder is writable."
                    )
                }
                current = session
                mutable.value =
                    AgentStatus(
                        true,
                        profileId,
                        session.grant.permissions,
                        minutes * 60L,
                        instructions = instructions,
                    )
                session.timer =
                    scope.launch {
                        while (isActive) {
                            delay(500)
                            synchronized(this@AgentAccess) {
                                if (current !== session) return@launch
                                val remaining = session.remaining()
                                if (remaining <= 0 || (profileId != null &&
                                        store.state.value.profiles.none { it.id == profileId })) stop()
                                else
                                    mutable.update {
                                        it.copy(remainingSeconds = (remaining + 999) / 1000)
                                    }
                            }
                        }
                    }
            }
        }

    @Synchronized
    fun stop() {
        val old = current ?: return
        current = null
        mutable.value = AgentStatus(activity = mutable.value.activity)
        old.timer?.cancel()
        old.transport.close()
    }

    @Synchronized
    override fun close() {
        closed = true
        stop()
        scope.cancel()
    }
}

private fun instructions(until: Long): String {
    val expires =
        Instant.ofEpochMilli(until)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    val windows = System.getProperty("os.name").startsWith("Windows")
    val shell = if (windows) "PowerShell" else "a shell"
    fun quote(value: String) = "'" + value.replace("'", if (windows) "''" else "'\\''") + "'"
    val process = ProcessHandle.current().info().command().orElse("java")
    val packaged = System.getProperty("jpackage.app-path")
        ?: process.takeIf { Path.of(it).fileName.toString().lowercase() in setOf("nnomm", "nnomm.exe") }
    val launcher = packaged?.let(::quote)
        ?: "${quote(process)} -cp ${quote(System.getProperty("java.class.path"))} nnomm.app.MainKt"
    val app = if (windows) "& $launcher" else launcher
    val pipe = if (windows) " | Out-String" else ""
    return """
        You have temporary access to NNOMM (New Nuclear Option Mod Manager) until $expires.
        Run these commands in $shell on the computer running NNOMM, as the same user.
        $app agent help --json$pipe
        $app agent status --json$pipe
        Help lists available commands, parameters and examples. Status shows your permissions and accessible profiles.
        Use this interface for NNOMM operations. Do not edit its files directly or bypass permissions.
        Access expires automatically.
    """
        .trimIndent()
}
