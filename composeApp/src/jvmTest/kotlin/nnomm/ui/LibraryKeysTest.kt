package nnomm.ui

import androidx.compose.ui.input.key.Key
import kotlin.test.*
import nnomm.core.rules.isOn
import nnomm.core.rules.libList

class LibraryKeysTest {
    /** A click on a row opens its details and gives the table the keyboard. */
    private fun DialogScene.clickRow(id: String) {
        click(store.state.value.mod(id).name)
        assertEquals(id, model.ui.panel?.modId)
    }

    @Test
    fun theKeysWorkAsSoonAsTheLibraryOpens() {
        for (start in listOf("library", "browse")) {
            DialogScene("page=$start").use { d ->
                if (start == "browse") d.press(Key.Two, ctrl = true)
                assertEquals(Page.Library, d.model.ui.page)
                assertTrue(d.press(Key.DirectionDown), "Arrow down, started on $start")
                d.press(Key.Enter)
                assertEquals(libList(d.store.state.value).first(), d.model.ui.panel?.modId, "Started on $start")
            }
        }
    }

    @Test
    fun theKeysWorkAgainAfterTheFocusedTableOrFilterWasLeft() {
        for (filter in listOf(false, true)) {
            DialogScene("page=library").use { d ->
                val ids = libList(d.store.state.value)
                if (filter) d.press(Key.Slash) else d.clickRow(ids[0])
                d.press(Key.One, ctrl = true)
                assertEquals(Page.Browse, d.model.ui.page)
                assertFalse(d.model.ui.libraryTableFocused)
                d.press(Key.Two, ctrl = true)
                assertTrue(d.press(Key.DirectionDown), "Arrow down, filter focused: $filter")
                d.press(Key.Enter)
                assertNotNull(d.model.ui.panel)
            }
        }
    }

    @Test
    fun theKeysWorkAfterTheCommandSearchCloses() {
        for (before in listOf("nothing", "table", "filter")) {
            DialogScene("page=library").use { d ->
                if (before == "table") d.clickRow(libList(d.store.state.value)[0])
                if (before == "filter") d.press(Key.Slash)
                d.press(Key.K, ctrl = true)
                assertEquals("palette", d.model.ui.overlayKind)
                d.press(Key.Escape)
                assertNull(d.model.ui.overlay)
                assertTrue(d.press(Key.DirectionDown), "Arrow down, focus before: $before")
                d.press(Key.Enter)
                assertNotNull(d.model.ui.panel)
            }
        }
    }

    @Test
    fun theKeysWorkAfterAClickOnLibraryInTheSidebar() {
        for (start in listOf("browse", "library")) {
            DialogScene("page=$start").use { d ->
                d.click("Library") { found -> found.minBy { it.x } }
                assertEquals(Page.Library, d.model.ui.page)
                assertTrue(d.press(Key.DirectionDown), "Arrow down, started on $start")
                d.press(Key.Enter)
                assertEquals(libList(d.store.state.value).first(), d.model.ui.panel?.modId)
            }
        }
    }

    @Test
    fun theKeysWorkAfterThePanelClosesWithItsCloseButton() {
        DialogScene("page=library").use { d ->
            val ids = libList(d.store.state.value)
            d.clickRow(ids[0])
            d.click("Close (Esc)")
            assertNull(d.model.ui.panel)
            assertTrue(d.press(Key.DirectionDown))
            d.press(Key.Enter)
            assertEquals(ids[1], d.model.ui.panel?.modId)
        }
    }

    /** The clicked control has the focus and then goes away, while page, dialog and panel stay. */
    @Test
    fun theKeysWorkAfterAClickedControlGoesAway() {
        for (name in listOf("Undo", "Close", "Clear the selection", "Uninstall")) {
            DialogScene("page=library").use { d ->
                val ids = libList(d.store.state.value)
                d.clickRow(ids[0])
                d.press(Key.Escape)
                if (name == "Undo" || name == "Close") {
                    d.press(Key.Delete)
                    assertFalse(ids[0] in d.store.state.value.installed)
                    // The title bar also has a Close; the toast's is drawn last.
                    d.click(name)
                    assertTrue(d.toasts().isEmpty(), name)
                } else {
                    d.model.ui.library.selection = setOf(ids[0])
                    d.settle()
                    d.click(name)
                    assertEquals(emptySet(), d.model.ui.library.selection, name)
                }
                assertEquals(emptyList(), d.focusedControl(), name)
                val before = d.model.ui.library.focusedId
                assertTrue(d.press(Key.DirectionDown), "Arrow down after $name")
                assertNotEquals(before, d.model.ui.library.focusedId, name)
                d.press(Key.Enter)
                assertEquals(d.model.ui.library.focusedId, assertNotNull(d.model.ui.panel, name).modId)
            }
        }
    }

    @Test
    fun tabProtectsTheSelectionBeforeTheNextFrame() {
        DialogScene("page=library&q=map").use { d ->
            d.model.ui.library.selection = setOf("minimap")
            d.settle()
            val before = assertNotNull(d.store.state.value.installed["minimap"])
            d.press(Key.Tab, settleAfter = false)
            d.press(Key.Delete)
            assertTrue(d.focusedControl().isNotEmpty(), "Tab must have focused a control")
            assertEquals(before, d.store.state.value.installed["minimap"], "Delete reached the Library")
        }
    }

    /** The title bar and the messages lie outside the shell. */
    @Test
    fun aFocusedControlOutsideTheShellKeepsTheKeys() {
        for (name in listOf("Search or run a command", "Undo")) {
            DialogScene("page=library&q=map").use { d ->
                d.store.toast("Uninstalled Nuclear Minimap", "Undo", ms = 600_000, undo = {})
                d.model.ui.library.selection = setOf("minimap")
                d.settle()
                var tabs = 0
                while (name !in d.focusedControl()) {
                    check(tabs++ < 100) { "Tab does not reach $name" }
                    d.press(Key.Tab)
                }
                val before = d.store.state.value
                val focused = d.model.ui.library.focusedId
                d.press(Key.DirectionDown)
                d.press(Key.Delete)
                assertEquals(focused, d.model.ui.library.focusedId, name)
                assertEquals(before.installed.keys, d.store.state.value.installed.keys, name)
                assertContains(d.focusedControl(), name)
            }
        }
    }

    @Test
    fun aSidebarControlUsedWithTheKeyboardKeepsSpaceEnterAndTab() {
        for (key in listOf(Key.Enter, Key.Spacebar)) {
            DialogScene("page=browse").use { d ->
                val before = d.store.state.value
                var tabs = 0
                while ("Library" !in d.focusedControl()) {
                    check(tabs++ < 20) { "Tab does not reach Library" }
                    d.press(Key.Tab)
                }
                d.press(key)
                assertEquals(Page.Library, d.model.ui.page)
                assertContains(d.focusedControl(), "Library")
                // The keys still press the control and do not act on a mod.
                d.model.ui.library.selection = setOf(libList(before).first())
                d.settle()
                d.press(Key.Spacebar)
                d.press(Key.Enter)
                assertEquals(before.profiles, d.store.state.value.profiles)
                assertNull(d.model.ui.panel)
                d.press(Key.Tab)
                assertNotEquals(emptyList(), d.focusedControl())
                assertFalse("Library" in d.focusedControl())
            }
        }
    }

    @Test
    fun theKeysStayWithTheFilterAfterItTakesTheFocusFromTheTable() {
        DialogScene("page=library").use { d ->
            val before = d.store.state.value
            d.clickRow(libList(before)[0])
            d.press(Key.Escape)
            d.press(Key.Slash)
            assertNotNull(d.focusedText())
            for (key in listOf(Key.Spacebar, Key.Delete, Key.Enter, Key.DirectionDown)) d.press(key)
            assertEquals(before.installed.keys, d.store.state.value.installed.keys)
            assertEquals(before.profiles, d.store.state.value.profiles)
            assertNull(d.model.ui.panel)
            assertNotNull(d.focusedText())
        }
    }

    @Test
    fun arrowsMoveAndSpaceEnterAndDeleteActOnTheFocusedMod() {
        DialogScene("page=library").use { d ->
            val before = d.store.state.value
            val ids = libList(before)
            d.clickRow(ids[0])
            // An open panel follows the arrows.
            d.press(Key.DirectionDown)
            assertEquals(ids[1], d.model.ui.panel?.modId)
            d.press(Key.DirectionDown)
            assertEquals(ids[2], d.model.ui.panel?.modId)
            d.press(Key.DirectionUp)
            assertEquals(ids[1], d.model.ui.panel?.modId)
            d.press(Key.Escape)
            assertNull(d.model.ui.panel)

            d.press(Key.Spacebar)
            assertEquals(!isOn(before, ids[1]), isOn(d.store.state.value, ids[1]))
            assertEquals(isOn(before, ids[0]), isOn(d.store.state.value, ids[0]))
            d.press(Key.Enter)
            assertEquals(ids[1], d.model.ui.panel?.modId)
            d.press(Key.Escape)

            d.press(Key.Delete)
            assertEquals(ids - ids[1], libList(d.store.state.value))
            // The next mod takes the focus.
            d.press(Key.Enter)
            assertEquals(ids[2], d.model.ui.panel?.modId)
        }
    }

    @Test
    fun ctrlASelectsOnlyTheModsInView() {
        DialogScene("page=library&q=flares").use { d ->
            d.clickRow("better-flares")
            d.press(Key.Escape)
            d.press(Key.A, ctrl = true)
            assertEquals(setOf("better-flares"), d.model.ui.library.selection)
            d.press(Key.Escape)
            assertEquals(emptySet(), d.model.ui.library.selection)
        }
    }
}
