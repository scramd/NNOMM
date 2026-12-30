package nnomm.ui

import kotlin.test.*
import nnomm.core.model.*
import nnomm.core.rules.availableVersion
import nnomm.core.rules.hasUpdate

class PreReleaseUpdateLabelTest {
    @Test
    fun preReleaseOnlyModUpdateRendersLibraryAndModPanelWithoutCrashing() {
        val preOnlyMod =
            CatalogMod(
                id = "pre-only",
                name = "Pre-Release Only Mod",
                authors = listOf("Tester"),
                versions =
                    listOf(
                        ModVersion("0.1.0-beta.1", category = ReleaseKind.PRE_RELEASE),
                        ModVersion("0.2.0-beta.1", category = ReleaseKind.PRE_RELEASE),
                    ),
            )
        assertNull(preOnlyMod.newestRelease)
        DialogScene(
                "page=library&panel=mod:pre-only",
                { s ->
                    s.copy(
                        nowMillis = s.nowMillis + 1L,
                        catalog = s.catalog + preOnlyMod,
                        installed =
                            s.installed +
                                ("pre-only" to
                                    InstalledMod(
                                        id = "pre-only",
                                        versions = setOf("0.1.0-beta.1"),
                                        defaultVersion = "0.1.0-beta.1",
                                        profiles =
                                            s.profiles.associate {
                                                it.id to ProfileMod(true, "0.1.0-beta.1")
                                            },
                                    )),
                    )
                },
            )
            .use { scene ->
                val state = scene.model.store.state.value
                assertTrue(hasUpdate(state, "pre-only"))
                assertEquals("0.2.0-beta.1", availableVersion(state, "pre-only")?.version)
                assertEquals("pre-only", scene.model.ui.panel?.modId)
            }
    }
}
