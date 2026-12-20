package nnomm.core

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import nnomm.core.agent.*
import nnomm.core.demo.Demo
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.store.*

class AgentBatchTest {
    private val home = Files.createTempDirectory("nnomm-batch-test-")
    private val game = home.resolve("game").createDirectories()
    private val plugins = game.resolve("BepInEx/plugins")
    private val payloads = RealModStore(home)
    private val persistence = RealPersistence(home)

    @AfterTest fun cleanup() = deleteTree(home)

    private fun dll(name: String, marker: Byte = 0): Path =
        home.resolve(name).also { file ->
            file.writeBytes(
                ByteArray(128).also {
                    it[0] = 77
                    it[1] = 90
                    it[60] = 64
                    it[64] = 80
                    it[65] = 69
                    it[127] = marker
                }
            )
        }

    private fun Path.request(on: Boolean = true) = AgentFile(toString(), digest(this), on)

    // Set NNOMM_TEST_CLIENT to the built launcher to include native stdin/stdout in this test.
    private fun cli(
        command: String,
        data: JsonObject = JsonObject(emptyMap()),
        ok: Boolean = true,
    ): JsonObject {
        val args = arrayOf(command, "--json", "--stdin")
        val launcher = System.getenv("NNOMM_TEST_CLIENT")
        val bytes = data.toString().encodeToByteArray()
        val out = java.io.ByteArrayOutputStream()
        val code =
            if (launcher == null) {
                agentCli(args, home, bytes.inputStream(), java.io.PrintStream(out))
            } else {
                val builder = ProcessBuilder(launcher, "agent", *args)
                builder.environment()["NNOMM_HOME"] = home.toString()
                val child = builder.start()
                child.outputStream.use { it.write(bytes) }
                child.inputStream.use { it.copyTo(out) }
                child.waitFor()
            }
        val result = Json.parseToJsonElement(out.toString(Charsets.UTF_8)).jsonObject
        assertEquals(ok, code == 0, "Request $command: ${result["error"]}")
        assertEquals(ok, result["ok"]?.jsonPrimitive?.boolean)
        return result
    }

    @Test
    fun cliDeploysAndChecksBatchWhileTheSameManagerStaysOpen() = fixture {
        val builds = (1..10).map { dll("Build $it.dll", it.toByte()).request() }
        AgentAccess(this, home).use { access ->
            access.start("test", setOf(Permission.READ, Permission.IMPORT, Permission.TOGGLE), 15)
            assertTrue("batch" in cli("help").getValue("commands").jsonObject)
            assertEquals(1, cli("status").getValue("profiles").jsonArray.size)
            val request = buildJsonObject { put("imports", Json.encodeToJsonElement(builds)) }
            val denied = JsonObject(request + ("profile" to JsonPrimitive("default")))
            cli("batch", denied, false)
            assertTrue(state.value.installed.isEmpty())
            val ids = cli("batch", request).getValue("imported").jsonArray
            assertEquals(10, ids.size)
            assertEquals(
                10,
                cli("inspect").getValue("mods").jsonArray.count {
                    it.jsonObject.getValue("on").jsonPrimitive.boolean
                },
            )
            assertTrue(gamePlan(state.value, "default").versions.isEmpty())
            builds.zip(ids).forEach { (file, id) ->
                val destination =
                    plugins.resolve(id.jsonPrimitive.content).resolve(Path.of(file.path).name)
                assertEquals(file.sha256, digest(destination))
            }
            access.stop()
            cli("status", ok = false)
        }
    }

    private fun fixture(
        catalog: List<CatalogMod> = emptyList(),
        downloader: Downloader = Demo.io().downloader,
        test: suspend AppStore.() -> Unit,
    ) = runBlocking {
        game.resolve("NuclearOption.exe").createFile()
        game.resolve("BepInEx/core").createDirectories().resolve("BepInEx.dll").writeText("loader")
        val folder = RealGameFolder(home, payloads, downloader, running = { false })
        val io =
            Demo.io()
                .copy(
                    modStore = payloads,
                    gameFolder = folder,
                    persistence = persistence,
                    settingsFile = persistence,
                    downloader = downloader,
                )
        val store =
            AppStore(
                AppState(
                    catalog = catalog,
                    game = folder.inspect(game.toString()),
                    profiles = listOf(Profile("default", "Default"), Profile("test", "Test")),
                    profileId = "test",
                ),
                io,
            )
        try {
            store.test()
        } finally {
            store.shutdown()
        }
    }

    @Test
    fun sameFilenameDifferentBuildsAreSeparateAndSwitchingDoesNotUninstall() = fixture {
        val first = dll("sample.dll", 1)
        val second = home.resolve("new").createDirectory().resolve(first.name)
        Files.move(first, second)
        dll("sample.dll", 2)
        val ids = agentBatch("test", AgentBatch(imports = listOf(first.request(), second.request(false)))) {}
        assertEquals(2, ids.distinct().size)
        val grant = Grant(null, setOf(Permission.SWITCH, Permission.UNINSTALL), Long.MAX_VALUE)
        suspend fun switchTo(id: String) {
            dispatch(this, grant, "switch", buildJsonObject { put("profile", id) }) {}
        }
        switchTo("default")
        assertEquals("default", state.value.profileId)
        assertFalse(plugins.resolve(ids.first()).exists())
        assertEquals(2, state.value.installed.size)
        switchTo("test")
        assertEquals(digest(first), digest(plugins.resolve(ids.first()).resolve(first.name)))
        dispatch(this, grant, "uninstall", buildJsonObject { put("id", ids.first()) }) {}
        assertFalse(plugins.resolve(ids.first()).exists())
        assertFalse(ids.first() in state.value.installed)
        assertFalse(state.value.deferredModChange)
        setSetting("showProfiles", JsonPrimitive(false))
        assertFailsWith<AgentError> { switchTo("test") }
    }

    @Test
    fun launchAndStopAreBoundToTheGameAndNeverQueuedForAnotherProfile() = fixture {
        val grant = Grant("test", setOf(Permission.LAUNCH, Permission.STOP), Long.MAX_VALUE)
        val args = buildJsonObject { put("profile", "test") }
        val original = state.value
        renameProfile("test", "Renamed")
        assertFailsWith<AgentBatchError> { agentLaunch(original) {} }
        assertFalse(io.launcher.running.value)
        dispatch(this, grant, "launch", args) {}
        assertTrue(io.launcher.running.value)
        kotlinx.coroutines.withTimeout(5000) { while (!state.value.gameRunning) kotlinx.coroutines.delay(10) }
        // A launcher without confirmed profile attribution needs all-profile permission.
        assertFailsWith<AgentError> { dispatch(this, grant, "stop-game", args) {} }
        assertTrue(io.launcher.running.value)
        dispatch(this, grant.copy(profileId = null), "stop-game", args) {}
        assertFalse(io.launcher.running.value)
    }

    @Test
    fun swapsLocalBuildsAndPersistsOnlyTheAuthorizedSwitches() = fixture {
        val old = dll("old.dll")
        val oldId = agentBatch("test", AgentBatch(imports = listOf(old.request()))) {}.single()
        val other = newProfile("Other", copyCurrent = true, activate = false)
        val empty = newProfile("Empty", copyCurrent = false, activate = false)
        assertEquals("test", state.value.profileId)
        val original = gamePlan(state.value, other).versions
        assertTrue(oldId in original)
        val first = dll("first.dll", 1)
        val second = dll("second.dll", 2)
        val installed =
            agentBatch(
                "test",
                AgentBatch(
                    imports = listOf(first.request(), second.request(false)),
                    disable = listOf(oldId),
                ),
            ) {}
        val saved = assertNotNull(persistence.load())
        assertEquals(original, gamePlan(saved, other).versions)
        assertTrue(gamePlan(saved, "default").versions.isEmpty())
        assertTrue(gamePlan(saved, empty).versions.isEmpty())
        assertEquals(setOf(installed.first()), gamePlan(saved).versions.keys)
        assertFalse(plugins.resolve(oldId).exists())
        assertEquals(digest(first), digest(plugins.resolve(installed.first()).resolve(first.name)))
        assertFalse(plugins.resolve(installed.last()).exists())
    }

    @Test
    fun preflightRejectsBadHashWrongProfileAndConflictingSwitches() = fixture {
        val good = dll("good.dll").request()
        val wrong = dll("other.dll", 1).request().copy(sha256 = good.sha256)
        assertFailsWith<AgentBatchError> {
            agentBatch("test", AgentBatch(imports = listOf(good, wrong))) {}
        }
        assertFailsWith<AgentBatchError> {
            agentBatch("default", AgentBatch(imports = listOf(good))) {}
        }
        assertFailsWith<AgentBatchError> {
            agentBatch("test", AgentBatch(enable = listOf("x"), disable = listOf("x"))) {}
        }
        assertTrue(state.value.installed.isEmpty())
        assertFalse(plugins.exists())
    }

    @Test
    fun revokedDuringPreparationLeavesNoProfileChangeAndRetryIsSafe() = fixture {
        val input = dll("test.dll")
        val hash = digest(input)
        val id = localModId(input, hash)
        val batch = AgentBatch(imports = listOf(input.request()))
        assertFailsWith<IllegalStateException> {
            agentBatch("test", batch) {
                check(!payloads.version(id, hash.take(12)).isDirectory()) { "Access ended." }
            }
        }
        assertTrue(state.value.installed.isEmpty())
        assertFalse(plugins.resolve(id).exists())
        assertEquals(listOf(id), agentBatch("test", batch) {})
    }

    @Test
    fun refusesStartingGameAndNeverDefersOrInstallsLoader() = fixture {
        val batch = AgentBatch(imports = listOf(dll("test.dll").request()))
        assertFailsWith<AgentBatchError> {
            checkAgentReady(state.value.copy(gameStarting = true), "test")
        }
        assertFailsWith<AgentBatchError> {
            checkAgentReady(state.value.copy(gameRunning = true), "test")
        }
        val loader = game.resolve("BepInEx/core/BepInEx.dll")
        loader.deleteExisting()
        assertFailsWith<AgentBatchError> { agentBatch("test", batch) {} }
        assertFalse(loader.exists())
        assertTrue(state.value.installed.isEmpty())
        assertFalse(state.value.deferredModChange)
    }

    @Test
    fun downloadingDoesNotChangeVersionsOrEnableMods() {
        val files = mapOf("1" to dll("one.dll", 1), "2" to dll("two.dll", 2))
        val mod =
            CatalogMod(
                "m",
                "M",
                versions = files.map { (version, file) -> ModVersion(version, hash = digest(file)) },
            )
        val downloader =
            object : Downloader {
                override suspend fun download(
                    mod: CatalogMod,
                    version: ModVersion,
                    progress: (Int) -> Unit,
                ) =
                    DownloadedFile(
                        files.getValue(version.version).toString(),
                        PayloadOrigin.REGISTRY_DOWNLOAD,
                        version.hash,
                    )
            }
        fixture(listOf(mod), downloader) {
            val one = AgentVersion("m", "1")
            val two = AgentVersion("m", "2")
            agentBatch("test", AgentBatch(installs = listOf(one))) {}
            assertTrue(gamePlan(state.value).versions.isEmpty())
            agentBatch("test", AgentBatch(enable = listOf("m"))) {}
            val other = newProfile("Other", copyCurrent = true, activate = false)
            agentBatch("test", AgentBatch(installs = listOf(two))) {}
            assertEquals("1", gamePlan(state.value).versions["m"])
            agentBatch("test", AgentBatch(versions = listOf(two))) {}
            assertEquals("1", gamePlan(state.value, other).versions["m"])
            assertEquals("2", gamePlan(state.value).versions["m"])
            assertEquals(digest(files.getValue("2")), digest(plugins.resolve("m/two.dll")))
        }
    }

    @Test
    fun preservesInterveningUiChanges() {
        val file = dll("sample.dll")
        val mod = CatalogMod("m", "M", versions = listOf(ModVersion("1", hash = digest(file))))
        lateinit var ui: AppStore
        val downloader =
            object : Downloader {
                override suspend fun download(
                    mod: CatalogMod,
                    version: ModVersion,
                    progress: (Int) -> Unit,
                ): DownloadedFile {
                    ui.renameProfile("test", "Changed while downloading")
                    return DownloadedFile(
                        file.toString(),
                        PayloadOrigin.REGISTRY_DOWNLOAD,
                        version.hash,
                    )
                }
            }
        fixture(listOf(mod), downloader) {
            ui = this
            val batch = AgentBatch(installs = listOf(AgentVersion("m", "1")), enable = listOf("m"))
            assertFailsWith<AgentBatchError> { agentBatch("test", batch) {} }
            assertEquals("Changed while downloading", state.value.profile().name)
            assertTrue(state.value.installed.isEmpty())
        }
    }

    @Test
    fun cannotReportSuccessForAnAlteredDeployment() = fixture {
        val file = dll("test.dll")
        val id = agentBatch("test", AgentBatch(imports = listOf(file.request()))) {}.single()
        plugins.resolve(id).resolve(file.name).writeText("modified")
        assertFailsWith<AgentBatchError> { agentBatch("test", AgentBatch(enable = listOf(id))) {} }
        assertEquals("modified", plugins.resolve(id).resolve(file.name).readText())
    }
}
