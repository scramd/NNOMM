package nnomm.ui

import androidx.compose.ui.input.key.Key
import kotlin.test.*
import nnomm.core.demo.Demo
import nnomm.core.rules.isOn

class DialogKeysTest {
    private fun DialogScene.fridayName() = store.state.value.profile("friday").name

    @Test
    fun enterConfirmsARenameOnlyWithAName() {
        // The narrow rail has no room for a name, so Rename opens the dialog there.
        DialogScene("page=library", width = 760, height = 720).use { d ->
            d.rightClick("F")
            d.click("Rename")
            assertEquals("Friday squad", d.focusedText())

            d.type("  ")
            d.press(Key.Enter)
            assertEquals("rename", d.model.ui.overlayKind)
            assertEquals("Friday squad", d.fridayName())

            d.type("Night crew")
            assertTrue(d.press(Key.Enter))
            assertNull(d.model.ui.overlay)
            assertEquals("Night crew", d.fridayName())
            assertEquals("Default", d.store.state.value.profile().name)
        }
    }

    @Test
    fun escapeClosesARenameWithoutSaving() {
        DialogScene("page=library").use { d ->
            d.model.openOverlay("rename", "friday")
            d.settle()
            d.type("Night crew")
            d.press(Key.Escape)
            assertNull(d.model.ui.overlay)
            assertEquals("Friday squad", d.fridayName())
        }
    }

    @Test
    fun enterUpdatesOnlyTheProfileThatFollowsThePack() {
        DialogScene("page=library").use { d ->
            assertTrue(isOn(d.store.state.value, "better-flares", "friday"))
            d.model.openOverlay("packupdate", "friday")
            d.settle()
            assertTrue(d.press(Key.Enter))
            assertNull(d.model.ui.overlay)
            val s = d.store.state.value
            assertEquals("1.4", s.profile("friday").pack?.version)
            // The new version of the pack no longer has this mod. The profile in use keeps it.
            assertFalse(isOn(s, "better-flares", "friday"))
            assertTrue(isOn(s, "better-flares", "default"))
            assertEquals("default", s.profileId)
        }
    }

    @Test
    fun enterImportsAModpackIntoANewProfile() {
        DialogScene("page=browse&overlay=import").use { d ->
            val before = d.store.state.value.profiles
            assertTrue(d.press(Key.Enter))
            assertNull(d.model.ui.overlay)
            val s = d.store.state.value
            val added = (s.profiles - before.toSet()).single()
            assertEquals(Demo.PACK_IMPORT.name, added.name)
            assertEquals(added.id, s.profileId)
            assertEquals(Page.Library, d.model.ui.page)
        }
    }

    @Test
    fun onlyTheButtonConfirmsADangerZoneAction() {
        // The demo answers a confirmed action with this message and removes nothing.
        val confirmed = "This does nothing in demo mode."
        for (enter in listOf(true, false)) {
            DialogScene("page=settings&cat=danger").use { d ->
                d.click("Remove all mods")
                assertEquals("confirm", d.model.ui.overlayKind)
                assertFalse(confirmed in d.toasts())
                if (enter) d.press(Key.Enter) else d.click("Remove all mods")
                assertEquals(!enter, confirmed in d.toasts(), "Enter: $enter")
            }
        }
    }

    @Test
    fun ctrlEnterStartsTheGameButNotFromADialog() {
        DialogScene("page=library").use { d ->
            fun starting() = d.toasts().any { it.startsWith("Starting Nuclear Option") }
            d.model.openOverlay("rename", "friday")
            d.settle()
            d.press(Key.Enter, ctrl = true)
            assertEquals("rename", d.model.ui.overlayKind)
            assertFalse(starting())
            d.model.closeOverlay()
            d.settle()
            d.press(Key.Enter, ctrl = true)
            assertTrue(starting())
        }
    }

    @Test
    fun aToastCanBeClosedOrUndone() {
        for (name in listOf("Close", "Undo")) {
            DialogScene("page=library").use { d ->
                var undone = 0
                // The toast must not run out of time on a slow computer.
                d.store.toast("Uninstalled Nuclear Minimap", "Undo", ms = 600_000, undo = { undone++ })
                d.settle()
                d.click(name)
                assertTrue(d.toasts().isEmpty(), name)
                assertEquals(if (name == "Undo") 1 else 0, undone, name)
            }
        }
    }
}
