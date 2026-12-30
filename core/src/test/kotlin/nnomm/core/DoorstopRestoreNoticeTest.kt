package nnomm.core

import java.nio.file.*
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import nnomm.core.io.real.*
import nnomm.core.model.*

/** A second game folder's failed restore is announced, also while another one is failing. */
class DoorstopRestoreNoticeTest {
    @Test
    fun eachNewlyFailedFolderIsAnnounced() = runBlocking {
        val original = "[General]\nenabled=true\ntarget_assembly=x\n".toByteArray()
        val home = Files.createTempDirectory("nnomm-notice-")
        val root = Files.createTempDirectory("nnomm-notice-")
        try {
            val a = root.resolve("A").createDirectories()
            val b = root.resolve("B").createDirectories()
            a.resolve("NuclearOption.exe").writeText("")
            b.resolve("NuclearOption.exe").writeText("")
            val aIni =
                a.resolve("doorstop_config.ini").apply { writeText("[General]\nenabled=false\n") }
            val bIni = b.resolve("doorstop_config.ini").apply { writeBytes(original) }
            DoorstopRestores(home)
                .write(
                    a,
                    mapOf(
                        "path" to aIni.toString(),
                        "bytes" to Base64.getEncoder().encodeToString(original),
                        "changed" to "true",
                    ),
                )
            val notices = CopyOnWriteArrayList<String>()
            val lockB = AtomicBoolean(false)
            withFakeGame {
                val launcher =
                    RealGameLauncher(
                        home,
                        scope,
                        command,
                        detect = { false },
                        notice = { notices += it },
                        writeDoorstop = { path, bytes ->
                            if (path.parent == a || (path.parent == b && lockB.get()))
                                throw FileSystemException(
                                    path.toString(),
                                    null,
                                    "used by another process",
                                )
                            Files.write(path, bytes)
                        },
                    )
                assertTrue(notices.single().contains(a.toString()), notices.toString())
                play(launcher, AppState(game = GameInfo(b.toString())), true) { lockB.set(true) }
                assertEquals(2, notices.size)
                assertTrue(notices.last().contains(b.toString()), notices.toString())
                lockB.set(false)
                poll()
                assertContentEquals(original, bIni.readBytes())
                assertTrue(DoorstopRestores(home).read(b).isEmpty())
                assertTrue(DoorstopRestores(home).read(a).isNotEmpty())
            }
        } finally {
            home.toFile().deleteRecursively()
            root.toFile().deleteRecursively()
        }
    }
}
