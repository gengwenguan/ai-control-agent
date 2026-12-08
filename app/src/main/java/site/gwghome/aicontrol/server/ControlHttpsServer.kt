package site.gwghome.aicontrol.server

import fi.iki.elonen.NanoHTTPD
import site.gwghome.aicontrol.certificates.CertificateMaterial
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLSocket

/** Only transport is separate. Routes, action locks, frames and request cache belong to the HTTP server. */
internal class ControlHttpsServer(
    private val delegate: ControlHttpServer,
    initial: CertificateMaterial,
) : NanoHTTPD(ControlHttpServer.DEFAULT_HOST, PORT) {
    @Volatile var material: CertificateMaterial = initial

    init {
        setServerSocketFactory {
            object : ServerSocket() {
                override fun accept(): Socket {
                    while (true) {
                        val socket = super.accept()
                        val current = material
                        if (System.currentTimeMillis() >= current.leaf.notAfter.time) {
                            socket.close()
                            continue
                        }
                        try {
                            return (current.context.socketFactory.createSocket(
                                socket, socket.inetAddress.hostAddress, socket.port, true,
                            ) as SSLSocket).apply {
                                useClientMode = false
                                enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                            }
                        } catch (_: Exception) {
                            // A bad connection must not terminate the accept loop.
                            socket.close()
                        }
                    }
                }
            }
        }
    }

    val usable: Boolean get() = isAlive && System.currentTimeMillis() < material.leaf.notAfter.time

    override fun serve(session: IHTTPSession): Response = delegate.serve(session)

    override fun createClientHandler(acceptSocket: Socket, inputStream: InputStream): ClientHandler =
        object : ClientHandler(inputStream, acceptSocket) {
            override fun close() {
                runCatching { acceptSocket.close() }
                runCatching { inputStream.close() }
            }

            override fun run() {
                val temporary = DefaultTempFileManager()
                try {
                    // Avoid reverse DNS just as on the HTTP control listener.
                    // NanoWSD's Upgrade response blocks here until the WebSocket closes.
                    delegate.executeConnection(acceptSocket, inputStream, temporary)
                } catch (_: Exception) {
                    // HTTP errors are rendered by the shared router; TLS/connection failures simply close.
                } finally {
                    temporary.clear()
                    close()
                    asyncRunner.closed(this)
                }
            }
        }

    companion object {
        const val PORT = 9443
    }
}
