package nnomm.ui

import kotlin.test.*
import nnomm.core.model.ConnectionKind
import nnomm.core.rules.isOn
import nnomm.ui.kit.MenuEntry
import nnomm.ui.library.browseItems
import nnomm.ui.library.modItems
import nnomm.ui.shell.profileItems

class RightClickMenusTest {
    private fun List<MenuEntry>.items() = filterIsInstance<MenuEntry.Item>()

    private fun List<MenuEntry>.item(text: String) = items().first { it.text == text }

    @Test
    fun browseMenuFollowsTheModState() {
        withModel { model ->
            val store = model.store
            val s = store.state.value
            val installed = s.installed.keys.first()
            val other = s.catalog.first { it.id !in s.installed }.id
            // An installed mod gets the Library's menu, without the Library's key names.
            assertEquals(
                modItems(model, s, installed).items().map { it.text },
                browseItems(model, s, installed).items().map { it.text },
            )
            assertTrue(browseItems(model, s, installed).items().all { it.hint == null })
            assertEquals(
                listOf("Open details", "Install"),
                browseItems(model, s, other).items().map { it.text },
            )
            val offline = s.copy(connection = s.connection.copy(kind = ConnectionKind.OFFLINE))
            assertFalse(browseItems(model, offline, other).item("Install").enabled)
        }
    }

    @Test
    fun onlyALocalModOffersToReplaceItsFile() {
        withModel { model ->
            val store = model.store
            val s = store.state.value
            val local = s.installed.keys.first { s.mod(it).localFile != null }
            val registry = s.installed.keys.first { s.mod(it).localFile == null }
            assertTrue("Replace the file" in modItems(model, s, local).items().map { it.text })
            assertTrue("Replace the file" !in modItems(model, s, registry).items().map { it.text })
            val request = nnomm.core.model.LocalFileChange(java.io.File("new.dll"), local)
            val busy = s.copy(localChanges = listOf(request))
            assertFalse(modItems(model, busy, local).item("Replace the file").enabled)
            assertFalse(browseItems(model, busy, local).item("Replace the file").enabled)
        }
    }

    @Test
    fun selectionMenuActsOnEverySelectedMod() {
        DialogScene("page=library").use { d ->
            val picked = setOf("autopilot", "better-flares")
            fun on() = picked.filter { isOn(d.store.state.value, it) }.toSet()
            d.click("Select Autopilot Hold")
            d.click("Select Better Flares")
            assertEquals(picked, on())
            for ((entry, expected) in listOf("Turn off" to emptySet<String>(), "Turn on" to picked)) {
                d.rightClick("Better Flares")
                d.click(entry)
                assertEquals(expected, on(), entry)
                assertEquals(picked, d.model.ui.library.selection, entry)
            }
            d.rightClick("Autopilot Hold")
            d.click("Uninstall (all profiles)")
            assertTrue(picked.none { it in d.store.state.value.installed })
            assertTrue(isOn(d.store.state.value, "warthog"))
        }
    }

    @Test
    fun aRightClickOutsideTheSelectionIsForThatRowOnly() {
        DialogScene("page=library").use { d ->
            d.click("Select Autopilot Hold")
            d.click("Select Better Flares")
            d.rightClick("A-9 Warthog II")
            assertEquals(emptySet(), d.model.ui.library.selection)
            d.click("Turn off")
            val s = d.store.state.value
            assertFalse(isOn(s, "warthog"))
            assertTrue(isOn(s, "autopilot") && isOn(s, "better-flares"))
        }
    }

    @Test
    fun profileMenuOffersPlayOnlyWhileTheGameIsNotRunning() {
        withModel { model ->
            val store = model.store
            val s = store.state.value
            val other = s.profiles.first { it.id != s.profileId }.id
            assertEquals(
                listOf("Use this profile", "Play with this profile"),
                profileItems(model, other).items().take(2).map { it.text },
            )
            assertEquals("Play", profileItems(model, s.profileId).items().first().text)
        }
        withModel("running=1") { model ->
            val store = model.store
            val texts = profileItems(model, store.state.value.profileId).items().map { it.text }
            assertTrue(texts.none { it.startsWith("Play") })
            assertEquals("Rename", texts.first())
            assertIs<MenuEntry.Item>(profileItems(model, store.state.value.profileId).first())
        }
    }
}
