@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package nnomm.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import nnomm.core.model.AppState
import nnomm.core.store.AppStore
import nnomm.ui.dialogs.registerDialogFactories
import nnomm.ui.kit.FocusMode
import nnomm.ui.kit.LocalFocusMode
import nnomm.ui.kit.windowInputMode
import nnomm.ui.settings.registerSettingsOverlays
import nnomm.ui.shell.*
import nnomm.ui.shots.*
import nnomm.ui.theme.NnommTheme

/** A model with the demo's data and no window, for rules that need no layout. */
internal fun withModel(address: String = "", block: (AppModel) -> Unit) {
    AppModel(mockStore(address), ShotPlatform).also { it.registerDialogFactories() }.use(block)
}

/**
 * The real shell with the demo's data, drawn without a window. Tests find a control by the text or
 * the accessible name that a player gets, and then use the pointer or the keyboard on it.
 */
internal class DialogScene(
    address: String,
    initialState: (AppState) -> AppState = { it },
    width: Int = 1328,
    height: Int = 792,
) : AutoCloseable {
    val store: AppStore = mockStore(address, initialState)
    val model =
        AppModel(store, ShotPlatform).also {
            registerSettingsOverlays(it)
            it.registerDialogFactories()
            applyMockAddress(it, address)
        }
    private var time = 0L
    private val scene: ImageComposeScene = swing {
        ImageComposeScene(width, height, Density(1f)) {
            NnommTheme(dark = true, reduceMotion = true) {
                // As in Main.kt: a key press or a click sets how focus shows and moves.
                val focusMode = remember { FocusMode() }
                CompositionLocalProvider(LocalFocusMode provides focusMode) {
                    Box(Modifier.fillMaxSize().windowInputMode(focusMode)) {
                        WindowShell { AppShell(model) }
                        AppLayers(model)
                    }
                }
            }
        }
    }
    /** The window's own content. Menus and tooltips are popups with an owner of their own. */
    private val window: SemanticsOwner

    init {
        settle()
        window = swing { scene.semanticsOwners.first() }
    }

    /** Draws enough frames for a change to show and for the focus requests that follow it. */
    fun settle() = repeat(3) {
        swing {
            time += 100_000_000L
            scene.render(time).close()
        }
    }

    // What the player sees

    /** The names of everything the player can click now. An open menu covers the window. */
    fun controls(): List<String> = swing { targets().flatMap { it.names() } }

    /** The entries of the open menu, or an empty list. */
    fun menu(): List<String> = swing { menuTargets().mapNotNull { it.names().firstOrNull() } }

    /** The text in the text field that has the focus, or null when no text field has it. */
    fun focusedText(): String? = swing {
        focusedField()?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    }

    /** The names of the control that has the focus, or an empty list. */
    fun focusedControl(): List<String> = swing {
        clickable(window)
            .lastOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true }
            ?.names()
            .orEmpty()
    }

    /** The names of the check boxes and switches that are on. */
    fun checked(): Set<String> = swing {
        tree(window.rootSemanticsNode)
            .filter { it.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On }
            .flatMap { it.names() }
            .toSet()
    }

    fun toasts(): List<String> = store.state.value.toasts.map { it.text }

    /**
     * The centre of the control named [name]. Of several, [pick] chooses one; the default is the one
     * drawn last, which lies on top.
     */
    fun find(name: String, pick: (List<Offset>) -> Offset = { it.last() }): Offset = swing {
        val found = targets().filter { name in it.names() }.map { it.boundsInRoot.center }
        check(found.isNotEmpty()) { "No control \"$name\". The controls are ${targets().map { it.names() }}" }
        pick(found)
    }

    // What the player does

    /**
     * Sends a key in the order of Main.kt: first the window's preview (a repeated character, the
     * command search, Ctrl Enter), then the focused control, then the shortcuts.
     */
    fun press(key: Key, ctrl: Boolean = false, settleAfter: Boolean = true): Boolean {
        val handled = swing {
            fun dispatch(type: KeyEventType): Boolean {
                val event = KeyEvent(key, type, isCtrlPressed = ctrl)
                return model.suppressHandledCharacter(event) ||
                    (model.ui.overlayKind == "palette" && model.shortcut(event)) ||
                    (ctrl && key == Key.Enter && model.shortcut(event)) ||
                    scene.sendKeyEvent(event) ||
                    model.shortcut(event)
            }
            val used = dispatch(KeyEventType.KeyDown)
            dispatch(KeyEventType.KeyUp)
            used
        }
        if (settleAfter) settle()
        return handled
    }

    /** Replaces the text of the focused text field, as an input method does. */
    fun type(text: String) {
        val accepted = swing {
            val field = checkNotNull(focusedField()) { "No text field has the focus" }
            field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(text))
        }
        check(accepted == true) { "The text field did not accept \"$text\"" }
        settle()
    }

    fun hover(name: String) = moveTo(find(name))

    fun click(name: String, pick: (List<Offset>) -> Offset = { it.last() }) = clickAt(find(name, pick))

    /** Clicks a text that is not a control. */
    fun clickText(text: String) = clickAt(swing {
        tree(window.rootSemanticsNode).last { text in it.names() }.boundsInRoot.center
    })

    fun rightClick(name: String) = clickAt(find(name), PointerButton.Secondary)

    /** Both clicks go in without a frame between them: the double-click limit runs on real time. */
    fun doubleClick(name: String) {
        val at = find(name)
        moveTo(at)
        repeat(2) {
            send(PointerEventType.Press, at, PointerButton.Primary)
            send(PointerEventType.Release, at, PointerButton.Primary)
        }
        settle()
    }

    /** Presses at [from], moves in steps to [to] with the button down, and lets go. */
    fun drag(from: Offset, to: Offset) {
        moveTo(from)
        send(PointerEventType.Press, from, PointerButton.Primary)
        settle()
        for (i in 1..10) {
            send(PointerEventType.Move, from + (to - from) * (i / 10f), PointerButton.Primary)
            settle()
        }
        send(PointerEventType.Release, to, PointerButton.Primary)
        settle()
    }

    override fun close() {
        swing { scene.close() }
        model.close()
    }

    private fun clickAt(at: Offset, button: PointerButton = PointerButton.Primary) {
        moveTo(at)
        send(PointerEventType.Press, at, button)
        settle()
        send(PointerEventType.Release, at, button)
        settle()
    }

    private fun moveTo(at: Offset) {
        swing { scene.sendPointerEvent(PointerEventType.Move, at) }
        settle()
    }

    private fun send(type: PointerEventType, at: Offset, button: PointerButton) = swing {
        val down = type != PointerEventType.Release
        scene.sendPointerEvent(
            type,
            at,
            buttons =
                PointerButtons(
                    isPrimaryPressed = down && button == PointerButton.Primary,
                    isSecondaryPressed = down && button == PointerButton.Secondary,
                ),
            button = button.takeIf { type != PointerEventType.Move },
        )
    }

    // The functions below run on Swing's thread, where Compose changes the tree.

    private fun tree(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap { tree(it) }

    private fun SemanticsNode.names(): List<String> =
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
            config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun clickable(owner: SemanticsOwner) =
        tree(owner.rootSemanticsNode).filter {
            it.config.getOrNull(SemanticsActions.OnClick) != null && !it.boundsInRoot.isEmpty
        }

    private fun menuTargets() = scene.semanticsOwners.filter { it !== window }.flatMap { clickable(it) }

    private fun targets() = menuTargets().ifEmpty { clickable(window) }

    private fun focusedField(): SemanticsNode? =
        scene.semanticsOwners
            .flatMap { tree(it.rootSemanticsNode) }
            .lastOrNull {
                it.config.getOrNull(SemanticsProperties.Focused) == true &&
                    it.config.getOrNull(SemanticsActions.SetText) != null
            }

    private fun <T> swing(block: () -> T): T {
        var result: Result<T>? = null
        javax.swing.SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
