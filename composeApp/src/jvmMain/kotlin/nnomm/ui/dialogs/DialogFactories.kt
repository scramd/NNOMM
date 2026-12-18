package nnomm.ui.dialogs

import nnomm.ui.AppModel
import nnomm.ui.palette.CommandPalette

/** Shared registration for the native window and deterministic mock-address renders. */
fun AppModel.registerDialogFactories() {
    overlayFactories["storage"] = ::LibraryStorage
    overlayFactories["graph"] = { nnomm.ui.panel.DependencyGraph(requireNotNull(it.ui.panel).modId) }
    overlayFactories["palette"] = ::CommandPalette
    overlayFactories["import"] = ::ImportDialog
    overlayFactories["packupdate"] = ::PackUpdateDialog
    overlayFactories["newprofile"] = ::NewProfileDialog
    overlayFactories["rename"] = ::RenameDialog
    overlayFactories["share"] = ::ShareDialog
    overlayFactories["packaddress"] = ::PackAddressDialog
    overlayFactories["trouble"] = ::TroubleDialog
    overlayFactories["first"] = ::FirstStart
}
