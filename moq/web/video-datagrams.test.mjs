import test from "node:test";
import assert from "node:assert/strict";
import {readVideoDatagrams} from "./video-datagrams.mjs";

function packet(id, {key = false, index = 0, count = 1} = {}) {
  const payload = new Uint8Array(index + 1 < count ? 1000 : 18);
  const head = new DataView(payload.buffer);
  head.setUint32(0, id);
  head.setUint16(4, index);
  head.setUint16(6, count);
  head.setUint8(8, Number(key));
  head.setBigUint64(9, BigInt(id));
  return {payload, timestamp: {value: id * 65536 + index}};
}

function fixture(t) {
  let now = 0, receive;
  t.mock.method(performance, "now", () => now);
  t.mock.timers.enable({apis: ["setTimeout"]});
  const idle = () => new Promise(setImmediate);
  const events = [];
  const done = readVideoDatagrams({
    recv: () => new Promise((resolve) => { receive = resolve; }),
    close() {},
  }, (_, id, key) => events.push({id, key}), requestKey => events.push({requestKey}));
  t.after(async () => {
    receive(null);
    await done;
  });
  return {
    events,
    async send(id, options) {
      receive(packet(id, options));
      await idle();
    },
    async advance(ms) {
      now += ms;
      t.mock.timers.tick(ms);
      await idle();
    },
  };
}

test("a complete IDR immediately repairs a gap left by a wholly missing frame", async (t) => {
  const f = fixture(t);
  await f.send(1, {key: true});
  await f.advance(20);
  await f.send(3, {key: true, count: 2, index: 1});
  await f.advance(20);
  await f.send(3, {key: true, count: 2});
  assert.deepEqual(f.events, [{id: 1, key: true}, {requestKey: false}, {id: 3, key: true}]);
  await f.send(2);
  await f.send(4);
  assert.deepEqual(f.events, [
    {id: 1, key: true}, {requestKey: false}, {id: 3, key: true}, {id: 4, key: false},
  ]);
});

test("a late first fragment does not extend the deadline started by a later frame", async (t) => {
  const f = fixture(t);
  await f.send(1, {key: true});
  await f.advance(20);
  await f.send(3);
  await f.advance(90);
  await f.send(2, {count: 2});
  await f.advance(9);
  assert.deepEqual(f.events, [{id: 1, key: true}]);
  await f.advance(1);
  assert.deepEqual(f.events, [{id: 1, key: true}, {requestKey: true}]);

  await f.advance(75);
  await f.send(2, {count: 2, index: 1});
  await f.send(4, {key: true});
  await f.send(5);
  assert.ok(f.events.slice(1, -2).every(event => event.requestKey === true));
  assert.deepEqual(f.events.slice(-2), [{id: 4, key: true}, {id: 5, key: false}]);
});
