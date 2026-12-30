@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package nnomm.ui.library

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nnomm.core.model.*
import nnomm.core.rules.*
import nnomm.ui.*
import nnomm.ui.kit.*
import nnomm.ui.theme.LocalNnTheme

@Composable
fun LibraryPage() {
    val model = LocalApp.current
    val view = model.ui.library
    // Toast and download ticks must not invalidate the library's rules or every row.
    val stateFlow =
        remember(model) {
            model.store.state
                .map { it.copy(toasts = emptyList(), downloads = emptyList()) }
                .distinctUntilChanged()
        }
    val s by stateFlow.collectAsState(model.store.state.value)
    val filter =
        LibraryFilter(
            view.filter,
            view.query,
            nnomm.core.model.LibrarySort.entries.firstOrNull { it.name.equals(view.sort, true) }
                ?: nnomm.core.model.LibrarySort.NAME,
            if (view.descending) -1 else 1,
        )
    val ids = remember(s, filter) { libList(s, filter) }
    // Mods that still download show as placeholders, in their place in the list.
    // An import into another profile also adds to the Library, so all profiles' downloads count.
    val pending by
        remember(model) {
                model.store.state.map { pendingInstalls(it, null) to pendingInstalls(it).toSet() }.distinctUntilChanged()
            }
            .collectAsState(model.store.state.value.let { pendingInstalls(it, null) to pendingInstalls(it).toSet() })
    val rows =
        remember(s, filter, pending) {
            if (pending.first.isEmpty()) ids else libList(s, filter, pending.first, pending.second)
        }
    val groups =
        remember(s, rows, view.groupBy) {
            if (view.groupBy == LibraryGroup.NONE) null else libGroups(s, rows, view.groupBy)
        }
    val visibleRows =
        remember(rows, groups, view.collapsedGroups) {
            if (groups == null) rows
            else groups.filter { it.key !in view.collapsedGroups }.flatMap { it.ids }
        }
    val visibleIds =
        remember(visibleRows, s.installed) { visibleRows.filter { it in s.installed } }
    val drawnIndexById =
        remember(rows, groups, view.collapsedGroups) {
            buildMap<String, Int> {
                if (groups == null) {
                    rows.forEachIndexed { idx, id -> put(id, idx + 1) }
                } else {
                    var idx = 1
                    groups.forEach { group ->
                        idx++ // group header row
                        if (group.key !in view.collapsedGroups) {
                            group.ids.forEach { id ->
                                put(id, idx)
                                idx++
                            }
                        }
                    }
                }
            }
        }
    val counts = remember(s) { libCounts(s) }
    var previousInstalled by remember { mutableStateOf(s.installed.keys) }
    LaunchedEffect(s.installed) {
        val removed = previousInstalled - s.installed.keys
        if (model.ui.panel?.modId in removed) model.ui.panel = null
        previousInstalled = s.installed.keys
    }
    var selectionProfile by remember { mutableStateOf(s.profileId) }
    LaunchedEffect(s.profileId) {
        if (selectionProfile != s.profileId) {
            view.selection = emptySet()
            view.focusedId = null
            view.anchorId = null
            selectionProfile = s.profileId
        }
    }
    val selection =
        remember(s.profileId) {
            RowSelection<String>().apply {
                selectAll(view.selection.toList())
                view.anchorId?.let(::activate)
                view.focusedId?.let(::focus)
            }
        }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val search = remember { FocusRequester() }
    val field = remember { FocusedField({ view.query }, { view.query = "" }) }
    val t = LocalNnTheme.current
    val c = t.colors
    LaunchedEffect(view.selection) {
        if (selection.picked != view.selection) selection.selectAll(view.selection.toList())
    }
    LaunchedEffect(selection) {
        snapshotFlow { Triple(selection.picked, selection.focused, selection.anchor) }
            .collect {
                view.selection = it.first
                view.focusedId = it.second
                view.anchorId = it.third
            }
    }
    val currentIds by rememberUpdatedState(visibleIds)
    // Maps each visible mod id to its exact LazyList item index (accounting for group headers).
    val currentDrawnIndex by rememberUpdatedState(drawnIndexById)
    fun toggle(all: Set<String>) {
        val picked = all.filter { it in model.store.state.value.installed }.toSet()
        picked.forEach(view::seen)
        if (picked.isNotEmpty())
            model.store.setOn(picked.toList(), !picked.all { isOn(model.store.state.value, it) })
    }
    fun remove(all: Set<String>) {
        val picked = all.filter { it in model.store.state.value.installed }.toSet()
        if (picked.isEmpty()) return
        val index = currentIds.indexOf(selection.focused)
        val next = currentIds.getOrNull((index + 1).coerceAtMost(currentIds.lastIndex))
        model.store.uninstall(picked.toList())
        selection.retain((currentIds - picked).toSet())
        if (next != null && next !in picked) selection.focus(next)
    }
    DisposableEffect(model, selection) {
        val keys =
            model.registerKeys(Page.Library) { event ->
                val rows = currentIds
                val index = rows.indexOf(selection.focused)
                val picked = selection.picked.ifEmpty { setOfNotNull(selection.focused) }
                when {
                    (event.isCtrlPressed || event.isMetaPressed) && event.key == Key.A ->
                        selection.selectAll(rows)
                    event.key in
                        listOf(Key.DirectionDown, Key.DirectionUp, Key.MoveHome, Key.MoveEnd) -> {
                        if (rows.isEmpty()) return@registerKeys false
                        val next =
                            if (event.key == Key.MoveHome) 0
                            else if (event.key == Key.MoveEnd) rows.lastIndex
                            else if (index < 0) 0
                            else
                                (index + if (event.key == Key.DirectionDown) 1 else -1).coerceIn(
                                    rows.indices
                                )
                        if (event.isShiftPressed)
                            selection.selectAll(
                                (selection.picked + setOfNotNull(rows.getOrNull(index), rows[next]))
                                    .toList()
                            )
                        selection.focus(rows[next])
                        model.ui.panel?.let { model.ui.openMod(rows[next], it.tab) }
                        val drawn = currentDrawnIndex[rows[next]] ?: 1
                        scope.launch {
                            val row =
                                listState.layoutInfo.visibleItemsInfo.firstOrNull {
                                    it.index == drawn
                                }
                            if (
                                row == null ||
                                    row.offset < 30 ||
                                    row.offset + row.size > listState.layoutInfo.viewportEndOffset
                            ) {
                                listState.scrollToItem(drawn, -30)
                            }
                        }
                    }
                    event.key == Key.Spacebar && picked.isNotEmpty() -> toggle(picked)
                    event.key == Key.Enter && selection.focused != null -> {
                        view.seen(selection.focused!!)
                        model.ui.openMod(selection.focused!!)
                    }
                    event.key == Key.Delete && picked.isNotEmpty() -> remove(picked)
                    else -> return@registerKeys false
                }
                true
            }
        val focus = model.registerSearch(Page.Library) { search.requestFocus() }
        onDispose {
            keys()
            focus()
            if (model.ui.focusedField === field) model.ui.focusedField = null
        }
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            FlowRow(
                Modifier.fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Label(
                    "Library",
                    Modifier.padding(end = 6.dp),
                    size = 20f,
                    weight = 650,
                    width = 112f,
                )
                if (s.settings.bool("showProfiles"))
                    LibraryMenu({ profileMenuItems(model) }) { open ->
                        LibraryProfileButton(s.profile().name, open)
                    }
                Spacer(Modifier.weight(1f))
                // Where Update all appears when there are updates, a quiet button looks for them.
                if (counts.getValue("upd") == 0 && s.installed.isNotEmpty()) {
                    val looking = s.connection.kind == nnomm.core.model.ConnectionKind.LOADING
                    Button(
                        if (looking) "Looking for updates…" else "Look for updates",
                        { model.store.lookForUpdates() },
                        kind = ButtonKind.Ghost,
                        icon = NnIcons.refresh,
                        enabled = !looking,
                    )
                }
                if (counts.getValue("upd") > 0)
                    Tooltip(
                        if (s.profiles.size > 1 && s.settings.bool("showProfiles"))
                            "Updates the versions that ${s.profile().name} uses"
                        else ""
                    ) {
                        Button(
                            "Update all (${counts.getValue("upd")})",
                            { model.store.updateAll() },
                            kind = ButtonKind.Upd,
                            icon = NnIcons.up,
                        )
                    }
                Button(
                    "Add from a file",
                    {
                        scope.launch {
                            model.acceptFiles(
                                model.platform.chooseFiles(
                                    "Add a mod from a file",
                                    listOf("dll", "zip", "7z", "nommpack", "nomm.json"),
                                    true,
                                )
                            )
                        }
                    },
                    icon = NnIcons.plus,
                )
                LibraryMenu({ moreItems(model) }) { IconButton(NnIcons.more, "More", it) }
            }
            if (s.installed.isEmpty() && pending.first.isEmpty()) {
                LibraryEmpty(
                    "No mods yet",
                    "Install a mod from Browse, or drop a mod file or a modpack on this window.",
                    icon = NnIcons.library,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            "Browse the most downloaded mods",
                            {
                                model.ui.browse.sort = "downloads"
                                model.ui.go(Page.Browse)
                            },
                            kind = ButtonKind.Strong,
                        )
                        Button("Import a modpack", { model.importPack() })
                    }
                }
            } else {
                LaunchedEffect(model) {
                    if (!model.isDemo && s.installedBytesByMod == null) model.store.refreshStoreUsage()
                }
                nnomm.ui.dialogs.StorageSummary(s) { model.openOverlay("storage") }
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf(
                            "all" to "All",
                            "on" to "On",
                            "off" to "Off",
                            "upd" to "Updates",
                            "local" to "Local files",
                            "prob" to "Problems",
                        )
                        .forEach { (key, title) ->
                            Chip(
                                title,
                                counts[key],
                                view.filter == key,
                                {
                                    view.selection = emptySet()
                                    view.filter = key
                                },
                            )
                        }
                    Spacer(Modifier.weight(1f))
                    Select(
                        listOf("No groups", "By game version", "By category", "By author"),
                        LibraryGroup.entries.indexOf(view.groupBy),
                        {
                            view.groupBy = LibraryGroup.entries[it]
                            view.collapsedGroups = emptySet()
                        },
                        modifier = Modifier.width(IntrinsicSize.Max),
                        height = 28.dp,
                    )
                    TextField(
                        view.query,
                        { view.query = it },
                        Modifier.width(200.dp).onFocusChanged {
                            model.ui.focusedField =
                                if (it.hasFocus) field
                                else model.ui.focusedField?.takeUnless { it === field }
                        },
                        "Filter by name",
                        NnIcons.search,
                        focusRequester = search,
                    )
                }
                s.trouble
                    ?.takeIf {
                        it.phase in
                            listOf(
                                nnomm.core.model.TroublePhase.TEST,
                                nnomm.core.model.TroublePhase.BASE,
                            )
                    }
                    ?.let {
                        Note(
                            "You are looking for a broken mod. ${if (it.off.size == 1) "1 mod is" else "${it.off.size} mods are"} off for the test. NNOMM turns them on again at the end.",
                            Modifier.padding(horizontal = 18.dp).padding(bottom = 10.dp),
                            warn = true,
                            icon = NnIcons.split,
                            action = {
                                Button(
                                    "Continue",
                                    { model.openOverlay("trouble") },
                                    size = ControlSize.Small,
                                )
                            },
                        )
                    }
                if (s.gameRunning)
                    Note(
                        "Nuclear Option is running. Changes apply the next time you start the game.",
                        Modifier.padding(horizontal = 18.dp).padding(bottom = 10.dp),
                    )
                s.profile()
                    .pack
                    ?.takeIf { it.nextVersion != null }
                    ?.let {
                        Note(
                            "${s.profile().name} ${it.nextVersion}${it.by.takeIf { it.isNotBlank() }?.let { " by $it" }.orEmpty()} is out. You have ${it.version}.",
                            Modifier.padding(horizontal = 18.dp).padding(bottom = 10.dp),
                            icon = NnIcons.box,
                            action = {
                                Button(
                                    "See what changes",
                                    { model.openOverlay("packupdate") },
                                    kind = ButtonKind.Upd,
                                    size = ControlSize.Small,
                                )
                            },
                        )
                    }
                BoxWithConstraints(Modifier.weight(1f)) {
                    Column {
                        LibraryTable(
                            rows,
                            Modifier.fillMaxSize(),
                            selection = selection,
                            state = listState,
                            onOpen = {
                                model.ui.library.seen(it)
                                model.ui.openMod(it)
                            },
                            isOff = { !isOn(s, it) },
                            isPlaceholder = { it !in s.installed },
                            groups = groups,
                            collapsedGroups = view.collapsedGroups,
                            onToggleGroup = view::toggleGroup,
                            header = { column ->
                                if (column == "select")
                                    CheckBox(
                                        visibleIds.isNotEmpty() && visibleIds.all { it in selection.picked },
                                        {
                                            if (visibleIds.all { it in selection.picked })
                                                selection.clear()
                                            else selection.selectAll(visibleIds)
                                        },
                                        description = "Select all",
                                    )
                                else {
                                    val heading =
                                        mapOf(
                                            "on" to ("on" to "On"),
                                            "name" to ("name" to "Name"),
                                            "version" to ("ver" to "Version"),
                                            "source" to ("source" to "Source"),
                                            "size" to ("size" to "Size"),
                                            "date" to ("upd" to "Released"),
                                        )[column]
                                    heading?.let { (key, title) ->
                                        Tooltip(
                                            when (key) {
                                                "ver" -> "Sort: mods with an update first"
                                                "upd" -> "Release date of the version you have"
                                                else -> ""
                                            }
                                        ) {
                                            SortHeading(title, view.sort == key, !view.descending) {
                                                if (view.sort == key)
                                                    view.descending = !view.descending
                                                else {
                                                    view.sort = key
                                                    view.descending = false
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            cell = { id, column ->
                                if (id in s.installed) LibraryCell(s, id, column, selection, visibleIds)
                                else PlaceholderCell(s, id, column)
                            },
                            rowMenu = { id ->
                                val now = model.store.state.value
                                if (id !in now.installed) browseItems(model, now, id)
                                else if (id in selection.picked && selection.picked.size > 1)
                                    selectionItems(model, now, selection.picked, ::remove) {
                                        selection.clear()
                                    }
                                else modItems(model, now, id)
                            },
                            footer = {
                                if (rows.isEmpty())
                                    LibraryEmpty("No mod in this view", "") {
                                        Button(
                                            "Show all mods",
                                            {
                                                view.query = ""
                                                view.filter = "all"
                                            },
                                        )
                                    }
                                FlowRow(
                                    Modifier.padding(
                                        start = 18.dp,
                                        end = 18.dp,
                                        top = 10.dp,
                                        bottom = if (selection.picked.isNotEmpty()) 70.dp else 16.dp,
                                    ),
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    listOf(
                                            if (model.isDemo || s.game.loaderPresent)
                                                "Mod loader BepInEx ${s.game.loaderVersion ?: if (model.isDemo) "5.4.23.4" else ""}".trim()
                                            else "Mod loader not installed",
                                            if (model.isDemo) "Game ${s.game.version ?: "—"}" else s.game.version?.takeUnless { it == "unknown" }?.let { "Nuclear Option $it" } ?: "Nuclear Option, version unknown",
                                        )
                                        .forEach { Label(it, color = c.text3, size = 12f) }
                                }
                            },
                        )
                    }
                }
            }
        }
        if (selection.picked.isNotEmpty())
            Row(
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp)
                    .background(c.raise2, RoundedCornerShape(9.dp))
                    .border(1.dp, c.line2, RoundedCornerShape(9.dp))
                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Label("${selection.picked.size} selected", weight = 600)
                Button(
                    "Turn on",
                    { model.store.setOn(selection.picked.toList(), true) },
                    size = ControlSize.Small,
                )
                Button(
                    "Turn off",
                    { model.store.setOn(selection.picked.toList(), false) },
                    size = ControlSize.Small,
                )
                if (selection.picked.any { hasUpdate(s, it) })
                    Button(
                        "Update",
                        {
                            selection.picked
                                .filter { hasUpdate(s, it) }
                                .forEach(model.store::update)
                        },
                        size = ControlSize.Small,
                        kind = ButtonKind.Upd,
                    )
                Tooltip(
                    if (s.settings.bool("showProfiles") && s.profiles.size > 1)
                        "Removes the mods from this computer, for all profiles"
                    else "Removes the mods from this computer"
                ) {
                    Button(
                        "Uninstall",
                        { remove(selection.picked) },
                        size = ControlSize.Small,
                        kind = ButtonKind.Danger,
                    )
                }
                IconButton(NnIcons.x, "Clear the selection", { selection.clear() }, small = true)
            }
    }
}

@Composable
private fun LibraryCell(
    s: AppState,
    id: String,
    column: String,
    selection: RowSelection<String>,
    ids: List<String>,
) {
    val model = LocalApp.current
    val mod = s.mod(id)
    var shift by remember { mutableStateOf(false) }
    when (column) {
        "select" ->
            CheckBox(
                id in selection.picked,
                {
                    model.ui.library.seen(id)
                    selection.select(ids, id, shift = shift, ctrl = true)
                },
                modifier =
                    Modifier.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
                        shift = it.keyboardModifiers.isShiftPressed
                    },
                description = "Select ${mod.name}",
            )
        "on" ->
            Switch(
                isOn(s, id),
                {
                    model.ui.library.seen(id)
                    model.store.toggle(id)
                },
                modifier = Modifier.alpha(if (isOn(s, id)) 1f else .8f),
                description = "${if (isOn(s, id)) "Turn off" else "Turn on"} ${mod.name}",
            )
        "icon" ->
            ModTile(
                id,
                mod.name,
                mod.demoPicture,
                TileSize.Normal,
                off = !isOn(s, id),
                imageUrl = mod.imageUrl,
            )
        "name" ->
            LibraryNameCell(
                mod.name,
                fresh = model.ui.library.isFresh(id),
                badges = {
                    problems(s, id).forEach { problem ->
                        Tooltip(
                            if ((problem.kind == nnomm.core.model.ProblemKind.INFO))
                                "The author made this version for game ${s.artifact(id)?.gameVersion}. The current game version is ${effectiveGameVersion(s) ?: "unknown"}. It may still work."
                            else "${problem.text}. Click for ways to fix it."
                        ) {
                            if ((problem.kind == nnomm.core.model.ProblemKind.INFO))
                                Badge(problem.text)
                            else
                                LibraryMenu({
                                    listOf(MenuEntry.Heading(problem.text)) +
                                        problemFixes(model.store.state.value, id, problem).map { fix
                                            ->
                                            MenuEntry.Item(fix.label, icon = fixIcon(fix), danger = fix.danger) {
                                                model.perform(fix.action)
                                            }
                                        }
                                }) { open ->
                                    Badge(
                                        problem.text,
                                        if (problem.kind == nnomm.core.model.ProblemKind.DANGER)
                                            BadgeKind.Danger
                                        else BadgeKind.Warn,
                                        NnIcons.alert,
                                        open,
                                    )
                                }
                        }
                    }
                },
            )
        "version" -> LibraryVersion(s, id)
        "source" -> TableValue(sourceOf(s, id))
        "size" ->
            LibrarySize(mod.newestRelease?.sizeKb?.let(::size) ?: "—", Modifier.fillMaxWidth())
        "date" -> TableValue(if (mod.updated == null) "—" else ago(updOf(s, id)))
        "menu" ->
            LibraryMenu({ modItems(model, model.store.state.value, id) }) {
                IconButton(NnIcons.more, "More", it, small = true)
            }
    }
}

/** A mod that is still downloading: its name and picture, grayed, and the download's progress. */
@Composable
private fun PlaceholderCell(s: AppState, id: String, column: String) {
    val mod = s.mod(id)
    val c = LocalNnTheme.current.colors
    when (column) {
        "icon" -> ModTile(id, mod.name, mod.demoPicture, TileSize.Normal, off = true, imageUrl = mod.imageUrl)
        "name" -> Label(mod.name, color = c.text3, maxLines = 1)
        "version" -> LibraryVersion(s, id)
        "size" -> LibrarySize(mod.installable?.sizeKb?.let(::size) ?: "—", Modifier.fillMaxWidth())
    }
}

@Composable
private fun LibraryVersion(s: AppState, id: String) {
    val model = LocalApp.current
    val downloads by
        remember(model, id) {
                model.store.state
                    .map { state ->
                        state.downloads.firstOrNull {
                            it.id == id && it.percent < 100 && it.error == null
                        }
                    }
                    .distinctUntilChanged()
            }
            .collectAsState(
                model.store.state.value.downloads.firstOrNull {
                    it.id == id && it.percent < 100 && it.error == null
                }
            )
    val version = verOf(s, id).orEmpty().let { if (it == "takeover") "From game folder" else it }
    val nextVersion = availableVersion(s, id)?.version
    val c = LocalNnTheme.current.colors
    when {
        downloads != null ->
            DownloadPill(
                downloads!!.percent / 100f,
                if (downloads!!.percent < 0) "Downloading" else "${downloads!!.percent}%",
            )
        hasUpdate(s, id) && nextVersion != null ->
            Tooltip(
                "Update to $nextVersion${if (s.settings.bool("showProfiles") && s.profiles.size > 1) " in ${s.profile().name}" else ""}"
            ) {
                control(
                    Modifier,
                    onClick = {
                        model.ui.library.seen(id)
                        model.store.update(id)
                    },
                ) { modifier, _, _ ->
                    Row(
                        modifier,
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Label(
                            version,
                            color = c.accentText,
                            weight = 600,
                            width = 88f,
                            maxLines = 1,
                        )
                        Icon(NnIcons.chevr, Modifier.size(12.dp), c.accentText)
                        Label(
                            nextVersion,
                            color = c.accentText,
                            weight = 600,
                            width = 88f,
                            maxLines = 1,
                        )
                    }
                }
            }
        packManaged(s, id) ->
            Tooltip("The modpack sets this version. It changes when the pack updates.") {
                TableValue(version)
            }
        isPinned(s, id) ->
            Tooltip(
                newerVersion(s, id)?.let {
                    "Keeping $version (${it.version} is available). Skipped by Update all."
                } ?: "Keeping $version. Skipped by Update all and automatic updates."
            ) {
                TableValue("$version (kept)")
            }
        else -> TableValue(version)
    }
}

/**
 * The word New, inverted in the theme's strong colour so it stands out without meaning anything
 * else: orange means updates, olive means on, yellow means a warning.
 */
@Composable
private fun NewTag() {
    val c = LocalNnTheme.current.colors
    Box(
        Modifier.background(c.strong, androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Label("New", color = c.strongInk, size = 11.5f, weight = 650, maxLines = 1)
    }
}

@Composable
private fun LibraryNameCell(name: String, fresh: Boolean = false, badges: @Composable RowScope.() -> Unit) {
    val c = LocalNnTheme.current.colors
    val off = LocalTableOff.current
    BoxWithConstraints {
        val badgeWidth = maxWidth * .65f
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Label(
                name,
                Modifier.weight(1f, fill = false),
                color = if (off) c.text3 else c.text,
                weight = if (off) 400 else 600,
                maxLines = 1,
            )
            // A mod added a moment ago has a New tag.
            if (fresh) NewTag()
            Row(
                Modifier.widthIn(max = badgeWidth),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                content = badges,
            )
        }
    }
}

@Composable
private fun LibraryProfileButton(name: String, onClick: () -> Unit) {
    val c = LocalNnTheme.current.colors
    Tooltip("Use another profile, or change this one") {
        control(Modifier, onClick = onClick) { modifier, _, _ ->
            Row(
                modifier.height(28.dp).padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Label(name, color = c.text2, weight = 500)
                Icon(NnIcons.chevd, color = c.text2)
            }
        }
    }
}

@Composable
private fun LibrarySize(text: String, modifier: Modifier = Modifier) {
    val c = LocalNnTheme.current.colors
    Label(
        text,
        modifier,
        color = if (LocalTableOff.current) c.text3 else c.text2,
        width = 88f,
        maxLines = 1,
        textAlign = TextAlign.End,
    )
}

@Composable
private fun LibraryEmpty(
    title: String,
    description: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    action: @Composable () -> Unit,
) {
    val c = LocalNnTheme.current.colors
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 68.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier.widthIn(max = 380.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            icon?.let { Icon(it, Modifier.size(28.dp), c.text3) }
            Label(title, size = 16f, weight = 600, textAlign = TextAlign.Center)
            if (description.isNotEmpty())
                Label(description, color = c.text2, textAlign = TextAlign.Center)
            action()
        }
    }
}
