"""Exercise the pinned browser client against the Rust HTTP/3 fixture."""
import hashlib
import http.server
import os
from pathlib import Path
import selectors
import subprocess
import sys
import tempfile
import threading

from playwright.sync_api import sync_playwright


DATAGRAM_MEDIA_TEST = """async ({port, fingerprint}) => {
    const NativeTransport = WebTransport;
    let injection = "key", discarded = null, reordered = null, held;
    let keyRequests = 0, dropVideo = false;
    let receiveBuffer;
    const watchBuffer = value => { receiveBuffer = value; };
    const frames = [];
    function fragment(bytes) {
        let i = 0;
        const read = () => {
            const first = bytes[i++];
            let mask = 0x80, n = 0;
            while (first & mask) { n++; mask >>= 1; }
            let x = BigInt(mask ? first & (mask - 1) : 0);
            while (n--) x = (x << 8n) | BigInt(bytes[i++]);
            return x;
        };
        const kind = Number(read());
        read(); // track alias
        const objectKey = read();
        if (!(kind & 4)) read();
        if (!(kind & 8)) i++;
        if (kind & 1) { const length = read(); i += Number(length); }
        if ((kind & 32) || bytes.byteLength - i < 17) return;
        const head = new DataView(bytes.buffer, bytes.byteOffset + i, 17);
        const id = head.getUint32(0), part = head.getUint16(4), total = head.getUint16(6);
        if (objectKey !== (BigInt(id) << 16n | BigInt(part)) || part >= total) return;
        return {id, part, total, key: head.getUint8(8) === 1, pts: Number(head.getBigUint64(9))};
    }
    // Inject faults at the actual downstream QUIC Datagram reader, before MoQ decoding.
    window.WebTransport = class extends NativeTransport {
        constructor(...args) {
            super(...args);
            const dg = this.datagrams;
            const readable = dg.readable.pipeThrough(new TransformStream({
                transform(bytes, out) {
                    const info = fragment(bytes);
                    if (info && dropVideo) return;
                    if (info && discarded?.id === info.id && (discarded.all || info.part === 1)) return;
                    if (info && ((injection === "key" && info.key && info.part === 1) ||
                        (injection === "delta" && !info.key && info.part === 1) ||
                        (injection === "all" && !info.key))) {
                        discarded = { ...info, all: injection === "all" };
                        injection = discarded.all ? "all-current" : null;
                        return;
                    }
                    if (info && !info.key && frames.length && !reordered && injection === null) {
                        if (!held && info.part === 0) { held = bytes; return; }
                        if (held && info.part === 1) {
                            out.enqueue(bytes);
                            out.enqueue(held);
                            held = undefined;
                            reordered = info.pts;
                            return;
                        }
                    }
                    out.enqueue(bytes);
                },
            }));
            Object.defineProperty(this, "datagrams", {value:new Proxy(dg, {
                get(target, property) {
                    if (property === "readable") return readable;
                    const value = Reflect.get(target, property, target);
                    return typeof value === "function" ? value.bind(target) : value;
                },
                set(target, property, value) {
                    const changed = Reflect.set(target, property, value, target);
                    if (property === "incomingMaxBufferedDatagrams" || property === "incomingHighWaterMark") {
                        watchBuffer(Reflect.get(target, property, target));
                    }
                    return changed;
                },
            })});
        }
    };
    const {connectScreen} = await import("/moq.js");
    const results = [], audioPts = [];
    let fatal, session;
    const wait = async (test, label) => {
        for (const end = performance.now()+5000; performance.now()<end;) {
            if (fatal) throw fatal;
            if (test()) return;
            await new Promise(resolve => setTimeout(resolve, 10));
        }
        throw new Error(label + "; frames=" + frames.length + "; requests=" + keyRequests + "; dropped=" +
            JSON.stringify(discarded));
    };
    const envelope = (packet) => {
        const len = new DataView(packet.buffer, packet.byteOffset, packet.byteLength).getUint32(0);
        return [JSON.parse(new TextDecoder().decode(packet.subarray(4,4+len))),packet.subarray(4+len)];
    };
    try {
        session = await connectScreen({
            url: `https://localhost:${port}/api/v1/moq`, namespace: "ai-control/fixture/screen",
            instanceId: "fixture", ticket: "fast-ticket", mediaTransport: "datagram",
            webtransport: {serverCertificateHashes: [{value: fingerprint}]},
            signal: AbortSignal.timeout(18000),
            diagnostic: (e) => { if (e.commandType === "requestVideoKey") keyRequests++; },
        });
        if (session.mediaTransport !== "datagram" || receiveBuffer !== 128)
            throw new Error(`Datagram receive buffer not set before reading: ${receiveBuffer}`);
        session.readResults((r) => results.push(r)).catch(e=>{fatal=e;});
        session.readVideo((data, pts, key, transport) => {
            const [meta, avc] = envelope(data);
            if (meta.keyFrame !== key || Number(meta.timestampUs) !== pts ||
                data.byteLength !== (key ? 81920 : 2700) ||
                avc[4] !== (key ? 0x65 : 0x41) ||
                !avc.subarray(5).every(byte=>byte===0x55)) throw new Error("damaged assembled AU");
            if (frames.length && pts <= frames.at(-1).pts) throw new Error("video timestamp moved backwards");
            frames.push({pts,key,transport,bytes:data.byteLength});
            if (transport === "stream") session.send({type:"videoConsumed", timestampUs:String(pts)});
        }, (request) => { if (request) session.requestKey(); }).catch(e=>{fatal=e;});
        const audio = session.subscribeAudio((data) => {
            const [meta, opus] = envelope(data);
            if (meta.codec !== "opus" || opus.join(",") !== "248,255,254") throw new Error("Opus payload");
            audioPts.push(Number(meta.timestampUs));
        });
        const reading = audio.read();
        await wait(()=>audioPts.length>=6 && frames.length>=5 && frames.some(f=>f.pts===reordered),
            "initial IDR recovery or reordered delta failed");
        if (!discarded?.key || frames.some(f=>f.pts===discarded.pts) || !frames[0].key || !keyRequests ||
            audioPts.some((p,i)=>i && p<=audioPts[i-1])) throw new Error("initial recovery invalid");
        for (const fault of ["delta","all"]) {
            const num = keyRequests;
            discarded = null;
            injection = fault;
            await wait(()=>discarded && keyRequests>num && frames.some(f=>f.key&&f.pts>discarded.pts),
                "missing fragment or whole frame did not trigger IDR");
            const after = frames.find(f=>f.pts>=discarded.pts);
            if (!after?.key || after.pts===discarded.pts) throw new Error("delta decoded across a gap");
        }
        session.send({type:"action",requestId:"during-datagram",path:"/api/v1/actions/global",
            body:{requestId:"during-datagram",instanceId:"fixture",action:"home"}});
        await wait(()=>results.some(r=>r.requestId==="during-datagram"),"control action did not complete");
        async function switchTo(transport) {
            const audioBefore = audioPts.length;
            const switched = session.switchMediaTransport(transport);
            const requestId = `switch-${transport}-${frames.length}`;
            session.send({type:"action",requestId,path:"/api/v1/actions/global",
                body:{requestId,instanceId:"fixture",action:"home"}});
            if (!await switched || session.mediaTransport !== transport) throw new Error(`failed to switch to ${transport}`);
            await wait(()=>frames.slice(-3).every(f=>f.transport===transport) && audioPts.length>audioBefore+3 &&
                results.some(r=>r.requestId===requestId), "media or control stopped during switching");
        }
        await switchTo("stream");
        dropVideo = true;
        const beforeFailedSwitch = frames.length;
        if (await session.switchMediaTransport("datagram") || session.mediaTransport !== "stream")
            throw new Error("committed a route whose keyframe was lost");
        dropVideo = false;
        const beforeRestore = frames.length;
        await wait(()=>frames.length>beforeRestore+3, "old route did not resume on the original session");
        if (frames.slice(beforeFailedSwitch).some(f=>f.transport!=="stream"))
            throw new Error("received video from the failed route");
        await switchTo("datagram");
        await switchTo("stream");
        const runs = frames.filter((f,i)=>i===0||frames[i-1].transport!==f.transport);
        if (runs.map(f=>f.transport).join(",")!=="datagram,stream,datagram,stream" || runs.some(f=>!f.key) ||
            audioPts.some((p,i)=>i && p<=audioPts[i-1])) throw new Error("invalid media handoff");
        audio.close();
        await reading;
        await wait(()=>results.some(r=>r.type==="fixtureAudio"&&!r.active),"mute did not release capture");
        return {audioPackets:audioPts.length,videoFrames:frames.length,largestAU:frames[0].bytes,
            reordered:true,missedIdr:true,missedDelta:true,missingWholeFrame:true,refreshRequests:keyRequests,
            switches:runs.length-1,restoredAfterLostKey:true};
    } finally {
        session?.close();
        window.WebTransport = NativeTransport;
    }
}"""


BRIDGE_TEST = """async ({port, fingerprint, delayedKey}) => {
    const NativeTransport = WebTransport;
    let refusedCreates = 0, failCreates = 0, admittedCreates = 0;
    let holdCloses = 0, delayedCloses = 0, completedCloses = 0;
    let holdWrites = 0, writeDelayMs = 0, delayedWrites = 0, releasedWrites = 0, fetchStreams = 0;
    let fetchGate, heldFetch = false;
    let dropFeedback = false, droppedFeedback = 0, repeatedFeedback = 0, lastDropped;
    let dropMoves = 0;
    const heldMoves = new Map();
    let holdPing;
    let resultProbe;
    const resultText = new TextDecoder();
    const subgroup = (bytes) => {
        let offset = 0;
        const read = () => {
            const first = bytes[offset++];
            if (first === undefined) throw new Error("short varint");
            let mask = 0x80, length = 0;
            while (first & mask) { length++; mask >>= 1; }
            let value = BigInt(first & (mask - 1));
            for (let i = 0; i < length; i++) value = (value << 8n) | BigInt(bytes[offset++]);
            return value;
        };
        try {
            // Draft-22 SUBGROUP_HEADER, including its priority bit.
            const type = Number(read()) & ~0x40;
            if ((type >= 0x10 && type <= 0x1f) || (type >= 0x30 && type <= 0x3f)) {
                return {alias: read(), group: read()};
            }
        } catch { /* Incomplete first chunk. */ }
    };
    window.WebTransport = class extends NativeTransport {
        constructor(...args) {
            super(...args);
            Object.defineProperty(this, "incomingUnidirectionalStreams", {
                value: this.incomingUnidirectionalStreams.pipeThrough(new TransformStream({
                    transform(stream, controller) {
                        const probe = resultProbe;
                        if (probe) {
                            const getReader = stream.getReader.bind(stream);
                            stream.getReader = () => {
                                const reader = getReader(), read = reader.read.bind(reader);
                                let first = true, header, body = "";
                                reader.read = async () => {
                                    const part = await read();
                                    if (!part.value) return part;
                                    if (first) {
                                        first = false;
                                        header = subgroup(part.value);
                                        if (header && header.alias === probe.alias && header.group === probe.target) {
                                            probe.heldAt = performance.now();
                                            await probe.release.promise;
                                            probe.released = true;
                                        }
                                    }
                                    if (header && probe.alias === undefined && body.length < 256) {
                                        body += resultText.decode(part.value);
                                        if (body.includes('"requestId":"results-probe-arm"')) {
                                            probe.alias = header.alias;
                                            probe.target = header.group + 1n;
                                        }
                                    }
                                    return part;
                                };
                                return reader;
                            };
                        }
                        controller.enqueue(stream);
                    },
                })),
            });
            const intercept = (writable) => {
                const getWriter = writable.getWriter.bind(writable);
                writable.getWriter = () => {
                    const writer = getWriter();
                    const write = writer.write.bind(writer);
                    writer.write = (bytes) => {
                        const message = resultText.decode(bytes);
                        if (message.includes('"requestId":"move-lost"')) {
                            dropMoves++;
                            return Promise.resolve();
                        }
                        for (const id of ["move-old", "move-before-boundary"]) {
                            if (message.includes(`"requestId":"${id}"`)) {
                                heldMoves.set(id, () => write(bytes));
                                return Promise.resolve();
                            }
                        }
                        if (dropFeedback) {
                            const key = bytes.join(",");
                            if (key !== lastDropped) {
                                lastDropped = key;
                                repeatedFeedback = 0;
                            } else if (++repeatedFeedback === 2) {
                                dropFeedback = false;
                            }
                            if (dropFeedback) {
                                droppedFeedback++;
                                return Promise.resolve();
                            }
                        }
                        return write(bytes);
                    };
                    return writer;
                };
                return writable;
            };
            const datagrams = this.datagrams;
            if (typeof datagrams.createWritable === "function") {
                const createWritable = datagrams.createWritable.bind(datagrams);
                datagrams.createWritable = (options) => intercept(createWritable(options));
            } else {
                intercept(datagrams.writable);
            }
        }
        async createUnidirectionalStream(options) {
            if (failCreates > 0) {
                failCreates--; refusedCreates++;
                throw Object.assign(new Error("Failed to create send stream"), {name: "WebTransportError"});
            }
            const stream = await super.createUnidirectionalStream(options);
            admittedCreates++;
            const closeDelay = holdCloses > 0;
            if (closeDelay) holdCloses--;
            const firstWriteDelay = holdWrites > 0 ? writeDelayMs : 0;
            if (firstWriteDelay) holdWrites--;
            const getWriter = stream.getWriter.bind(stream);
            stream.getWriter = () => {
                const writer = getWriter();
                const write = writer.write.bind(writer);
                let first = true;
                writer.write = async (chunk) => {
                    if (holdPing && resultText.decode(chunk).includes('"type":"ping"')) {
                        const gate = holdPing;
                        holdPing = undefined;
                        gate.held = true;
                        await gate.wait;
                    }
                    if (first) {
                        first = false;
                        // Draft-22 FETCH_HEADER begins with stream type 0x5.
                        if (chunk[0] === 5) {
                            fetchStreams++;
                            if (fetchGate) {
                                heldFetch = true;
                                await fetchGate;
                            }
                        }
                        if (firstWriteDelay) {
                            delayedWrites++;
                            await new Promise((resolve) => setTimeout(resolve, firstWriteDelay));
                            releasedWrites++;
                        }
                    }
                    return write(chunk);
                };
                if (closeDelay) {
                    const close = writer.close.bind(writer);
                    writer.close = async () => {
                        delayedCloses++;
                        await new Promise((resolve) => setTimeout(resolve, 4500));
                        completedCloses++;
                        return close();
                    };
                }
                return writer;
            };
            return stream;
        }
    };
    const {connectScreen} = await import("/moq.js");
    const options = {
        url: `https://localhost:${port}/api/v1/moq`,
        namespace: "ai-control/fixture/screen", instanceId: "fixture",
        webtransport: {serverCertificateHashes: [{value: fingerprint}]},
        signal: AbortSignal.timeout(30000),
    };
    const connect = (ticket) => connectScreen({...options, ticket});
    const denied = async (ticket) => {
        try { const unexpected = await connect(ticket); unexpected.close(); }
        catch { return; }
        throw new Error("invalid or reused ticket accepted");
    };
    const deadline = (promise, label, ms = 1500) => Promise.race([
        promise, new Promise((_, reject) => setTimeout(() => reject(new Error(label)), ms)),
    ]);
    const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
    const waitFor = async (test, label) => {
        await deadline((async () => { while (!test()) await delay(15); })(), label);
    };
    const action = (stream, requestId) => stream.send({
        type: "action", requestId, path: "/api/v1/actions/global",
        body: {requestId, instanceId: "fixture", action: "home"},
    });
    await deadline(denied("invalid"), "invalid ticket did not close");
    const fast = await connect("fast-ticket");
    let slow;
    try {
        const results = [], keys = [];
        let frames = 0, deltas = 0, fastError;
        void fast.readResults((result) => results.push(result)).catch((error) => { fastError = error; });
        // Publish a startup backlog before the native subscription catches up.
        // Leave its actual QUIC send streams open past the old 3-second stall.
        holdCloses = 8;
        const burstAt = performance.now();
        for (let i = 0; i < 8; i++) action(fast, `startup-${i}`);
        void fast.readVideo((packet, timestamp, first) => {
            const size = new DataView(packet.buffer, packet.byteOffset, 4).getUint32(0);
            const meta = JSON.parse(new TextDecoder().decode(packet.subarray(4, 4 + size)));
            if (first !== meta.keyFrame || timestamp !== Number(meta.timestampUs) || meta.sequence !== undefined) {
                throw new Error("video objects do not match group/PTS contract");
            }
            if (first) keys.push(performance.now());
            else deltas++;
            frames++;
            fast.send({type: "videoConsumed", timestampUs: String(timestamp)});
        }, () => {}).catch((error) => { fastError = error; });
        await waitFor(() => results[0]?.type === "ready" && deltas > 0, "missing ready/video");
        const move = (requestId, x) => ({
            requestId, instanceId: "fixture", dragId: "one", phase: "move", dragErrorsOnly: true,
            boundary: false, screenEpoch: "1", space: "normalized", durationMs: 32,
            pointers: [{id: 1, point: {x, y: .5}}],
        });
        const reliableSeen = (id) => results.some((message) => message.requestId === id);
        const moveResults = () => results.filter((message) => message.type === "fixtureMove").map((message) => message.body);
        action(fast, "move-anchor");
        await waitFor(() => reliableSeen("move-anchor") || fastError, "lost reliable move anchor");
        if (fastError) throw fastError;
        await waitFor(() => fast.sendMove(move("move-lost", .2)), "move track was not subscribed");
        if (!fast.sendMove(move("move-old", .3))) throw new Error("move track closed");
        await waitFor(() => dropMoves === 1 && heldMoves.has("move-old"), "missing datagram fault injection");
        const newest = move("move-newest", .4);
        if (!fast.sendMove(newest)) throw new Error("move track closed");
        await waitFor(() => moveResults().length === 1 || fastError, "lost move blocked newer datagram");
        await heldMoves.get("move-old")();
        if (!fast.sendMove(move("move-before-boundary", .5))) throw new Error("move track closed");
        await waitFor(() => heldMoves.has("move-before-boundary"), "missing boundary fault injection");
        action(fast, "move-boundary");
        await waitFor(() => reliableSeen("move-boundary") || fastError, "datagram blocked reliable boundary");
        await heldMoves.get("move-before-boundary")();
        const after = move("move-after-boundary", .6);
        if (!fast.sendMove(after)) throw new Error("move track closed");
        await waitFor(() => moveResults().some((body) => body.requestId === after.requestId) || fastError,
            "lost move after reliable boundary");
        if (fastError) throw fastError;
        let releasePing;
        const ping = {wait: new Promise(resolve => {releasePing = resolve;})};
        holdPing = ping;
        fast.send({type: "ping"});
        try {
            await waitFor(() => ping.held || fastError, "heartbeat was not held");
            if (!fast.sendMove(move("move-past-delayed-ping", .7))) throw new Error("move track closed");
            await waitFor(() => moveResults().some(body => body.requestId === "move-past-delayed-ping") || fastError,
                "delayed heartbeat blocked movement");
        } finally {
            releasePing();
        }
        if (fastError) throw fastError;
        if (JSON.stringify(moveResults().map(({requestId, pointers}) => ({requestId, pointers}))) !==
            JSON.stringify([newest, after, move("move-past-delayed-ping", .7)]
                .map(({requestId, pointers}) => ({requestId, pointers})))) {
            throw new Error("stale datagram was delivered or pointer format changed");
        }
        let framesWhileWaitingForKey = 0;
        if (delayedKey) {
            let wanted = keys.length + 1;
            fast.requestKey();
            await waitFor(() => keys.length >= wanted || fastError, "first delayed IDR missing");
            if (fastError) throw fastError;
            await delay(160);
            wanted = keys.length + 1;
            const before = frames;
            fast.requestKey();
            action(fast, "during-key-delay");
            await delay(250);
            framesWhileWaitingForKey = frames - before;
            if (framesWhileWaitingForKey < 4) throw new Error("refresh stopped the GOP before its replacement IDR");
            if (results.filter((result) => result.requestId === "during-key-delay").length !== 1) {
                throw new Error("control result blocked or repeated while awaiting IDR");
            }
            await waitFor(() => keys.length >= wanted || fastError, "replacement delayed IDR missing");
            if (fastError) throw fastError;
        }
        await waitFor(() => results.filter((r) => r.requestId?.startsWith("startup-")).length === 8 || fastError,
            "startup commands waited for FIN or skipped a group");
        if (fastError) throw fastError;
        const startupResultMs = performance.now() - burstAt;
        const startupIds = results.filter((r) => r.requestId?.startsWith("startup-")).map((r) => r.requestId);
        if (startupIds.some((id, i) => id !== `startup-${i}`)) throw new Error("startup actions reordered");
        if (delayedCloses !== 8 || completedCloses !== 0) throw new Error("FIN delay was not exercised");
        const duringDelay = frames;
        await delay(3200);
        action(fast, "during-fin-delay");
        await waitFor(() => results.some((r) => r.requestId === "during-fin-delay") || fastError,
            "later command blocked behind an unfinished group");
        if (fastError) throw fastError;
        if (frames <= duringDelay + 20) throw new Error("video feedback blocked behind FIN");
        const framesDuringFinDelay = frames - duringDelay;
        results.splice(1);
        await delay(140);
        // A prior refresh can finish during the settling delay. Count only
        // IDRs that arrive after this request.
        const nextKey = keys.length + 1;
        const requestedAt = performance.now();
        fast.requestKey();
        await waitFor(() => keys.length === nextKey || fastError, "NEW_GROUP_REQUEST produced no IDR");
        if (fastError) throw fastError;
        const refreshMs = keys.at(-1) - requestedAt;
        if (refreshMs > 650 || refreshMs < 0) throw new Error(`IDR not driven by refresh (${refreshMs} ms)`);
        const audioPackets = [];
        const audio = fast.subscribeAudio((packet) => {
            const length = new DataView(packet.buffer, packet.byteOffset, packet.byteLength).getUint32(0);
            const meta = JSON.parse(resultText.decode(packet.subarray(4, 4 + length)));
            if (meta.codec !== "opus" || meta.type !== "audio" || meta.sequence !== undefined ||
                packet.subarray(4 + length).join(",") !== "248,255,254") throw new Error("invalid Opus envelope");
            audioPackets.push(Number(meta.timestampUs));
        });
        const reading = audio.read();
        await Promise.race([reading, waitFor(() => audioPackets.length >= 4, "no MoQ audio packets")]);
        audio.close();
        await deadline(reading, "audio subscription did not close");
        await waitFor(() => results.some(r => r.type === "fixtureAudio" && !r.active), "mute did not release device demand");
        if (audioPackets.length < 4 || audioPackets.some((pts, i) => i > 0 && pts <= audioPackets[i-1]) ||
            JSON.stringify(results.filter(r => r.type === "fixtureAudio").map(r => r.active)) !== "[true,false]") {
            throw new Error("audio track demand or timestamps incorrect");
        }
        results.splice(1);
        // Use the fixture's ten-second tickets before the long fault cases.
        await deadline(denied("fast-ticket"), "replayed ticket did not close");
        slow = await connect("slow-ticket");
        if (slow.subscribeAudio) throw new Error("audio advertised without capture capability");
        const slowResults = [];
        void slow.readResults((result) => slowResults.push(result)).catch(() => {});
        void slow.readVideo(() => {}, () => {}).catch(() => {});
        action(fast, "fast-1");
        action(slow, "slow-1");
        await waitFor(() => results.length >= 2 && slowResults.length >= 2, "no bidirectional action results");
        if (results[1].peer !== "fast" || results[1].requestId !== "fast-1" ||
            slowResults[1].peer !== "slow" || slowResults[1].requestId !== "slow-1") {
            throw new Error("results crossed peers");
        }
        const before = frames;
        const slowClose = await deadline(slow.closed, "slow viewer did not time out", 4500);
        if (!slowClose.message.includes("消费确认超时") || slowClose.cause?.code !== 64) {
            throw new Error(`missing consumption close reason: ${slowClose.message}`);
        }
        action(fast, "fast-2");
        await waitFor(() => results.length >= 3 && frames > before + 10 || fastError, "healthy viewer stalled");
        if (fastError) throw fastError;
        if (results[2].peer !== "fast" || results[2].requestId !== "fast-2") throw new Error("bad result");
        const healthyFramesDuringSlowPeer = frames - before;

        const probe = resultProbe = {release: Promise.withResolvers()};
        const resultIds = Array.from({length: 40}, (_, i) => `results-probe-${i}`);
        const recoveredIds = () => results.filter((r) => resultIds.includes(r.requestId)).map((r) => r.requestId);
        let resultFetchRecovery;
        try {
            action(fast, "results-probe-arm");
            await waitFor(() => probe.alias !== undefined &&
                results.some((r) => r.requestId === "results-probe-arm"), "could not identify results track");
            const beforeFrames = frames;
            action(fast, resultIds[0]);
            await waitFor(() => probe.heldAt !== undefined, "original result stream was not held");
            // Let the group age before later results expose the hole. The old
            // 500 ms pool can reclaim it before the ~1 s FETCH grace elapses.
            await delay(200);
            for (const id of resultIds.slice(1)) {
                action(fast, id);
                await delay(8);
            }
            await waitFor(() => recoveredIds().length >= resultIds.length || fastError,
                "FETCH did not recover an overtaken result");
            if (fastError) throw new Error(`${fastError.message}: ${fastError.detail}`, {cause: fastError});
            if (probe.released || frames <= beforeFrames + 10) throw new Error("no recovery while original was held");
            resultFetchRecovery = {recoveredMs: performance.now() - probe.heldAt,
                group: String(probe.target), results: recoveredIds().length, frames: frames - beforeFrames};
        } finally {
            resultProbe = undefined;
            probe.release.resolve();
        }
        await waitFor(() => probe.released, "original result stream did not resume");
        action(fast, "after-result-fetch");
        await waitFor(() => results.some((r) => r.requestId === "after-result-fetch") || fastError,
            "control stopped after the original result stream arrived");
        if (fastError) throw fastError;
        if (JSON.stringify(recoveredIds()) !== JSON.stringify(resultIds)) {
            throw new Error("fetched results reordered or repeated");
        }

        const pauses = [];
        for (let pause = 0; pause < 3; pause++) {
            const beforePause = frames;
            const until = performance.now() + 1000;
            while (performance.now() < until) {}
            const resumed = performance.now();
            action(fast, `pause-${pause}`);
            await waitFor(() => frames > beforePause + 5 &&
                results.some((result) => result.requestId === `pause-${pause}`) || fastError, "pause recovery failed");
            if (fastError) throw fastError;
            pauses.push(performance.now() - resumed);
            await delay(100);
        }
        failCreates = 3;
        action(fast, "create-retry");
        await waitFor(() => results.some((result) => result.requestId === "create-retry") || fastError,
            "rejected create lost a command");
        if (fastError) throw fastError;
        if (refusedCreates !== 3) throw new Error("stream create fault was not exercised");
        const fetchRecovery = [];
        for (const ms of [1200, 2500]) {
            const ids = [`late-${ms}`, `following-${ms}`];
            const beforeFrames = frames, beforeFetches = fetchStreams;
            const started = performance.now();
            holdWrites = 1;
            writeDelayMs = ms;
            ids.forEach((id) => action(fast, id));
            await waitFor(() => ids.every((id) => results.some((r) => r.requestId === id)) || fastError,
                "FETCH did not recover an overtaken command");
            if (fastError) throw fastError;
            const recoveredMs = performance.now() - started;
            // Let the delayed original arrive too: the ordered reader must deduplicate it.
            await delay(ms + 150);
            const actual = results.filter((r) => ids.includes(r.requestId)).map((r) => r.requestId);
            if (JSON.stringify(actual) !== JSON.stringify(ids)) throw new Error("fetched action reordered or replayed");
            if (fetchStreams <= beforeFetches) throw new Error("command FETCH stream was not exercised");
            if (frames <= beforeFrames + 20) throw new Error("video stalled during command FETCH");
            fetchRecovery.push({delayMs: ms, recoveredMs, fetchStreams: fetchStreams - beforeFetches,
                frames: frames - beforeFrames});
        }
        if (delayedWrites !== 2 || releasedWrites !== 2) throw new Error("first write delay was not exercised");
        const blockedIds = ["blocked-command", "behind-blocked-command"];
        const gate = Promise.withResolvers();
        fetchGate = gate.promise;
        holdWrites = 1;
        writeDelayMs = 4800;
        blockedIds.forEach((id) => action(fast, id));
        let framesWithBlockedCommand;
        try {
            await waitFor(() => heldFetch || fastError, "command FETCH did not start");
            if (fastError) throw fastError;
            const beforeBlocked = frames;
            await delay(3300);
            if (fastError) throw fastError;
            if (results.some((r) => blockedIds.includes(r.requestId))) throw new Error("action crossed the command gap");
            framesWithBlockedCommand = frames - beforeBlocked;
            if (framesWithBlockedCommand < 60) throw new Error("feedback did not advance during the command gap");
        } finally {
            fetchGate = undefined;
            gate.resolve();
        }
        await waitFor(() => blockedIds.every((id) => results.some((r) => r.requestId === id)) || fastError,
            "blocked commands did not recover");
        await waitFor(() => releasedWrites === 3 || fastError, "blocked original was not released");
        await delay(100);
        if (fastError) throw fastError;
        const blockedResults = results.filter((r) => blockedIds.includes(r.requestId)).map((r) => r.requestId);
        if (JSON.stringify(blockedResults) !== JSON.stringify(blockedIds)) throw new Error("blocked action reordered or replayed");

        dropFeedback = true;
        await waitFor(() => !dropFeedback || fastError, "missing feedback retry after the last ACK was lost");
        if (fastError) throw fastError;
        const beforeRetry = frames;
        await waitFor(() => frames > beforeRetry + 12 || fastError, "video did not resume after feedback retry");
        if (fastError) throw fastError;
        return {frames, deltas, framesWhileWaitingForKey, refreshMs, pauseRecoveryMs: pauses, refusedCreates, admittedCreates,
            fetchRecovery, resultFetchRecovery, framesWithBlockedCommand, droppedFeedback, repeatedFeedback,
            startupResultMs, delayedCloses, healthyFramesDuringFinDelay: framesDuringFinDelay,
            slowCloseReason: slowClose.message, healthyFramesDuringSlowPeer};
    } finally {
        slow?.close();
        fast.close();
        window.WebTransport = NativeTransport;
    }
}"""


def main():
    delayed_key = "--delayed-key" in sys.argv
    datagram_media = "--datagram-media" in sys.argv
    udp = next((arg for arg in sys.argv if arg in ("--udp-repair","--udp-no-repair")), None)
    full_bridge = "--bridge" in sys.argv or delayed_key
    fixture, bundle = map(lambda name: Path(name).resolve(),
                          (arg for arg in sys.argv[1:] if arg not in ("--bridge", "--delayed-key", "--datagram-media",udp)))
    with tempfile.TemporaryDirectory(prefix="moq-catalog-") as tmp:
        folder = Path(tmp)
        subprocess.run(
            [
                "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                "-nodes", "-days", "1", "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost",
                "-outform", "DER", "-out", "cert.der", "-keyout", "private.pem",
            ],
            cwd=folder, check=True, capture_output=True,
        )
        subprocess.run(
            ["openssl", "pkcs8", "-topk8", "-nocrypt", "-in", "private.pem", "-outform", "DER", "-out", "key.der"],
            cwd=folder, check=True, capture_output=True,
        )
        fingerprint = hashlib.sha256((folder / "cert.der").read_bytes()).hexdigest()

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path == "/moq.js":
                    body, mime = bundle.read_bytes(), "application/javascript"
                else:
                    body, mime = b"<!doctype html><title>MoQ catalog fixture</title>", "text/html"
                self.send_response(200)
                self.send_header("Content-Type", mime)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler) as page_server:
            thread = threading.Thread(target=page_server.serve_forever, daemon=True)
            thread.start()
            with subprocess.Popen(
                [fixture, folder / "cert.der", folder / "key.der"],
                stdout=subprocess.PIPE, text=True,
                env={**os.environ, "RUST_BACKTRACE": "1", "MOQ_FIXTURE_KEY_DELAY_MS": "500" if delayed_key else "0",
                     **({"MOQ_FIXTURE_FRAGMENT_VIDEO": "1"} if datagram_media or udp else {})},
            ) as server:
                try:
                    with selectors.DefaultSelector() as selector:
                        selector.register(server.stdout, selectors.EVENT_READ)
                        if not selector.select(timeout=5):
                            raise TimeoutError("WebTransport fixture did not bind")
                        port = int(server.stdout.readline())
                    with sync_playwright() as playwright:
                        if udp:
                            from moq_udp_repair import verify
                            verify(playwright, page_server.server_port, folder, port, fingerprint, udp == "--udp-repair")
                            return
                        browser = playwright.chromium.launch()
                        page = browser.new_page()
                        opened = []

                        def log_console(message):
                            print(f"browser {message.type}: {message.text}")
                            if message.text.startswith("subscribe start:") and " track=" in message.text:
                                opened.append(message.text.rsplit(" track=", 1)[1])

                        page.on("console", log_console)
                        page.goto(f"http://localhost:{page_server.server_port}")
                        if datagram_media:
                            print(page.evaluate(DATAGRAM_MEDIA_TEST, {"port": port, "fingerprint": fingerprint}))
                            tracks = ["catalog", "results", "video", "video-datagram", "audio", "audio-datagram"]
                            assert sorted(opened) == sorted(tracks), opened
                            return
                        if full_bridge:
                            print(page.evaluate(BRIDGE_TEST, {"port": port, "fingerprint": fingerprint,
                                                             "delayedKey": delayed_key}))
                            return
                        result = page.evaluate(
                            """async ({port, fingerprint}) => {
                                const {open} = await import("/moq.js");
                                const stream = await open({
                                    url: `https://localhost:${port}/api/v1/moq`,
                                    namespace: "ai-control/fixture/screen",
                                    webtransport: {serverCertificateHashes: [{value: fingerprint}]},
                                    signal: AbortSignal.timeout(5000),
                                });
                                try {
                                    return {
                                        version: stream.session.version,
                                        catalog: await Promise.race([
                                            stream.readCatalog(),
                                            new Promise((_, reject) => setTimeout(() => reject(new Error("Catalog timeout")), 5000)),
                                        ]),
                                    };
                                } finally {
                                    stream.close();
                                }
                            }""",
                            {"port": port, "fingerprint": fingerprint},
                        )
                        assert result["version"] == "moq-transport-22", result
                        assert result["catalog"]["tracks"] == [
                            {"name": "video", "packaging": "ai-control.screen.v1", "isLive": True, "role": "video"}
                        ], result
                        print(result)
                        browser.close()
                finally:
                    if server.poll() is None:
                        server.terminate()
                    page_server.shutdown()


if __name__ == "__main__":
    main()
