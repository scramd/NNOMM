package nnomm.ui.settings

import kotlin.test.*
import nnomm.core.agent.Permission
import nnomm.core.agent.Permission.*
import nnomm.ui.DialogScene

class AgentDraftTest {
    @Test
    fun narrowWindowLetsTheUserEditAPresetBeforeStarting() {
        DialogScene("page=settings&cat=game", width = 760, height = 860).use { d ->
            fun labels(vararg permissions: Permission) = permissions.map { it.label }.toSet()
            val preset = labels(READ, IMPORT, TOGGLE, VERSION)
            d.click("Agent access")
            assertEquals(emptySet(), d.checked())
            d.click("Test local mods")
            assertEquals(preset, d.checked())
            // One profile cannot grant what reaches all of them.
            d.click(CREATE.label)
            assertEquals(preset, d.checked())
            d.click("All profiles")
            assertEquals(preset, d.checked())
            d.click(CREATE.label)
            d.click(DELETE.label)
            assertEquals(preset + labels(CREATE, DELETE), d.checked())
            // The session would get exactly what the page shows.
            assertEquals(d.checked(), d.model.ui.settings.agent.permissions.map { it.label }.toSet())
            d.click("Clear")
            assertEquals(emptySet(), d.checked())
            assertFalse(d.model.agent.status.value.active)
        }
    }

    @Test
    fun presetsNeverGrantAcrossProfilesOrIncludeDestructiveActions() {
        val draft = AgentDraft()
        assertTrue(draft.permissions.isEmpty())
        assertFalse(draft.allProfiles)
        for (preset in agentPresets.values) {
            assertTrue(preset.none { it in setOf(DELETE, UNINSTALL, STOP) })
            draft.select(preset)
            assertFalse(draft.allProfiles)
            assertFalse(CREATE in draft.permissions)
        }
        draft.select(agentPresets.getValue("Read only"))
        assertEquals(setOf(READ, READ_SETTINGS), draft.permissions)
        draft.select(agentPresets.getValue("Test local mods"))
        assertEquals(setOf(READ, IMPORT, TOGGLE, VERSION), draft.permissions)
    }

    @Test
    fun narrowingScopeDropsGlobalGrantsUntilExplicitlySelectedAgain() {
        val draft = AgentDraft()
        draft.changeScope(true)
        draft.select(setOf(CREATE, UNINSTALL))
        assertEquals(setOf(CREATE, UNINSTALL), draft.permissions)
        draft.changeScope(false)
        draft.changeScope(true)
        assertTrue(draft.permissions.isEmpty())
        draft.select(setOf(DELETE))
        assertEquals(setOf(DELETE), draft.permissions)
    }

    @Test
    fun customDurationMustBeValidBeforeStarting() {
        val draft = AgentDraft()
        assertEquals(30, draft.minutes)
        draft.duration = 4
        for (value in listOf("", "0", "1441")) {
            draft.custom = value
            assertNull(draft.minutes)
        }
        draft.custom = "1440"
        assertEquals(1440, draft.minutes)
    }
}
