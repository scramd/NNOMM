package nnomm.core.agent

import java.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import nnomm.core.agent.Permission.*
import nnomm.core.io.real.gameProcessRunning
import nnomm.core.model.*
import nnomm.core.settings.SETTINGS
import nnomm.core.store.*

internal class AgentError(message: String) : Exception(message)

internal fun deny(message: String): Nothing = throw AgentError(message)

internal data class Grant(
    val profileId: String?,
    val permissions: Set<Permission>,
    val until: Long,
) {
    fun need(permission: Permission) {
        if (permission !in permissions) deny("Permission required: ${permission.label}.")
    }

    fun target(state: AppState, args: JsonObject): String {
        val id =
            if ("profile" in args) args.string("profile")
            else profileId ?: deny("Specify a profile ID.")
        if ((profileId != null && id != profileId) || state.profiles.none { it.id == id })
            deny("Profile unavailable or outside this session.")
        return id
    }
}

private data class Command(val permission: Permission?, val example: String, val note: String = "")

private val operations =
    mapOf(
        "help" to Command(null, "{}"),
        "status" to Command(null, "{}"),
        "inspect" to
            Command(
                READ,
                """{"profile":"ID"}""",
                "Profile switches, installed versions and game state.",
            ),
        "catalog" to
            Command(
                READ,
                """{"query":"name or ID"}""",
                "Search registry mods and available versions.",
            ),
        "create" to
            Command(CREATE, """{"name":"New profile"}""", "Create an empty inactive profile."),
        "rename" to Command(RENAME, """{"profile":"ID","name":"New name"}"""),
        "delete" to
            Command(
                DELETE,
                """{"profile":"ID"}""",
                "Inactive profiles only. Default cannot be deleted.",
            ),
        "switch" to Command(SWITCH, """{"profile":"ID"}""", "Make this profile active."),
        "uninstall" to
            Command(UNINSTALL, """{"id":"mod ID"}""", "Removes the mod from all profiles."),
        "settings" to
            Command(
                READ_SETTINGS,
                """{"profile":"ID"}""",
                "Use {} for global settings with All profiles.",
            ),
        "set" to
            Command(
                WRITE_SETTINGS,
                """{"profile":"ID","key":"console","value":false}""",
                "Omit profile for global settings with All profiles. Only listed toggles and selections.",
            ),
        "launch" to
            Command(
                LAUNCH,
                """{"profile":"ID"}""",
                "Request a game launch with the active profile.",
            ),
        "stop-game" to
            Command(STOP, """{"profile":"ID"}""", "Stop the game launched with this profile. An external launch requires All profiles."),
    )
internal val commands = operations.keys + "batch"

private fun JsonObject.string(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        ?: deny("Supply a non-empty $key string.")

private fun success(block: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("ok", true)
    block()
}

private val modPermissions = setOf(TOGGLE, VERSION, IMPORT, INSTALL)

private fun Grant.help() = success {
    put(
        "usage",
        "agent <command> --json [--stdin]. For arguments, use --stdin and send one UTF-8 JSON object. Use profile IDs from status.",
    )
    putJsonObject("commands") {
        operations.forEach { (name, spec) ->
            if (spec.permission == null || spec.permission in permissions)
                putJsonObject(name) {
                    put("example", Json.parseToJsonElement(spec.example))
                    if (spec.note.isNotEmpty()) put("description", spec.note)
                    if (name == "set") putJsonObject("choices") {
                        preferences.filter { profileId == null || it.ov || it.profileOnly }.forEach {
                            putJsonObject(it.key) {
                                put("scope", if (it.profileOnly || profileId != null) "profile"
                                    else if (it.ov) "profile or global" else "global")
                                if (it.type == "toggle") put("type", "boolean")
                                else put("values", Json.encodeToJsonElement(it.options))
                            }
                        }
                    }
                }
        }
        if (permissions.any { it in modPermissions })
            putJsonObject("batch") {
                put(
                    "description",
                    "Active profile only. Combine fields in one request. Use exact IDs and versions. Imports require absolute local DLL paths and SHA-256. Enable an import with on only if allowed. After an error check state before retrying.",
                )
                putJsonObject("example") {
                    put("profile", profileId ?: "ID")
                    if (IMPORT in permissions)
                        putJsonArray("imports") {
                            addJsonObject {
                                put("path", "absolute DLL path")
                                put("sha256", "64 hex digits")
                                if (TOGGLE in permissions) put("on", true)
                            }
                        }
                    if (TOGGLE in permissions) {
                        put("enable", JsonArray(listOf(JsonPrimitive("mod ID"))))
                        put("disable", JsonArray(listOf(JsonPrimitive("other mod ID"))))
                    }
                    for ((permission, field) in
                        listOf(VERSION to "versions", INSTALL to "installs")) if (
                        permission in permissions
                    )
                        putJsonArray(field) {
                            addJsonObject {
                                put("id", "mod ID")
                                put("version", "exact version")
                            }
                        }
                }
            }
    }
}

private fun Grant.status(s: AppState) = success {
    put("expires", Instant.ofEpochMilli(until).toString())
    put("scope", if (profileId == null) "all" else "one")
    putJsonArray("permissions") { permissions.forEach { add(it.name) } }
    putJsonArray("profiles") {
        s.profiles
            .filter { profileId == null || it.id == profileId }
            .forEach {
                addJsonObject {
                    put("id", it.id)
                    put("name", it.name)
                    put("active", it.id == s.profileId)
                }
            }
    }
}

private fun inspect(s: AppState, profile: String) = success {
    put("profile", profile)
    put("active", s.profileId == profile)
    put("running", s.gameRunning)
    put("starting", s.gameStarting)
    put("gameVersion", s.game.version)
    put("pending", s.gameIoPending || s.deferredModChange)
    putJsonArray("mods") {
        for ((id, m) in s.installed) addJsonObject {
            val selection = m.profiles[profile]
            put("id", id)
            put("name", s.mod(id).name)
            put("source", m.source.name)
            put("on", selection?.on == true)
            put("version", selection?.version ?: m.defaultVersion)
            put("versions", Json.encodeToJsonElement(m.versions))
            put("missing", m.fileMissing)
            if (s.profileId == profile)
                put("problem", id in s.applyProblems || id in s.placementConflicts)
        }
    }
}

private fun catalog(s: AppState, query: String) = success {
    putJsonArray("mods") {
        for (m in s.catalog) {
            if (
                m.localFile != null || !(m.id.contains(query, true) || m.name.contains(query, true))
            )
                continue
            addJsonObject {
                put("id", m.id)
                put("name", m.name)
                putJsonArray("versions") {
                    m.versions.forEach {
                        addJsonObject {
                            put("version", it.version)
                            put("gameVersion", it.gameVersion)
                            put("dependencies", Json.encodeToJsonElement(it.dependencies))
                        }
                    }
                }
            }
        }
    }
}

// Changing paths, command arguments, update policies or hiding profiles can bypass other grants.
private val preferences =
    SETTINGS.filter {
        it.key in setOf(
            "console", "autoDeps", "warnOld", "newFrom", "ownSettings", "ownSettingsP",
            "hideServer", "showServers", "theme", "density", "textSize", "motion",
            "tileSkipNuclear", "startPage",
        )
    }

private fun Grant.settings(
    store: AppStore,
    s: AppState,
    args: JsonObject,
    write: Boolean,
): JsonObject {
    val profile = if (profileId == null && "profile" !in args) null else target(s, args)
    val options =
        preferences.filter { if (profile == null) !it.profileOnly else it.ov || it.profileOnly }
    if (!write)
        return success {
            putJsonObject("settings") {
                for (d in options) putJsonObject(d.key) {
                    val value =
                        if (profile == null) s.settings.general[d.key]
                        else s.settings.value(d.key, profile)
                    put("value", value ?: d.defaultValue ?: JsonNull)
                    put("options", Json.encodeToJsonElement(d.options))
                }
            }
        }
    val key = args.string("key")
    val d = options.singleOrNull { it.key == key } ?: deny("Setting unavailable in this scope.")
    val value = args["value"] as? JsonPrimitive ?: deny("Supply a setting value.")
    if (d.type == "toggle") {
        if (value.isString || value.booleanOrNull == null) deny("Expected a boolean.")
    } else if (!value.isString || value.content !in d.options) deny("Invalid selection.")
    if (profile != null && !d.profileOnly && key !in s.settings.overrides[profile].orEmpty())
        store.ovset(key, profile)
    store.setSetting(key, value, profile)
    return success()
}

private fun checkIdle(s: AppState, store: AppStore) {
    if (
        !s.firstStart.complete ||
            s.trouble != null ||
            s.gameStarting ||
            s.gameRunning ||
            store.io.launcher.running.value ||
            gameProcessRunning() ||
            s.gameIoPending ||
            s.deferredModChange ||
            s.downloads.any { it.status == DownloadStatus.ACTIVE } ||
            s.game.loaderRecoveryPending ||
            s.applyProblems.isNotEmpty() ||
            s.placementConflicts.isNotEmpty()
    )
        deny("Game or manager busy. Resolve pending changes before retrying.")
}

private suspend fun Grant.batch(
    store: AppStore,
    s: AppState,
    args: JsonObject,
    checkAccess: () -> Unit,
): JsonObject {
    val profile = target(s, args)
    val batch =
        try {
            Json.decodeFromJsonElement<AgentBatch>(JsonObject(args - "profile"))
        } catch (_: SerializationException) {
            deny("Invalid batch. See agent help.")
        }
    if (batch.imports.isNotEmpty()) need(IMPORT)
    if (batch.installs.isNotEmpty()) need(INSTALL)
    if (batch.versions.isNotEmpty()) need(VERSION)
    if (batch.enable.isNotEmpty() || batch.disable.isNotEmpty() || batch.imports.any { it.on })
        need(TOGGLE)
    if (batch == AgentBatch()) deny("Empty batch.")
    checkIdle(s, store)
    val imported = store.agentBatch(profile, batch, checkAccess)
    return success {
        put("profile", profile)
        put("imported", Json.encodeToJsonElement(imported))
    }
}

internal suspend fun dispatch(
    store: AppStore,
    grant: Grant,
    command: String,
    args: JsonObject,
    checkAccess: () -> Unit,
): JsonObject {
    checkAccess()
    val snapshot = store.state.value
    if (command == "batch") return grant.batch(store, snapshot, args, checkAccess)
    val op = operations[command] ?: deny("Unknown command. See agent help.")
    op.permission?.let(grant::need)
    val fields = Json.parseToJsonElement(op.example).jsonObject.keys
    if (args.keys.any { it !in fields }) deny("Unexpected argument. See agent help.")
    when (command) {
        "help" -> return grant.help()
        "status" -> return grant.status(snapshot)
        "inspect" -> return inspect(snapshot, grant.target(snapshot, args))
        "catalog" -> return catalog(snapshot, args.string("query"))
        "settings" -> return grant.settings(store, snapshot, args, false)
    }

    if (command == "stop-game") {
        val target = grant.target(snapshot, args)
        if (!snapshot.gameRunning || !store.io.launcher.running.value) deny("Game is not running.")
        if (target != snapshot.profileId) deny("Requires the active profile.")
        val launcher = store.io.launcher
        checkAccess()
        val stopped = if (launcher is nnomm.core.io.real.RealGameLauncher)
            launcher.stopForAgent(grant.profileId, checkAccess)
        else grant.profileId == null && launcher.stop()
        if (!stopped)
            deny("The running game cannot be attributed to the authorized profile.")
        return success()
    }
    checkIdle(snapshot, store)
    when (command) {
        "switch" -> {
            val id = grant.target(snapshot, args)
            if (id != "default" && snapshot.settings.general["showProfiles"]?.content == "false")
                deny("Show profiles in NNOMM first.")
            val next = snapshot.copy(profileId = id)
            store.commitAgentBatch(snapshot, next, next.installed.keys, checkAccess) {}
            return success()
        }
        "uninstall" -> {
            val id = args.string("id")
            if (grant.profileId != null || id !in snapshot.installed)
                deny("Requires All profiles and an installed mod.")
            store.agentUninstall(snapshot, id, checkAccess)
            return success()
        }
        "launch" -> {
            if (grant.target(snapshot, args) != snapshot.profileId) deny("Requires the active profile.")
            if (snapshot.game.folder == null || snapshot.game.folderMissing) deny("Check the game folder.")
            store.agentLaunch(snapshot, checkAccess)
            return success { put("requested", command) }
        }
    }

    return store.agentAction(checkAccess) {
            val s = store.state.value
            checkIdle(s, store)
            fun target() = grant.target(s, args)
            fun name() =
                args.string("name").trim().also {
                    if (it.length > 100 || it.any(Char::isISOControl)) deny("Invalid profile name.")
                }
            checkAccess()
            when (command) {
                "create" -> {
                    if (grant.profileId != null) deny("Requires All profiles.")
                    val id =
                        store.newProfile(
                            name(),
                            copyCurrent = false,
                            ownSettings = false,
                            activate = false,
                        )
                    success { put("profile", id) }
                }
                "rename" -> {
                    store.renameProfile(target(), name())
                    success()
                }
                "delete" -> {
                    val id = target()
                    if (id == "default" || id == s.profileId)
                        deny("Cannot delete Default or the active profile.")
                    store.deleteProfile(id)
                    success()
                }
                "set" -> grant.settings(store, s, args, true)
                else -> deny("Unknown command.")
            }
        }
}
