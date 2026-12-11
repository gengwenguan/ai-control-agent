// Retain the SDK's queued open when Chromium refuses an exhausted stream limit.
// Only a create that returned no stream is retried; no object/action is replayed.
const sessions = new WeakMap();
export async function createSendStream(quic, options) {
  let state = sessions.get(quic);
  if (!state) {
    state = {closed: false};
    state.stopped = quic.closed.then(
      () => { state.closed = true; },
      () => { state.closed = true; },
    );
    sessions.set(quic, state);
  }
  const deadline = performance.now() + 250;
  for (;;) {
    if (state.closed) throw new Error("MoQ 会话已关闭");
    try {
      return await quic.createUnidirectionalStream(options);
    } catch (error) {
      if (state.closed) throw error;
      if (error.name !== "WebTransportError" || performance.now() >= deadline) {
        quic.close({closeCode: 66, reason: "send stream unavailable"});
        throw error;
      }
      await Promise.race([state.stopped, new Promise((resolve) => setTimeout(resolve, 16))]);
    }
  }
}
