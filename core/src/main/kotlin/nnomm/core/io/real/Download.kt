package nnomm.core.io.real

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.utils.io.*
import java.io.IOException
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.time.Duration
import kotlin.io.path.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*

private val strongTag = Regex("\"[!#-~]*\"")
private val cacheEntry = Regex("[0-9a-f]{64}\\.(part|meta)")

// Runs under RealRuntime's exclusive home lock before any downloads.
internal fun expireDownloads(home: Path) {
    val folder = safe(home, "partials")
    if (!folder.isDirectory()) return
    val cutoff = System.currentTimeMillis() - Duration.ofDays(7).toMillis()
    Files.list(folder).use { paths ->
        paths
            .filter { cacheEntry.matches(it.name) }
            .map { it.nameWithoutExtension }
            .distinct()
            .forEach { key ->
                runCatching { Partial(folder, key).expire(cutoff) }
            }
    }
}

private data class Prefix(val offset: Long, val total: Long, val tag: String) {
    fun matches(response: HttpResponse, length: Long?, etag: String?) =
        response.status.value == 206 &&
            tag == etag &&
            response.headers.getAll("Content-Range")?.singleOrNull() ==
                "bytes $offset-${total - 1}/$total" &&
            (length == null || length == total - offset)
}

private class Partial(folder: Path, key: String) {
    val data = safe(folder, "$key.part")
    private val meta = safe(folder, "$key.meta")

    fun expire(cutoff: Long) {
        val latest = if (data.isRegularFile()) data else meta
        if (latest.isRegularFile() && latest.getLastModifiedTime().toMillis() < cutoff) discard()
    }

    fun discard() {
        if (data.isRegularFile()) data.deleteIfExists()
        if (meta.isRegularFile()) meta.deleteIfExists()
    }

    fun read(): Prefix? {
        if (!data.isRegularFile() || !meta.isRegularFile() || meta.fileSize() > 4096) return null
        val text = meta.readBytes().decodeToString()
        val total = text.substringBefore('\n').toLongOrNull() ?: return null
        val tag = text.substringAfter('\n')
        val offset = data.fileSize()
        if (offset !in 1..total || !strongTag.matches(tag)) return null
        return Prefix(offset, total, tag)
    }

    fun begin(total: Long?, tag: String?): Path? {
        discard()
        if (
            total == null ||
                total <= 0 ||
                tag == null ||
                tag.length > 4000 ||
                !strongTag.matches(tag)
        )
            return null
        // A crash cannot leave a new identity beside old bytes.
        meta.writeText("$total\n$tag", Charsets.UTF_8, CREATE_NEW)
        return data
    }
}

// Foreground and background downloads may request the same file. Move each successful
// transfer into the caller's own staging directory before releasing the lock.
private val transfers = Array(256) { Mutex() }

internal suspend fun HttpClient.transfer(
    home: Path,
    destination: Path,
    url: String,
    expected: String?,
    name: String,
    progress: (Int) -> Unit,
) {
    if (expected == null) {
        retryTransfer { requestFile(url, destination, null, null, progress) }
        return
    }
    require(expected.matches(Regex("[0-9a-f]{64}"))) { "Invalid SHA-256 for $name" }
    val key =
        MessageDigest.getInstance("SHA-256").digest("$expected$url".toByteArray()).toHexString()
    transfers[key.take(2).toInt(16)].withLock {
        var partial =
            runCatching { Partial(safe(home, "partials").createDirectories(), key) }.getOrNull()
        retryTransfer {
            val cache = partial
            val prefix = runCatching { cache?.read() }.getOrNull()
            val path =
                if (prefix != null && prefix.offset == prefix.total) cache!!.data
                else requestFile(url, destination, cache, prefix, progress) { partial = null }
            if (digest(path) != expected) {
                runCatching { cache?.discard() }
                if (prefix != null) {
                    partial = null
                    throw IOException("SHA-256 mismatch for $name")
                }
                throw IllegalArgumentException("SHA-256 mismatch for $name")
            }
            if (path != destination) {
                Files.move(path, destination, StandardCopyOption.REPLACE_EXISTING)
                runCatching { cache?.discard() }
            }
        }
    }
}

private suspend fun HttpClient.requestFile(
    url: String,
    destination: Path,
    partial: Partial?,
    prefix: Prefix?,
    progress: (Int) -> Unit,
    disableCache: () -> Unit = {},
): Path {
    try {
        return prepareGet(url) {
                timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
                header("Accept-Encoding", "identity")
                if (prefix != null) {
                    header("Range", "bytes=${prefix.offset}-")
                    header("If-Range", prefix.tag)
                }
            }
            .execute { response ->
                val headers = response.headers
                val length = headers["Content-Length"]?.toLongOrNull()
                val tag = headers.getAll("ETag")?.singleOrNull()
                val resume = prefix?.takeIf { it.matches(response, length, tag) }
                val full = response.status.value == 200 && headers["Content-Range"] == null
                val encoding = headers["Content-Encoding"] ?: "identity"
                if ((!full && resume == null) || !encoding.equals("identity", true)) {
                    runCatching { partial?.discard() }
                    throw IOException("Unexpected download response: ${response.status}")
                }
                val path =
                    if (resume != null) partial!!.data
                    else runCatching { partial?.begin(length, tag) }.getOrNull() ?: destination
                if (path == destination) destination.deleteIfExists()
                val total = resume?.total ?: length
                val channel = response.bodyAsChannel()
                var received = resume?.offset ?: 0L
                var lastPercent = -2
                val mode = if (resume != null) APPEND else CREATE_NEW
                val output = try {
                    Files.newOutputStream(path, mode, WRITE, LinkOption.NOFOLLOW_LINKS)
                } catch (e: IOException) {
                    disableCache()
                    throw e
                }
                output.use { out ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = channel.readAvailable(buffer)
                        if (n < 0) break
                        if (total != null && n > total - received) {
                            disableCache()
                            runCatching { partial?.discard() }
                            throw IOException("Download too long")
                        }
                        out.write(buffer, 0, n)
                        received += n
                        val percent =
                            if (total != null && total > 0)
                                (received * 100 / total).toInt().coerceIn(0, 99)
                            else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            progress(percent)
                        }
                    }
                }
                if (total != null && received != total) throw IOException("Incomplete download")
                path
            }
    } catch (e: ClientRequestException) {
        if (prefix == null || e.response.status.value !in listOf(412, 416)) throw e
        runCatching { partial?.discard() }
        throw IOException("Download changed", e)
    }
}

private suspend fun retryTransfer(block: suspend () -> Unit) {
    repeat(3) { attempt ->
        try {
            block()
            return
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ClientRequestException || e is IllegalArgumentException || attempt == 2)
                throw e
            delay(250L * (attempt + 1))
        }
    }
}
