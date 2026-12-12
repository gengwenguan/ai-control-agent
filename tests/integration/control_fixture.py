"""Local TLS/WebSocket fixture for browser interaction tests, never an Android backend."""
import base64
import hashlib
import json
import queue
import socket
import ssl
import struct
import subprocess
import tempfile
import threading
import time
from pathlib import Path


def enable_tls(server):
    temporary = tempfile.TemporaryDirectory(prefix="control-wss-fixture-")
    cert, key = (Path(temporary.name) / name for name in ("cert.pem", "key.pem"))
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-keyout", str(key), "-out", str(cert)],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    return temporary


def serve_control(handler, fixture, instance):
    key = handler.headers["Sec-WebSocket-Key"]
    accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest())
    handler.send_response(101)
    handler.send_header("Upgrade", "websocket")
    handler.send_header("Connection", "Upgrade")
    handler.send_header("Sec-WebSocket-Accept", accept.decode())
    handler.end_headers()
    done = threading.Event()
    messages = queue.Queue()
    owner = None

    def send(value):
        raw = json.dumps(value).encode()
        header = bytes([0x81, len(raw)]) if len(raw) < 126 else b"\x81\x7e" + struct.pack("!H", len(raw))
        handler.connection.sendall(header + raw)

    def worker():
        nonlocal owner
        try:
            send({"type": "ready", "version": 1, "instanceId": instance})
            while not done.is_set():
                message = messages.get()
                if message is None or done.is_set():
                    break
                body, path = message["body"], message["path"]
                assert body["instanceId"] == instance
                fixture.actions.append(body if path.endswith("/drag") else {"path": path, **body})
                fixture.wss_actions += 1

                def reply(raw, code=200, **_):
                    if fixture.drop_reply:
                        raise OSError("Fixture drops an executed action's receipt")
                    send({"type": "result", "instanceId": instance, "requestId": body["requestId"],
                          "httpStatus": code, "body": json.loads(raw)})

                handler.ws_reply = reply
                if path.endswith("/drag"):
                    with fixture.action_lock:
                        if body["phase"] == "start":
                            owner = body["dragId"]
                        if body["phase"] == "move" and fixture.move_delay:
                            time.sleep(fixture.move_delay)
                        if body["phase"] == "move" and fixture.supersede and not body.get("boundary"):
                            fixture.superseded += 1
                            reply(b'{"status":"superseded"}', code=202)
                        else:
                            handler.drag(body)
                elif path.endswith("/volume") and hasattr(handler, "volume"):
                    handler.volume(body)
                else:
                    reply(b'{"status":"submitted"}', code=202)
                fixture.outstanding -= 1
        except (OSError, ConnectionError):
            pass
        finally:
            done.set()
            with fixture.action_lock:
                if fixture.drag_id == owner:
                    fixture.drag_id = None
                    fixture.pointers = []
            try:
                handler.connection.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    thread = threading.Thread(target=worker, daemon=True)
    thread.start()
    try:
        while not done.is_set():
            header = handler.rfile.read(2)
            if len(header) != 2 or header[0] & 0x0f == 8:
                break
            length = header[1] & 0x7f
            if length == 126:
                length = struct.unpack("!H", handler.rfile.read(2))[0]
            if length > 16 * 1024 or not header[1] & 0x80:
                break
            mask = handler.rfile.read(4)
            raw = handler.rfile.read(length)
            if len(mask) != 4 or len(raw) != length:
                break
            text = bytes(value ^ mask[index % 4] for index, value in enumerate(raw)).decode()
            if text == "ping":
                continue
            fixture.outstanding += 1
            fixture.max_outstanding = max(fixture.max_outstanding, fixture.outstanding)
            messages.put(json.loads(text))
    except OSError:
        pass  # Expected when the worker deliberately drops a receipt and closes TLS.
    finally:
        done.set()
        messages.put(None)
        thread.join(1)
        handler.close_connection = True
