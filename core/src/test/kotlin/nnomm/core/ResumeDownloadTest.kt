package nnomm.core

import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.ClientRequestException
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.coroutines.*
import nnomm.core.io.real.*
import nnomm.core.model.*

class ResumeDownloadTest {
    private class Fixture {
        val home = Files.createTempDirectory("resume-")
        val bytes = ByteArray(262144) { (it % 251).toByte() }
        val requests = CopyOnWriteArrayList<Pair<String?, String?>>()
        @Volatile var tag = "\"release\""
        @Volatile var mode = "normal"
        val server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/test.dll") { exchange ->
                    exchange.responseHeaders.add("Location", "/actual.dll")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                }
                createContext("/actual.dll") { exchange ->
                    val range = exchange.requestHeaders.getFirst("Range")
                    requests.add(range to exchange.requestHeaders.getFirst("If-Range"))
                    val action = mode
                    val offset = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                    try {
                        if (tag.isNotEmpty()) exchange.responseHeaders.add("ETag", tag)
                        if (action == "missing") {
                            exchange.sendResponseHeaders(404, -1)
                        } else if (offset > 0 && action in listOf("reject", "precondition")) {
                            exchange.sendResponseHeaders(if (action == "reject") 416 else 412, -1)
                        } else if (action == "drop") {
                            mode = "normal"
                            tag = "\"new\""
                            exchange.responseHeaders.add("Connection", "close")
                            exchange.sendResponseHeaders(200, bytes.size.toLong())
                            exchange.responseBody.write(bytes, 0, bytes.size / 2)
                            exchange.responseBody.flush()
                        } else if (offset > 0 && action != "ignore") {
                            val start = if (action == "wrong") 0 else offset
                            exchange.responseHeaders.add(
                                "Content-Range",
                                "bytes $start-${bytes.lastIndex}/${bytes.size}",
                            )
                            exchange.sendResponseHeaders(206, (bytes.size - offset).toLong())
                            exchange.responseBody.write(bytes, offset, bytes.size - offset)
                        } else {
                            exchange.sendResponseHeaders(200, bytes.size.toLong())
                            exchange.responseBody.write(bytes)
                        }
                    } catch (_: IOException) {
                        // The client may abort a response.
                    } finally {
                        exchange.close()
                    }
                }
                start()
            }
        val client = networkClient("test")
        val version =
            ModVersion(
                "1",
                downloadUrl = "http://127.0.0.1:${server.address.port}/test.dll",
                hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(),
            )
        val folder = home.resolve("partials")

        suspend fun download(progress: (Int) -> Unit = {}) =
            RealDownloader(client, home).download(CatalogMod("test", "Test"), version, progress)

        suspend fun interrupt() {
            assertFailsWith<CancellationException> {
                download { if (it >= 25) throw CancellationException() }
            }
            assertTrue(home.resolve("staging").listDirectoryEntries().isEmpty())
        }

        suspend fun complete() {
            download().use { assertContentEquals(bytes, Path.of(it.path).readBytes()) }
            assertTrue(folder.listDirectoryEntries().isEmpty())
        }
    }

    private fun fixture(block: suspend Fixture.() -> Unit) = runBlocking {
        val fixture = Fixture()
        try {
            fixture.block()
        } finally {
            fixture.client.close()
            fixture.server.stop(0)
            deleteTree(fixture.home)
        }
    }

    @Test
    fun automaticRetryCountsTheSavedBytes() = fixture {
        var fail = true
        val progress = mutableListOf<Int>()
        download {
                if (fail && it >= 25) {
                    fail = false
                    throw IOException("interrupted")
                }
                if (!fail) progress.add(it)
            }
            .use { assertContentEquals(bytes, Path.of(it.path).readBytes()) }
        assertEquals(2, requests.size)
        assertEquals(tag, requests.last().second)
        assertTrue(progress.first() >= 25)
        assertEquals(100, progress.last())
    }

    @Test
    fun repeatedFailuresStopAfterThreeTriesAndKeepEveryByteForTheNextDownload() = fixture {
        // Each try receives one more part of the file and then fails.
        assertFailsWith<IOException> { download { if (it >= 25) throw IOException("interrupted") } }
        val offsets =
            requests.map { it.first?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L }
        assertEquals(3, offsets.size)
        assertEquals(offsets.distinct().sorted(), offsets, "Every try continues the one before")
        assertTrue(home.resolve("staging").listDirectoryEntries().isEmpty())
        val saved = folder.listDirectoryEntries("*.part").single().fileSize()
        assertTrue(saved > offsets.last())
        complete()
        assertEquals("bytes=$saved-" to tag, requests.last())
    }

    @Test
    fun missingFileIsNotRetried() = fixture {
        mode = "missing"
        assertFailsWith<ClientRequestException> { download() }
        assertEquals(1, requests.size)
        assertTrue(folder.listDirectoryEntries().isEmpty())
        assertTrue(home.resolve("staging").listDirectoryEntries().isEmpty())
    }

    @Test
    fun cancelDuringAFailureDoesNotRetryAndTheNextDownloadResumes() = fixture {
        supervisorScope {
            val task = async {
                val owner = currentCoroutineContext()[Job]!!
                download {
                    if (it >= 25) {
                        owner.cancel()
                        throw IOException("interrupted")
                    }
                }
            }
            assertFailsWith<CancellationException> { task.await() }
        }
        assertEquals(1, requests.size)
        assertTrue(home.resolve("staging").listDirectoryEntries().isEmpty())
        complete()
        assertNotNull(requests.last().first, "The saved part is used again")
    }

    @Test
    fun nextDownloaderUsesExactOffsetAndValidator() = fixture {
        interrupt()
        val offset = folder.listDirectoryEntries("*.part").single().fileSize()
        complete()
        assertEquals("bytes=$offset-" to tag, requests.last())
    }

    @Test
    fun ignoredRangeReplacesPrefixAndWeakTagsNeverResume() = fixture {
        interrupt()
        mode = "ignore"
        complete()
        assertEquals(2, requests.size)
        tag = "W/\"weak\""
        interrupt()
        assertTrue(folder.listDirectoryEntries().isEmpty())
        complete()
        assertNull(requests.last().first)
    }

    @Test
    fun rejectedRangeChangedTagWrongOffsetAndCorruptPrefixRestartCleanly() = fixture {
        for (action in listOf("reject", "precondition", "changed", "wrong", "corrupt")) {
            requests.clear()
            interrupt()
            mode = action
            if (action == "changed") tag = "\"replacement\""
            if (action == "corrupt")
                folder.listDirectoryEntries("*.part").single().writeText("broken")
            complete()
            assertEquals(3, requests.size, action)
            assertNotNull(requests[1].first)
            assertNull(requests.last().first)
        }
    }

    @Test
    fun badHashCannotPublishOrLeaveReusableBytes() = fixture {
        interrupt()
        bytes[bytes.lastIndex]++
        val progress = mutableListOf<Int>()
        assertFailsWith<IllegalArgumentException> { download { progress.add(it) } }
        assertFalse(100 in progress)
        assertTrue(folder.listDirectoryEntries().isEmpty())
    }

    @Test
    fun simultaneousRequestsHaveIndependentLifetimes() = fixture {
        interrupt()
        coroutineScope {
            val first = async { download() }
            val second = async { download() }
            first.await().use { a ->
                second.await().use { b ->
                    assertNotEquals(a.path, b.path)
                    assertContentEquals(bytes, Path.of(b.path).readBytes())
                }
                assertContentEquals(bytes, Path.of(a.path).readBytes())
            }
        }
        assertEquals(1, requests.count { it.first != null })
    }

    @Test
    fun appearingValidatorReplacesInterruptedStagingFile() = fixture {
        tag = ""
        mode = "drop"
        complete()
        assertEquals(2, requests.size)
    }

    @Test
    fun completePartialIsVerifiedLocally() = fixture {
        interrupt()
        folder.listDirectoryEntries("*.part").single().writeBytes(bytes)
        complete()
        assertEquals(1, requests.size)
    }

    @Test
    fun damagedOrUnwritableCacheDoesNotBlockDownload() = fixture {
        interrupt()
        val meta = folder.listDirectoryEntries("*.meta").single()
        meta.writeBytes(byteArrayOf(-1))
        complete()
        assertNull(requests.last().first)
        meta.createDirectory()
        download().use { assertContentEquals(bytes, Path.of(it.path).readBytes()) }
        assertTrue(meta.isDirectory())
    }

    @Test
    fun startupExpiresOldPartialsOnly() = fixture {
        interrupt()
        val old = folder.listDirectoryEntries()
        folder.listDirectoryEntries("*.meta").single().setLastModifiedTime(FileTime.fromMillis(0))
        val keep = folder.resolve("keep").createFile()
        expireDownloads(home)
        assertTrue(old.all { it.exists() })
        (old + listOf(keep)).forEach { it.setLastModifiedTime(FileTime.fromMillis(0)) }
        expireDownloads(home)
        assertEquals(listOf(keep), folder.listDirectoryEntries())
    }
}
