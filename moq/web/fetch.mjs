import { Gate } from "./node_modules/@moq/net/auth_gate.js";
import { StreamCode, StreamError } from "./node_modules/@moq/net/error.js";
import { hooks } from "./node_modules/@moq/net/internal.js";
import { Writer } from "./node_modules/@moq/net/stream.js";
import { untilAborted } from "./node_modules/@moq/net/util/abort.js";
import { wireOf } from "./node_modules/@moq/net/wire.js";
import { FetchHeader, FetchOk } from "./node_modules/@moq/net/ietf/fetch.js";
import * as Message from "./node_modules/@moq/net/ietf/message.js";
import { FetchFrame } from "./node_modules/@moq/net/ietf/object.js";
import { toWire } from "./node_modules/@moq/net/ietf/priority.js";
import { RequestStream } from "./node_modules/@moq/net/ietf/request_stream.js";

// The native ordered reader fetches a missing command group when another QUIC
// stream overtakes it. Answer from the same publication cache, without replaying
// an action or changing the subscription's sequence checks.
export async function serveFetch({ quic, session, source, grant, msg, stream }) {
  const request = new RequestStream(stream, session, quic, {finCancels: false});
  const task = async () => {
    const type = msg.type, filter = type.filter;
    if (type.kind !== "filtered" || type.trackName !== "commands" || msg.rangeFilters ||
        filter?.kind !== "absolute" || filter.startGroup !== filter.endGroup ||
        filter.startObject !== 0n) {
      await request.refuse("fetch", {condition: "not_supported", reasonPhrase: "command group fetch required"});
      return;
    }
    const stop = new AbortController();
    const cancel = new StreamError(StreamCode.Cancel, {message: "fetch cancelled"});
    void request.ended.then(() => stop.abort(cancel));
    const gate = new Gate(grant);
    const watch = gate.watch(type.trackNamespace, () => stop.abort(cancel));
    let track, group, data;
    try {
      if (!gate.allows(type.trackNamespace)) {
        await request.refuse("fetch", {condition: "unauthorized", reasonPhrase: "not granted"});
        return;
      }
      const broadcast = source && wireOf(source).local(type.trackNamespace);
      if (broadcast) {
        track = broadcast.track(type.trackName).subscribe({
          ranges: [{start: filter.startGroup, end: filter.endGroup}],
        });
        group = hooks.cachedGroup(track, filter.startGroup);
      }
      if (!group) {
        await request.refuse("fetch", {condition: "does_not_exist", reasonPhrase: "command group unavailable"});
        return;
      }
      const info = await untilAborted(track.info, stop.signal);
      const frame = await untilAborted(group.readFrameIndex(), stop.signal);
      if (!frame || frame.index !== 0) throw new Error("invalid cached command");
      const version = session.version;
      await untilAborted(Message.write(request.writer, FetchOk.id, new FetchOk({
        endOfTrack: false, endLocation: {group: filter.startGroup, object: 0n},
      }), version), stop.signal);
      data = await Writer.tryOpen(quic, {
        version, cancel: request.ended, sendOrder: 32,
      });
      if (!data) return;
      await untilAborted(new FetchHeader({requestId: msg.requestId}).encode(data, version), stop.signal);
      await untilAborted(new FetchFrame({
        payload: frame.payload, priority: toWire(info.priority),
      }).encode(data, {group: filter.startGroup, object: 0, first: true}, version), stop.signal);
      data.close();
      await untilAborted(data.closed, stop.signal);
    } catch (error) {
      data?.reset(error);
      throw error;
    } finally {
      watch.dispose();
      group?.close();
      track?.close();
    }
  };
  await request.serve(task());
}
