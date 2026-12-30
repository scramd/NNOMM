@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package nnomm.ui.shell

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draganddrop.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import nnomm.core.model.DownloadStatus
import nnomm.core.rules.*
import nnomm.ui.*
import nnomm.ui.browse.BrowsePage
import nnomm.ui.kit.*
import nnomm.ui.library.LibraryPage
import nnomm.ui.library.profileMenuItems
import nnomm.ui.panel.ModPanel
import nnomm.ui.settings.SettingsPage
import nnomm.ui.settings.AgentBanner
import nnomm.ui.theme.*

@Composable
fun AppShell(model: AppModel) {
    val ui = model.ui
    val theme = LocalNnTheme.current
    val c = theme.colors
    val rootFocus = remember { FocusRequester() }
    var shellCoords by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    LaunchedEffect(model) { rootFocus.requestFocus() }
    // A control that goes away takes the focus with it. The page has its keys then too.
    val inputMode = LocalFocusMode.current
    var shellFocused by remember { mutableStateOf(false) }
    // A second key can arrive after Tab but before recomposition. Read focus at dispatch.
    DisposableEffect(ui, inputMode) {
        ui.pageKeysEnabled = { shellFocused || !inputMode.hasFocus }
        onDispose { ui.pageKeysEnabled = { false } }
    }
    CompositionLocalProvider(
        LocalApp provides model,
        LocalOptionalApp provides model,
        LocalShortcutHandler provides model::shortcut,
        LocalTooltipsOn provides (ui.overlay == null && !ui.dragging),
    ) {
        val dropTarget =
            remember(model) {
                object : DragAndDropTarget {
                    override fun onEntered(event: DragAndDropEvent) {
                        if (ui.overlay == null) ui.dragging = true
                    }

                    override fun onExited(event: DragAndDropEvent) {
                        ui.dragging = false
                    }

                    override fun onEnded(event: DragAndDropEvent) {
                        ui.dragging = false
                    }

                    override fun onDrop(event: DragAndDropEvent): Boolean {
                        val files =
                            (event.dragData() as? DragData.FilesList)?.readFiles() ?: return false
                        model.acceptFiles(
                            files.map {
                                if (it.startsWith("file:")) java.io.File(java.net.URI(it))
                                else java.io.File(it)
                            }
                        )
                        return true
                    }
                }
            }
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .background(c.bg)
                .focusRequester(rootFocus)
                .onGloballyPositioned { shellCoords = it }
                // A click outside the rename field ends the rename, also on a part that takes no focus.
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                    val field = ui.renameField
                    val shell = shellCoords
                    if (ui.renamingProfile != null && field != null && field.isAttached && shell != null) {
                        val at = event.changes.firstOrNull()?.position
                        if (at != null && !shell.localBoundingBoxOf(field).contains(at)) rootFocus.requestFocus()
                    }
                }
                .onFocusChanged { shellFocused = it.isFocused }
                .focusable()
                .dragAndDropTarget({ it.dragData() is DragData.FilesList }, dropTarget)
        ) {
            val narrow = maxWidth <= 940.dp
            // The page between the side areas keeps at least this width; the mod panel gives way
            // first, then the sidebar.
            val pageRoom = maxWidth - 480.dp
            val panelWidth =
                PaneWidths.fit(Pane.ModPanel, pageRoom - Pane.Sidebar.min)
            val sideWidth =
                PaneWidths.fit(Pane.Sidebar, pageRoom - if (ui.panel != null) panelWidth else 0.dp)
            Column(Modifier.fillMaxSize()) {
                AgentBanner(model)
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Box(Modifier.fillMaxHeight()) {
                        Sidebar(model, narrow, sideWidth, focusShell = { rootFocus.requestFocus() })
                        if (!narrow) PaneEdge(Pane.Sidebar, sideWidth)
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        Row(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f).fillMaxHeight()) { PageContent(ui.page) }
                            if (!narrow) PanelHost(ui.panel, panelWidth, resizable = true)
                        }
                        if (narrow) Box(Modifier.align(Alignment.CenterEnd)) { PanelHost(ui.panel, Pane.ModPanel.default, resizable = false) }
                    }
                }
            }
        }
    }
}

/** Place above the complete window, including its title bar. */
@Composable
fun AppLayers(model: AppModel) {
    val progress by
        remember(model) {
            model.store.state.map { it.localChanges to it.updatingGameFolder }.distinctUntilChanged()
        }.collectAsState(model.store.state.value.let { it.localChanges to it.updatingGameFolder })
    val (localChanges, updating) = progress
    val toasts by
        remember(model) { model.store.state.map { it.toasts }.distinctUntilChanged() }
            .collectAsState(model.store.state.value.toasts)
    val ui = model.ui
    val theme = LocalNnTheme.current
    CompositionLocalProvider(
        LocalApp provides model,
        LocalOptionalApp provides model,
        LocalShortcutHandler provides model::shortcut,
    ) {
        Box(Modifier.fillMaxSize().onKeyEvent(model::shortcut)) {
            ui.overlay?.Content()
            if (ui.dragging || ui.overlayKind == "drop") DropLayer()
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp).fillMaxWidth(.92f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ui.updateStatus?.let { message ->
                    LaunchedEffect(message) {
                        kotlinx.coroutines.delay(7000)
                        ui.updateStatus = null
                    }
                    Toast(
                        message,
                        if (message.startsWith("An NNOMM update")) "Get update"
                        else if (message.startsWith("Automatic updates are unavailable")) "Releases page" else null,
                        model.openAppReleases,
                        onClose = { ui.updateStatus = null },
                    )
                }
                val slots = if (ui.updateStatus == null) 3 else 2
                val current = localChanges.firstOrNull()
                val queued = if (updating) localChanges.size else localChanges.size - 1
                val more = if (queued > 0) " (+$queued queued)" else ""
                if (updating) Toast("Updating the game folder…$more")
                else if (current != null) {
                    val action = if (current.replaceId == null) "Adding" else "Replacing"
                    Toast("$action ${shortName(current.file.name)}…$more")
                }
                toasts.takeLast(if (updating || current != null) slots - 1 else slots).forEach { toast ->
                    key(toast.id) {
                        var visible by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) { visible = true }
                        AnimatedVisibility(
                            visible,
                            enter =
                                fadeIn(tween(theme.panelMillis, easing = LinearOutSlowInEasing)) +
                                    slideInVertically(
                                        tween(theme.panelMillis, easing = LinearOutSlowInEasing)
                                    ) {
                                        6
                                    },
                        ) {
                            Toast(
                                toast.text,
                                toast.action,
                                { model.runToast(toast.id) },
                                onClose = { model.store.dismissToast(toast.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PageContent(page: Page) {
    when (page) {
        Page.Browse -> BrowsePage()
        Page.Library -> LibraryPage()
        Page.Settings -> SettingsPage()
        Page.Servers ->
            Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp)) {
                Label("Servers", size = 20f, weight = 650, width = 112f)
                Column(
                    Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        NnIcons.server,
                        Modifier.size(28.dp),
                        color = LocalNnTheme.current.colors.text3,
                    )
                    Spacer(Modifier.height(14.dp))
                    Label("Coming later", size = 16f, weight = 650)
                    Spacer(Modifier.height(8.dp))
                    Label(
                        "A list of dedicated servers comes in a later version of NNOMM.",
                        color = LocalNnTheme.current.colors.text2,
                    )
                }
            }
    }
}

@Composable
private fun PanelHost(ref: PanelRef?, width: Dp, resizable: Boolean) {
    val line = LocalNnTheme.current.colors.line
    val duration = LocalNnTheme.current.panelMillis
    if (ref == null) return
    // Reserve the panel width immediately; animate its paint, never table measurement.
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val offset by animateDpAsState(if (entered) 0.dp else 24.dp, tween(duration))
    Box(
        Modifier.width(width)
            .fillMaxHeight()
            .offset(x = if (duration == 0) 0.dp else offset)
            .background(LocalNnTheme.current.colors.side)
            .drawBehind {
                drawLine(
                    line,
                    androidx.compose.ui.geometry.Offset.Zero,
                    androidx.compose.ui.geometry.Offset(0f, size.height),
                    1.dp.toPx(),
                )
            }
    ) {
        ModPanel(ref)
        if (resizable) PaneEdge(Pane.ModPanel, width, atStart = true)
    }
}

@Composable
private fun Nav(
    label: String,
    icon: ImageVector,
    narrow: Boolean,
    selected: Boolean = false,
    tail: String? = null,
    action: () -> Unit,
) {
    val c = LocalNnTheme.current.colors
    Tooltip(label) {
        control(Modifier.fillMaxWidth(), onClick = action) { m, hover, _ ->
            Row(
                m.height(32.dp)
                    .background(
                        if (selected) c.raise2 else if (hover) c.raise else Color.Transparent,
                        RoundedCornerShape(6.dp),
                    )
                    .padding(horizontal = if (narrow) 0.dp else 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement =
                    if (narrow) Arrangement.Center else Arrangement.spacedBy(10.dp),
            ) {
                if (narrow)
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(icon, color = if (selected) c.text else c.text2)
                        tail?.let {
                            Label(
                                it,
                                Modifier.align(Alignment.TopEnd),
                                size = 10.5f,
                                color = c.accentText,
                                weight = 600,
                            )
                        }
                    }
                else Icon(icon, color = if (selected) c.text else c.text2)
                if (!narrow) {
                    Label(
                        label,
                        Modifier.weight(1f),
                        color = if (selected) c.text else c.text2,
                        weight = 500,
                    )
                    tail?.let { Label(it, size = 11.5f, weight = 600, color = c.accentText) }
                }
            }
        }
    }
}

@Composable
private fun Sidebar(model: AppModel, narrow: Boolean, width: Dp, focusShell: () -> Unit) {
    val s by
        remember(model) {
                model.store.state
                    .map {
                        it.copy(
                            toasts = emptyList(),
                            downloads = emptyList(),
                            releaseNotes = emptyMap(),
                            notesStatus = emptyMap(),
                        )
                    }
                    .distinctUntilChanged()
            }
            .collectAsState(model.store.state.value)
    val ui = model.ui
    val c = LocalNnTheme.current.colors
    val inputMode = LocalFocusMode.current
    // After a click the opened page has the keys. With the keyboard, focus stays on the control, so
    // that Tab goes on from there.
    fun go(page: Page) {
        ui.go(page)
        if (!inputMode.keyboard) focusShell()
    }
    var menu by remember { mutableStateOf<String?>(null) }
    val dismiss = {
        menu = null
        ui.dismissMenu = null
    }
    fun open(kind: String) {
        menu = kind
        ui.dismissMenu = dismiss
    }
    val profilesShown = s.settings.general["showProfiles"]?.content != "false"
    SideEffect { ui.sidebarNames = !narrow && profilesShown }
    // Dragging a profile: the order while the pointer is down, and how far the row is from its slot.
    var dragId by remember { mutableStateOf<String?>(null) }
    var dragDy by remember { mutableStateOf(0f) }
    var order by remember { mutableStateOf<List<String>?>(null) }
    val step = with(LocalDensity.current) { 34.dp.toPx() }
    val shown =
        order?.mapNotNull { id -> s.profiles.find { it.id == id } }?.takeIf { it.size == s.profiles.size }
            ?: s.profiles
    Column(
        Modifier.width(if (narrow) 52.dp else width)
            .fillMaxHeight()
            .background(c.side)
            .drawBehind {
                drawLine(
                    c.line,
                    androidx.compose.ui.geometry.Offset(size.width, 0f),
                    androidx.compose.ui.geometry.Offset(size.width, size.height),
                    1.dp.toPx(),
                )
            }
            .padding(
                start = if (narrow) 6.dp else 8.dp,
                end = if (narrow) 6.dp else 8.dp,
                top = 10.dp,
                bottom = 8.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Nav("Browse", NnIcons.browse, narrow, ui.page == Page.Browse) { go(Page.Browse) }
        Nav(
            "Library",
            NnIcons.library,
            narrow,
            ui.page == Page.Library,
            updates(s).size.takeIf { it > 0 }?.toString(),
        ) {
            go(Page.Library)
        }
        if (model.showServers())
            Nav("Servers", NnIcons.server, narrow, ui.page == Page.Servers) { go(Page.Servers) }
        if (profilesShown) {
            RightClickMenu({ profileListItems(model) }) {
            Row(
                Modifier.padding(top = if (narrow) 8.dp else 14.dp)
                    .height(28.dp)
                    .fillMaxWidth()
                    .padding(start = if (narrow) 0.dp else 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!narrow) Label("Profiles", Modifier.weight(1f), size = 12f, color = c.text3)
                IconButton(NnIcons.plus, "New profile", { model.openOverlay("newprofile") })
            }
            }
            RightClickMenu({ profileListItems(model) }, Modifier.weight(1f)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                CompositionLocalProvider(LocalTooltipsOn provides (LocalTooltipsOn.current && dragId == null)) {
                shown.forEach { profile -> key(profile.id) {
                    // The row shows a "…" button for its menu while the pointer is over it or it
                    // has keyboard focus, so the profile's actions are not right-click only.
                    var focused by remember { mutableStateOf(false) }
                    val menuKey = "profile:${profile.id}"
                    val renaming = ui.renamingProfile == profile.id && !narrow
                    val dragged = dragId == profile.id
                    RightClickMenu(
                        { profileItems(model, profile.id) },
                        Modifier.onFocusChanged { focused = it.hasFocus }
                            .zIndex(if (dragged) 1f else 0f)
                            .graphicsLayer { translationY = if (dragged) dragDy else 0f }
                            .pointerInput(profile.id, renaming) {
                                if (renaming) return@pointerInput
                                detectDragGestures(
                                    onDragStart = {
                                        dragId = profile.id
                                        dragDy = 0f
                                        order = model.store.state.value.profiles.map { it.id }
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragDy += amount.y
                                        val list = order ?: return@detectDragGestures
                                        val i = list.indexOf(profile.id)
                                        if (dragDy > step / 2 && i < list.size - 1) {
                                            order = list.toMutableList().apply { add(i + 1, removeAt(i)) }
                                            dragDy -= step
                                        } else if (dragDy < -step / 2 && i > 0) {
                                            order = list.toMutableList().apply { add(i - 1, removeAt(i)) }
                                            dragDy += step
                                        }
                                    },
                                    onDragEnd = {
                                        order?.indexOf(profile.id)?.let { model.store.moveProfile(profile.id, it) }
                                        dragId = null
                                        dragDy = 0f
                                        order = null
                                    },
                                    onDragCancel = {
                                        dragId = null
                                        dragDy = 0f
                                        order = null
                                    },
                                )
                            },
                    ) {
                        Tooltip(
                            "${profile.name}${if (profile.id == s.profileId) " (in use)" else ""}. Right-click for more."
                        ) {
                            control(
                                Modifier.fillMaxWidth(),
                                onClick = { if (!renaming) model.useProfile(profile.id) },
                            ) { rowModifier, hover, _ ->
                                Row(
                                    rowModifier
                                        .height(32.dp)
                                        .background(
                                            if (hover || dragged) c.raise else Color.Transparent,
                                            RoundedCornerShape(6.dp),
                                        )
                                        .padding(horizontal = if (narrow) 0.dp else 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    if (narrow)
                                        Box(
                                            Modifier.size(24.dp)
                                                .background(
                                                    if (profile.id == s.profileId) c.onFill
                                                    else Color.Transparent,
                                                    RoundedCornerShape(50),
                                                )
                                                .border(1.5.dp, c.line2, RoundedCornerShape(50)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Label(
                                                profile.name.take(1).uppercase(),
                                                color =
                                                    if (profile.id == s.profileId) c.on
                                                    else c.text2,
                                                size = 11.5f,
                                            )
                                        }
                                    else {
                                        Box(
                                            Modifier.size(16.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Box(
                                                Modifier.size(10.dp)
                                                    .background(
                                                        if (profile.id == s.profileId) c.on
                                                        else Color.Transparent,
                                                        RoundedCornerShape(50),
                                                    )
                                                    .border(
                                                        1.5.dp,
                                                        if (profile.id == s.profileId) c.on
                                                        else c.text3,
                                                        RoundedCornerShape(50),
                                                    )
                                            )
                                        }
                                        if (renaming)
                                            RenameField(
                                                profile.name,
                                                Modifier.weight(1f).onGloballyPositioned { ui.renameField = it },
                                            ) { name ->
                                                if (name != null && name.isNotBlank()) model.store.renameProfile(profile.id, name)
                                                ui.renamingProfile = null
                                            }
                                        else
                                            Label(
                                                profile.name,
                                                Modifier.weight(1f).onDoubleClick { model.startRename(profile.id) },
                                                color =
                                                    if (profile.id == s.profileId) c.text else c.text2,
                                                maxLines = 1,
                                            )
                                        if (renaming) Unit
                                        else if (hover || focused || menu == menuKey)
                                            Box {
                                                IconButton(
                                                    NnIcons.more,
                                                    "Actions for ${profile.name}",
                                                    { if (menu == menuKey) dismiss() else open(menuKey) },
                                                    small = true,
                                                )
                                                Menu(
                                                    menu == menuKey,
                                                    dismiss,
                                                    if (menu == menuKey) profileItems(model, profile.id)
                                                    else emptyList(),
                                                )
                                            }
                                        else
                                            Label(
                                                if (profile.pack?.nextVersion != null) "update"
                                                else onCount(s, profile.id).toString(),
                                                size = 11.5f,
                                                weight =
                                                    if (profile.pack?.nextVersion != null) 600 else 400,
                                                color =
                                                    if (profile.pack?.nextVersion != null) c.accentText
                                                    else c.text3,
                                            )
                                    }
                                }
                            }
                        }
                    }
                } }
                }
            }
            }
        }
        if (s.settings.general["showProfiles"]?.content == "false") Spacer(Modifier.weight(1f))
        DownloadQueue(model, narrow)
        Column(
            Modifier.fillMaxWidth()
                .padding(vertical = 4.dp)
                .then(
                    if (narrow) Modifier
                    else
                        Modifier.background(c.bg, RoundedCornerShape(9.dp))
                            .border(1.dp, c.line, RoundedCornerShape(9.dp))
                            .padding(9.dp)
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!narrow) {
                if (s.settings.bool("showProfiles"))
                    Box {
                        Tooltip("Use another profile, or change this one") {
                            Row(
                                Modifier.fillMaxWidth().clickable { open("playwith") },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Label(s.profile().name, Modifier.padding(end = 5.dp), weight = 600)
                                Icon(NnIcons.chevd)
                            }
                        }
                        Menu(
                            menu == "playwith",
                            dismiss,
                            if (menu == "playwith") profileMenuItems(model) else emptyList(),
                        )
                    }
                Label(
                    "${onCount(s)} of ${mods(s.installed.size)} on",
                    Modifier.offset(y = (-5).dp).padding(bottom = 0.dp),
                    size = 12f,
                    color = c.text2,
                )
            }
            if (s.gameRunning || s.gameStarting)
                RightClickMenu({ runningItems(model) }) {
                Tooltip(if (s.gameRunning) "Nuclear Option is running. Right-click to stop it." else "Starting Nuclear Option…") {
                    Row(
                        Modifier.fillMaxWidth()
                            .height(34.dp)
                            .border(1.dp, c.on, RoundedCornerShape(6.dp)),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement =
                            Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
                    ) {
                        Box(Modifier.size(6.dp).background(c.on, RoundedCornerShape(50)))
                        if (!narrow)
                            Label(
                                if (s.gameRunning) "Game is running" else "Starting…",
                                color = c.on,
                                weight = 600,
                            )
                    }
                }
                }
            else
                RightClickMenu({ playItems(model) }) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                    Box(Modifier.weight(1f)) {
                        Tooltip(
                            "Start Nuclear Option (Ctrl Enter)" +
                                if (narrow) ". Right-click for more." else ""
                        ) {
                            control(Modifier.fillMaxWidth(), onClick = { model.store.play() }) {
                                m,
                                hover,
                                _ ->
                                Row(
                                    m.height(34.dp)
                                        .background(
                                            if (hover) c.accent.copy(alpha = .85f) else c.accent,
                                            RoundedCornerShape(
                                                topStart = 6.dp,
                                                bottomStart = 6.dp,
                                                topEnd = if (narrow) 6.dp else 0.dp,
                                                bottomEnd = if (narrow) 6.dp else 0.dp,
                                            ),
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement =
                                        Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                ) {
                                    Icon(NnIcons.play, color = c.accentInk)
                                    if (!narrow)
                                        Label(
                                            "Play",
                                            color = c.accentInk,
                                            size = 14f,
                                            width = 112f,
                                            weight = 600,
                                        )
                                }
                            }
                        }
                    }
                    if (!narrow)
                        Box {
                            Tooltip("More ways to start") {
                                control(Modifier, onClick = { open("play") }) { m, _, _ ->
                                    Box(
                                        m.size(30.dp, 34.dp)
                                            .background(
                                                c.accent,
                                                RoundedCornerShape(topEnd = 6.dp, bottomEnd = 6.dp),
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(NnIcons.chevd, color = c.accentInk)
                                    }
                                }
                            }
                            Menu(menu == "play", dismiss, playItems(model))
                        }
                }
                }
        }
        Nav("Settings", NnIcons.gear, narrow, ui.page == Page.Settings) { go(Page.Settings) }
    }
}

/** The one-line state of the download list: running downloads first, then failures. */
internal fun downloadSummary(active: Int, failed: Int, total: Int): String =
    when {
        total == 0 -> "No downloads"
        active > 0 -> "$active download${if (active == 1) "" else "s"}"
        failed > 0 -> "$failed download${if (failed == 1) "" else "s"} failed"
        else -> "Downloads finished"
    }

@Composable
private fun DownloadQueue(model: AppModel, narrow: Boolean) {
    val s by
        remember(model) {
                model.store.state.map { it.copy(toasts = emptyList()) }.distinctUntilChanged()
            }
            .collectAsState(model.store.state.value)
    val ui = model.ui
    val c = LocalNnTheme.current.colors
    if (s.downloads.isNotEmpty() || ui.downloadsOpen)
        Box {
            Column(
                Modifier.fillMaxWidth()
                    .clickable { ui.downloadsOpen = !ui.downloadsOpen }
                    .padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(NnIcons.download)
                    if (!narrow)
                        Label(
                            downloadSummary(
                                s.downloads.count { it.status == DownloadStatus.ACTIVE },
                                s.downloads.count { it.status == DownloadStatus.FAILED },
                                s.downloads.size,
                            ),
                            size = 12f,
                        )
                }
                val active = s.downloads.filter { it.status == DownloadStatus.ACTIVE }
                if (active.isNotEmpty())
                    ProgressBar(
                        if (active.any { it.percent < 0 }) -1f
                        else active.map { it.percent }.average().toFloat() / 100,
                        neutral = true,
                    )
            }
            AnchoredPopover(
                ui.downloadsOpen,
                { ui.downloadsOpen = false },
                offset = DpOffset(if (narrow) 46.dp else 216.dp, 0.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Label("Downloads", weight = 650)
                    LinkButton("Clear finished", { model.store.clearFinished() })
                }
                if (s.downloads.isEmpty()) Label("No downloads.", color = c.text3)
                s.downloads.asReversed().forEach { d ->
                    val source = remember(d.id) { MutableInteractionSource() }
                    val hovered by source.collectIsHoveredAsState()
                    Row(
                        Modifier.fillMaxWidth()
                            .hoverable(source)
                            .background(
                                if (hovered) c.raise2 else Color.Transparent,
                                RoundedCornerShape(6.dp),
                            )
                            .padding(horizontal = 9.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ModTile(d.id, s.mod(d.id).name, s.mod(d.id).demoPicture, TileSize.Small)
                        Label(s.catalog.find { it.id == d.id }?.name ?: d.id, Modifier.weight(1f))
                        Label(
                            when (d.status) {
                                DownloadStatus.FAILED -> "Failed"
                                DownloadStatus.COMPLETE ->
                                    if (d.kind == nnomm.core.model.DownloadKind.UPDATE) "Updated"
                                    else "Installed"
                                DownloadStatus.ACTIVE ->
                                    if (d.percent < 0) "Downloading" else "${d.percent}%"
                            },
                            size = 12f,
                            color = c.text3,
                        )
                        if (d.status == DownloadStatus.FAILED)
                            IconButton(
                                NnIcons.refresh,
                                "Try again",
                                { model.store.retryDownload(d) },
                                small = true,
                            )
                        if (d.status != DownloadStatus.COMPLETE)
                            IconButton(
                                NnIcons.x,
                                if (d.status == DownloadStatus.FAILED) "Remove from the list"
                                else "Cancel",
                                {
                                    if (d.status == DownloadStatus.FAILED)
                                        model.store.removeFailedDownload(d)
                                    else model.store.cancelDownload(d.id)
                                },
                                small = true,
                            )
                    }
                    if (d.status == DownloadStatus.ACTIVE)
                        ProgressBar(d.percent / 100f, neutral = true)
                }
            }
        }
}

/**
 * The profile name as a text field, in place in the sidebar. A long name scrolls inside it. Enter
 * or a click elsewhere keeps the name, Escape keeps the old one; [onDone] gets null then.
 */
@Composable
private fun RenameField(name: String, modifier: Modifier, onDone: (String?) -> Unit) {
    val t = LocalNnTheme.current
    val c = t.colors
    var value by remember {
        mutableStateOf(
            androidx.compose.ui.text.input.TextFieldValue(name, androidx.compose.ui.text.TextRange(0, name.length))
        )
    }
    val focus = remember { FocusRequester() }
    val ui = LocalApp.current.ui
    // While it has focus, the window's typing keys (such as "/" for search) leave it alone.
    val typing = remember { FocusedField({ value.text }, {}) }
    DisposableEffect(typing) { onDispose { if (ui.focusedField === typing) ui.focusedField = null } }
    var focusedOnce by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    fun finish(result: String?) {
        if (done) return
        done = true
        onDone(result)
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    androidx.compose.foundation.text.BasicTextField(
        value,
        { value = it },
        modifier
            .focusRequester(focus)
            .onFocusChanged {
                if (it.isFocused) {
                    focusedOnce = true
                    ui.focusedField = typing
                } else {
                    if (ui.focusedField === typing) ui.focusedField = null
                    if (focusedOnce) finish(value.text)
                }
            }
            .onPreviewKeyEvent { e ->
                if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) false
                else
                    when (e.key) {
                        androidx.compose.ui.input.key.Key.Enter,
                        androidx.compose.ui.input.key.Key.NumPadEnter -> {
                            finish(value.text)
                            true
                        }
                        androidx.compose.ui.input.key.Key.Escape -> {
                            finish(null)
                            true
                        }
                        else -> false
                    }
            }
            .background(c.bg, RoundedCornerShape(4.dp))
            .border(1.dp, c.text3, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 3.dp),
        singleLine = true,
        textStyle = t.text(13f).copy(color = c.text),
        cursorBrush = androidx.compose.ui.graphics.SolidColor(c.text),
    )
}

/**
 * Runs [action] on a double click without consuming the clicks, so that the first click still does
 * what a single click does.
 */
private fun Modifier.onDoubleClick(action: () -> Unit) =
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            if (waitForUpOrCancellation() == null) return@awaitEachGesture
            withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
                awaitFirstDown(requireUnconsumed = false)
            } ?: return@awaitEachGesture
            if (waitForUpOrCancellation() != null) action()
        }
    }

/** The Play button's menu, also on a right-click on Play (the only way in the narrow rail). */
internal fun playItems(model: AppModel): List<MenuEntry> {
    fun open(path: String?) {
        model.store.state.value.game.folder?.let {
            model.openPath(if (path == null) java.io.File(it) else java.io.File(it, path))
        }
    }
    return listOf(
        MenuEntry.Item(
            "Play without mods",
            icon = NnIcons.play,
            action = { model.store.play(true) },
        ),
        MenuEntry.Separator,
        MenuEntry.Item("Open the game folder", icon = NnIcons.folder, action = { open(null) }),
        MenuEntry.Item(
            "Open the mod log",
            icon = NnIcons.file,
            action = { open("BepInEx/LogOutput.log") },
        ),
    )
}

/** Right-click on "Game is running". */
internal fun runningItems(model: AppModel): List<MenuEntry> =
    buildList {
        if (model.store.state.value.gameRunning)
            add(MenuEntry.Item("Stop the game", icon = NnIcons.square, action = { model.store.stopGame() }))
        add(
            MenuEntry.Item("Open the game folder", icon = NnIcons.folder, action = {
                model.store.state.value.game.folder?.let { model.openPath(java.io.File(it)) }
            })
        )
    }

/** Right-click on the profile list, beside the profiles. */
internal fun profileListItems(model: AppModel): List<MenuEntry> =
    listOf(
        MenuEntry.Item(
            "New profile",
            icon = NnIcons.plus,
            action = { model.openOverlay("newprofile") },
        ),
        MenuEntry.Item("Import a modpack", icon = NnIcons.box, action = { model.importPack() }),
    )

internal fun profileItems(model: AppModel, id: String): List<MenuEntry> = buildList {
    val s = model.store.state.value
    if (id != s.profileId)
        add(
            MenuEntry.Item(
                "Use this profile",
                icon = NnIcons.check,
                action = { model.useProfile(id) },
            )
        )
    if (!s.gameRunning && !s.gameStarting)
        add(
            MenuEntry.Item(
                if (id == s.profileId) "Play" else "Play with this profile",
                icon = NnIcons.play,
                action = {
                    if (id != s.profileId) model.useProfile(id)
                    if (model.store.state.value.profileId == id) model.store.play()
                },
            )
        )
    if (isNotEmpty()) add(MenuEntry.Separator)
    fun layer(kind: String) = model.openOverlay(kind, id)
    add(MenuEntry.Item("Rename", icon = NnIcons.pencil, action = { model.startRename(id) }))
    add(
        MenuEntry.Item(
            "Make a copy",
            icon = NnIcons.copy,
            action = {
                model.store.copyProfile(id)
                model.ui.go(Page.Library)
            },
        )
    )
    add(
        MenuEntry.Item(
            "Share as a modpack",
            icon = NnIcons.share,
            action = { layer("share") },
        )
    )
    add(
        MenuEntry.Item(
            "Settings for this profile",
            icon = NnIcons.gear,
            action = {
                model.ui.go(Page.Settings)
                model.ui.settings.scope = "profile"
                model.ui.settings.profileId = id
                model.ui.settings.query = ""
            },
        )
    )
    s.profile(id).pack?.nextVersion?.let {
        add(
            MenuEntry.Item(
                "See what changes in $it",
                icon = NnIcons.box,
                action = { layer("packupdate") },
            )
        )
    }
    add(nnomm.ui.library.packAddressItem(model, s.profile(id)))
    if (followsPack(s.profile(id)))
        add(
            MenuEntry.Item(
                "Stop following this pack",
                icon = NnIcons.unlink,
                action = { model.store.stopFollowingPack(id) },
            )
        )
    nnomm.ui.library.moveItems(model, id).takeIf { it.isNotEmpty() }?.let {
        add(MenuEntry.Separator)
        addAll(it)
    }
    if (id != "default") {
        add(MenuEntry.Separator)
        add(
            MenuEntry.Item(
                "Delete this profile",
                icon = NnIcons.trash,
                danger = true,
                action = { model.store.deleteProfile(id) },
            )
        )
    }
}

@Composable
fun DropLayer() {
    val c = LocalNnTheme.current.colors
    Box(Modifier.fillMaxSize().background(c.scrim).padding(18.dp)) {
        Column(
            Modifier.fillMaxSize()
                .background(c.bg.copy(alpha = .86f), RoundedCornerShape(14.dp))
                .drawBehind {
                    drawRoundRect(
                        c.accent,
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(14.dp.toPx()),
                        style =
                            Stroke(
                                2.dp.toPx(),
                                pathEffect =
                                    PathEffect.dashPathEffect(
                                        floatArrayOf(8.dp.toPx(), 6.dp.toPx())
                                    ),
                            ),
                    )
                },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(NnIcons.download, Modifier.size(34.dp), color = c.accent)
            Spacer(Modifier.height(8.dp))
            Label("Drop to install", size = 24f, weight = 650, width = 114f)
            Spacer(Modifier.height(10.dp))
            Label(
                "Mod files (.dll, .zip) go into your Library. If the file is a mod from the registry, NNOMM recognises it and can update it later. A modpack (.nommpack) opens a preview first.",
                Modifier.padding(horizontal = 16.dp),
                textAlign = TextAlign.Center,
                color = c.text2,
            )
        }
    }
}
