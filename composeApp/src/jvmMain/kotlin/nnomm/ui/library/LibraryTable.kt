@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package nnomm.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import nnomm.core.rules.LibraryModGroup
import nnomm.ui.LocalApp
import nnomm.ui.kit.*
import nnomm.ui.theme.LocalNnTheme

/** Kit table primitives, with a scrollable footline as in the mock's .scroll container. */
@Composable
internal fun LibraryTable(
    keys: List<String>,
    modifier: Modifier,
    selection: RowSelection<String>,
    state: LazyListState,
    onOpen: (String) -> Unit,
    isOff: (String) -> Boolean,
    /** A mod that is not installed yet: it cannot be selected and opens only its details. */
    isPlaceholder: (String) -> Boolean = { false },
    groups: List<LibraryModGroup>? = null,
    collapsedGroups: Set<String> = emptySet(),
    onToggleGroup: (String) -> Unit = {},
    header: @Composable (String) -> Unit,
    cell: @Composable (String, String) -> Unit,
    rowMenu: (String) -> List<MenuEntry>,
    footer: @Composable () -> Unit,
) {
    val model = LocalApp.current
    val focus = remember { FocusRequester() }
    val c = LocalNnTheme.current.colors
    val visibleKeys =
        remember(keys, groups, collapsedGroups) {
            if (groups == null) keys
            else groups.filter { it.key !in collapsedGroups }.flatMap { it.ids }
        }
    LaunchedEffect(visibleKeys) { selection.retain(visibleKeys.toSet()) }
    DisposableEffect(model) { onDispose { model.ui.libraryTableFocused = false } }
    BoxWithConstraints(
        modifier
            .focusRequester(focus)
            .onFocusChanged { model.ui.libraryTableFocused = it.isFocused }
            .focusable()
    ) {
        val narrow = maxWidth <= 800.dp
        LazyList(Modifier.fillMaxSize(), state) {
            stickyHeader {
                Box(
                    Modifier.fillMaxWidth().height(30.dp).background(c.bg).drawBehind {
                        drawLine(
                            c.line2,
                            Offset(0f, size.height - .5f),
                            Offset(size.width, size.height - .5f),
                        )
                    }
                ) {
                    TableCells(LibraryColumns, narrow, header)
                }
            }
            if (groups == null) {
                items(keys, key = { it }) { key ->
                    LibraryTableRowItem(
                        key = key,
                        visibleKeys = visibleKeys,
                        narrow = narrow,
                        focus = focus,
                        selection = selection,
                        isOff = isOff,
                        isPlaceholder = isPlaceholder,
                        onOpen = onOpen,
                        cell = cell,
                        rowMenu = rowMenu,
                    )
                }
            } else {
                groups.forEach { group ->
                    val collapsed = group.key in collapsedGroups
                    item(key = "group:${group.key}") {
                        GroupHeaderRow(
                            label = group.label,
                            count = group.ids.size,
                            collapsed = collapsed,
                            onClick = {
                                focus.requestFocus()
                                onToggleGroup(group.key)
                            },
                        )
                    }
                    if (!collapsed) {
                        items(group.ids, key = { it }) { key ->
                            LibraryTableRowItem(
                                key = key,
                                visibleKeys = visibleKeys,
                                narrow = narrow,
                                focus = focus,
                                selection = selection,
                                isOff = isOff,
                                isPlaceholder = isPlaceholder,
                                onOpen = onOpen,
                                cell = cell,
                                rowMenu = rowMenu,
                            )
                        }
                    }
                }
            }
            item(key = "library-footline") { footer() }
        }
    }
}

@Composable
private fun GroupHeaderRow(
    label: String,
    count: Int,
    collapsed: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalNnTheme.current.colors
    val stateLabel = if (collapsed) "Collapsed" else "Expanded"
    control(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = "$label, $count ${if (count == 1) "mod" else "mods"}"
            stateDescription = stateLabel
        },
        onClick = onClick,
    ) { modifier, _, _ ->
        Row(
            modifier
                .fillMaxWidth()
                .height(30.dp)
                .background(c.raise)
                .drawBehind {
                    drawLine(
                        c.line,
                        Offset(0f, size.height - .5f),
                        Offset(size.width, size.height - .5f),
                    )
                }
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(if (collapsed) NnIcons.chevr else NnIcons.chevd, Modifier.size(13.dp), c.text2)
            Label(label, color = c.text, size = 12f, weight = 600, maxLines = 1)
            Label("($count)", color = c.text3, size = 12f, maxLines = 1)
        }
    }
}

@Composable
private fun LibraryTableRowItem(
    key: String,
    visibleKeys: List<String>,
    narrow: Boolean,
    focus: FocusRequester,
    selection: RowSelection<String>,
    isOff: (String) -> Boolean,
    isPlaceholder: (String) -> Boolean,
    onOpen: (String) -> Unit,
    cell: @Composable (String, String) -> Unit,
    rowMenu: (String) -> List<MenuEntry>,
) {
    val model = LocalApp.current
    DisposableEffect(key) {
        val dispose = model.store.metadataVisible(key)
        onDispose { dispose() }
    }
    RightClickMenu(
        { rowMenu(key) },
        onOpen = {
            focus.requestFocus()
            model.ui.library.seen(key)
            // The menu and the keys it names must mean this row. A placeholder has no keys.
            if (!isPlaceholder(key)) selection.contextTarget(key)
        },
    ) {
        TableRow(
            Modifier.fillMaxWidth(),
            key in selection.picked,
            key == selection.focused,
            isOff(key),
            onSelect = { shift, ctrl ->
                focus.requestFocus()
                if (isPlaceholder(key)) onOpen(key)
                else if (shift || ctrl)
                    selection.select(visibleKeys.filterNot(isPlaceholder), key, shift, ctrl = true)
                else {
                    selection.activate(key)
                    onOpen(key)
                }
            },
        ) {
            TableCells(LibraryColumns, narrow) { cell(key, it) }
        }
    }
}
