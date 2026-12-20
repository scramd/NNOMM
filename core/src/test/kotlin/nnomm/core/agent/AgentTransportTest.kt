package nnomm.core.agent

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.serialization.json.*

class AgentTransportTest {
    private val home = Files.createTempDirectory("nnomm-agent-test")
    private val file = home.resolve(".agent-session")
    private val calls = AtomicInteger()
    private val ok = buildJsonObject { put("ok", true) }

    @AfterTest
    fun cleanup() {
        home.toFile().deleteRecursively()
    }

    private fun cli(vararg args: String, data: String = ""): Pair<Int, JsonObject> {
        val out = ByteArrayOutputStream()
        val code = agentCli(arrayOf(*args), home, data.byteInputStream(), PrintStream(out))
        val reply = Json.parseToJsonElement(out.toString(Charsets.UTF_8)).jsonObject
        assertEquals(code == 0, reply["ok"]?.jsonPrimitive?.boolean)
        return code to reply
    }

    @Test
    fun offUntilStartedAndPrivateUntilStopped() {
        val transport =
            AgentTransport(home) { command, payload ->
                calls.incrementAndGet()
                buildJsonObject {
                    put("ok", command == "batch")
                    put("payload", payload)
                }
            }
        assertEquals(3, cli("help", "--json").first)
        assertFalse(Files.exists(file))
        transport.use {
            it.start()
            val acl = Files.getFileAttributeView(file, AclFileAttributeView::class.java)
            if (acl != null) {
                assertEquals(acl.owner, acl.acl.single().principal())
            } else {
                assertEquals(
                    PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(file),
                )
            }
            val (code, response) = cli("batch", "--stdin", "--json", data = """{"name":"für 家"}""")
            assertEquals(0, code)
            assertEquals(
                "für 家",
                response.getValue("payload").jsonObject.getValue("name").jsonPrimitive.content,
            )
            assertEquals(1, cli("status", "--json").first)
            assertEquals(2, calls.get())
        }
        assertFalse(Files.exists(file))
        assertEquals(3, cli("status").first)
        assertEquals(2, calls.get())
    }

    @Test
    fun invalidArgumentsAndOversizedInputNeverReachTheManager() {
        AgentTransport(home) { _, _ ->
                calls.incrementAndGet()
                ok
            }
            .use {
                it.start()
                assertEquals(2, cli("batch", "--unknown").first)
                assertEquals(2, cli("batch", "--stdin", "--stdin").first)
                assertEquals(2, cli("batch", "--stdin", data = "[]").first)
                assertEquals(
                    2,
                    cli("batch", "--stdin", data = " ".repeat(1024 * 1024) + "{}").first,
                )
                assertEquals(0, calls.get())
            }
    }

    @Test
    fun incompleteReplyDoesNotRepeatAnActionOrExposeTheException() {
        AgentTransport(home) { command, _ ->
                calls.incrementAndGet()
                if (command == "batch") error("private detail")
                ok
            }
            .use {
                it.start()
                val (code, response) = cli("batch")
                assertEquals(3, code)
                assertContains(
                    response.getValue("error").jsonPrimitive.content,
                    "Check the current state",
                )
                assertFalse("private detail" in response.toString())
                assertEquals(1, calls.get())
                assertEquals(0, cli("status").first)
            }
    }

    @Test
    fun staleKeyAndMalformedFramesCannotDispatchOrStopNewSession() {
        fun newSession() =
            AgentTransport(home) { _, _ ->
                calls.incrementAndGet()
                ok
            }
        val old =
            newSession().use {
                it.start()
                Files.readAllBytes(file).drop(4).toByteArray()
            }
        newSession().use {
            it.start()
            val current = ByteArray(32)
            val port =
                DataInputStream(Files.newInputStream(file)).use { data ->
                    val port = data.readInt()
                    data.readFully(current)
                    port
                }
            assertFalse(old.contentEquals(current))
            fun send(key: ByteArray, length: Int, bytes: ByteArray) {
                Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
                    socket.soTimeout = 5000
                    val out = DataOutputStream(socket.getOutputStream())
                    out.write(key)
                    val admission = socket.getInputStream().read()
                    if (key === old) {
                        assertEquals(-1, admission)
                        return
                    }
                    assertEquals(1, admission)
                    out.writeInt(length)
                    out.write(bytes)
                }
            }
            val valid = """{"command":"help","args":{}}""".encodeToByteArray()
            send(old, valid.size, valid)
            send(current, Int.MAX_VALUE, byteArrayOf())
            send(current, 3, "bad".encodeToByteArray())
            assertEquals(0, cli("help").first)
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun stopRevokesAdmissionWhileTheCurrentRequestFinishes() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val transport =
            AgentTransport(home) { _, _ ->
                calls.incrementAndGet()
                entered.countDown()
                check(finish.await(10, TimeUnit.SECONDS))
                ok
            }
        transport.use {
            it.start()
            val code = AtomicInteger(-1)
            val client = thread { code.set(cli("batch").first) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                transport.close()
                assertEquals(3, cli("batch").first)
                assertEquals(1, calls.get())
            } finally {
                finish.countDown()
                client.join(5000)
            }
            assertEquals(0, code.get())
        }
    }
}
