package nnomm.ui.dialogs

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.*
import java.util.Locale
import kotlin.math.abs
import nnomm.core.model.*
import nnomm.core.rules.*
import nnomm.ui.*
import nnomm.ui.kit.*
import nnomm.ui.theme.LocalNnTheme

private val colors = listOf(0xffa7b865, 0xff79afcb, 0xffda9a62, 0xffb69acc, 0xff73b9a6, 0xffca858b)
internal data class Block(val id: String?, val bytes: Long, val count: Int = 1)

private fun volume(bytes: Long) = when {
    bytes >= 1073741824 -> String.format(Locale.ROOT, "%.1f GB", bytes / 1073741824.0)
    bytes < 1024 -> "$bytes B"
    else -> size((bytes + 512) / 1024)
}

internal fun storageEntries(bytes: Map<String, Long>) =
    bytes.filterValues { it > 0 }.map { Block(it.key, it.value) }.sortedByDescending { it.bytes }

// The grey rectangle opens another treemap of just the remaining files.
internal fun groups(entries: List<Block>): List<Block> {
    val total = entries.sumOf { it.bytes }
    var remaining = total
    val result = mutableListOf<Block>()
    for (entry in entries) {
        if (result.size == colors.size) break
        if (result.isNotEmpty() && (entry.bytes < total * .045 ||
            (remaining < total * .09 && remaining > entry.bytes))) break
        result += entry
        remaining -= entry.bytes
    }
    if (remaining > 0) result += Block(null, remaining, entries.size - result.size)
    return result
}

private fun tint(block: Block, index: Int) =
    if (block.id == null) Color(0xff91968e) else Color(colors[index])

@Composable
internal fun StorageSummary(s: AppState, open: () -> Unit) {
    val c = LocalNnTheme.current.colors
    val data = s.installedBytesByMod
    val blocks = remember(data) { groups(storageEntries(data.orEmpty())) }
    val text = when {
        data == null && s.storeScanStatus in listOf(LoadStatus.FAILED, LoadStatus.READY) -> "Size unavailable"
        data == null -> "Measuring..."
        else -> volume(blocks.sumOf { it.bytes }) + " on disk"
    }
    control(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 10.dp), onClick = open) { m, hover, _ ->
        Row(m.background(if (hover) c.raise2 else c.raise, RoundedCornerShape(6.dp)).padding(10.dp, 7.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("Library storage", weight = 550)
            Row(Modifier.weight(1f).height(7.dp).clip(RoundedCornerShape(3.dp)), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                blocks.forEachIndexed { i, block ->
                    Spacer(Modifier.weight(block.bytes.toFloat()).fillMaxHeight().background(tint(block, i)))
                }
            }
            Label(text, color = c.text2)
            Icon(NnIcons.chevr)
        }
    }
}

internal class LibraryStorage(private val model: AppModel) : Overlay {
    @Composable
    override fun Content() {
        val s by model.store.state.collectAsState()
        val theme = LocalNnTheme.current
        val data = s.installedBytesByMod
        val entries = remember(data) { storageEntries(data.orEmpty()) }
        var offsets by remember(entries) { mutableStateOf(listOf(0)) }
        val visible = remember(entries, offsets) { entries.drop(offsets.last()) }
        val tiles = remember(visible) { groups(visible) }
        val focus = remember { FocusRequester() }
        var focusMore by remember { mutableStateOf(false) }
        fun back() {
            focusMore = true
            offsets = offsets.dropLast(1)
        }
        fun choose(block: Block) {
            if (block.id != null) {
                model.closeOverlay()
                model.ui.openMod(block.id)
            } else {
                focusMore = false
                offsets = offsets + (entries.size - block.count)
            }
        }
        Dialog(true, "Library storage", model::closeOverlay, wide = true, headerClose = true,
            showFooter = false, footer = {}) {
            val c = LocalNnTheme.current.colors
            when {
                data == null && s.storeScanStatus in listOf(LoadStatus.FAILED, LoadStatus.READY) -> {
                    Label("Could not measure installed files.")
                    Button("Retry", model.store::refreshStoreUsage)
                }
                data == null -> Label("Measuring installed files...")
                entries.isEmpty() -> Label("No installed files on disk.")
                else -> {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        if (offsets.size > 1) Button("Back", ::back, size = ControlSize.Small, kind = ButtonKind.Line)
                        val suffix = if (offsets.size == 1) " on disk" else " of " + volume(entries.sumOf { it.bytes })
                        Label(volume(tiles.sumOf { it.bytes }) + suffix, Modifier.weight(1f), weight = 600)
                        Label(plural(visible.size, "mod", "mods"))
                    }
                    val target = if (focusMore) tiles.last() else tiles.first()
                    val more = tiles.last().takeIf { it.id == null }
                    val tiny = more != null && more.bytes < .04 * tiles.sumOf { it.bytes }
                    CompositionLocalProvider(LocalNnTheme provides theme) {
                        BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(640f / 380f)) {
                            val width = maxWidth
                            val height = maxHeight
                            rectangles(tiles, width.value, height.value).forEachIndexed { i, r ->
                                val block = tiles[i]
                                val modifier = Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp)
                                StorageTile(s, block, tint(block, i),
                                    if (block == target && !(tiny && block == more)) modifier.focusRequester(focus) else modifier,
                                    { choose(block) })
                            }
                        }
                    }
                    if (tiny && more != null)
                        Button("Show " + plural(more.count, "more mod", "more mods"), { choose(more) },
                            if (focusMore) Modifier.focusRequester(focus) else Modifier)
                    LaunchedEffect(offsets) {
                        if (offsets.size > 1 || focusMore) {
                            withFrameNanos { }
                            focus.requestFocus()
                        }
                    }
                    Label("Installed versions across all profiles, counted once. Excludes missing files, unused older versions and unfinished downloads.", color = c.text2)
                }
            }
        }
    }
}

internal data class Area(val x: Float, val y: Float, val w: Float, val h: Float)

// Split the longer axis at the nearest balance of bytes, preserving descending order.
internal fun rectangles(items: List<Block>, w: Float, h: Float, x: Float = 0f, y: Float = 0f): List<Area> {
    if (items.isEmpty()) return emptyList()
    if (items.size == 1) return listOf(Area(x, y, w, h))
    val total = items.sumOf { it.bytes }.toDouble()
    var n = 1
    var a = items.first().bytes
    while (n < items.lastIndex && abs(total / 2 - a - items[n].bytes) < abs(total / 2 - a))
        a += items[n++].bytes
    val cut = (maxOf(w, h) * (a / total)).toFloat()
    return if (w >= h)
        rectangles(items.take(n), cut, h, x, y) + rectangles(items.drop(n), w - cut, h, x + cut, y)
    else rectangles(items.take(n), w, cut, x, y) + rectangles(items.drop(n), w, h - cut, x, y + cut)
}

@Composable
private fun StorageTile(s: AppState, block: Block, tint: Color, modifier: Modifier, open: () -> Unit) {
    val c = LocalNnTheme.current.colors
    val mod = block.id?.let { s.mod(it) }
    val title = mod?.name ?: plural(block.count, "more mod", "more mods")
    val shape = RoundedCornerShape(5.dp)
    Box(modifier.padding(2.dp)) {
        Tooltip("$title, " + volume(block.bytes)) {
            control(Modifier.fillMaxSize(), onClick = open) { m, hovered, _ ->
                BoxWithConstraints(m.clip(shape).background(lerp(c.bg, tint, if (hovered) .48f else .32f))
                    .border(if (hovered) 2.dp else 1.dp, lerp(c.bg, tint, if (hovered) 1f else .55f), shape)) {
                    val tileWidth = maxWidth
                    val tileHeight = maxHeight
                    val compact = maxHeight < 106.dp || maxWidth < 85.dp
                    Column(Modifier.fillMaxSize().padding(if (compact) 7.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp, if (compact) Alignment.CenterVertically else Alignment.Top)) {
                        if (!compact) {
                            if (mod == null) Icon(NnIcons.chevr)
                            else ModTile(mod.id, mod.name, mod.demoPicture, TileSize.Small, imageUrl = mod.imageUrl)
                        }
                        Label(title, weight = 650, size = (tileWidth.value * .07f).coerceIn(13f,20f),
                            maxLines = if (tileHeight < 90.dp) 1 else 3)
                        Label(volume(block.bytes), maxLines = 1)
                    }
                }
            }
        }
    }
}

