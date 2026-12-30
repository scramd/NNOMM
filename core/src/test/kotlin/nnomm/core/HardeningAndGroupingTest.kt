package nnomm.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import nnomm.core.io.real.*
import nnomm.core.model.*
import nnomm.core.rules.*

class HardeningAndGroupingTest {
    @Test
    fun parseRetryAfterHandlesSecondsHttpDateAndClamping() {
        val now = 1_700_000_000_000L
        assertEquals(12_000L, parseRetryAfterMillis("12", now))
        assertEquals(1_000L, parseRetryAfterMillis("0", now))
        assertEquals(120_000L, parseRetryAfterMillis("9999", now))
        assertNull(parseRetryAfterMillis("not-a-date", now))
        assertNull(parseRetryAfterMillis(null, now))

        val futureDate =
            DateTimeFormatter.RFC_1123_DATE_TIME.format(
                Instant.ofEpochMilli(now + 25_000L).atZone(ZoneOffset.UTC)
            )
        assertEquals(25_000L, parseRetryAfterMillis(futureDate, now))
    }

    @Test
    fun realMetaSourceRetriesOn429WithSharedCooldownAndParsesLastModified() = runBlocking {
        val home = Files.createTempDirectory("nnomm-meta-retry-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val attempts = AtomicInteger(0)
        val client =
            io.ktor.client.HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
                expectSuccess = true
            }
        try {
            server.createContext("/mod.zip") { ex ->
                val count = attempts.incrementAndGet()
                if (count == 1) {
                    ex.responseHeaders.add("Retry-After", "3")
                    ex.sendResponseHeaders(429, -1)
                } else {
                    ex.responseHeaders.add("Content-Length", "4096")
                    ex.responseHeaders.add("Last-Modified", "Wed, 30 Dec 2026 12:00:00 GMT")
                    ex.sendResponseHeaders(200, -1)
                }
                ex.close()
            }
            server.createContext("/gone.zip") { ex ->
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            server.start()
            val port = server.address.port
            val clock = AtomicLong(1_700_000_000_000L)
            val waited = mutableListOf<Long>()
            val source =
                RealMetaSource(
                    client = client,
                    home = home,
                    nowMillis = { clock.get() },
                    delayFn = { ms ->
                        waited += ms
                        clock.addAndGet(ms)
                    },
                    validateUrl = { it },
                )
            val mod = CatalogMod("alpha", "Alpha")
            val version =
                ModVersion("1.0.0", downloadUrl = "http://127.0.0.1:$port/mod.zip")
            val meta = source.metadata(mod, version)
            assertEquals(2, attempts.get())
            assertEquals(listOf(3_000L), waited)
            assertEquals(4L, meta.sizeKb)
            assertNotNull(meta.dateMillis)

            // 404 is cached negatively without hammering the server on immediate repeat.
            val goneMod = CatalogMod("gone", "Gone")
            val goneVer = ModVersion("1.0.0", downloadUrl = "http://127.0.0.1:$port/gone.zip")
            val goneMeta = source.metadata(goneMod, goneVer)
            assertNull(goneMeta.sizeKb)
            assertNull(goneMeta.dateMillis)
            source.shutdown()
        } finally {
            client.close()
            server.stop(0)
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun libGroupsSupportsGameVersionCategoryAndAuthor() {
        val m1 =
            CatalogMod(
                id = "m1",
                name = "Alpha",
                authors = listOf("Zed"),
                tags = listOf("HUD", "Map"),
                versions = listOf(ModVersion("1.0.0", gameVersion = "0.35.0")),
            )
        val m2 =
            CatalogMod(
                id = "m2",
                name = "Beta",
                authors = listOf("Alice"),
                tags = listOf("Aircraft"),
                versions = listOf(ModVersion("1.0.0", gameVersion = "0.34.6")),
            )
        val m3 =
            CatalogMod(
                id = "m3",
                name = "LocalMod",
                authors = emptyList(),
                tags = emptyList(),
                localFile = "local.dll",
                versions = listOf(ModVersion("1.0.0")),
            )
        val state =
            AppState(
                catalog = listOf(m1, m2, m3),
                installed =
                    mapOf(
                        "m1" to InstalledMod("m1", ModSource.REGISTRY, versions = setOf("1.0.0"), defaultVersion = "1.0.0"),
                        "m2" to InstalledMod("m2", ModSource.REGISTRY, versions = setOf("1.0.0"), defaultVersion = "1.0.0"),
                        "m3" to InstalledMod("m3", ModSource.LOCAL, versions = setOf("1.0.0"), defaultVersion = "1.0.0"),
                    ),
                game = GameInfo(version = "0.35.0"),
            )
        val ids = listOf("m1", "m2", "m3")

        val byGame = libGroups(state, ids, LibraryGroup.GAME_VERSION)
        assertEquals(listOf("0.35.0", "0.34.6", "Unknown game version"), byGame.map { it.key })
        assertEquals("Game 0.35.0 (current)", byGame[0].label)
        assertEquals("Game 0.34.6", byGame[1].label)

        val byCategory = libGroups(state, ids, LibraryGroup.CATEGORY)
        assertEquals(listOf("Aircraft", "HUD", "Local files"), byCategory.map { it.key })

        val byAuthor = libGroups(state, ids, LibraryGroup.AUTHOR)
        assertEquals(listOf("Alice", "Zed", "Unknown author"), byAuthor.map { it.key })

        val none = libGroups(state, ids, LibraryGroup.NONE)
        assertEquals(1, none.size)
        assertEquals(ids, none.single().ids)
    }
}
