package nnomm.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import nnomm.core.demo.Demo
import nnomm.core.model.ModVersion
import nnomm.core.model.PackageReference
import nnomm.core.rules.Relation
import nnomm.core.rules.directDependencies
import nnomm.core.rules.modRelations

class ModRelationsTest {
    private val state = Demo.state()

    @Test
    fun graphShowsOnlyInstalledUsersAndSkipsThePreviousRoot() {
        assertEquals(listOf("blueprinter"), state.directDependencies("harrier-kai"))
        assertEquals(
            mapOf(Relation.NeededBy to listOf("vortex", "warthog")),
            state.modRelations("blueprinter", "harrier-kai"),
        )
        assertTrue(state.modRelations("harrier-kai", "blueprinter").isEmpty())
    }

    @Test
    fun conflictsAreSymmetricAndOnlyShownAtTheRoot() {
        assertEquals(listOf("free-cam"), state.modRelations("spectator")[Relation.Conflicts])
        assertEquals(listOf("spectator"), state.modRelations("free-cam")[Relation.Conflicts])
        assertTrue(state.modRelations("spectator", "free-cam").isEmpty())
    }

    @Test
    fun selectedVersionIncludesItsAddonParentAndUnlistedConflicts() {
        val id = "harrier-kai"
        val selected = ModVersion(
            version = state.installed.getValue(id).defaultVersion,
            dependencies = emptyList(),
            extends = PackageReference("blueprinter"),
            incompatibilities = listOf(PackageReference("unlisted")),
        )
        val changed = state.copy(
            catalog = state.catalog.map {
                if (it.id == id) it.copy(versions = listOf(ModVersion("999.0"), selected)) else it
            }
        )
        assertEquals(listOf("blueprinter"), changed.directDependencies(id))
        assertTrue(id in changed.modRelations("blueprinter").getValue(Relation.NeededBy))
        assertEquals(listOf("unlisted"), changed.modRelations(id)[Relation.Conflicts])
    }
}
