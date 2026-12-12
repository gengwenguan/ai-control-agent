import { build } from "esbuild";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";

const output = process.argv[2];
if (!output) throw new Error("Pass the output bundle path");
await build({
  entryPoints: ["session.mjs"],
  outfile: output,
  bundle: true,
  format: "esm",
  target: "es2022",
  minify: true,
  legalComments: "eof",
  plugins: [{
    name: "webtransport-handshake-diagnostics",
    setup(builder) {
      builder.onLoad({filter: /[\\/]@moq[\\/]net[\\/]connection[\\/]connect\.js$/}, async ({path}) => {
        let contents = await readFile(path, "utf8");
        const replace = (from, to) => {
          if (contents.split(from).length !== 2) throw new Error(`MoQ handshake log patch no longer matches ${path}: ${from}`);
          contents = contents.replace(from, to);
        };
        // Keep the callback out of WebTransport's options and observe each actual dial,
        // including a hedged attempt. The original ready promise still drives negotiation.
        replace("serverCertificateHashes: _hashes, ...webtransport",
          "serverCertificateHashes: _hashes, onHandshake, mediaDatagramReceiveBuffer, ...webtransport");
        replace("return { url: finalUrl, options: finalOptions };",
          "return { url: finalUrl, options: finalOptions, onHandshake, mediaDatagramReceiveBuffer };");
        replace("    const quic = new WebTransport(target.url, target.options);",
          `    const started = performance.now();
    const report = (phase, error) => {
        try {
            target.onHandshake?.({phase, stageMs: Math.round(performance.now() - started),
                errorName: error?.name, detail: error?.message, source: error?.source,
                code: error?.streamErrorCode ?? undefined});
        } catch { /* Diagnostics must not affect the dial. */ }
    };
    report("webtransport_opening");
    let quic;
    try {
        quic = new WebTransport(target.url, target.options);
    } catch (error) {
        report("webtransport_failed", error);
        throw error;
    }
    // Chromium can queue only one incoming datagram by default. A burst of
    // video fragments will otherwise discard part of an IDR before MoQ reads it.
    const datagrams = quic.datagrams;
    if (datagrams && target.mediaDatagramReceiveBuffer) {
        if ("incomingMaxBufferedDatagrams" in datagrams) {
            datagrams.incomingMaxBufferedDatagrams = target.mediaDatagramReceiveBuffer;
        } else if ("incomingHighWaterMark" in datagrams) {
            datagrams.incomingHighWaterMark = target.mediaDatagramReceiveBuffer;
        }
    }
    if (target.onHandshake) void quic.ready.then(
        () => report("webtransport_ready"), error => report("webtransport_failed", error));`);
        return {contents, loader: "js"};
      });
    },
  }, {
    name: "ietf-draft22-stream-credit",
    setup(builder) {
      builder.onLoad({filter: /[\\/]@moq[\\/]net[\\/]open\.js$/}, async ({path}) => {
        const original = "quic.createUnidirectionalStream(options(sendOrder))";
        const contents = await readFile(path, "utf8");
        if (contents.split(original).length !== 2) throw new Error(`MoQ stream patch no longer matches ${path}`);
        return {contents: `import {createSendStream} from ${JSON.stringify(resolve("send-stream.mjs"))};\n` +
          contents.replace(original, "createSendStream(quic, options(sendOrder))"), loader: "js"};
      });
    },
  }, {
    name: "ietf-draft22-command-fetch",
    setup(builder) {
      builder.onLoad({filter: /[\\/]@moq[\\/]net[\\/]ietf[\\/]connection\.js$/}, async ({path}) => {
        let contents = await readFile(path, "utf8");
        const replace = (from, to) => {
          if (contents.split(from).length !== 2) throw new Error(`MoQ FETCH patch no longer matches ${path}: ${from}`);
          contents = contents.replace(from, to);
        };
        replace("    #publisher;", "    #publisher;\n    #published;");
        replace("        this.liveness = liveness;", "        this.liveness = liveness;\n        this.#published = publish;");
        replace('this.#refuseUnsupported(stream, "fetch", "FETCH is not supported")',
          "serveFetch({quic: this.#quic, session: this.#session, source: this.#published, grant: this.#auth.scope, msg, stream})");
        return {contents: `import {serveFetch} from ${JSON.stringify(resolve("fetch.mjs"))};\n` + contents, loader: "js"};
      });
    },
  }, {
    // @moq/net 0.22.0 implements the local refresh API, but its IETF subscriber
    // omits DYNAMIC_GROUPS and only sends priority updates. Keep the wire fix
    // scoped to the pinned library in this bundle, without editing node_modules.
    name: "ietf-draft22-refresh",
    setup(builder) {
      builder.onLoad({filter: /[\\/]@moq[\\/]net[\\/]ietf[\\/](subscriber|properties)\.js$/}, async ({path}) => {
        let contents = await readFile(path, "utf8");
        const replace = (from, to) => {
          if (contents.split(from).length !== 2) throw new Error(`MoQ patch no longer matches ${path}: ${from}`);
          contents = contents.replace(from, to);
        };
        if (path.endsWith("properties.js")) {
          replace("if (abs === 4n) {", `if (abs === 0x30n) {
            once(abs);
            if (value > 1n) throw new Error("invalid DYNAMIC_GROUPS");
            properties.dynamicGroups = value === 1n;
        } else if (abs === 4n) {`);
        } else {
          replace("maxAge: maxCacheDuration === undefined ? null : Duration.millis(Number(maxCacheDuration)),",
            `maxAge: maxCacheDuration === undefined ? null : Duration.millis(Number(maxCacheDuration)),
                refresh: ok.properties.dynamicGroups ? {interval: Duration.millis(150)} : undefined,`);
          replace("const stop = new AbortController();\n        void stopped.then(() => stop.abort());",
            `const stop = new AbortController();
        const demand = producer.demand();
        const asked = hooks.demandAsked(demand);
        const edge = hooks.producerLargest(producer);
        let sentGroup;
        void stopped.then(() => stop.abort());`);
          replace("if (!subscription || wanted === sent || unanswered.peek() > 0) {",
            `const group = asked.peek();
            const largest = edge.peek()?.group;
            const refresh = group !== undefined && largest !== undefined && group > largest && group !== sentGroup;
            if (!subscription || (wanted === sent && !refresh) || unanswered.peek() > 0) {`);
          replace("unanswered.changed(() => resolve()));",
            "unanswered.changed(() => resolve()), asked.changed(() => resolve()), edge.changed(() => resolve()));");
          replace("parameters.subscriberPriority = wanted;",
            "parameters.subscriberPriority = wanted;\n            if (refresh) parameters.vars.set(0x32n, group);");
          replace("sent = wanted;\n            console.debug(`subscribe update:",
            "sent = wanted;\n            if (refresh) { sentGroup = group; demand.refresh.peek(); }\n            console.debug(`subscribe update:");
        }
        return {contents, loader: "js"};
      });
    },
  }],
});
