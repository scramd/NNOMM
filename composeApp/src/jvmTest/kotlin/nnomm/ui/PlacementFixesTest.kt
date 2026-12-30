package nnomm.ui

import java.util.concurrent.Executors
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import nnomm.core.demo.Demo
import nnomm.core.io.GameFolder
import nnomm.core.io.GamePlan
import nnomm.core.model.ActionKind
import nnomm.core.rules.isOn
import nnomm.core.rules.problemFixes
import nnomm.core.rules.problems
import nnomm.core.store.AppStore

class PlacementFixesTest {
    private val collision =
        listOf("minimap", "delivery").associateWith {
            "Two enabled mods use the same game folder name. Turn off one of them and Retry."
        }

    @Test
    fun eachCollisionBadgeOffersOnlyItsOwnTurnOff() {
        val state = Demo.state().copy(applyProblems = collision)
        collision.keys.forEach { id ->
            val problem = problems(state, id).single { it.key == "placement" }
            val fixes = problemFixes(state, id, problem)
            assertEquals(listOf(ActionKind.RETRYAPPLY, ActionKind.TURNOFF), fixes.map { it.action.kind })
            assertEquals(id, fixes.last().action.id)
            assertEquals("Turn off ${state.mod(id).name}", fixes.last().label)
        }
    }

    @Test
    fun playCollisionDoesNotOfferBulkTurnOff() = playWith(collision) { store ->
        assertTrue(store.state.value.toasts.none { it.action == "Turn off" })
        collision.keys.forEach { assertTrue(isOn(store.state.value, it), it) }
    }

    @Test
    fun bulkTurnOffLeavesCollidingModsForThePlayerToChoose() =
        playWith(collision + ("better-flares" to "The file is open in another program.")) { store ->
            store.runToast(store.state.value.toasts.single { it.action == "Turn off" }.id)
            assertFalse(isOn(store.state.value, "better-flares"))
            collision.keys.forEach { assertTrue(isOn(store.state.value, it), it) }
        }

    /** Presses Play while the game folder refuses [failures], and checks after Play gave up. */
    private fun playWith(failures: Map<String, String>, check: (AppStore) -> Unit) {
        // Play shows all its messages in one step on this one thread. So a task that is queued
        // after the first message runs when no other message can follow.
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { thread ->
            runBlocking {
                val io = Demo.io()
                val folder =
                    object : GameFolder by io.gameFolder {
                        override val applySucceeded = false
                        override val applyProblems = MutableStateFlow(failures)

                        override suspend fun apply(plan: GamePlan) {
                            error("Placement refused")
                        }
                    }
                val store = AppStore(Demo.state(), io.copy(gameFolder = folder), CoroutineScope(thread))
                try {
                    store.play()
                    withTimeout(5000) { store.state.first { s -> s.toasts.any { it.action == "Retry" } } }
                    withContext(thread) {}
                    check(store)
                } finally {
                    store.shutdown()
                }
            }
        }
    }
}
