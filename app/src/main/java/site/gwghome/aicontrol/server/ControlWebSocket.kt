package site.gwghome.aicontrol.server

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import site.gwghome.aicontrol.control.ControlBackend
import java.io.IOException
import java.net.Socket

internal class ControlWebSocket(
    handshake: NanoHTTPD.IHTTPSession,
    private val socket: Socket,
    instanceId: String,
    server: ControlHttpServer,
    backend: ControlBackend,
) : NanoWSD.WebSocket(handshake) {
    private val session = ControlSession(instanceId, server, backend, { send(it) }, { socket.close() })

    override fun onOpen() {
        socket.tcpNoDelay = true
        socket.soTimeout = 10_000
        session.start()
    }

    override fun onMessage(message: NanoWSD.WebSocketFrame) {
        if (message.opCode == NanoWSD.WebSocketFrame.OpCode.Text && message.binaryPayload.size <= 16 * 1024) {
            session.receive(message.textPayload)
        } else session.close()
    }

    override fun onPong(pong: NanoWSD.WebSocketFrame) = Unit
    override fun onException(exception: IOException) = session.close()
    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) =
        session.close()
}
