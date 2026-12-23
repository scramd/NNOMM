package nnomm.ui.shots

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import nnomm.ui.AppModel
import nnomm.ui.dialogs.registerDialogFactories
import nnomm.ui.shell.*

data class MockShot(
    val name: String,
    val address: String,
    val width: Int = 1328,
    val height: Int = 792,
    val seed: (AppModel) -> Unit = {},
    val initialState: (nnomm.core.model.AppState) -> nnomm.core.model.AppState = { it },
)

val mockShots =
    listOf(
        MockShot("01-browse", "page=browse", 1328, 792),
        MockShot("02-browse-search", "page=browse&q=hud&panel=mod:fuel-planner", 1328, 792),
        MockShot("03-browse-list-tags", "page=browse&view=list&tags=Map,Visual", 1328, 792),
        MockShot("04-library", "page=library", 1328, 792),
        MockShot(
            "05-library-bulk",
            "page=library&sel=minimap,delivery,spectator&panel=mod:harrier-kai&tab=needs",
            1328,
            792,
        ),
        MockShot(
            "06-library-updates",
            "page=library&lf=upd&dl=minimap&panel=mod:minimap&tab=new",
            1328,
            792,
        ),
        MockShot("08-settings-game", "page=settings&cat=game", 1328, 792),
        MockShot("10-settings-profile", "page=settings&scope=profile&pid=hardcore", 1328, 792),
        MockShot("11-settings-search", "page=settings&sq=update", 1328, 792),
        MockShot("12-palette", "page=library&overlay=palette&pq=map", 1328, 792),
        MockShot("13-import", "page=library&overlay=import", 1328, 792),
        MockShot("14-pack-update", "page=library&prof=friday&overlay=packupdate", 1328, 792),
        MockShot("15-troubleshoot", "page=library&trouble=1", 1328, 792),
        MockShot("16-first-start", "mock=first", 1328, 792),
        MockShot("17-drop", "page=library&overlay=drop", 1328, 792),
        MockShot("18-light-library", "page=library&theme=light&panel=mod:spectator", 1328, 792),
        MockShot("19-light-browse", "page=browse&theme=light", 1328, 792),
        MockShot("20-narrow-browse", "page=browse", 728, 720),
        MockShot("21-narrow-library", "page=library&panel=mod:minimap", 728, 720),
        MockShot("22-empty-library", "page=library&mock=empty", 1328, 792),
        MockShot("23-offline", "page=browse&mock=offline", 1328, 792),
        MockShot("24-new-profile", "page=library&overlay=newprofile", 1328, 792),
        MockShot("25-share", "page=library&overlay=share", 1328, 792),
        MockShot("26-settings-danger", "page=settings&cat=danger", 1328, 792),
        MockShot("27-settings-mods", "page=settings&cat=mods", 1328, 792),
        MockShot("28-import-add", "page=library&overlay=import&mode=add", 1328, 792),
        MockShot("30-local-mod", "page=library&lf=local&panel=mod:local-testhud", 1328, 792),
        MockShot("31-friday", "page=library&prof=friday&panel=mod:harrier-kai", 1328, 792),
        MockShot("32-settings-registry", "page=settings&cat=browse", 1328, 792),
        MockShot("36-browse-tags", "page=browse&tags=HUD,Map", 1328, 792),
        MockShot("37-browse-hide-tags", "page=browse&tags=HUD&hide=Map,Multiplayer", 1328, 792),
    )

val localFileShots = listOf("dark", "light").flatMap { theme ->
    listOf(1360, 760).map { width ->
        MockShot(
            "local-replace-$theme-$width",
            "page=library&lf=local&panel=mod:local-testhud&theme=$theme",
            width,
            860,
            initialState = {
                it.copy(
                    localChanges = listOf(
                        nnomm.core.model.LocalFileChange(java.io.File("TestHUD.dll"), "local-testhud")
                    )
                )
            },
        )
    }
}

val placementShot = MockShot(
    "local-apply",
    "page=library&lf=local&panel=mod:local-testhud",
    initialState = {
        it.copy(
            updatingGameFolder = true,
            localChanges = listOf(nnomm.core.model.LocalFileChange(java.io.File("Next.dll"))),
        )
    },
)

val agentShots = listOf("dark", "light").flatMap { theme ->
    listOf(1360, 760).flatMap { width ->
        listOf("draft", "active").map { stage ->
            MockShot("agent-$stage-$theme-$width", "page=settings&cat=agent&prof=friday&theme=$theme", width, 860,
                seed = { model ->
                    val permissions = nnomm.ui.settings.agentPresets.getValue("Test local mods")
                    val draft = model.ui.settings.agent
                    draft.profileId = "friday"
                    draft.select(permissions)
                    if (stage == "active") {
                        model.previewAgent(nnomm.core.agent.AgentStatus(
                            active = true,
                            profileId = draft.profileId,
                            permissions = permissions,
                            remainingSeconds = 1485,
                            activity = listOf("OK  status", "OK  help"),
                        ))
                    } else {
                        // Show the enabled state of the button in the non-interactive render.
                        model.isDemo = false
                    }
                })
        }
    }
}

val libraryShots = listOf("dark", "light").flatMap { theme ->
    listOf(1360, 760).flatMap { width ->
        listOf(
            "storage" to "overlay=storage",
            "graph" to "panel=mod:harrier-kai&tab=needs&overlay=graph",
            "conflict" to "panel=mod:spectator&tab=needs",
            "needs" to "panel=mod:blueprinter&tab=needs",
        ).map { (name, query) ->
            MockShot("library-$name-$theme-$width", "page=library&theme=$theme&$query", width, 860)
        }
    }
}

val followupShots = listOf("dark", "light").flatMap { theme ->
        listOf(1328, 728).flatMap { width ->
            val size = if (width == 1328) "wide" else "narrow"
            listOf(
                MockShot("followup-storage-$theme-$size", "page=settings&cat=storage&theme=$theme", width, if (width == 1328) 792 else 720),
                MockShot("followup-storage-unknown-$theme-$size", "page=settings&cat=storage&theme=$theme", width, if (width == 1328) 792 else 720,
                    initialState = { it.copy(storeUnusedMb = null) }),
                MockShot("closing-storage-failed-$theme-$size", "page=settings&cat=storage&theme=$theme", width, if (width == 1328) 792 else 720,
                    initialState = { it.copy(storeScanStatus = nnomm.core.model.LoadStatus.FAILED) }),
                MockShot("closing-danger-$theme-$size", "page=settings&cat=danger&theme=$theme", width, if (width == 1328) 792 else 720),
                MockShot("closing-confirm-$theme-$size", "page=settings&cat=danger&theme=$theme", width, if (width == 1328) 792 else 720,
                    seed = { it.ui.settings.confirmKey = "dzAll"; it.openOverlay("confirm") }),
                MockShot("followup-collision-$theme-$size", "page=library&panel=mod:minimap&theme=$theme", width, if (width == 1328) 792 else 720,
                    initialState = { it.copy(applyProblems = listOf("minimap", "delivery").associateWith {
                        "Two enabled mods use the same game folder name. Turn off one of them and Retry."
                    }) }),
            )
        }
    }

private fun nnomm.core.model.AppState.profilesHidden() =
    copy(
        profileId = "default",
        settings =
            settings.copy(
                general =
                    settings.general +
                        ("showProfiles" to kotlinx.serialization.json.JsonPrimitive(false))
            ),
    )

/** States of the basic-feature fixes: hidden profiles, profile menus, dialogs and toasts. */
val featureShots =
    listOf(
        MockShot(
            "feature-import-profiles-hidden",
            "page=library&overlay=import",
            initialState = { it.profilesHidden() },
        ),
        MockShot(
            "feature-library-no-updates",
            "page=library",
            initialState = { s ->
                s.copy(
                    installed =
                        s.installed.mapValues { (id, m) ->
                            val v = s.mod(id).installable?.version ?: return@mapValues m
                            m.copy(
                                versions = m.versions + v,
                                defaultVersion = v,
                                profiles = m.profiles.mapValues { it.value.copy(version = v) },
                            )
                        }
                )
            },
        ),
        MockShot(
            "feature-share-again",
            "page=library&overlay=share",
            initialState = { s ->
                s.copy(
                    profiles =
                        s.profiles.map {
                            if (it.id == "default")
                                it.copy(
                                    lastShare =
                                        nnomm.core.model.ShareInfo(
                                            "Squad night",
                                            "1.2",
                                            "Mako",
                                            "https://example.com/squad-night.nommpack",
                                        )
                                )
                            else it
                        }
                )
            },
        ),
        MockShot(
            "feature-registry-off",
            "page=settings&cat=browse",
            initialState = {
                it.copy(
                    settings =
                        it.settings.copy(
                            general =
                                it.settings.general +
                                    ("sources" to kotlinx.serialization.json.JsonPrimitive(nnomm.core.io.real.DEFAULT_REGISTRY)) +
                                    ("sourcesOff" to kotlinx.serialization.json.JsonPrimitive("https://example.com/squad-mods.json"))
                        )
                )
            },
        ),
    )

/** Rename in place, profile order, import into any profile, the update address, new and downloading mods. */
val editShots =
    listOf("dark", "light").flatMap { theme ->
        listOf(
            MockShot(
                "edit-$theme-rename",
                "page=library&theme=$theme",
                initialState = { s ->
                    s.copy(profiles = s.profiles.map { if (it.id == s.profiles.last().id) it.copy(name = "Weekend squad with the long campaign mods") else it })
                },
                seed = { it.ui.renamingProfile = it.store.state.value.profiles.last().id },
            ),
            MockShot("edit-$theme-import-add", "page=library&overlay=import&mode=add&theme=$theme"),
            MockShot("edit-$theme-narrow-import-add", "page=library&overlay=import&mode=add&theme=$theme", 728, 720),
            MockShot("edit-$theme-pack-address", "page=library&overlay=packaddress&theme=$theme"),
            MockShot("edit-$theme-pack-address-change", "page=library&prof=friday&overlay=packaddress&theme=$theme"),
            MockShot(
                "edit-$theme-library-new",
                "page=library&theme=$theme",
                initialState = { s ->
                    val waiting = s.catalog.filter { it.id !in s.installed && it.installable != null }.take(2)
                    s.copy(
                        downloads =
                            waiting.mapIndexed { i, m ->
                                nnomm.core.model.Download(m.id, nnomm.core.model.DownloadKind.INSTALL, s.profileId, m.installable!!.version, percent = if (i == 0) 40 else 0)
                            }
                    )
                },
                seed = {
                    it.ui.library.fresh = setOf(it.store.state.value.installed.keys.sorted().first())
                },
            ),
            MockShot(
                "edit-$theme-narrow-library-new",
                "page=library&theme=$theme",
                728,
                720,
                initialState = { s ->
                    val waiting = s.catalog.filter { it.id !in s.installed && it.installable != null }.take(2)
                    s.copy(
                        downloads =
                            waiting.mapIndexed { i, m ->
                                nnomm.core.model.Download(m.id, nnomm.core.model.DownloadKind.INSTALL, s.profileId, m.installable!!.version, percent = if (i == 0) 40 else 0)
                            }
                    )
                },
                seed = {
                    it.ui.library.fresh = setOf(it.store.state.value.installed.keys.sorted().first())
                },
            ),
        )
    }

/** The Readme tab is not in the mock; these pictures show it with the demo readme. */
val readmeShots =
    listOf("dark", "light").flatMap { theme ->
        listOf(
            MockShot("readme-$theme-wide", "page=library&panel=mod:minimap&tab=readme&theme=$theme"),
            MockShot(
                "readme-$theme-narrow",
                "page=library&panel=mod:minimap&tab=readme&theme=$theme",
                728,
                720,
            ),
            // Tall enough to show the whole demo readme: tables, code and a closed section.
            MockShot(
                "readme-$theme-tall",
                "page=library&panel=mod:minimap&tab=readme&theme=$theme",
                728,
                1500,
            ),
        )
    }

fun MockShot.spec() =
    ShotSpec(name, !address.contains("theme=light"), width, height) {
        val model = remember {
            AppModel(mockStore(address, initialState), ShotPlatform).also {
                nnomm.ui.settings.registerSettingsOverlays(it)
                it.registerDialogFactories()
                applyMockAddress(it, address)
                seed(it)
                if (address.contains("mock=first")) it.openOverlay("first")
                if (address.contains("trouble=1")) it.openOverlay("trouble")
            }
        }
        DisposableEffect(model) { onDispose { model.close() } }
        Box(Modifier.fillMaxSize()) {
            WindowShell { AppShell(model) }
            AppLayers(model)
        }
    }
