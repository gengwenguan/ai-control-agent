"""Drop encrypted UDP from the local synthetic media fixture before Chromium can ACK.

Only the two loopback sockets and this test browser's ephemeral traffic secrets are
used. Locate the known fixture pattern to target an exact fragment; forward the
original ciphertext untouched otherwise. No APK instrumentation or receiver-side
loss simulation. Optional dependency: aioquic (tested with 1.9).
"""
import re
import select
import socket
import struct
import threading
from contextlib import ExitStack

from aioquic.quic.crypto import CryptoContext
from aioquic.tls import CipherSuite


class FixtureLink:
    def __init__(self, port, secrets):
        self.port, self.secrets = port, secrets
        self.version, self.cid_len, self.expected = 1, 0, 0
        self.decryptor = None
        self.targets, self.wanted = {}, "key"
        self.stop = threading.Event()
        self.error = None

    def inspect(self, packet):
        if packet[0] & 0x80 or len(packet) < 32:
            return False
        if self.decryptor is None:
            lines = self.secrets.read_text().splitlines() if self.secrets.exists() else []
            keys = [line.split() for line in lines if line.startswith("SERVER_TRAFFIC_SECRET_0 ")]
            if not keys:
                return False
            for suite in (CipherSuite.AES_128_GCM_SHA256, CipherSuite.AES_256_GCM_SHA384,
                          CipherSuite.CHACHA20_POLY1305_SHA256):
                context = CryptoContext()
                context.setup(cipher_suite=suite, secret=bytes.fromhex(keys[-1][2]), version=self.version)
                try:
                    context.decrypt_packet(packet, 1 + self.cid_len, self.expected)
                except ValueError:
                    continue
                self.decryptor = context
                break
        if self.decryptor is None:
            return False
        try:
            _, plain, pn, _ = self.decryptor.decrypt_packet(packet, 1 + self.cid_len, self.expected)
        except ValueError:
            return False
        self.expected = max(self.expected, pn + 1)
        # A full, noninitial fragment in this fixture contains 983 copies of 0x55.
        # Verify the immediately preceding media header before acting on it.
        for run in re.finditer(b"\x55{983}", plain):
            if run.start() < 17:
                continue
            frame, part, count, flag, pts = struct.unpack_from(">IHHBQ", plain, run.start()-17)
            if (part, count, flag) not in ((3, 84, 1), (1, 3, 0)):
                continue
            kind = "key" if flag else "delta"
            if kind == self.wanted:
                self.wanted = None
                self.targets[kind] = dict(frame=frame, part=part, pts=pts, dropped=pn, copies=[])
                return True
            target = self.targets.get(kind)
            if target and target["frame"] == frame and target["dropped"] != pn:
                target["copies"].append(pn)
        return False

    def run(self, front, back):
        client = None
        try:
            while not self.stop.is_set():
                for sock in select.select([front, back], [], [], .05)[0]:
                    data, address = sock.recvfrom(65535)
                    if sock is front:
                        client = address
                        if data[0] & 0x80 and len(data) >= 1200 and self.decryptor is None:
                            # A client Initial's source CID becomes the server's destination CID.
                            offset = 6 + data[5]
                            if offset < len(data):
                                self.cid_len = data[offset]
                                self.version = int.from_bytes(data[1:5], "big")
                        back.send(data)
                    elif client and not self.inspect(data):
                        front.sendto(data, client)
        except Exception as exc:
            self.error = exc


CHECK = """async ({port, fingerprint, enabled}) => {
    const {connectScreen} = await import('/moq.js');
    const session = await connectScreen({
        url:`https://localhost:${port}/api/v1/moq${enabled?'?videoRepair=1':''}`,
        namespace:'ai-control/fixture/screen', instanceId:'fixture', ticket:'fast-ticket',
        mediaTransport:'datagram', webtransport:{serverCertificateHashes:[{value:fingerprint}]},
        signal:AbortSignal.timeout(15000)
    });
    const frames = new Map(); let error;
    session.readResults(()=>{}).catch(e=>error=e);
    session.readVideo((bytes,pts,key,mode)=>{
        const n=new DataView(bytes.buffer,bytes.byteOffset).getUint32(0);
        const meta=JSON.parse(new TextDecoder().decode(bytes.subarray(4,4+n)));
        const avc=bytes.subarray(4+n);
        if(mode!=='datagram'||Number(meta.timestampUs)!==pts||meta.keyFrame!==key||
           bytes.length!==(key?81920:2700)||avc[4]!==(key?0x65:0x41)||!avc.subarray(5).every(b=>b===0x55))
            throw Error('corrupt reassembled fixture');
        frames.set(pts,key);
    }, refresh=>{if(refresh)session.requestKey();}).catch(e=>error=e);
    try {
        for (const kind of ['key','delta']) {
            if(kind==='delta') await window.armDelta();
            let ok=false, seen;
            for(const end=performance.now()+4500;performance.now()<end;) {
                if(error)throw error;
                seen=await window.lossRecord(kind);
                if(seen && (enabled ? frames.has(seen.pts) && seen.copies.length>0 :
                    [...frames.keys()].some(pts=>pts>seen.pts))) {ok=true;break;}
                await new Promise(r=>setTimeout(r,10));
            }
            if(!ok || frames.has(seen.pts)!==enabled || (!enabled && seen.copies.length))
                throw Error(`${kind} repair=${enabled} target=${JSON.stringify(seen)} assembled=${frames.size}`);
        }
    } finally {session.close();}
}"""


def verify(playwright, page_port, folder, port, fingerprint, enabled):
    link = FixtureLink(port, folder / "fixture.keys")
    with ExitStack() as stack:
        front = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        front.bind(("127.0.0.1", port))
        back = stack.enter_context(socket.socket(socket.AF_INET6, socket.SOCK_DGRAM))
        back.connect(("::1", port))
        thread = threading.Thread(target=link.run, args=(front, back), daemon=True)
        thread.start()
        stack.callback(thread.join, 2)
        stack.callback(link.stop.set)
        browser = playwright.chromium.launch(args=[
            "--host-resolver-rules=MAP localhost 127.0.0.1",
            f"--ssl-key-log-file={link.secrets}",
        ])
        stack.callback(browser.close)
        page = browser.new_page()
        page.expose_function("armDelta", lambda: setattr(link, "wanted", "delta"))
        def record(kind):
            if link.error:
                raise link.error
            return link.targets.get(kind)
        page.expose_function("lossRecord", record)
        page.goto(f"http://127.0.0.1:{page_port}", wait_until="networkidle")
        try:
            page.evaluate(CHECK, dict(port=port, fingerprint=fingerprint, enabled=enabled))
        finally:
            if link.error:
                raise RuntimeError("fixture UDP relay failed") from link.error
        print("UDP repair", enabled, link.targets)
