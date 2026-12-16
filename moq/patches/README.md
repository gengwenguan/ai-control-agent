# Native Datagram send callbacks

The application uses verified crates.io archives plus these patches. Prepare them
with `python3 moq/prepare-deps.py` before a direct Cargo invocation; Android's
`moq/build-android.sh` does this automatically. Python 3 and `patch` are required.
Preparation uses the Cargo archive cache when available, otherwise downloads from
`static.crates.io`. SHA-256 values are pinned in the script. Only `moq/.deps/` is
written; the registry remains unchanged. Re-run preparation after changing patches.

| Package | Archive version | Source baseline |
| --- | --- | --- |
| moq-net / moq-tokio | 0.22.0 | moq-dev/moq `c17e69b04d0d3e8042b73a255fdff32f2d73ef50` |
| kuic | 0.1.1 | moq-dev/moq `3b4a56f2d8b9e3792cec68ec86738bcebb3a63f9` |

The patched `src/` baselines match those published packages. The archives retain
their normalized Cargo manifests and MIT/Apache-2.0 licensing. Cargo uses relative
`[patch.crates-io]` paths and the committed lockfile; no machine-local checkout or
uncommitted dependency repository is needed to reproduce the application build.
The patches include upstream-source regression fixtures for later maintenance.

`datagram::Producer::set_source(Arc<dyn SourceFactory>)` must run before consumers
exist. Each subscription gets an independent `Source`; cloning a reader copies its
cursor. `poll_datagram(waiter, max_size, None)` returns one packet or registers the waiter
and returns `Pending`. Finish/error terminates that reader. `Producer::finish()`
interrupts source tracks. Native QUIC invokes the callback only when congestion
control and pacing permit packet construction. Other transports/local readers can
poll it without that timing guarantee.

Callbacks can run under the connection lock: no session access, blocking I/O, JNI,
or transport reentry. Application queue guards are released before wakeups and
packet allocation. The media source raises a coalesced flag for keyframe requests;
the bridge services it through the existing 150 ms rate limit.

The transport reserves actual WebTransport framing; MoQ reserves 32 bytes for its
headers. Application video retains the existing 1,000-byte packet / 17-byte header
/ 983-byte nonfinal fragment format. At most one packet can be held for packet-tail
deferral after construction; packets already handed to transport cannot be revoked.
The native relay also pulls from its bounded incoming packet ring, but that ring
has no application GOP semantics. Direct and Hub room media both support
Datagram tracks on demand. Hub upstream video uses ranked sources with bounded repair;
reliable viewers can remain active alongside Datagram viewers.

QUIC ACK/congestion control remain active. This adds no media ACK, credit or
periodic playback report. Empty sender queues do not prove successful decoding
or display. Stream/WSS feedback remains in place.

`set_scheduled_source(factory, options)` opts a native publisher into ranked
connection-local scheduling. If `options.repair` is set, the original MoQ key
tags the encoded DATAGRAM locally. QUIC loss can call that same reader with
`Some(key)`; it may return only the original object or decline without ending
the fresh reader. A late ACK cancels outstanding hints. The [direct phone
design](../../docs/design/datagram-direct-minimal.md) documents the actual call sites,
tracking bounds, retry limits, and the opt-in browser test.

`lazy-source-readiness.patch` follows `kuic.patch`. A scheduled source can wake
the connection and then return no packet (for example, after cache expiry).
The packet builder records that it actually polled a source before allowing an
ACK-only packet in this case; ordinary stream sendability assertions remain
active. Its regression test combines an empty scheduled source with pending ACKs.
