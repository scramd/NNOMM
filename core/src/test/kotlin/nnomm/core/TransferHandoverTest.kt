package nnomm.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import nnomm.core.demo.Demo
import nnomm.core.io.*
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.rules.isOn
import nnomm.core.store.AppStore

@OptIn(ExperimentalCoroutinesApi::class)
class TransferHandoverTest {
    @Test
    fun immediateRetryAfterCancelActuallyRestarts() = runTest {
        val base = Demo.state()
        val mod = CatalogMod("probe", "Probe", versions = listOf(ModVersion("1")))
        val state =
            base.copy(
                catalog = listOf(mod),
                installed = emptyMap(),
                downloads = emptyList(),
                game = GameInfo(),
            )
        var calls = 0
        val enteredCleanup = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        val original = Demo.io()
        val store =
            AppStore(
                state,
                original.copy(
                    downloader =
                        object : Downloader {
                            override suspend fun download(
                                mod: CatalogMod,
                                version: ModVersion,
                                progress: (Int) -> Unit,
                            ): DownloadedFile {
                                calls++
                                if (calls == 1) {
                                    try {
                                        progress(25)
                                        awaitCancellation()
                                    } finally {
                                        withContext(NonCancellable) {
                                            enteredCleanup.complete(Unit)
                                            releaseCleanup.await()
                                        }
                                    }
                                }
                                progress(50)
                                releaseReplacement.await()
                                return DownloadedFile("fixture")
                            }
                        }
                ),
                backgroundScope,
            )
        try {
            store.install("probe")
            runCurrent()
            store.cancelDownload("probe")
            runCurrent()
            assertTrue(enteredCleanup.isCompleted)
            store.install("probe")
            runCurrent()
            releaseCleanup.complete(Unit)
            runCurrent()
            assertEquals(
                50,
                store.state.value.downloads.single().percent,
                "Old completion must keep the replacement row",
            )
            releaseReplacement.complete(Unit)
            runCurrent()
            assertEquals(2, calls, "Retry must start a fresh transfer")
            assertTrue("probe" in store.state.value.installed)
        } finally {
            releaseCleanup.complete(Unit)
            releaseReplacement.complete(Unit)
            store.close()
            runCurrent()
        }
    }

    private val shared = PackageReference("shared")

    /** "a" and "b" both need "shared". */
    private val twoUsers =
        readyState(
            listOf(
                testMod("shared", ModVersion("1")),
                testMod("a", needing("1", shared)),
                testMod("b", needing("1", shared)),
            )
        )

    @Test
    fun concurrentInstallsShareOneDependencyTransfer() = runTest {
        val downloads = GatedDownloads()
        val store = testStore(twoUsers, downloads)
        store.install("a")
        store.install("b")
        runCurrent()
        assertEquals(listOf("a/1", "b/1", "shared/1"), downloads.started.sorted())
        downloads.finish("a/1", "b/1")
        runCurrent()
        assertTrue(store.state.value.installed.isEmpty(), "Both wait for the dependency")

        downloads.finish("shared/1")
        runCurrent()
        for (id in listOf("a", "b", "shared")) assertTrue(isOn(store.state.value, id), id)
        assertEquals(3, downloads.started.size)
    }

    @Test
    fun cancelOfOneInstallKeepsTheDependencyTransferOfTheOther() = runTest {
        val downloads = GatedDownloads()
        val store = testStore(twoUsers, downloads)
        store.install("a")
        store.install("b")
        runCurrent()
        store.cancelDownload("a")
        runCurrent()
        assertEquals(listOf("a/1"), downloads.cancelled)
        assertEquals(
            setOf("shared", "b"),
            store.state.value.downloads.map { it.id }.toSet(),
            "Only the row of the cancelled mod leaves the queue",
        )

        downloads.finish("shared/1", "b/1")
        runCurrent()
        assertEquals(setOf("shared", "b"), store.state.value.installed.keys)
        assertTrue(isOn(store.state.value, "b") && isOn(store.state.value, "shared"))
        assertEquals(3, downloads.started.size, "Nothing was downloaded twice")
    }

    @Test
    fun cancelOfASharedDependencyStopsBothInstallsAndEitherCanStartAgain() = runTest {
        val downloads = GatedDownloads()
        val store = testStore(twoUsers, downloads)
        store.install("a")
        store.install("b")
        runCurrent()
        store.cancelDownload("shared")
        runCurrent()
        assertEquals(listOf("a/1", "b/1", "shared/1"), downloads.cancelled.sorted())
        assertTrue(store.state.value.downloads.isEmpty())
        assertTrue(store.state.value.installed.isEmpty())

        store.install("a")
        runCurrent()
        downloads.finish("a/1", "shared/1")
        runCurrent()
        assertEquals(setOf("a", "shared"), store.state.value.installed.keys)
    }

    private val single = readyState(listOf(testMod("probe", ModVersion("1"))))

    @Test
    fun failedDiskWriteIsShownAndRetryDownloadsAgain() = runTest {
        val downloads = GatedDownloads()
        var diskFull = true
        val store =
            testStore(single, downloads) { if (diskFull) throw java.io.IOException("Disk full") }
        store.install("probe")
        runCurrent()
        downloads.finish("probe/1")
        runCurrent()
        assertTrue(store.state.value.installed.isEmpty())
        assertEquals(0, downloads.openFiles, "The downloaded file is cleaned up")
        val row = store.state.value.downloads.single()
        assertEquals(DownloadStatus.FAILED, row.status)
        assertTrue(store.state.value.toasts.any { it.text == "Could not download probe." })

        diskFull = false
        store.retryDownload(row)
        runCurrent()
        downloads.finish("probe/1")
        runCurrent()
        assertTrue(isOn(store.state.value, "probe"))
        assertEquals(0, downloads.openFiles)
        assertEquals(DownloadStatus.COMPLETE, store.state.value.downloads.single().status)
    }

    @Test
    fun cancelDuringTheDiskWriteInstallsNothingAndDoesNotBlockTheNextInstall() = runTest {
        val downloads = GatedDownloads()
        val writing = CompletableDeferred<Unit>()
        val store = testStore(single, downloads) { writing.await() }
        store.install("probe")
        runCurrent()
        downloads.finish("probe/1")
        runCurrent()
        assertEquals(1, downloads.openFiles, "The write has the file")
        store.cancelDownload("probe")
        runCurrent()
        writing.complete(Unit)
        runCurrent()
        assertTrue(store.state.value.installed.isEmpty())
        assertTrue(store.state.value.downloads.isEmpty())
        assertEquals(0, downloads.openFiles)

        store.install("probe")
        runCurrent()
        downloads.finish("probe/1")
        runCurrent()
        assertTrue(isOn(store.state.value, "probe"))
    }

    @Test
    fun installForAProfileDeletedDuringTheTransferCommitsNothing() = runTest {
        val downloads = GatedDownloads()
        val state =
            readyState(single.catalog, profiles = listOf("default", "server"), active = "server")
        val store = testStore(state, downloads)
        store.install("probe")
        runCurrent()
        store.deleteProfile("server")
        downloads.finish("probe/1")
        runCurrent()
        assertTrue(store.state.value.installed.isEmpty())
        assertTrue(store.state.value.downloads.none { it.status == DownloadStatus.ACTIVE })
        assertTrue(store.state.value.toasts.none { it.text.startsWith("Installed") })
    }

    @Test fun cancelAtBodyCompletionLeavesNoStaging() = checkCancelledReturn(false)

    @Test fun cancelAtBodyCompletionOnDefaultLeavesNoStaging() = checkCancelledReturn(true)

    private fun checkCancelledReturn(onDefault: Boolean) = runBlocking {
        val home = Files.createTempDirectory("nnomm-cancel-boundary-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mod.dll") { e ->
            e.sendResponseHeaders(200, 4)
            e.responseBody.use { it.write(byteArrayOf(1, 2, 3, 4)) }
            e.close()
        }
        server.start()
        val client = networkClient("probe")
        try {
            val mod =
                CatalogMod(
                    "probe",
                    "Probe",
                    versions =
                        listOf(
                            ModVersion(
                                "1",
                                downloadUrl = "http://127.0.0.1:${server.address.port}/mod.dll",
                            )
                        ),
                )
            val task =
                async(if (onDefault) Dispatchers.Default else coroutineContext) {
                    val owner = currentCoroutineContext()[Job]!!
                    RealDownloader(client, home)
                        .download(mod, mod.versions.single()) { if (it == 100) owner.cancel() }
                        .use {}
                }
            assertFailsWith<CancellationException> { task.await() }
            assertTrue(
                home.resolve("staging").listDirectoryEntries().isEmpty(),
                "Cancelled return must close the staged payload",
            )
        } finally {
            client.close()
            server.stop(0)
            deleteTree(home)
        }
    }
}
