package site.gwghome.aicontrol.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AdbClientIntegrationTest {
    @Test
    fun authenticatesAndTransfersShellPushAndPull() {
        val pushed = AtomicReference<ByteArray>()
        val server = FakeAdbServer { socket ->
            authenticate(socket)
            serveShell(socket, "hello\n__AI_CONTROL_EXIT_0__\n")
            pushed.set(servePush(socket))
            servePull(socket, "pulled-from-tv".toByteArray())
        }
        val identity = AdbIdentity.generate()
        val upload = ByteArray(10_000) { (it % 251).toByte() }

        AdbClient.connect("127.0.0.1", server.port, identity).use { client ->
            assertEquals("hello", client.shell("echo hello"))
            client.push("/data/local/tmp/test.apk", upload)
            assertArrayEquals("pulled-from-tv".toByteArray(), client.pull("/data/local/tmp/test.apk", 1024))
        }

        server.await()
        assertArrayEquals(upload, pushed.get())
    }

    @Test
    fun reportsRemoteShellExitCode() {
        val server = FakeAdbServer { socket ->
            authenticate(socket, requirePublicKey = false)
            serveShell(socket, "permission denied\n__AI_CONTROL_EXIT_7__\n")
        }

        AdbClient.connect("127.0.0.1", server.port, AdbIdentity.generate()).use { client ->
            try {
                client.shell("false")
                fail("Expected shell failure")
            } catch (error: AdbShellException) {
                assertEquals(7, error.exitCode)
                assertEquals("permission denied", error.output)
            }
        }
        server.await()
    }

    @Test
    fun readTimeoutBoundsAuthenticationWait() {
        val server = FakeAdbServer { socket ->
            socket.readPacket()
            Thread.sleep(500)
        }

        try {
            AdbClient.connect(
                "127.0.0.1",
                server.port,
                AdbIdentity.generate(),
                readTimeoutMillis = 100,
            )
            fail("Expected timeout")
        } catch (_: SocketTimeoutException) {
            // Expected.
        }
        server.await()
    }

    @Test
    fun closingObservedSocketCancelsAuthentication() {
        val socketReference = AtomicReference<Closeable>()
        val socketReady = CountDownLatch(1)
        val server = FakeAdbServer { socket ->
            runCatching {
                socket.readPacket()
                socket.readPacket()
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Throwable?> {
                runCatching {
                    AdbClient.connect(
                        "127.0.0.1",
                        server.port,
                        AdbIdentity.generate(),
                        readTimeoutMillis = 10_000,
                        socketReady = {
                            socketReference.set(it)
                            socketReady.countDown()
                        },
                    )
                }.exceptionOrNull()
            }
            assertTrue(socketReady.await(2, TimeUnit.SECONDS))
            assertTrue(server.awaitConnection())
            socketReference.get().close()
            val error = result.get(2, TimeUnit.SECONDS)
            assertTrue(error is SocketException)
        } finally {
            executor.shutdownNow()
        }
        server.await()
    }

    private fun authenticate(socket: Socket, requirePublicKey: Boolean = true) {
        val connect = socket.readPacket()
        assertEquals(CMD_CNXN, connect.command)
        val token = ByteArray(20) { (it + 1).toByte() }
        socket.sendPacket(CMD_AUTH, AUTH_TOKEN, 0, token)
        val signature = socket.readPacket()
        assertEquals(CMD_AUTH, signature.command)
        assertEquals(AUTH_SIGNATURE, signature.arg0)
        assertEquals(256, signature.payload.size)
        if (requirePublicKey) {
            socket.sendPacket(CMD_AUTH, AUTH_TOKEN, 0, token.reversedArray())
            val publicKey = socket.readPacket()
            assertEquals(CMD_AUTH, publicKey.command)
            assertEquals(AUTH_RSAPUBLICKEY, publicKey.arg0)
            assertEquals(0, publicKey.payload.last().toInt())
            assertTrue(publicKey.payload.toString(StandardCharsets.US_ASCII).contains(" ai-control@android"))
        }
        socket.sendPacket(CMD_CNXN, ADB_VERSION, MAX_PAYLOAD, "device::fake\u0000".toByteArray())
    }

    private fun serveShell(socket: Socket, output: String) {
        val open = socket.readPacket()
        assertEquals(CMD_OPEN, open.command)
        assertTrue(open.payload.toString(StandardCharsets.UTF_8).startsWith("shell:"))
        val localId = open.arg0
        val remoteId = 101
        socket.sendPacket(CMD_OKAY, remoteId, localId)
        socket.sendPacket(CMD_WRTE, remoteId, localId, output.toByteArray())
        assertEquals(CMD_OKAY, socket.readPacket().command)
        socket.sendPacket(CMD_CLSE, remoteId, localId)
        assertEquals(CMD_CLSE, socket.readPacket().command)
    }

    private fun servePush(socket: Socket): ByteArray {
        val open = socket.readPacket()
        assertEquals("sync:\u0000", open.payload.toString(StandardCharsets.UTF_8))
        val localId = open.arg0
        val remoteId = 102
        socket.sendPacket(CMD_OKAY, remoteId, localId)
        val sync = ByteArrayOutputStream()
        while (true) {
            val write = socket.readPacket()
            assertEquals(CMD_WRTE, write.command)
            sync.write(write.payload)
            socket.sendPacket(CMD_OKAY, remoteId, localId)
            if (sync.toByteArray().hasCompleteSyncDone()) break
        }
        val frames = sync.toByteArray()
        var offset = 0
        assertEquals(SYNC_SEND, frames.intLe(offset))
        val sendLength = frames.intLe(offset + 4)
        offset += 8 + sendLength
        val uploaded = ByteArrayOutputStream()
        while (frames.intLe(offset) == SYNC_DATA) {
            val length = frames.intLe(offset + 4)
            uploaded.write(frames, offset + 8, length)
            offset += 8 + length
        }
        assertEquals(SYNC_DONE, frames.intLe(offset))
        socket.sendPacket(CMD_WRTE, remoteId, localId, syncFrame(SYNC_OKAY, ByteArray(0)))
        assertEquals(CMD_OKAY, socket.readPacket().command)
        assertEquals(CMD_CLSE, socket.readPacket().command)
        socket.sendPacket(CMD_CLSE, remoteId, localId)
        return uploaded.toByteArray()
    }

    private fun servePull(socket: Socket, content: ByteArray) {
        val open = socket.readPacket()
        val localId = open.arg0
        val remoteId = 103
        socket.sendPacket(CMD_OKAY, remoteId, localId)
        val request = socket.readPacket()
        assertEquals(CMD_WRTE, request.command)
        assertEquals(SYNC_RECV, request.payload.intLe(0))
        socket.sendPacket(CMD_OKAY, remoteId, localId)
        val response = syncFrame(SYNC_DATA, content) + syncFrame(SYNC_DONE, ByteArray(0))
        socket.sendPacket(CMD_WRTE, remoteId, localId, response)
        assertEquals(CMD_OKAY, socket.readPacket().command)
        assertEquals(CMD_CLSE, socket.readPacket().command)
        socket.sendPacket(CMD_CLSE, remoteId, localId)
    }

    private class FakeAdbServer(private val handler: (Socket) -> Unit) {
        private val server = ServerSocket(0, 1)
        private val failure = AtomicReference<Throwable>()
        private val accepted = CountDownLatch(1)
        val port: Int = server.localPort
        private val thread = Thread({
            try {
                server.accept().use {
                    accepted.countDown()
                    handler(it)
                }
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                runCatching { server.close() }
            }
        }, "fake-adbd").apply {
            isDaemon = true
            start()
        }

        fun awaitConnection(): Boolean = accepted.await(2, TimeUnit.SECONDS)

        fun await() {
            thread.join(3_000)
            if (thread.isAlive) fail("Fake ADB server did not finish")
            failure.get()?.let { throw AssertionError("Fake ADB server failed", it) }
        }
    }

    private data class Packet(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    private fun Socket.readPacket(): Packet {
        val header = getInputStream().readExactly(24)
        val command = header.intLe(0)
        val length = header.intLe(12)
        val payload = getInputStream().readExactly(length)
        assertEquals(command.inv(), header.intLe(20))
        assertEquals(payload.sumOf { it.toInt() and 0xff }, header.intLe(16))
        return Packet(command, header.intLe(4), header.intLe(8), payload)
    }

    private fun Socket.sendPacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) {
        val header = ByteArray(24)
        header.putIntLe(0, command)
        header.putIntLe(4, arg0)
        header.putIntLe(8, arg1)
        header.putIntLe(12, payload.size)
        header.putIntLe(16, payload.sumOf { it.toInt() and 0xff })
        header.putIntLe(20, command.inv())
        getOutputStream().write(header)
        getOutputStream().write(payload)
        getOutputStream().flush()
    }

    private fun syncFrame(id: Int, payload: ByteArray): ByteArray =
        ByteArray(8 + payload.size).also {
            it.putIntLe(0, id)
            it.putIntLe(4, payload.size)
            payload.copyInto(it, 8)
        }

    private fun ByteArray.hasCompleteSyncDone(): Boolean {
        var offset = 0
        while (offset + 8 <= size) {
            val id = intLe(offset)
            val length = intLe(offset + 4)
            if (id == SYNC_DONE) return true
            if (length < 0 || offset + 8 + length > size) return false
            offset += 8 + length
        }
        return false
    }

    private fun java.io.InputStream.readExactly(length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = read(result, offset, length - offset)
            if (read < 0) throw EOFException()
            offset += read
        }
        return result
    }

    private fun ByteArray.putIntLe(offset: Int, value: Int) {
        repeat(4) { this[offset + it] = (value ushr (it * 8)).toByte() }
    }

    private fun ByteArray.intLe(offset: Int): Int =
        (this[offset].toInt() and 0xff) or
            ((this[offset + 1].toInt() and 0xff) shl 8) or
            ((this[offset + 2].toInt() and 0xff) shl 16) or
            ((this[offset + 3].toInt() and 0xff) shl 24)

    private companion object {
        const val ADB_VERSION = 0x01000000
        const val MAX_PAYLOAD = 4096
        const val CMD_CNXN = 0x4e584e43
        const val CMD_AUTH = 0x48545541
        const val CMD_OPEN = 0x4e45504f
        const val CMD_OKAY = 0x59414b4f
        const val CMD_CLSE = 0x45534c43
        const val CMD_WRTE = 0x45545257
        const val AUTH_TOKEN = 1
        const val AUTH_SIGNATURE = 2
        const val AUTH_RSAPUBLICKEY = 3
        const val SYNC_SEND = 0x444e4553
        const val SYNC_RECV = 0x56434552
        const val SYNC_DATA = 0x41544144
        const val SYNC_DONE = 0x454e4f44
        const val SYNC_OKAY = 0x59414b4f
    }
}
