package nnomm.ui

import androidx.compose.ui.input.key.Key
import kotlin.test.*
import nnomm.core.model.LoadStatus
import nnomm.ui.dialogs.*

class LibraryInsightsTest {
    @Test
    fun mapCoversEveryFileExactlyOnce() {
        val files = storageEntries((1..80).associate { "file-$it" to it.toLong() } + ("zero" to 0L))
        assertEquals(80, files.size)
        var remaining = files
        while (remaining.isNotEmpty()) {
            val blocks = groups(remaining)
            val bytes = remaining.sumOf { it.bytes }
            assertEquals(bytes, blocks.sumOf { it.bytes })
            val areas = rectangles(blocks, 640f, 380f)
            assertEquals(blocks.size, areas.size)
            areas.forEachIndexed { index, r ->
                assertEquals(blocks[index].bytes.toDouble() / bytes, r.w * r.h / 243200.0, .00001)
                assertTrue(r.x >= 0 && r.y >= 0 && r.x + r.w <= 640.01 && r.y + r.h <= 380.01)
            }
            val shown = blocks.filter { it.id != null }
            assertTrue(shown.isNotEmpty())
            assertEquals(remaining.take(shown.size), shown)
            remaining = remaining.drop(shown.size)
        }
    }

    @Test
    fun treemapDrillDownBackAndOpen() {
        DialogScene("page=library&overlay=storage").use { d ->
            assertFalse("Back" in d.controls())
            d.click(d.controls().single { it.endsWith("more mods") })
            assertEquals("storage", d.model.ui.overlayKind)
            // The rest has its own map, of smaller mods. Back shows the largest ones again.
            d.click("Back")
            assertFalse("Back" in d.controls())
            d.click("Nuclear Satellite Map")
            assertNull(d.model.ui.overlay)
            assertEquals("satellite-map", d.model.ui.panel?.modId)
        }
    }

    @Test
    fun storageTabAndEnterOpenFirstModAlsoWhenTheCacheEstimateFailed() {
        DialogScene("page=library&overlay=storage", { it.copy(storeScanStatus = LoadStatus.FAILED) }).use { d ->
            d.press(Key.Tab)
            d.press(Key.Enter)
            assertEquals("satellite-map", d.model.ui.panel?.modId)
            assertNull(d.model.ui.overlay)
        }
    }

    @Test
    fun graphOpensTheFollowedMod() {
        DialogScene("page=library&panel=mod:harrier-kai&tab=needs&overlay=graph").use { d ->
            d.click("Blueprinter")
            assertEquals("graph", d.model.ui.overlayKind)
            d.click("Open details")
            assertNull(d.model.ui.overlay)
            assertEquals(PanelRef("blueprinter"), d.model.ui.panel)
        }
    }

    @Test
    fun graphGoesBackToTheModItCameFrom() {
        DialogScene("page=library&panel=mod:harrier-kai&tab=needs&overlay=graph").use { d ->
            d.click("Blueprinter")
            d.click("Back")
            d.click("Open details")
            assertEquals(PanelRef("harrier-kai"), d.model.ui.panel)
        }
    }

    @Test
    fun closingTheGraphLeavesThePanelAsItWas() {
        DialogScene("page=library&panel=mod:harrier-kai&tab=needs&overlay=graph").use { d ->
            d.click("Blueprinter")
            d.press(Key.Escape)
            assertNull(d.model.ui.overlay)
            assertEquals(PanelRef("harrier-kai", PanelTab.Needs), d.model.ui.panel)
        }
    }
}