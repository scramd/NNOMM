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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
        assertEquals(MAX_RETRY_AFTER_CACHE_MILLIS, parseRetryAfterMillis("99999", now))
        assertNull(parseRetryAfterMillis("not-a-date", now))
        assertNull(parseRetryAfterMillis(null, now))

        val futureDate =
            DateTimeFormatter.RFC_1123_DATE_TIME.format(
                Instant.ofEpochMilli(now + 25_000L).atZone(ZoneOffset.UTC)
            )
        assertEquals(25_000L, parseRetryAfterMillis(futureDate, now))
    }

    @Test
    fun realMetaSourceSharesHostCooldownAndCaches404() = runBlocking {
        val home = Files.createTempDirectory("nnomm-meta-retry-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val modAttempts = AtomicInteger(0)
        val mod2Attempts = AtomicInteger(0)
        val goneAttempts = AtomicInteger(0)
        val client =
            io.ktor.client.HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
                expectSuccess = true
            }
        try {
            server.createContext("/mod.zip") { ex ->
                val count = modAttempts.incrementAndGet()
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
            server.createContext("/mod2.zip") { ex ->
                val count = mod2Attempts.incrementAndGet()
                if (count == 1) {
                    ex.responseHeaders.add("Retry-After", "5")
                    ex.sendResponseHeaders(429, -1)
                } else {
                    ex.responseHeaders.add("Content-Length", "8192")
                    ex.sendResponseHeaders(200, -1)
                }
                ex.close()
            }
            server.createContext("/gone.zip") { ex ->
                goneAttempts.incrementAndGet()
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            server.start()
            val port = server.address.port
            val clock = AtomicLong(1_700_000_000_000L)
            val waited = java.util.Collections.synchronizedList(mutableListOf<Long>())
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
            val mod1 = CatalogMod("alpha", "Alpha")
            val ver1 = ModVersion("1.0.0", downloadUrl = "http://127.0.0.1:$port/mod.zip")
            val mod2 = CatalogMod("beta", "Beta")
            val ver2 = ModVersion("1.0.0", downloadUrl = "http://127.0.0.1:$port/mod2.zip")

            val (meta1, meta2) =
                listOf(
                        async { source.metadata(mod1, ver1) },
                        async { source.metadata(mod2, ver2) },
                    )
                    .awaitAll()

            assertEquals(2, modAttempts.get())
            assertEquals(2, mod2Attempts.get())
            assertEquals(4L, meta1.sizeKb)
            assertNotNull(meta1.dateMillis)
            assertEquals(8L, meta2.sizeKb)
            assertTrue(waited.sum() >= 5_000L, "Expected shared host cooldown wait >= 5000ms, got $waited")

            // 404 is cached negatively: a second metadata call does not hit the server again.
            val goneMod = CatalogMod("gone", "Gone")
            val goneVer = ModVersion("1.0.0", downloadUrl = "http://127.0.0.1:$port/gone.zip")
            val firstGone = source.metadata(goneMod, goneVer)
            val secondGone = source.metadata(goneMod, goneVer)
            assertNull(firstGone.sizeKb)
            assertNull(secondGone.sizeKb)
            assertEquals(1, goneAttempts.get())

            // A long Retry-After (>30s) returns immediately without sleeping on subsequent callers.
            server.createContext("/hour.zip") { ex ->
                ex.responseHeaders.add("Retry-After", "3600")
                ex.sendResponseHeaders(429, -1)
                ex.close()
            }
            server.createContext("/other-same-host.zip") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            waited.clear()
            source.metadata(
                CatalogMod("hour", "Hour"),
                ModVersion("1.0.0", downloadUrl = "http://127.0.0.1:$port/hour.zip"),
            )
            val otherMeta =
                source.metadata(
                    CatalogMod("other", "Other"),
                    ModVersion("1.0.0", downloadUrl = "http://127.0.0.1:$port/other-same-host.zip"),
                )
            assertNull(otherMeta.sizeKb)
            assertTrue(waited.isEmpty(), "Expected no inline sleep for >30s host cooldown, got $waited")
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
