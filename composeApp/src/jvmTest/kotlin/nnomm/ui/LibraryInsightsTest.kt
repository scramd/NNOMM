package nnomm.ui

import androidx.compose.ui.input.key.Key
import kotlin.test.*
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
        DialogScene("page=library&overlay=storage").use { scene ->
            scene.click(915f, 425f)
            assertEquals("storage", scene.model.ui.overlayKind)
            scene.click(365f, 120f)
            scene.click(460f, 250f)
            assertNull(scene.model.ui.overlay)
            assertEquals("satellite-map", scene.model.ui.panel?.modId)
        }
    }

    @Test
    fun storageTabAndEnterOpenFirstMod() {
        DialogScene("page=library&overlay=storage").use { scene ->
            scene.press(Key.Tab)
            scene.press(Key.Enter)
            assertEquals("satellite-map", scene.model.ui.panel?.modId)
            assertNull(scene.model.ui.overlay)
        }
    }

    @Test
    fun storageIsIndependentOfTheCacheEstimate() {
        DialogScene("page=library&overlay=storage", { it.copy(storeScanStatus = nnomm.core.model.LoadStatus.FAILED) }).use { scene ->
            scene.click(460f, 250f)
            assertEquals("satellite-map", scene.model.ui.panel?.modId)
        }
    }

    @Test
    fun graphOpensTheFollowedMod() {
        DialogScene("page=library&panel=mod:harrier-kai&tab=needs&overlay=graph").use { scene ->
            scene.click(535f, 235f)
            scene.click(910f, 155f)
            assertNull(scene.model.ui.overlay)
            assertEquals(PanelRef("blueprinter"), scene.model.ui.panel)
        }
    }

    @Test
    fun graphFollowsLinksAndRestoresPanel() {
        DialogScene("page=library&panel=mod:harrier-kai&tab=needs&overlay=graph").use { scene ->
            scene.click(535f, 245f)
            assertEquals("graph", scene.model.ui.overlayKind)
            scene.press(Key.Escape)
            assertNull(scene.model.ui.overlay)
            assertEquals(PanelRef("harrier-kai", PanelTab.Needs), scene.model.ui.panel)
        }
    }
}
