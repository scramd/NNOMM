package nnomm.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import nnomm.core.io.real.RealGameLauncher
import nnomm.core.io.real.gameProcessRunning
import nnomm.core.model.AppState

/** Report readiness and stay alive until the test closes its end of the connection. */
private object FakeGameChild {
    @JvmStatic
    fun main(args: Array<String>) {
        Socket(InetAddress.getLoopbackAddress(), args.first().toInt()).use { socket ->
            DataOutputStream(socket.getOutputStream()).writeLong(ProcessHandle.current().pid())
            socket.getInputStream().read()
        }
    }
}

internal suspend fun withFakeGame(test: suspend FakeGame.() -> Unit) {
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        val game = FakeGame(server)
        try {
            game.test()
        } finally {
            game.scope.coroutineContext.job.cancelAndJoin()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class FakeGame(private val server: ServerSocket) {
    private val dispatcher = UnconfinedTestDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val jdk = Path.of(System.getProperty("java.home"))
    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val classpath =
        listOf(FakeGameChild::class.java, Unit::class.java).joinToString(File.pathSeparator) {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
    val command =
        listOf(
            jdk.resolve(if (windows) "bin/java.exe" else "bin/java").toString(),
            "-cp",
            classpath,
            FakeGameChild::class.java.name,
            server.localPort.toString(),
        )

    // Drive the launcher's periodic checks without sleeping through real polling intervals.
    fun poll() {
        dispatcher.scheduler.advanceTimeBy(3000)
        dispatcher.scheduler.runCurrent()
    }

    suspend fun play(
        launcher: RealGameLauncher,
        state: AppState,
        withoutMods: Boolean,
        whileRunning: suspend () -> Unit = {},
    ) {
        launcher.start(state, withoutMods)
        withChild {
            assertTrue(launcher.running.value)
            whileRunning()
        }
        if (scope.isActive) {
            poll()
            withTimeout(10_000) { launcher.running.first { !it } }
        }
    }

    private suspend fun withChild(test: suspend () -> Unit) {
        server.soTimeout = 15_000
        val socket = server.accept()
        val child =
            socket.use {
                it.soTimeout = 15_000
                val pid = DataInputStream(it.getInputStream()).readLong()
                val process = ProcessHandle.of(pid).orElseThrow()
                check(process.parent().orElseThrow() == ProcessHandle.current())
                try {
                    test()
                    assertTrue(process.isAlive, "Fake game exited before release")
                } finally {
                    it.close()
                    try {
                        process.onExit().get(15, TimeUnit.SECONDS)
                    } catch (timeout: TimeoutException) {
                        process.destroyForcibly()
                        process.onExit().get(5, TimeUnit.SECONDS)
                        throw AssertionError("Fake game did not exit when released", timeout)
                    }
                }
                process
            }
        assertFalse(child.isAlive)
    }

    /** Exercise the production OS process scan, not the launcher's injected detection hook. */
    suspend fun detectedGame(root: Path, test: suspend () -> Unit) {
        assertFalse(gameProcessRunning(), "Game already detected before fake game startup")
        val output = root.resolve("child.log")
        val process =
            ProcessBuilder(if (windows) windowsGameCommand(root) else command + "NuclearOption.exe")
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start()
        try {
            withChild {
                assertTrue(gameProcessRunning(), "Fake game process not detected")
                test()
            }
            assertEquals(0, process.waitFor(), output.readText())
        } catch (timeout: SocketTimeoutException) {
            val status = if (process.isAlive) "still running" else "exit ${process.exitValue()}"
            throw AssertionError("No fake game handshake ($status): ${output.readText()}", timeout)
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
        assertFalse(gameProcessRunning(), "Game still detected after fake game exit")
    }

    // Windows ProcessHandle exposes the image name but not arguments. Give the JDK launcher
    // that name in a private directory, pointing it at the test JDK's actual server VM.
    private fun windowsGameCommand(root: Path): List<String> {
        val exe = root.resolve("bin").createDirectories().resolve("NuclearOption.exe")
        jdk.resolve("bin/java.exe").copyTo(exe)
        for (dll in listOf("java.dll", "jli.dll")) {
            jdk.resolve("bin/$dll").copyTo(exe.resolveSibling(dll))
        }
        for (dll in jdk.resolve("bin").listDirectoryEntries("vcruntime140*.dll")) {
            dll.copyTo(exe.resolveSibling(dll.name))
        }
        jdk.resolve("lib/jvm.cfg")
            .copyTo(root.resolve("lib").createDirectories().resolve("jvm.cfg"))
        return listOf(exe.toString(), "-XXaltjvm=${jdk.resolve("bin/server")}") + command.drop(1)
    }
}
