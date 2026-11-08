package site.gwghome.aicontrol.tv

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.math.min

interface AdbDevice : Closeable {
    fun shell(script: String, maxOutputBytes: Int = DEFAULT_SHELL_OUTPUT_LIMIT): String
    fun push(path: String, data: ByteArray, mode: Int = 0x81a4, modifiedSeconds: Int = currentUnixSeconds())
    fun pull(path: String, maxBytes: Int): ByteArray

    companion object {
        const val DEFAULT_SHELL_OUTPUT_LIMIT = 1024 * 1024

        private fun currentUnixSeconds(): Int = (System.currentTimeMillis() / 1000L).toInt()
    }
}

open class AdbException(message: String, cause: Throwable? = null) : IOException(message, cause)
class AdbAuthenticationException(message: String) : AdbException(message)
class AdbProtocolException(message: String) : AdbException(message)
class AdbShellException(val exitCode: Int, val output: String) :
    AdbException("ADB shell exited with $exitCode${if (output.isBlank()) "" else ": $output"}")

class AdbClient private constructor(
    private val socket: Socket,
    private val identity: AdbIdentity,
) : AdbDevice {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private var nextLocalId = 1
    private var peerMaxData = MAX_PAYLOAD
    var peerBanner: String = ""
        private set

    override fun shell(script: String, maxOutputBytes: Int): String {
        require(maxOutputBytes in 1..MAX_SHELL_OUTPUT)
        val wrapped = buildString {
            append("(\n")
            append(script)
            append("\n); rc=\$?; printf '\\n")
            append(EXIT_MARKER)
            append("%s__\\n' \"\$rc\"; exit \"\$rc\"")
        }
        val command = "sh -c ${shellQuote(wrapped)}"
        val raw = executeShell(command, maxOutputBytes)
        val match = EXIT_PATTERN.matchEntire(raw)
            ?: throw AdbProtocolException("ADB shell closed without an exit marker")
        val code = match.groupValues[2].toIntOrNull()
            ?: throw AdbProtocolException("Invalid ADB shell exit code")
        val cleanOutput = match.groupValues[1].trimEnd('\r', '\n')
        if (code != 0) throw AdbShellException(code, cleanOutput)
        return cleanOutput
    }

    override fun push(path: String, data: ByteArray, mode: Int, modifiedSeconds: Int) {
        require(path.isNotBlank() && !path.contains('\u0000'))
        val stream = openStream("sync:")
        try {
            stream.writeSync(SYNC_SEND, "$path,$mode".toByteArray(StandardCharsets.UTF_8))
            var offset = 0
            while (offset < data.size) {
                val size = min(SYNC_DATA_MAX, data.size - offset)
                stream.writeSync(SYNC_DATA, data.copyOfRange(offset, offset + size))
                offset += size
            }
            stream.writeSyncValue(SYNC_DONE, modifiedSeconds)
            val reader = StreamReader(stream)
            when (reader.readId()) {
                SYNC_OKAY -> {
                    val length = reader.readLength()
                    if (length > 0) reader.readBytes(length)
                }
                SYNC_FAIL -> throw AdbProtocolException(
                    "ADB push failed: ${reader.readBytes(reader.readLength()).toString(StandardCharsets.UTF_8)}",
                )
                else -> throw AdbProtocolException("Unexpected ADB push response")
            }
            stream.closeGracefully()
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun pull(path: String, maxBytes: Int): ByteArray {
        require(path.isNotBlank() && !path.contains('\u0000'))
        require(maxBytes > 0)
        val stream = openStream("sync:")
        try {
            stream.writeSync(SYNC_RECV, path.toByteArray(StandardCharsets.UTF_8))
            val reader = StreamReader(stream)
            val result = ByteArrayOutputStream(min(maxBytes, 64 * 1024))
            while (true) {
                when (reader.readId()) {
                    SYNC_DATA -> {
                        val length = reader.readLength()
                        if (length !in 0..SYNC_DATA_MAX || result.size().toLong() + length > maxBytes) {
                            throw AdbProtocolException("ADB pull exceeded the configured limit")
                        }
                        result.write(reader.readBytes(length))
                    }
                    SYNC_DONE -> {
                        reader.readLength()
                        stream.closeGracefully()
                        return result.toByteArray()
                    }
                    SYNC_FAIL -> throw AdbProtocolException(
                        "ADB pull failed: ${reader.readBytes(reader.readLength()).toString(StandardCharsets.UTF_8)}",
                    )
                    else -> throw AdbProtocolException("Unexpected ADB pull response")
                }
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }

    private fun connect() {
        send(Packet(CMD_CNXN, ADB_VERSION, MAX_PAYLOAD, "host::\u0000".toByteArray(StandardCharsets.UTF_8)))
        var sentSignature = false
        while (true) {
            val packet = receive()
            when (packet.command) {
                CMD_CNXN -> {
                    peerMaxData = packet.arg1.coerceIn(1, MAX_PAYLOAD)
                    peerBanner = packet.payload.toString(StandardCharsets.UTF_8).trimEnd('\u0000')
                    return
                }
                CMD_AUTH -> {
                    if (packet.arg0 != AUTH_TOKEN || packet.payload.size != AUTH_TOKEN_SIZE) {
                        throw AdbAuthenticationException("Unsupported ADB authentication challenge")
                    }
                    if (!sentSignature) {
                        send(Packet(CMD_AUTH, AUTH_SIGNATURE, 0, identity.signToken(packet.payload)))
                        sentSignature = true
                    } else {
                        send(Packet(CMD_AUTH, AUTH_RSAPUBLICKEY, 0, identity.publicKeyPayload()))
                    }
                }
                CMD_STLS -> throw AdbAuthenticationException(
                    "This TV requires TLS wireless debugging; the built-in client currently supports traditional TCP ADB only",
                )
                else -> throw AdbProtocolException("Unexpected command during ADB connection: ${packet.command.name()}")
            }
        }
    }

    private fun executeShell(command: String, maxOutputBytes: Int): String {
        val stream = openStream("shell:$command")
        val result = ByteArrayOutputStream()
        while (true) {
            val chunk = stream.readChunk() ?: break
            if (result.size().toLong() + chunk.size > maxOutputBytes) {
                close()
                throw AdbProtocolException("ADB shell output exceeded $maxOutputBytes bytes")
            }
            result.write(chunk)
        }
        return result.toByteArray().toString(StandardCharsets.UTF_8)
    }

    private fun openStream(destination: String): AdbStream {
        val localId = nextLocalId++
        send(
            Packet(
                CMD_OPEN,
                localId,
                0,
                (destination + '\u0000').toByteArray(StandardCharsets.UTF_8),
            ),
        )
        while (true) {
            val packet = receive()
            when (packet.command) {
                CMD_OKAY -> {
                    if (packet.arg1 != localId || packet.arg0 <= 0) {
                        throw AdbProtocolException("ADB stream identifier mismatch")
                    }
                    return AdbStream(localId, packet.arg0)
                }
                CMD_CLSE -> throw AdbProtocolException("ADB rejected stream: $destination")
                CMD_STLS -> throw AdbAuthenticationException("TLS ADB is not supported")
                else -> throw AdbProtocolException("Unexpected response to ADB OPEN: ${packet.command.name()}")
            }
        }
    }

    private fun send(packet: Packet) {
        if (packet.payload.size > MAX_PAYLOAD) {
            throw AdbProtocolException("ADB packet payload exceeded $MAX_PAYLOAD bytes")
        }
        val checksum = packet.payload.fold(0L) { total, byte -> total + (byte.toInt() and 0xff) }.toInt()
        val header = ByteArray(HEADER_SIZE)
        header.putIntLe(0, packet.command)
        header.putIntLe(4, packet.arg0)
        header.putIntLe(8, packet.arg1)
        header.putIntLe(12, packet.payload.size)
        header.putIntLe(16, checksum)
        header.putIntLe(20, packet.command.inv())
        synchronized(output) {
            output.write(header)
            output.write(packet.payload)
            output.flush()
        }
    }

    private fun receive(): Packet {
        val header = input.readExactly(HEADER_SIZE)
        val command = header.intLe(0)
        val arg0 = header.intLe(4)
        val arg1 = header.intLe(8)
        val length = header.intLe(12)
        val checksum = header.intLe(16)
        val magic = header.intLe(20)
        if (magic != command.inv()) throw AdbProtocolException("Invalid ADB packet magic")
        if (length !in 0..MAX_PAYLOAD) throw AdbProtocolException("Invalid ADB payload length: $length")
        val payload = input.readExactly(length)
        val actualChecksum = payload.fold(0L) { total, byte -> total + (byte.toInt() and 0xff) }.toInt()
        if (checksum != actualChecksum) throw AdbProtocolException("Invalid ADB payload checksum")
        return Packet(command, arg0, arg1, payload)
    }

    private inner class AdbStream(
        private val localId: Int,
        private val remoteId: Int,
    ) {
        private var closed = false

        fun writeFully(data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                val length = min(peerMaxData, data.size - offset)
                send(Packet(CMD_WRTE, localId, remoteId, data.copyOfRange(offset, offset + length)))
                awaitReady()
                offset += length
            }
        }

        fun writeSync(id: Int, payload: ByteArray) {
            val frame = ByteArray(8 + payload.size)
            frame.putIntLe(0, id)
            frame.putIntLe(4, payload.size)
            payload.copyInto(frame, 8)
            writeFully(frame)
        }

        fun writeSyncValue(id: Int, value: Int) {
            val frame = ByteArray(8)
            frame.putIntLe(0, id)
            frame.putIntLe(4, value)
            writeFully(frame)
        }

        fun readChunk(): ByteArray? {
            if (closed) return null
            while (true) {
                val packet = receiveForStream()
                when (packet.command) {
                    CMD_WRTE -> {
                        send(Packet(CMD_OKAY, localId, remoteId, EMPTY))
                        return packet.payload
                    }
                    CMD_CLSE -> {
                        send(Packet(CMD_CLSE, localId, remoteId, EMPTY))
                        closed = true
                        return null
                    }
                    CMD_OKAY -> Unit
                    else -> throw AdbProtocolException("Unexpected ADB stream packet: ${packet.command.name()}")
                }
            }
        }

        fun closeGracefully() {
            if (closed) return
            send(Packet(CMD_CLSE, localId, remoteId, EMPTY))
            while (true) {
                val packet = receiveForStream()
                when (packet.command) {
                    CMD_CLSE -> {
                        closed = true
                        return
                    }
                    CMD_WRTE -> send(Packet(CMD_OKAY, localId, remoteId, EMPTY))
                    CMD_OKAY -> Unit
                    else -> throw AdbProtocolException("Unexpected packet while closing ADB stream")
                }
            }
        }

        private fun awaitReady() {
            while (true) {
                val packet = receiveForStream()
                when (packet.command) {
                    CMD_OKAY -> return
                    CMD_WRTE -> {
                        send(Packet(CMD_OKAY, localId, remoteId, EMPTY))
                        throw AdbProtocolException("ADB peer wrote data before acknowledging the request")
                    }
                    CMD_CLSE -> {
                        closed = true
                        throw AdbProtocolException("ADB stream closed while writing")
                    }
                    else -> throw AdbProtocolException("Unexpected ADB write response")
                }
            }
        }

        private fun receiveForStream(): Packet {
            val packet = receive()
            if (packet.arg1 != localId || (packet.arg0 != remoteId && packet.arg0 != 0)) {
                throw AdbProtocolException("ADB stream packet used unexpected identifiers")
            }
            return packet
        }
    }

    private class StreamReader(private val stream: AdbStream) {
        private var buffer = EMPTY
        private var offset = 0

        fun readId(): Int = readBytes(4).intLe(0)
        fun readLength(): Int = readBytes(4).intLe(0).also {
            if (it < 0 || it > MAX_SYNC_RESPONSE) throw AdbProtocolException("Invalid ADB sync length: $it")
        }

        fun readBytes(length: Int): ByteArray {
            require(length >= 0)
            val result = ByteArray(length)
            var written = 0
            while (written < length) {
                if (offset == buffer.size) {
                    buffer = stream.readChunk() ?: throw EOFException("ADB sync stream ended early")
                    offset = 0
                }
                val count = min(length - written, buffer.size - offset)
                buffer.copyInto(result, written, offset, offset + count)
                offset += count
                written += count
            }
            return result
        }
    }

    private data class Packet(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    companion object {
        fun connect(
            host: String,
            port: Int,
            identity: AdbIdentity,
            connectTimeoutMillis: Int = 5_000,
            readTimeoutMillis: Int = 60_000,
            socketReady: (Closeable) -> Unit = {},
        ): AdbClient {
            require(host.isNotBlank())
            require(port in 1..65535)
            require(connectTimeoutMillis > 0 && readTimeoutMillis > 0)
            val socket = Socket()
            try {
                socketReady(socket)
                socket.tcpNoDelay = true
                socket.soTimeout = readTimeoutMillis
                socket.connect(InetSocketAddress(host, port), connectTimeoutMillis)
                return AdbClient(socket, identity).also { it.connect() }
            } catch (error: Throwable) {
                runCatching { socket.close() }
                throw error
            }
        }

        internal fun shellQuote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

        private const val ADB_VERSION = 0x01000000
        private const val MAX_PAYLOAD = 4096
        private const val MAX_SHELL_OUTPUT = 4 * 1024 * 1024
        private const val HEADER_SIZE = 24
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3
        private const val AUTH_TOKEN_SIZE = 20
        private const val SYNC_DATA_MAX = 64 * 1024
        private const val MAX_SYNC_RESPONSE = 16 * 1024 * 1024
        private const val EXIT_MARKER = "__AI_CONTROL_EXIT_"
        private val EXIT_PATTERN = Regex("(?s)^(.*)\\r?\\n${EXIT_MARKER}([0-9]+)__\\r?\\n?$")
        private val EMPTY = ByteArray(0)

        private const val CMD_CNXN = 0x4e584e43
        private const val CMD_AUTH = 0x48545541
        private const val CMD_OPEN = 0x4e45504f
        private const val CMD_OKAY = 0x59414b4f
        private const val CMD_CLSE = 0x45534c43
        private const val CMD_WRTE = 0x45545257
        private const val CMD_STLS = 0x534c5453

        private const val SYNC_SEND = 0x444e4553
        private const val SYNC_RECV = 0x56434552
        private const val SYNC_DATA = 0x41544144
        private const val SYNC_DONE = 0x454e4f44
        private const val SYNC_OKAY = 0x59414b4f
        private const val SYNC_FAIL = 0x4c494146
    }
}

private fun java.io.InputStream.readExactly(length: Int): ByteArray {
    val result = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val count = read(result, offset, length - offset)
        if (count < 0) throw EOFException("ADB connection closed")
        offset += count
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

private fun Int.name(): String = ByteArray(4) { index -> (this ushr (index * 8)).toByte() }
    .toString(StandardCharsets.US_ASCII)

private fun currentUnixSeconds(): Int = (System.currentTimeMillis() / 1000L).toInt()
