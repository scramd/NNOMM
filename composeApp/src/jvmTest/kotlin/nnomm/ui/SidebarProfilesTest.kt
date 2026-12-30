package nnomm.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import kotlin.test.*

/** The profiles in the wide sidebar, used with the pointer and the keyboard. */
class SidebarProfilesTest {
    private fun DialogScene.fridayName() = store.state.value.profile("friday").name

    private fun DialogScene.openRowMenu(profile: String) {
        hover(profile)
        click("Actions for $profile")
    }

    @Test
    fun theRowsMenuButtonActsOnThatRowWithoutSwitching() {
        DialogScene("page=library").use { d ->
            assertFalse("Actions for Friday squad" in d.controls())
            d.openRowMenu("Friday squad")
            assertContains(d.menu(), "Use this profile")
            d.press(Key.Escape)
            assertEquals(emptyList(), d.menu())
            assertEquals("default", d.store.state.value.profileId)

            d.openRowMenu("Friday squad")
            d.click("Use this profile")
            assertEquals("friday", d.store.state.value.profileId)
        }
    }

    @Test
    fun aRightClickOpensTheSameMenuAsTheButton() {
        DialogScene("page=library").use { d ->
            d.openRowMenu("Friday squad")
            val menu = d.menu()
            d.press(Key.Escape)
            d.rightClick("Friday squad")
            assertEquals(menu, d.menu())
            assertEquals("default", d.store.state.value.profileId)
        }
    }

    @Test
    fun aDoubleClickOnTheNameRenamesInPlace() {
        DialogScene("page=library").use { d ->
            d.doubleClick("Friday squad")
            assertEquals("Friday squad", d.focusedText())
            assertNull(d.model.ui.overlay)
        }
    }

    @Test
    fun enterOrAClickElsewhereKeepsTheNewNameAndEscapeDoesNot() {
        fun check(ending: String, expected: String, finish: (DialogScene) -> Unit) {
            DialogScene("page=library").use { d ->
                d.openRowMenu("Friday squad")
                d.click("Rename")
                assertEquals("Friday squad", d.focusedText(), ending)
                assertNull(d.model.ui.overlay, ending)
                // "/" belongs to the name here. Elsewhere it goes to the search field.
                d.press(Key.Slash)
                assertEquals("Friday squad", d.focusedText(), ending)

                d.type("Night crew")
                finish(d)
                assertNull(d.focusedText(), ending)
                assertEquals(expected, d.fridayName(), ending)
                assertContains(d.controls(), expected, ending)
                assertEquals("default", d.store.state.value.profileId, ending)
            }
        }
        check("Enter", "Night crew") { it.press(Key.Enter) }
        // The heading takes no focus itself.
        check("click elsewhere", "Night crew") { it.clickText("Profiles") }
        check("Escape", "Friday squad") { it.press(Key.Escape) }
    }

    @Test
    fun aDragReordersTheProfilesWithoutSwitching() {
        DialogScene("page=library").use { d ->
            fun order() = d.store.state.value.profiles.map { it.id }
            assertEquals(listOf("default", "hardcore", "friday"), order())
            val friday = d.find("Friday squad")
            val row = friday.y - d.find("Hardcore sim").y
            d.drag(friday, friday - Offset(0f, 2 * row))
            assertEquals(listOf("friday", "default", "hardcore"), order())
            assertEquals("default", d.store.state.value.profileId)
        }
    }

    @Test
    fun theLibraryAndThePlayBoxHaveTheSameProfileMenu() {
        DialogScene("page=library&prof=friday").use { d ->
            // The profile in use has its name in three places: the Library header is furthest to
            // the right, the Play box is the lowest.
            d.click("Friday squad") { all -> all.maxBy { it.x } }
            val menu = d.menu()
            for (entry in
                listOf("Default", "Hardcore sim", "Friday squad", "New profile", "Rename", "Make a copy",
                    "Share as a modpack", "Delete this profile"))
                assertContains(menu, entry)
            d.press(Key.Escape)
            assertEquals(emptyList(), d.menu())

            d.click("Friday squad") { all -> all.maxBy { it.y } }
            assertEquals(menu, d.menu())
            d.click("Hardcore sim")
            assertEquals("hardcore", d.store.state.value.profileId)
        }
    }
}
