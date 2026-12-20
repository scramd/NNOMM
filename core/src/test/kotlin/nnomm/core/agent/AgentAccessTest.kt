package nnomm.core.agent

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import nnomm.core.agent.Permission.*
import nnomm.core.demo.Demo
import nnomm.core.store.AppStore

class AgentAccessTest {
    private val home = Files.createTempDirectory("nnomm-access-test")
    private val store = AppStore(Demo.state(), Demo.io())
    private val time = AtomicLong(System.currentTimeMillis())
    private val access = AgentAccess(store, home, time::get)

    @AfterTest
    fun cleanup() {
        access.close()
        store.close()
        home.toFile().deleteRecursively()
    }

    private fun call(command: String, data: String = "{}", ok: Boolean = true): JsonObject {
        val out = ByteArrayOutputStream()
        val rc =
            agentCli(
                arrayOf(command, "--json", "--stdin"),
                home,
                data.byteInputStream(),
                PrintStream(out),
            )
        val response = Json.parseToJsonElement(out.toString(Charsets.UTF_8)).jsonObject
        assertEquals(ok, rc == 0, "Command: $command, ${response["error"]}")
        assertEquals(ok, response["ok"]?.jsonPrimitive?.boolean)
        return response
    }

    @Test
    fun sessionIsWindowOwnedAndExpires() = runBlocking {
        call("status", ok = false)
        access.start("friday", setOf(READ), 1)
        val instructions = access.status.value.instructions
        assertTrue("agent help --json" in instructions && "agent status --json" in instructions)
        assertFalse("friday" in instructions || ".agent-session" in instructions)
        assertEquals(1, call("status").getValue("profiles").jsonArray.size)
        assertFalse("batch" in call("help").getValue("commands").jsonObject)
        call("inspect")
        call("inspect", """{"profile":"default"}""", false)
        call("settings", ok = false)
        assertTrue(access.status.value.activity.first().contains("Denied"))
        time.addAndGet(61_000L)
        call("inspect", ok = false)
        withTimeout(5000) { access.status.first { !it.active } }
        access.start(null, setOf(READ), 15)
        access.close()
        call("status", ok = false)
        assertFailsWith<IllegalStateException> { access.start(null, setOf(READ), 1) }
        Unit
    }

    @Test
    fun independentProfilePermissions() = runBlocking {
        for (global in listOf(CREATE, UNINSTALL)) {
            assertFailsWith<IllegalArgumentException> { access.start("friday", setOf(global), 30) }
        }
        access.start(null, setOf(CREATE), 30)
        val id =
            call("create", """{"name":"Private test"}""").getValue("profile").jsonPrimitive.content
        val args = """{"profile":"$id"}"""
        assertEquals("default", store.state.value.profileId)
        assertTrue(store.state.value.installed.values.none { it.profiles[id]?.on == true })
        call("switch", args, false)
        call("delete", args, false)
        access.stop()
        call("status", ok = false)
        access.start(id, setOf(RENAME, DELETE), 30)
        call("rename", """{"name":"Renamed"}""")
        assertEquals("Renamed", store.state.value.profile(id).name)
        call("delete", """{"profile":"friday"}""", false)
        call("delete", args)
        assertFalse(access.status.value.active)
        assertTrue(access.status.value.activity.first().contains("delete"))
        assertEquals("default", store.state.value.profileId)
        assertFalse(store.state.value.profiles.any { it.id == id })
        access.stop()
        access.start(null, setOf(DELETE), 30)
        call("delete", """{"profile":"default"}""", false)
        store.useProfile("friday")
        call("delete", """{"profile":"friday"}""", false)
        Unit
    }

    @Test
    fun settingsCannotTriggerAutomaticUpdates() = runBlocking {
        access.start(null, setOf(WRITE_SETTINGS), 30)
        call("set", """{"key":"checkUpdates","value":"Every hour while NNOMM is open"}""", false)
        call("set", """{"key":"prerelease","value":true}""", false)
        call("set", """{"key":"theme","value":"Light"}""")
        assertEquals(JsonPrimitive("Light"), store.state.value.settings.general["theme"])
    }

    @Test
    fun combinedRequestsCheckEveryGrantAndNeverFallBackToGlobalSettings() = runBlocking {
        val before = store.state.value
        access.start("default", setOf(IMPORT, READ_SETTINGS, WRITE_SETTINGS), 30)
        val requests =
            listOf(
                """{"imports":[{"path":"file.dll","sha256":"bad","on":true}]}""",
                """{"versions":[{"id":"a","version":"2"}]}""",
                """{"installs":[{"id":"a","version":"2"}]}""",
                """{"enable":["a"]}""",
            )
        for (request in requests) {
            assertTrue(
                call("batch", request, false)["error"]!!
                    .jsonPrimitive
                    .content
                    .startsWith("Permission required")
            )
        }
        call("uninstall", """{"id":"a"}""", false)
        call("launch", ok = false)
        call("stop-game", ok = false)
        call("set", """{"key":"showProfiles","value":false}""", false)
        call("set", """{"key":"gamePath","value":"forbidden"}""", false)
        call("set", """{"key":"console","profile":"friday","value":true}""", false)
        call("set", """{"key":"console","value":"true"}""", false)
        call("set", """{"key":"console","value":true}""")
        assertTrue(store.state.value.settings.bool("console", "default"))
        assertEquals(before.settings.general, store.state.value.settings.general)
        assertEquals(before.installed, store.state.value.installed)
        assertFalse("gamePath" in call("settings").getValue("settings").jsonObject)
    }
}
