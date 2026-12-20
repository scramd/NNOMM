package nnomm.core.agent

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Timer
import kotlin.concurrent.schedule
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

private const val DISCOVERY = ".agent-session"

internal fun clearStaleAgentSession(home: Path) {
    runCatching { Files.deleteIfExists(home.resolve(DISCOVERY)) }
}
private const val KEY_BYTES = 32
private const val REQUEST_LIMIT = 1024 * 1024
private const val RESPONSE_LIMIT = 8 * REQUEST_LIMIT
private const val UNKNOWN_RESULT =
    "No complete reply. Check the current state before repeating an action."

private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
private val commandName = Regex("[a-z][a-z0-9-]{0,63}")

private fun transportError(message: String) = buildJsonObject {
    put("ok", false)
    put("error", message)
}

// The manager holds the exclusive home lock. Publish only after restricting the empty file.
private fun publish(path: Path, port: Int, key: ByteArray) {
    val tmp = Files.createTempFile(path.parent, ".agent-", ".tmp")
    try {
        val view = Files.getFileAttributeView(tmp, AclFileAttributeView::class.java, NOFOLLOW_LINKS)
        if (view == null) {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
        } else {
            val owner = view.owner
            check(owner !is GroupPrincipal) { "A private per-user session file is required." }
            val grant =
                AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(AclEntryPermission.values().toSet())
                    .build()
            view.acl = listOf(grant)
            check(view.acl.singleOrNull()?.principal() == owner) {
                "Could not protect the session file."
            }
        }
        DataOutputStream(Files.newOutputStream(tmp, NOFOLLOW_LINKS)).use {
            it.writeInt(port)
            it.write(key)
        }
        Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(tmp)
    }
}

private fun DataInputStream.frame(limit: Int): JsonObject {
    val length = readInt()
    require(length in 1..limit)
    val bytes = ByteArray(length)
    readFully(bytes)
    return Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
}

private fun DataOutputStream.frame(bytes: ByteArray) {
    writeInt(bytes.size)
    write(bytes)
    flush()
}

/**
 * One listener per grant. Stop closes admission immediately without interrupting an active write.
 */
class AgentTransport(
    home: Path,
    private val handle: suspend (command: String, args: JsonObject) -> JsonObject,
) : AutoCloseable {
    private val path = home.resolve(DISCOVERY)
    private var listener: ServerSocket? = null

    @Synchronized
    fun start() {
        check(listener == null)
        val key = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        val server = ServerSocket(0, 8, loopback)
        try {
            publish(path, server.localPort, key)
            listener = server
            thread(isDaemon = true, name = "NNOMM agent") {
                val timer = Timer("NNOMM agent I/O", true)
                try {
                    while (!server.isClosed) {
                        val socket =
                            try {
                                server.accept()
                            } catch (_: java.io.IOException) {
                                break
                            }
                        // Malformed or disconnected clients cannot take down the listener.
                        runCatching { socket.use { serve(server, it, timer, key) } }
                    }
                } finally {
                    timer.cancel()
                    synchronized(this) { if (listener === server) close() }
                }
            }
        } catch (e: Exception) {
            server.close()
            close()
            throw e
        }
    }

    private fun serve(server: ServerSocket, socket: Socket, timer: Timer, key: ByteArray) {
        // Absolute bounds include partial frames and clients that stop reading the reply.
        val readDeadline = timer.schedule(3000L) { runCatching { socket.close() } }
        val request =
            try {
                val input = DataInputStream(socket.getInputStream())
                val supplied = ByteArray(KEY_BYTES)
                input.readFully(supplied)
                if (!MessageDigest.isEqual(key, supplied)) return
                // The client must not queue a mutation behind a previous slow operation. It sends
                // the command only once this listener has admitted it and can service the request.
                socket.getOutputStream().write(1)
                input.frame(REQUEST_LIMIT)
            } finally {
                readDeadline.cancel()
            }
        val command = request.getValue("command").jsonPrimitive.content
        require(commandName.matches(command))
        val args = request.getValue("args").jsonObject
        if (server.isClosed) return
        val reply = runBlocking { handle(command, args) }
        val bytes = reply.toString().encodeToByteArray()
        val writeDeadline = timer.schedule(5000L) { runCatching { socket.close() } }
        try {
            val out = DataOutputStream(socket.getOutputStream())
            out.frame(
                if (bytes.size <= RESPONSE_LIMIT) bytes
                else transportError(UNKNOWN_RESULT).toString().encodeToByteArray()
            )
        } finally {
            writeDeadline.cancel()
        }
    }

    @Synchronized
    override fun close() {
        val server = listener ?: return
        listener = null
        server.close()
        runCatching { Files.deleteIfExists(path) }
    }
}

/** CLI only. Never opens a manager, creates a home, grants access or retries an action. */
fun agentCli(
    args: Array<String>,
    home: Path,
    input: InputStream = System.`in`,
    output: PrintStream = System.out,
): Int {
    fun result(reply: JsonObject, code: Int): Int {
        output.write((reply.toString() + "\n").encodeToByteArray())
        output.flush()
        return code
    }
    val command = args.firstOrNull().orEmpty()
    val options = args.drop(1)
    if (
        !commandName.matches(command) ||
            options.distinct().size != options.size ||
            options.any { it != "--json" && it != "--stdin" }
    )
        return result(transportError("Usage: agent <command> [--json] [--stdin]"), 2)

    val request =
        try {
            val payload =
                if ("--stdin" in options) {
                    val bytes = input.readNBytes(REQUEST_LIMIT + 1)
                    require(bytes.size <= REQUEST_LIMIT)
                    Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
                        .jsonObject
                } else JsonObject(emptyMap())
            buildJsonObject {
                    put("command", command)
                    put("args", payload)
                }
                .toString()
                .encodeToByteArray()
                .also { require(it.size <= REQUEST_LIMIT) }
        } catch (_: Exception) {
            return result(
                transportError("Expected one UTF-8 JSON object. Maximum request size is 1 MiB."),
                2,
            )
        }

    var sent = false
    return try {
        val file = home.resolve(DISCOVERY)
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        val key = ByteArray(KEY_BYTES)
        val port =
            DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS)).use {
                val port = it.readInt()
                it.readFully(key)
                require(it.read() == -1)
                port
            }
        Socket().use { socket ->
            socket.connect(InetSocketAddress(loopback, port), 2000)
            val out = DataOutputStream(socket.getOutputStream())
            val replyStream = DataInputStream(socket.getInputStream())
            out.write(key)
            socket.soTimeout = 5000
            try {
                require(replyStream.read() == 1)
            } catch (_: java.net.SocketTimeoutException) {
                return result(transportError("NNOMM is busy. No action was sent."), 3)
            }
            socket.soTimeout = 120_000
            sent = true
            out.frame(request)
            val reply = replyStream.frame(RESPONSE_LIMIT)
            result(reply, if (reply["ok"] == JsonPrimitive(true)) 0 else 1)
        }
    } catch (_: Exception) {
        result(transportError(if (sent) UNKNOWN_RESULT else "No active NNOMM agent session."), 3)
    }
}
