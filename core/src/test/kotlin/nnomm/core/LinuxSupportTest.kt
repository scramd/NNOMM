package nnomm.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import nnomm.core.io.DownloadedFile
import nnomm.core.io.Downloader
import nnomm.core.io.real.*
import nnomm.core.model.*

class LinuxSupportTest {
    private val sampleRunBepInEx =
        """
        #!/bin/sh
        # BepInEx start script
        executable_name=""
        enabled="1"
        target_assembly="BepInEx/core/BepInEx.Preloader.dll"
        echo "running"
        """
            .trimIndent() + "\n"

    private fun fakeLinuxBepInExZip(target: Path): Path {
        ZipOutputStream(Files.newOutputStream(target)).use { zip ->
            fun entry(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            entry(".doorstop_version", "4.0.0".toByteArray())
            entry("libdoorstop.so", byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            entry("run_bepinex.sh", sampleRunBepInEx.toByteArray(RunBepInExScript.charset))
            entry("BepInEx/core/BepInEx.dll", "5.4.23.4".toByteArray(Charsets.UTF_16LE))
        }
        return target
    }

    @Test
    fun detectGameExecutableHandlesWindowsNativeLinuxAndBoth() {
        val dir = Files.createTempDirectory("nnomm-detect-")
        try {
            assertNull(detectGameExecutable(dir))

            val linuxOnly = dir.resolve("linux").createDirectories()
            linuxOnly.resolve("NuclearOption.x86_64").writeText("")
            assertEquals(
                "NuclearOption.x86_64" to GamePlatform.LINUX_NATIVE,
                detectGameExecutable(linuxOnly),
            )

            val winOnly = dir.resolve("win").createDirectories()
            winOnly.resolve("NuclearOption.exe").writeText("")
            assertEquals(
                "NuclearOption.exe" to GamePlatform.WINDOWS,
                detectGameExecutable(winOnly),
            )

            val both = dir.resolve("both").createDirectories()
            val winExe = both.resolve("NuclearOption.exe").also { it.writeText("") }
            val linuxExe = both.resolve("NuclearOption.x86_64").also { it.writeText("") }
            Files.setLastModifiedTime(winExe, FileTime.fromMillis(1_000L))
            Files.setLastModifiedTime(linuxExe, FileTime.fromMillis(2_000L))
            assertEquals(
                "NuclearOption.x86_64" to GamePlatform.LINUX_NATIVE,
                detectGameExecutable(both, osName = "Windows 11"),
            )
            Files.setLastModifiedTime(winExe, FileTime.fromMillis(3_000L))
            assertEquals(
                "NuclearOption.exe" to GamePlatform.WINDOWS,
                detectGameExecutable(both, osName = "Linux"),
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun findGameFolderDiscoversNativeLinuxAndSecondarySteamLibrary() = runBlocking {
        val dir = Files.createTempDirectory("nnomm-steam-linux-")
        try {
            val steamRoot = dir.resolve("steam").createDirectories()
            val extraLib = dir.resolve("extra-lib").createDirectories()
            val gameDir = extraLib.resolve("steamapps/common/Nuclear Option").createDirectories()
            gameDir.resolve("NuclearOption.x86_64").writeText("")

            steamRoot.resolve("steamapps").createDirectories()
            steamRoot
                .resolve("steamapps/libraryfolders.vdf")
                .writeText(
                    """
                    "libraryfolders"
                    {
                        "0" { "path" "${steamRoot.toString().replace("\\", "\\\\")}" }
                        "1" { "path" "${extraLib.toString().replace("\\", "\\\\")}" }
                    }
                    """
                        .trimIndent()
                )

            val found =
                findGameFolder(
                    SettingsValues(),
                    osName = "Linux",
                    linuxSteamRoots = listOf(steamRoot),
                )
            assertEquals(gameDir.toString(), found)

            val customDir = dir.resolve("custom").createDirectories()
            customDir.resolve("NuclearOption.x86_64").writeText("")
            val explicit =
                findGameFolder(
                    SettingsValues(general = mapOf("gamePath" to JsonPrimitive(customDir.toString()))),
                    osName = "Linux",
                    linuxSteamRoots = listOf(steamRoot),
                )
            assertEquals(customDir.toString(), explicit)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun isGameExecutableNameMatchesNativeLinuxBinary() {
        assertTrue(isGameExecutableName("NuclearOption.exe"))
        assertTrue(isGameExecutableName("nuclearoption.exe"))
        assertTrue(isGameExecutableName("NuclearOption.x86_64"))
        assertTrue(isGameExecutableName("NuclearOption"))
        assertFalse(isGameExecutableName("NuclearOption.x86_64.bak"))
        assertFalse(isGameExecutableName("bash"))
    }

    @Test
    fun runBepInExScriptEditsEnabledAndPreservesOtherLines() {
        val doc = RunBepInExScript.read(sampleRunBepInEx.toByteArray(RunBepInExScript.charset))
        assertTrue(doc.healthy)
        assertFalse(doc.explicitlyDisabled)

        val disabledBytes = doc.setEnabled(false)
        val disabledText = String(disabledBytes, RunBepInExScript.charset)
        assertTrue(disabledText.contains("enabled=\"0\""))
        assertTrue(disabledText.contains("target_assembly=\"BepInEx/core/BepInEx.Preloader.dll\""))
        assertTrue(disabledText.contains("echo \"running\""))

        val disabledDoc = RunBepInExScript.read(disabledBytes)
        assertTrue(disabledDoc.healthy)
        assertTrue(disabledDoc.explicitlyDisabled)

        val reenabledBytes = disabledDoc.setEnabled(true)
        assertContentEquals(sampleRunBepInEx.toByteArray(RunBepInExScript.charset), reenabledBytes)

        val brokenDoc =
            RunBepInExScript.read("#!/bin/sh\necho broken\n".toByteArray(RunBepInExScript.charset))
        assertFalse(brokenDoc.healthy)
    }

    @Test
    fun nativeLinuxLoaderInstallRepairRemoveAndVanillaLaunch() = runBlocking {
        val root = Files.createTempDirectory("nnomm-linux-loader-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val home = root.resolve("home").createDirectories()
            val game = root.resolve("game").createDirectories()
            game.resolve("NuclearOption.x86_64").writeText("")
            game.resolve("NuclearOption_Data").createDirectories()
            game
                .resolve("NuclearOption_Data/globalgamemanagers")
                .writeText("bundleVersion=0.35.1\u0000")

            val loaderZip = fakeLinuxBepInExZip(root.resolve("bepinex-linux.zip"))
            var requestedUrl: String? = null
            var requestedHash: String? = null
            val downloader =
                object : Downloader {
                    override suspend fun download(
                        mod: CatalogMod,
                        version: ModVersion,
                        progress: (Int) -> Unit,
                    ): DownloadedFile {
                        requestedUrl = version.downloadUrl
                        requestedHash = version.hash
                        val copy = Files.createTempFile(root, "dl-", ".zip")
                        Files.copy(loaderZip, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        return DownloadedFile(copy.toString()) { Files.deleteIfExists(copy) }
                    }
                }
            val store = RealModStore(home, home.resolve("mods").toString()) { emptyList() }
            val notices = mutableListOf<String>()
            val folder =
                RealGameFolder(
                    home,
                    store,
                    downloader,
                    { emptyList() },
                    { false },
                    { notices += it },
                )

            val before = folder.inspect(game.toString())
            assertFalse(before.folderMissing)
            assertEquals(GamePlatform.LINUX_NATIVE, before.platform)
            assertEquals("0.35.1", before.version)
            assertFalse(before.loaderPresent)

            folder.installLoader(game.toString())
            assertEquals(BEPINEX_LINUX_X64_URL, requestedUrl)
            assertEquals(BEPINEX_LINUX_X64_SHA256, requestedHash)
            assertTrue(game.resolve("libdoorstop.so").isRegularFile())
            assertTrue(game.resolve("run_bepinex.sh").isRegularFile())
            assertTrue(game.resolve("BepInEx/core/BepInEx.dll").isRegularFile())
            if (Files.getFileAttributeView(game.resolve("run_bepinex.sh"), PosixFileAttributeView::class.java) != null) {
                val perms = Files.getPosixFilePermissions(game.resolve("run_bepinex.sh"))
                assertTrue(PosixFilePermission.OWNER_EXECUTE in perms)
            }

            val afterInstall = folder.inspect(game.toString())
            assertTrue(afterInstall.loaderPresent)
            assertEquals("5.4.23.4", afterInstall.loaderVersion)
            assertEquals(GamePlatform.LINUX_NATIVE, afterInstall.platform)
            assertTrue(afterInstall.loaderComplete)

            // Repair restores a deleted run_bepinex.sh.
            val scriptPath = game.resolve("run_bepinex.sh")
            Files.delete(scriptPath)
            assertFalse(scriptPath.exists())
            folder.repairLoader(game.toString())
            assertTrue(scriptPath.isRegularFile())
            assertFalse(RunBepInExScript.read(scriptPath.readBytes()).explicitlyDisabled)

            // Vanilla launch disables run_bepinex.sh during run and restores original bytes after.
            val originalScript = scriptPath.readBytes()
            var seenDisabled = false
            val launcher =
                RealGameLauncher(
                    home,
                    scope,
                    fakeCommand =
                        if (System.getProperty("os.name").startsWith("Windows", true))
                            listOf("cmd.exe", "/c", "exit", "0")
                        else listOf("/bin/sh", "-c", "exit 0"),
                    detect = { false },
                    writeDoorstop = { path, bytes ->
                        if (String(bytes, RunBepInExScript.charset).contains("enabled=\"0\""))
                            seenDisabled = true
                        Files.write(path, bytes)
                    },
                )
            launcher.start(AppState(game = afterInstall), withoutMods = true)
            // Wait for background watcher to finish and restore.
            val deadline = System.currentTimeMillis() + 5_000
            while (launcher.running.value && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            // Wait briefly for restore to complete after running flips false.
            val restoreDeadline = System.currentTimeMillis() + 5_000
            while (
                !scriptPath.readBytes().contentEquals(originalScript) &&
                    System.currentTimeMillis() < restoreDeadline
            ) {
                Thread.sleep(50)
            }
            assertTrue(seenDisabled, "Expected run_bepinex.sh to be disabled for vanilla launch")
            assertContentEquals(originalScript, scriptPath.readBytes())

            // Clean removal removes Linux loader files.
            val removed = folder.removeLoader(game.toString())
            assertTrue(removed.removed > 0)
            assertFalse(game.resolve("libdoorstop.so").exists())
            assertFalse(game.resolve("run_bepinex.sh").exists())
            assertFalse(game.resolve("BepInEx/core/BepInEx.dll").exists())

            // Repair re-enables an unowned (adopted) Linux BepInEx install whose run_bepinex.sh is disabled.
            val adoptedGame = root.resolve("adopted-game").createDirectories()
            adoptedGame.resolve("NuclearOption.x86_64").writeText("")
            adoptedGame.resolve("BepInEx/core").createDirectories()
            adoptedGame
                .resolve("BepInEx/core/BepInEx.dll")
                .writeBytes("5.4.23.4".toByteArray(Charsets.UTF_16LE))
            adoptedGame
                .resolve("run_bepinex.sh")
                .writeBytes(
                    RunBepInExScript.read(sampleRunBepInEx.toByteArray(RunBepInExScript.charset))
                        .setEnabled(false)
                )
            folder.repairLoader(adoptedGame.toString())
            assertFalse(
                RunBepInExScript.read(adoptedGame.resolve("run_bepinex.sh").readBytes())
                    .explicitlyDisabled
            )

            // Switching a game folder from Windows/Proton BepInEx to native Linux marks the loader
            // incomplete until native Linux bootstrap files (libdoorstop.so, run_bepinex.sh) exist.
            val switchedGame = root.resolve("switched-game").createDirectories()
            switchedGame.resolve("NuclearOption.x86_64").writeText("")
            switchedGame.resolve("BepInEx/core").createDirectories()
            switchedGame
                .resolve("BepInEx/core/BepInEx.dll")
                .writeBytes("5.4.23.4".toByteArray(Charsets.UTF_16LE))
            switchedGame.resolve("winhttp.dll").writeText("old proton proxy")
            switchedGame.resolve("doorstop_config.ini").writeText("[General]\nenabled=true\n")
            val switchedInfo = folder.inspect(switchedGame.toString())
            assertEquals(GamePlatform.LINUX_NATIVE, switchedInfo.platform)
            assertTrue(switchedInfo.loaderPresent)
            assertFalse(switchedInfo.loaderComplete)
            assertTrue(switchedInfo.loaderResumeAllowed)
            folder.installLoader(switchedGame.toString())
            assertTrue(switchedGame.resolve("libdoorstop.so").isRegularFile())
            assertTrue(switchedGame.resolve("run_bepinex.sh").isRegularFile())
            assertTrue(folder.inspect(switchedGame.toString()).loaderComplete)
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }
}
