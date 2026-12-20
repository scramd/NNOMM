@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package nnomm.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nnomm.core.agent.AgentStatus
import nnomm.core.agent.Permission
import nnomm.core.agent.Permission.*
import nnomm.core.model.AppState
import nnomm.ui.AppModel
import nnomm.ui.Page
import nnomm.ui.kit.*
import nnomm.ui.theme.LocalNnTheme

internal val agentPresets = linkedMapOf(
    "Read only" to setOf(READ, READ_SETTINGS),
    "Test local mods" to setOf(READ, TOGGLE, VERSION, IMPORT),
    "Manage profiles" to setOf(READ, SWITCH, CREATE, RENAME),
)

private val globalOnly = setOf(CREATE, UNINSTALL)
private val durations = listOf(15, 30, 60, 120)

/** A draft belongs to this window. A preset can never widen the scope or start a session. */
internal class AgentDraft {
    var profileId by mutableStateOf("default")
    var allProfiles by mutableStateOf(false)
        private set
    var permissions by mutableStateOf(emptySet<Permission>())
        private set
    var duration by mutableStateOf(1)
    var custom by mutableStateOf("")
    val minutes get() = durations.getOrNull(duration) ?: custom.toIntOrNull()?.takeIf { it in 1..1440 }
    var starting by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)

    fun changeScope(all: Boolean) {
        allProfiles = all
        select(permissions)
    }

    fun allowed(selection: Set<Permission>) = if (allProfiles) selection else selection - globalOnly

    fun select(selection: Set<Permission>) {
        permissions = allowed(selection)
        error = null
    }
}

@Composable
internal fun AgentBanner(model: AppModel) {
    val session by model.agentStatus.collectAsState()
    if (!session.active) return
    val c = LocalNnTheme.current.colors
    val profiles by remember(model) { model.store.state.map { it.profiles }.distinctUntilChanged() }
        .collectAsState(model.store.state.value.profiles)
    val profile = if (session.profileId == null) "All profiles"
        else profiles.firstOrNull { it.id == session.profileId }?.name ?: "Profile removed"
    val seconds = session.remainingSeconds
    val left = "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    Row(
        Modifier.fillMaxWidth().background(c.warnBg).padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label("Agent access", color = c.warn, weight = 650)
        Label(profile, Modifier.weight(1f), maxLines = 1)
        Label("$left left", width = 88f, weight = 600)
        Button("Permissions", {
            model.ui.go(Page.Settings)
            model.ui.settings.apply {
                category = "agent"
                scope = "all"
                query = ""
            }
        }, size = ControlSize.Small)
        Button("Stop access", model.agent::stop, size = ControlSize.Small, kind = ButtonKind.Danger)
    }
}

@Composable
internal fun AgentSettings(model: AppModel, state: AppState) {
    val session by model.agentStatus.collectAsState()
    val draft = model.ui.settings.agent
    val c = LocalNnTheme.current.colors
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Label("Agent access", size = 15f, weight = 650)
        when {
            session.active -> ActiveSession(model, session, state)
            draft.starting -> Label("Starting temporary access…", color = c.text2)
            else -> {
                Label("Access is off. During a session, local programs running as you can use the selected permissions.",
                    color = c.text2)
                AgentForm(model, state, draft)
            }
        }
        if (session.active || session.activity.isNotEmpty()) {
            Heading("Recent activity")
            if (session.activity.isEmpty()) Label("No requests yet.", color = c.text2)
            session.activity.forEach { Label(it, color = c.text2) }
        }
    }
}

@Composable
private fun Heading(text: String) {
    val c = LocalNnTheme.current.colors
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(c.line))
    Label(text, weight = 650)
}

@Composable
private fun ProfileNotice(profileId: String?, permissions: Set<Permission>, state: AppState) {
    val c = LocalNnTheme.current.colors
    if (permissions.any { it in setOf(TOGGLE, VERSION, INSTALL, IMPORT, LAUNCH, STOP) }) {
        if (profileId != null && profileId != state.profileId)
            Label("This profile is inactive. Mod changes and game controls require the active profile.", color = c.warn)
        else if (state.gameRunning || state.gameStarting)
            Label("NNOMM refuses mod changes while the game is running or starting.", color = c.warn)
    }
}

@Composable
private fun AgentForm(model: AppModel, state: AppState, draft: AgentDraft) {
    val c = LocalNnTheme.current.colors
    val index = state.profiles.indexOfFirst { it.id == draft.profileId }
    val missing = !draft.allProfiles && index == -1
    Heading("Profile access")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SegmentedControl(listOf("One profile", "All profiles"), if (draft.allProfiles) 1 else 0,
            { draft.changeScope(it == 1) })
        if (!draft.allProfiles) Select(state.profiles.map { it.name }, index,
            { draft.profileId = state.profiles[it].id }, Modifier.width(210.dp))
    }
    if (missing) Label("This profile no longer exists. Choose another profile.", color = c.warn)
    else ProfileNotice(if (draft.allProfiles) null else draft.profileId, draft.permissions, state)
    Heading("Permissions")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        agentPresets.forEach { (name, preset) ->
            val label = if (!draft.allProfiles && CREATE in preset) "Manage profile" else name
            Chip(label, selected = draft.permissions == draft.allowed(preset), onClick = { draft.select(preset) })
        }
        Button("Clear", { draft.select(emptySet()) }, size = ControlSize.Small, kind = ButtonKind.Ghost)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 476.dp) 2 else 1
        val perColumn = (Permission.entries.size + columns - 1) / columns
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Permission.entries.chunked(perColumn).forEach { group ->
                Column(Modifier.weight(1f)) {
                    group.forEach { permission ->
                        val selected = permission in draft.permissions
                        val enabled = draft.allProfiles || permission !in globalOnly
                        control(
                            Modifier.fillMaxWidth().semantics { toggleableState = ToggleableState(selected) },
                            enabled = enabled,
                            role = Role.Checkbox,
                            onClick = {
                                draft.select(if (selected) draft.permissions - permission else draft.permissions + permission)
                            },
                        ) { modifier, hovered, _ ->
                            Row(
                                modifier.heightIn(min = 29.dp).alpha(if (enabled) 1f else .5f)
                                    .background(if (hovered) c.raise else Color.Transparent, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SelectionGlyph(selected, radio = false)
                                Label(permission.label)
                            }
                        }
                    }
                }
            }
        }
    }
    if (!draft.allProfiles) Label("Creating profiles and uninstalling mods require All profiles.", color = c.text2)
    if (DELETE in draft.permissions) Label("Only inactive profiles other than Default can be deleted.", color = c.warn)
    if (LAUNCH in draft.permissions) Label("Launching the game follows your settings. Closing NNOMM ends access.", color = c.warn)
    if (STOP in draft.permissions) Label("Stopping the game can lose unsaved progress.", color = c.warn)
    if (IMPORT in draft.permissions || INSTALL in draft.permissions)
        Label("Mods can run code when the game starts. Only allow installs from sources you trust.", color = c.warn)
    Heading("Duration")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SegmentedControl(listOf("15 min", "30 min", "1 h", "2 h", "Custom"), draft.duration, { draft.duration = it })
        if (draft.duration == durations.size) Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SettingField(draft.custom, { value ->
                if (value.length <= 4 && value.all { it in '0'..'9' }) draft.custom = value
            }, Modifier.width(70.dp), "1–1440")
            Label("minutes")
        }
    }
    if (draft.minutes == null) Label("Enter 1 to 1440 minutes.", color = c.warn)
    draft.error?.let { Label(it, color = c.danger) }
    if (model.isDemo) Label("Temporary access is unavailable in the demo.", color = c.text2)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button("Start temporary access", model::startAgentAccess, kind = ButtonKind.Strong,
            enabled = !model.isDemo && !missing && draft.minutes != null && draft.permissions.isNotEmpty())
        Label("${draft.permissions.size} of ${Permission.entries.size} selected", color = c.text2)
    }
}

@Composable
private fun ActiveSession(model: AppModel, session: AgentStatus, state: AppState) {
    val c = LocalNnTheme.current.colors
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(message) {
        if (message != null) {
            delay(3500)
            message = null
        }
    }
    Label("Paste the instructions into your agent chat, then tell the agent what to do.", color = c.text2)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button("Copy agent instructions", {
            scope.launch {
                message = try {
                    model.platform.copyAndConfirm(session.instructions)
                    "Instructions copied."
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    "Could not copy the instructions. Try again."
                }
            }
        }, kind = ButtonKind.Strong)
        Button("Stop access", model.agent::stop, kind = ButtonKind.Danger)
    }
    message?.let { Label(it, color = c.text2) }
    ProfileNotice(session.profileId, session.permissions, state)
    Heading("Granted permissions")
    Permission.entries.filter { it in session.permissions }.forEach { Label(it.label) }
    Label("Stop access to change the profile, permissions or duration.", color = c.text2)
}
