import test from "node:test";
import assert from "node:assert/strict";
import {createSendStream} from "./send-stream.mjs";

function transport(create) {
  let resolve;
  const quic = {
    attempts: 0, closed: new Promise((r) => { resolve = r; }),
    async createUnidirectionalStream(options) { this.attempts++; return create(options); },
    close(info) { this.info = info; resolve(info); },
  };
  return quic;
}
const unavailable = () => Object.assign(new Error("Failed to create send stream"), {name: "WebTransportError"});

test("retry only rejected creates and deliver the admitted stream once", async () => {
  const stream = {}, options = {waitUntilAvailable: true, sendOrder: 32};
  let attempts = 0;
  const quic = transport((actual) => {
    assert.equal(actual, options);
    if (++attempts <= 3) throw unavailable();
    return stream;
  });
  assert.equal(await createSendStream(quic, options), stream);
  assert.equal(quic.attempts, 4);
  assert.equal(quic.info, undefined);
  quic.close();
});

test("persistent exhaustion ends the session within the create retry budget", async () => {
  const quic = transport(() => { throw unavailable(); });
  const started = performance.now();
  await assert.rejects(createSendStream(quic, {}), {name: "WebTransportError"});
  assert.equal(quic.info.closeCode, 66);
  assert.ok(performance.now() - started < 500);
  assert.ok(quic.attempts > 1);
});

test("closing during retry stops new creates", async () => {
  const quic = transport(() => { queueMicrotask(() => quic.close()); throw unavailable(); });
  await assert.rejects(createSendStream(quic, {}));
  assert.equal(quic.attempts, 1);
});

test("invalid create arguments fail immediately", async () => {
  const quic = transport(() => { throw new TypeError("invalid options"); });
  await assert.rejects(createSendStream(quic, {}), TypeError);
  assert.equal(quic.attempts, 1);
  assert.equal(quic.info.closeCode, 66);
});
