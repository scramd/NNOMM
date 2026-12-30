@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package nnomm.ui

import androidx.compose.ui.input.key.*
import java.io.File
import kotlin.test.*
import nnomm.core.rules.isOn
import nnomm.core.rules.palItems
import nnomm.ui.shots.ShotPlatform
import nnomm.ui.shots.mockStore

class ShellContractTest {
    private fun AppModel.press(key: Key, ctrl: Boolean = false) =
        shortcut(KeyEvent(key, KeyEventType.KeyDown, isCtrlPressed = ctrl))

    @Test
    fun paletteArrowsChooseTheItemThatEnterRuns() {
        DialogScene("page=library").use { d ->
            // Up from the first item goes round to the last one.
            d.press(Key.K, ctrl = true)
            val last = palItems(d.store.state.value, "").last()
            assertEquals("Use Friday squad", last.label)
            d.press(Key.DirectionUp)
            d.press(Key.Enter)
            assertNull(d.model.ui.overlay)
            assertEquals("friday", d.store.state.value.profileId)

            d.press(Key.K, ctrl = true)
            repeat(palItems(d.store.state.value, "").indexOfFirst { it.label == "Browse" }) {
                d.press(Key.DirectionDown)
            }
            d.press(Key.Enter)
            assertEquals(Page.Browse, d.model.ui.page)
        }
    }

    @Test
    fun paletteCtrlEnterRunsTheOtherActionOfAModAndNotTheGame() {
        DialogScene("page=library").use { d ->
            assertTrue(isOn(d.store.state.value, "minimap"))
            d.press(Key.K, ctrl = true)
            d.type("Nuclear Minimap")
            d.press(Key.Enter, ctrl = true)
            assertNull(d.model.ui.overlay)
            assertFalse(isOn(d.store.state.value, "minimap"))
            assertNull(d.model.ui.panel)
            assertFalse(d.toasts().any { it.startsWith("Starting Nuclear Option") })

            d.press(Key.K, ctrl = true)
            d.type("Nuclear Minimap")
            d.press(Key.Enter)
            assertEquals("minimap", d.model.ui.panel?.modId)
        }
    }

    @Test
    fun paletteBlocksPageShortcutsAndClosesWithOneKeyWhenItHasText() {
        DialogScene("page=library").use { d ->
            for (ctrlK in listOf(false, true)) {
                d.press(Key.K, ctrl = true)
                d.type("map")
                d.press(Key.One, ctrl = true)
                assertEquals("palette", d.model.ui.overlayKind)
                assertEquals(Page.Library, d.model.ui.page)
                if (ctrlK) d.press(Key.K, ctrl = true) else d.press(Key.Escape)
                assertNull(d.model.ui.overlay)
            }
        }
    }

    @Test
    fun slashGoesToTheFilterOfTheLibrary() {
        DialogScene("page=library").use { d ->
            assertNull(d.focusedText())
            d.press(Key.Slash)
            d.type("flares")
            assertContains(d.controls(), "Select Better Flares")
            assertFalse("Select Autopilot Hold" in d.controls())
            d.press(Key.Escape)
            assertEquals("", d.focusedText())
            assertContains(d.controls(), "Select Autopilot Hold")
        }
    }

    @Test
    fun ctrlNumbersAndCommaOpenThePages() = withModel { model ->
        for ((key, page) in
            listOf(Key.Two to Page.Library, Key.Three to Page.Servers, Key.Comma to Page.Settings, Key.One to Page.Browse)) {
            assertTrue(model.press(key, ctrl = true))
            assertEquals(page, model.ui.page)
        }
    }

    @Test
    fun escapeTakesOneLayerAtATime() = withModel { model ->
        val ui = model.ui
        ui.go(Page.Library)
        ui.library.selection = setOf("minimap")
        ui.openMod("minimap")
        var text = "typed"
        ui.focusedField = FocusedField({ text }, { text = "" })
        model.openOverlay("rename")
        ui.downloadsOpen = true
        ui.dismissMenu = { ui.dismissMenu = null }
        fun open() =
            listOfNotNull(
                "menu".takeIf { ui.dismissMenu != null },
                "downloads".takeIf { ui.downloadsOpen },
                "dialog".takeIf { ui.overlay != null },
                "text".takeIf { text.isNotEmpty() },
                "panel".takeIf { ui.panel != null },
                "selection".takeIf { ui.library.selection.isNotEmpty() },
            )
        val layers = listOf("menu", "downloads", "dialog", "text", "panel", "selection")
        assertEquals(layers, open())
        for (closed in 1..layers.size) {
            assertTrue(model.press(Key.Escape))
            assertEquals(layers.drop(closed), open())
        }
        assertFalse(model.press(Key.Escape))
    }

    @Test
    fun pageKeysRunOnlyWhenNothingElseHasTheKeyboard() = withModel { model ->
        val ui = model.ui
        ui.go(Page.Library)
        val keys = listOf(Key.Enter, Key.Spacebar, Key.Delete, Key.DirectionDown)
        val ran = mutableListOf<Key>()
        model.registerKeys(Page.Library) { ran.add(it.key) }
        fun pressAll(): List<Key> {
            ran.clear()
            // A key that the page does not take must stay free for the focused control.
            val taken = keys.filter { model.press(it) }
            assertEquals(ran, taken, "the keys that ran and the keys reported as used")
            return taken
        }
        assertEquals(keys, pressAll())

        model.openOverlay("rename")
        assertEquals(emptyList(), pressAll(), "a dialog is open")
        model.closeOverlay()
        ui.focusedField = FocusedField({ "text" }, {})
        assertEquals(emptyList(), pressAll(), "a text field has the focus")
        ui.focusedField = null
        ui.dismissMenu = {}
        assertEquals(emptyList(), pressAll(), "a menu is open")
        ui.dismissMenu = null
        ui.pageKeysEnabled = { false }
        assertEquals(emptyList(), pressAll(), "a control has the focus")
        ui.pageKeysEnabled = { true }
        ui.go(Page.Browse)
        assertEquals(emptyList(), pressAll(), "another page is open")

        ui.go(Page.Library)
        assertEquals(keys, pressAll())
    }

    @Test
    fun aDroppedModpackOpensAPreviewForANewProfile() = withModel { model ->
        for (name in listOf("training.nomm.json", "TRAINING.NOMMPACK")) {
            val file = File(name)
            model.ui.importMode = "add"
            model.acceptFiles(listOf(file))
            assertEquals("import", model.ui.overlayKind)
            assertEquals(file, model.ui.importFile)
            assertEquals("new", model.ui.importMode)
            // The next import must not start with this file.
            model.closeOverlay()
            assertNull(model.ui.importFile)
        }
    }

    @Test
    fun aDroppedModpackIsKeptWhenTheImportDialogIsNotRegistered() =
        AppModel(mockStore(""), ShotPlatform).use { model ->
            val file = File("training.nomm.json")
            model.acceptFiles(listOf(file))
            assertEquals(file, model.ui.importFile)
            assertNull(model.ui.overlay)
            assertNull(model.ui.overlayKind)
        }

    @Test
    fun aDroppedFileThatIsNoModSaysSo() = withModel { model ->
        model.acceptFiles(listOf(File("notes.txt")))
        assertNull(model.ui.overlay)
        assertContains(assertNotNull(model.ui.updateStatus), "notes.txt")
    }

    @Test
    fun switchingTheProfileClearsTheSelection() = withModel { model ->
        model.ui.library.selection = setOf("minimap")
        model.useProfile("friday")
        assertEquals("friday", model.store.state.value.profileId)
        assertTrue(model.ui.library.selection.isEmpty())
    }

    @Test
    fun typedCharactersStandInForTheKeysThatX11LeavesOut() {
        fun typed(code: Int, type: KeyEventType = KeyEventType.Unknown) =
            shortcutEvent(KeyEvent(Key.Unknown, type, codePoint = code))
        for ((code, key) in listOf(32 to Key.Spacebar, 47 to Key.Slash)) {
            assertEquals(key, typed(code).key)
            assertEquals(KeyEventType.KeyDown, typed(code).type)
        }
        assertEquals(KeyEventType.KeyUp, typed(32, KeyEventType.KeyUp).type)
        // Any other text is not a command.
        assertEquals(Key.Unknown, typed('a'.code).key)
    }

    @Test
    fun physicalAndTypedSpaceRunOnce() = withModel { model ->
        var calls = 0
        model.registerKeys(Page.Browse) {
            calls++
            true
        }
        assertTrue(model.press(Key.Spacebar))
        val typed = KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = 32)
        assertTrue(model.suppressHandledCharacter(typed))
        assertFalse(model.suppressHandledCharacter(typed))
        assertEquals(1, calls)
    }
}
