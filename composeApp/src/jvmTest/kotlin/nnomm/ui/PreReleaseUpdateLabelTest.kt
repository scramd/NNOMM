package nnomm.ui

import kotlin.test.*
import nnomm.core.model.*

class PreReleaseUpdateLabelTest {
    @Test
    fun theLibraryAndThePanelOfferTheUpdateOfAModWithOnlyTestVersions() {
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
                // The filter brings the row into view; the list does not draw rows below the window.
                "page=library&q=pre-release&panel=mod:pre-only",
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
                assertContains(scene.controls(), "Select Pre-Release Only Mod")
                // The version in the row is a button that names the version it updates to.
                assertContains(scene.controls(), "0.2.0-beta.1")
                assertContains(scene.controls(), "Update to 0.2.0-beta.1")
            }
    }
}
