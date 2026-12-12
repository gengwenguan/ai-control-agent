import { Clock, Errors, Origin, Path, StreamCode, Time } from "@moq/net";
import { connect } from "./node_modules/@moq/net/connection/index.js";

const VERSION = "moq-transport-22";
const AUDIO_FORMAT = "ai-control.audio.v1";
const text = new TextDecoder("utf-8", { fatal: true });
const json = new TextEncoder();
const empty = new Uint8Array();
const MAX_MOVE_DATAGRAM = 1000;
const controlRange = {ranges: [{start: 0n, order: "ascending", priority: 32}]};

function closeError(reason) {
  const labels = {
    2: "MoQ 鉴权失败", 3: "MoQ 协议错误", 17: "MoQ 命令等待超时",
    21: "MoQ 协议版本不匹配", 22: "MoQ 凭据格式错误", 48: "MoQ 能力不支持",
    64: "MoQ 视频消费确认超时", 65: "MoQ 命令序号缺口", 66: "MoQ 发送流创建失败",
  };
  const error = new Error(labels[reason?.code] || reason?.message || "MoQ 传输已关闭", {cause: reason});
  error.code = reason?.code;
  error.detail = reason?.detail;
  error.retryable = ![2, 3, 21, 22, 48, 65].includes(reason?.code);
  return error;
}

function protocolError(message, detail) {
  const error = new Error(message);
  error.retryable = false;
  error.detail = detail;
  return error;
}

// The caller owns reconnect policy. Each new dial starts with a fresh control session.
export async function open({ url, namespace, ticket, signal, webtransport, diagnostic }) {
  const publisher = new Origin.Producer();
  const subscriber = new Origin.Producer();
  let session, broadcast;
  const close = () => {
    signal?.removeEventListener("abort", close);
    session?.close();
    broadcast?.close();
    subscriber.close();
    publisher.close();
  };
  try {
    signal?.throwIfAborted();
    signal?.addEventListener("abort", close, {once: true});
    session = await connect({
      url: new URL(url),
      versions: [VERSION],
      websocket: { enabled: false },
      webtransport: diagnostic ? {...webtransport, onHandshake: diagnostic} : webtransport,
      publish: publisher.consume(),
      consume: subscriber,
      tokens: ticket ? [ticket] : [],
      signal,
    });
    if (session.version !== VERSION) throw protocolError("MoQ 协议版本不匹配");
    signal?.throwIfAborted();
    diagnostic?.({phase: "setup_ready"});
    const request = subscriber.request(Path.from(namespace));
    broadcast = await request.broadcast();
    const catalog = broadcast.track("catalog")
      .subscribe({ranges: [{start: {live: {min: null, max: null}}, priority: 32}]}).ordered();
    const readCatalog = async () => {
      const frame = await catalog.readFrame();
      if (!frame) throw new Error("MoQ Catalog 已关闭");
      const parsed = JSON.parse(text.decode(frame.payload));
      if (parsed.timescale !== 1_000_000 ||
          !parsed.tracks?.some((track) => track.name === "video" && track.packaging === "ai-control.screen.v1")) {
        throw protocolError("MoQ 视频封装不支持");
      }
      return parsed;
    };
    return { close, readCatalog, broadcast, publisher, session };
  } catch (error) {
    close();
    if (error.name === "Session") throw closeError(error);
    throw error;
  }
}

export async function connectScreen(options) {
  const stream = await open(options);
  try {
    const catalog = await stream.readCatalog();
    const {instanceId} = options;
    const control = catalog.control;
    if (!control || typeof control.controlSessionId !== "string" ||
        control.commandsNamespace !== `ai-control/${instanceId}/control/${control.controlSessionId}` ||
        control.commandsTrack !== "commands" || control.resultsTrack !== "results" ||
        (control.videoFeedbackTrack !== undefined && control.videoFeedbackTrack !== "video-feedback")) {
      throw protocolError("MoQ 控制轨道无效");
    }
    options.diagnostic?.({phase: "connected", peerId: control.controlSessionId});
    const route = stream.publisher.route(Path.from(control.commandsNamespace));
    const commands = route.broadcast.createTrack(control.commandsTrack, {
      priority: 32, maxAge: Clock.Duration.millis(3000),
    });
    if (!commands) throw new Error("MoQ 无法发布命令轨道");
    const feedback = control.videoFeedbackTrack &&
      route.broadcast.createDatagrams(control.videoFeedbackTrack, {priority: 32});
    if (control.videoFeedbackTrack && !feedback) throw new Error("MoQ 无法发布视频确认轨道");
    const moves = control.dragMoveTrack === "drag-moves" &&
      route.broadcast.createDatagrams(control.dragMoveTrack, {priority: 32});
    const results = stream.broadcast.track(control.resultsTrack).subscribe(controlRange).ordered();
    const video = stream.broadcast.track("video").subscribe().ordered();
    const hasAudio = catalog.tracks.some((track) =>
      track.name === "audio" && track.packaging === AUDIO_FORMAT && track.codec === "opus");
    let seq = 1, actionSeq = 0, feedbackSeq = 0, moveSeq = 0;
    let stopped = false, feedbackTimer, consumed = -1n, sent = -1n;
    let failed;
    const localFailure = new Promise((resolve) => { failed = resolve; });
    const close = () => {
      options.signal?.removeEventListener("abort", close);
      stopped = true;
      clearTimeout(feedbackTimer);
      stream.close();
    };
    options.signal?.addEventListener("abort", close, {once: true});
    const closed = Promise.race([Promise.resolve(stream.session.closed).then(closeError), localFailure]);
    void closed.then(close);
    const write = (message) => {
      if (stopped) throw new Error("MoQ 控制连接已关闭");
      const payload = json.encode(JSON.stringify({
        ...message, seq, instanceId, controlSessionId: control.controlSessionId,
      }));
      if (payload.byteLength > 16 * 1024) throw new Error("MoQ 控制消息过大");
      commands.writeFrame({timestamp: Time.Timestamp.unscaled(seq), payload});
      if (message.type === "action") actionSeq = seq;
      options.diagnostic?.({phase: "command", peerId: control.controlSessionId, seq, commandType: message.type,
        ...(message.type === "videoConsumed" ? {feedbackSeq: seq, feedbackTimestampUs: String(message.timestampUs)} : {})});
      seq++;
    };
    const publishFeedback = (retry = 0) => {
      feedbackTimer = undefined;
      if (stopped) return;
      try {
        const timestampUs = String(consumed);
        if (feedback) {
          // Object 0's Group ID is the cumulative PTS in microseconds. A retry
          // repeats the same object; a newer PTS replaces all older feedback.
          feedback.write({timestamp: Time.Timestamp.unscaled(consumed), payload: empty});
          if (!retry) options.diagnostic?.({phase: "feedback", peerId: control.controlSessionId,
            feedbackSeq: ++feedbackSeq, feedbackTimestampUs: timestampUs});
          // The last ACK can be lost just as the video window stops sending.
          if (retry < 2) feedbackTimer = setTimeout(() => publishFeedback(retry + 1), retry ? 200 : 100);
        } else {
          write({type: "videoConsumed", timestampUs});
        }
        sent = consumed;
      } catch (error) {
        failed(closeError(error));
        close();
      }
    };
    // Run the Catalog reader throughout the session. Decoder state changes only
    // once the corresponding access unit reaches the shared playback path.
    const catalogs = async () => { for (;;) await stream.readCatalog(); };
    return {
      close,
      closed,
      catalogs,
      subscribeAudio: hasAudio ? (accept) => {
        const audio = stream.broadcast.track("audio").subscribe();
        return {
          close: () => audio.close(),
          async read() {
            let last = -1n;
            for (;;) {
              const group = await audio.recvGroup();
              if (!group) return;
              let frame;
              try {
                if (group.start > last) frame = await group.readFrame();
              } catch (error) {
                // Opus packets are independent. A reset or expiry only drops this group.
                if (!(error instanceof Errors.Stream)) throw error;
              } finally {
                group.close();
              }
              if (!frame) continue;
              last = group.start;
              await accept(frame.payload);
            }
          },
        };
      } : undefined,
      sendMove(body) {
        if (stopped || !moves || moves.priority.peek() === undefined) return false;
        // Only reliable actions fence movement on servers that advertise support.
        const afterCommandSeq = control.dragMoveActionAnchor === true ? actionSeq : seq - 1;
        const payload = json.encode(JSON.stringify({afterCommandSeq, body}));
        if (payload.byteLength > MAX_MOVE_DATAGRAM) return false;
        moves.write({timestamp: Time.Timestamp.unscaled(++moveSeq), payload});
        return true;
      },
      send(message) {
        if (stopped) throw new Error("MoQ 控制连接已关闭");
        if (message.type !== "videoConsumed") return write(message);
        const timestamp = BigInt(message.timestampUs);
        if (timestamp <= consumed) return;
        const queued = consumed > sent;
        consumed = timestamp;
        if (queued) return;
        clearTimeout(feedbackTimer);
        feedbackTimer = setTimeout(publishFeedback, 16);
      },
      async readResults(accept) {
        for (let expected = 0n; ; expected++) {
          const item = await results.nextItem();
          if (!item) throw new Error("MoQ 控制回执已关闭");
          if (item.kind === "gap") {
            throw protocolError("MoQ 控制回执不连续",
              `expected=${expected}; gap=[${item.start},${item.end}); ${item.error.message || item.error.name}`);
          }
          const {group} = item;
          try {
            if (group.start !== expected) {
              throw protocolError("MoQ 控制回执不连续", `expected=${expected}; received=${group.start}`);
            }
            const frame = await group.readFrame();
            if (!frame || frame.payload.byteLength > 16 * 1024 || await group.readFrame()) {
              throw protocolError("MoQ 控制回执无效");
            }
            const message = JSON.parse(text.decode(frame.payload));
            if (message.type === "closed") {
              failed(closeError(message));
              return;
            }
            accept(message);
          } finally {
            group.close();
          }
        }
      },
      async readVideo(accept, lost) {
        for (;;) {
          const item = await video.nextItem();
          if (!item) throw new Error("MoQ 视频订阅已关闭");
          if (item.kind === "gap") {
            // Budget expiry of an old GOP must not refresh the newer one.
            if (!(item.error instanceof Errors.Stream && item.error.code === StreamCode.Old)) lost();
            continue;
          }
          const {group} = item;
          try {
            for (let expected = 0; ; expected++) {
              let frame;
              try {
                frame = await group.readFrameIndex();
              } catch (error) {
                // A stream reset only invalidates this GOP. A closed subscription
                // still errors out at the next video.nextItem().
                // Old groups yield to the live edge without refreshing its new GOP.
                if (!(error instanceof Errors.Stream && error.code === StreamCode.Old)) lost();
                break;
              }
              if (!frame) break;
              if (frame.index !== expected) {
                lost();
                break;
              }
              await accept(frame.payload, frame.timestamp.asMicros(), expected === 0);
            }
          } finally {
            group.close();
          }
        }
      },
      requestKey() { void video.refresh().catch(() => {}); },
    };
  } catch (error) {
    stream.close();
    throw error;
  }
}
