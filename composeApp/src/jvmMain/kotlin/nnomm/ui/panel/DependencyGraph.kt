package nnomm.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nnomm.core.model.*
import nnomm.core.rules.*
import nnomm.ui.*
import nnomm.ui.dialogs.Dialog
import nnomm.ui.kit.*
import nnomm.ui.theme.LocalNnTheme

class DependencyGraph(private val modId: String) : Overlay {
    @Composable
    override fun Content() {
        val model = LocalApp.current
        val state by model.store.state.collectAsState()
        val theme = LocalNnTheme.current
        val history = remember(this) { mutableStateListOf(modId) }
        val root = history.last()
        key(root) {
            Dialog(
                open = true,
                title = "Dependencies and conflicts",
                onDismiss = model::closeOverlay,
                wide = true,
                headerClose = true,
                leftFooter = {
                    Button("Back", { history.removeAt(history.lastIndex) },
                        kind = ButtonKind.Ghost, enabled = history.size > 1)
                },
                footer = { Button("Close", model::closeOverlay) },
            ) {
                Label("Choose a mod to follow its links. On and Off refer to ${state.profile().name}.",
                    color = theme.colors.text2, lineHeight = 18.sp)
                CompositionLocalProvider(LocalNnTheme provides theme) {
                    DependencyTree(state, root) { history.add(it) }
                }
            }
        }
    }
}

@Composable
internal fun DependencyTree(state: AppState, root: String, follow: ((String) -> Unit)? = null) {
    val model = LocalApp.current
    val theme = LocalNnTheme.current
    val c = theme.colors
    val shape = RoundedCornerShape(theme.radius)
    val groups = remember(state.catalog, state.installed, state.profileId, root) { state.modRelations(root) }
    if (groups.isEmpty() && follow == null) {
        Label("No dependencies or conflicts listed.", color = c.text2)
        return
    }
    Column(Modifier.fillMaxWidth()) {
        val mod = state.mod(root)
        Row(
            Modifier.fillMaxWidth().background(c.raise2, shape).border(1.dp, c.line2, shape).padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModTile(mod.id, mod.name, mod.demoPicture, TileSize.Small, imageUrl = mod.imageUrl)
            Label(mod.name, Modifier.weight(1f), weight = 700)
            Button(
                if (follow == null) "Expand" else "Open details",
                {
                    if (follow == null) model.openOverlay("graph")
                    else {
                        model.closeOverlay()
                        model.ui.openMod(root)
                    }
                },
                kind = ButtonKind.Line,
                size = ControlSize.Small,
            )
        }
        Branches(state, groups, if (follow != null) root else null, follow)
    }
}

// Each row draws its own section of the stem so wrapped names keep the elbow centred.
private fun Modifier.stem(color: Color, elbow: Color? = null, last: Boolean = false) =
    drawBehind {
        val x = 19.dp.toPx()
        val edge = 39.dp.toPx()
        val middle = (size.height + 6.dp.toPx()) / 2
        drawRect(color, Offset(x, 0f), Size(1.dp.toPx(), if (last) middle else size.height))
        if (elbow != null) drawRect(elbow, Offset(x, middle), Size(edge - x, 1.dp.toPx()))
    }

@Composable
private fun Branches(
    state: AppState,
    groups: Map<Relation, List<String>>,
    expandFrom: String?,
    follow: ((String) -> Unit)?,
) {
    val model = LocalApp.current
    val c = LocalNnTheme.current.colors
    val shape = RoundedCornerShape(LocalNnTheme.current.radius)
    groups.forEach { (relation, ids) ->
        val conflict = relation == Relation.Conflicts
        Label(relation.heading,
            Modifier.fillMaxWidth().stem(c.text3).padding(start = 39.dp, top = 15.dp, bottom = 1.dp),
            size = 12f, weight = 550, color = if (conflict) c.warn else c.text2, lineHeight = 17.sp)
        ids.forEachIndexed { index, id ->
            val last = relation == groups.keys.last() && index == ids.lastIndex
            val known = state.catalog.any { it.id == id }
            val mod = state.mod(id)
            val installed = state.installed[id]
            val status = when {
                installed == null -> "Not installed"
                installed.fileMissing -> "File missing"
                isOn(state, id) -> "On"
                else -> "Off"
            }
            Row(
                Modifier.fillMaxWidth().stem(c.text3, if (conflict) c.warn else c.text3, last)
                    .padding(start = 39.dp, top = 6.dp)
                    .background(c.bg, shape).border(1.dp, if (conflict) c.warn else c.line2, shape)
                    .padding(1.dp).padding(end = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                control(Modifier.weight(1f), enabled = known, onClick = {
                    if (follow != null) follow(id) else model.ui.openMod(id)
                }) { modifier, hovered, _ ->
                    Row(
                        modifier.background(if (hovered) c.raise2 else Color.Transparent, shape).padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ModTile(mod.id, mod.name, mod.demoPicture, TileSize.Small, imageUrl = mod.imageUrl)
                        Label(mod.name, Modifier.weight(1f))
                        Label(status, size = 12f,
                            color = if (status != "On") c.text2 else if (conflict) c.warn else c.on)
                    }
                }
                if (follow == null && relation == Relation.Needs && known) DependencyAction(state, id)
            }
            if (expandFrom != null) {
                val nested = remember(state.catalog, state.installed, state.profileId, id, expandFrom) {
                    state.modRelations(id, expandFrom)
                }
                if (nested.isNotEmpty()) {
                    val stem = if (last) Modifier else Modifier.stem(c.text3)
                    Column(stem.padding(start = 39.dp)) {
                        Branches(state, nested, null, follow)
                    }
                }
            }
        }
    }
}

@Composable
private fun DependencyAction(state: AppState, id: String) {
    val model = LocalApp.current
    val action = modAction(state, id)
    val installed = state.installed[id]
    when {
        action.percent != null -> DownloadPill(action.percent!! / 100f, action.label)
        installed == null || installed.fileMissing -> {
            val offline = state.connection.kind == ConnectionKind.OFFLINE && state.mod(id).localFile == null
            val tip = if (offline) "Needs a connection" else action.tooltip
            val button = @Composable {
                Button(action.label, { action.action?.let(model::perform) },
                    size = ControlSize.Small, enabled = !offline && !action.disabled)
            }
            if (tip != null) Tooltip(tip, button) else button()
        }
        !isOn(state, id) -> Button("Turn on", { model.store.setOn(listOf(id), true) },
            kind = ButtonKind.Line, size = ControlSize.Small)
    }
}
