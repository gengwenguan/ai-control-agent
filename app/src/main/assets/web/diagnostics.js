(() => {
  "use strict";

  const PATH = "/api/v1/diagnostics/web";
  const PREFIX = "phone-control-diagnostic-";
  const MAX_BYTES = 16 * 1024;
  const MAX_CACHE_BYTES = 128 * 1024;
  const MAX_BATCHES = 12;
  const LIFETIME = 48 * 60 * 60 * 1000;
  const encoder = new TextEncoder();
  const id = crypto.randomUUID?.() || `web-${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const queue = new Map();
  const fields = new Set([
    "instanceId", "version", "versionCode", "attemptId", "peerId", "transport", "mode",
    "phase", "reason", "detail", "code", "retryable", "seq", "commandType", "source", "stage", "stageMs", "errorName",
    "received", "decoded", "drawn", "acknowledged", "bytes", "lastTimestampUs", "lastFrameAgeMs",
    "decodeQueueSize", "width", "height", "rttMs", "pendingActions",
    "feedbackSeq", "feedbackTimestampUs", "feedbackAgeMs",
  ]);
  let enabled = false, sending = false, timer, lastAttempt = -Infinity;
  let events = [], context = {}, counts = {}, snapshot = () => ({});
  let reportStatus = "等待连接";

  function clean(value) {
    return String(value).replace(/(?:https?|wss?):\/\/[^\s"'<>]+/gi, "[url]")
      .replace(/(?:ticket|token|authorization)\s*[:=]\s*\S+/gi, "[credential]")
      .slice(0, 256);
  }

  function select(data) {
    const selected = {};
    for (const [key, value] of Object.entries(data || {})) {
      if (!fields.has(key)) continue;
      if (typeof value === "string") selected[key] = clean(value);
      else if (typeof value === "boolean" || typeof value === "number" && Number.isFinite(value)) {
        selected[key] = value;
      }
    }
    return selected;
  }

  function render() {
    const label = document.querySelector("#diagnosticId");
    const status = document.querySelector("#diagnosticStatus");
    if (label) label.textContent = id;
    if (status) status.textContent = reportStatus;
  }

  function remove(batchId) {
    queue.delete(batchId);
    try { localStorage.removeItem(PREFIX + batchId); } catch { /* Memory queue remains usable. */ }
  }

  function restore() {
    try {
      for (const key of Object.keys(localStorage)) {
        if (!key.startsWith(PREFIX)) continue;
        const raw = localStorage.getItem(key);
        const batch = JSON.parse(raw);
        if (!batch || key !== PREFIX + batch.batchId || typeof batch.createdAt !== "number" ||
            Date.now() - batch.createdAt > LIFETIME || encoder.encode(raw).length > MAX_BYTES) {
          localStorage.removeItem(key);
          continue;
        }
        queue.set(batch.batchId, {raw, at: batch.createdAt});
      }
    } catch { /* Storage may be disabled or full. */ }
    const oldest = [...queue].sort((a, b) => a[1].at - b[1].at);
    let bytes = oldest.reduce((total, [, item]) => total + encoder.encode(item.raw).length, 0);
    while (oldest.length > MAX_BATCHES || bytes > MAX_CACHE_BYTES ||
           oldest.length && Date.now() - oldest[0][1].at > LIFETIME) {
      const [batchId, item] = oldest.shift();
      bytes -= encoder.encode(item.raw).length;
      remove(batchId);
    }
  }

  function collect() {
    if (!events.length && !Object.keys(counts).length) return;
    const batchId = crypto.randomUUID?.() || `${id}-${Date.now()}-${Math.random().toString(16).slice(2)}`;
    const batch = {
      batchId, sessionId: id, createdAt: Date.now(),
      environment: {
        browser: /Firefox/i.test(navigator.userAgent) ? "Firefox"
          : /Edg/i.test(navigator.userAgent) ? "Edge"
            : /Chrome|CriOS/i.test(navigator.userAgent) ? "Chrome" : /Safari/i.test(navigator.userAgent) ? "Safari" : "other",
        mobile: /Mobile|Android/i.test(navigator.userAgent),
      },
      events,
      summary: {...select(context), ...select(snapshot()), ...counts},
    };
    let raw = JSON.stringify(batch);
    while (encoder.encode(raw).length > MAX_BYTES && batch.events.length) {
      batch.events.shift();
      raw = JSON.stringify(batch);
    }
    events = [];
    counts = {};
    if (encoder.encode(raw).length > MAX_BYTES) return;
    queue.set(batchId, {raw, at: batch.createdAt});
    try { localStorage.setItem(PREFIX + batchId, raw); } catch { /* Retry from memory. */ }
    restore();
  }

  async function flush() {
    clearTimeout(timer);
    timer = undefined;
    if (!enabled || sending) return;
    collect();
    restore();
    if (!queue.size) return;
    if (!navigator.onLine) { reportStatus = "离线，已缓存"; render(); return; }
    sending = true;
    lastAttempt = performance.now();
    try {
      for (const [batchId, item] of [...queue]) {
        const controller = new AbortController();
        const timeout = setTimeout(() => controller.abort(), 5000);
        try {
          const response = await fetch(PATH, {
            method: "POST", headers: {"Content-Type": "application/json"},
            body: item.raw, cache: "no-store", signal: controller.signal,
          });
          if (!response.ok) throw new Error(`HTTP ${response.status}`);
          const receipt = await response.json();
          if (receipt.batchId !== batchId || receipt.accepted !== true) throw new Error("invalid receipt");
          remove(batchId);
        } finally { clearTimeout(timeout); }
      }
      reportStatus = `已上传 ${new Date().toLocaleTimeString()}`;
    } catch {
      reportStatus = "待补传，已缓存";
    } finally {
      sending = false;
      render();
    }
  }

  function record(kind, data = {}, urgent = false) {
    events.push({
      at: Date.now(), elapsedMs: Math.round(performance.now()), kind: clean(kind),
      hidden: document.hidden, online: navigator.onLine, ...select(context),
      ...(urgent ? select(snapshot()) : {}), ...select(data),
    });
    if (events.length > 40) events.shift();
    if (urgent && timer === undefined) {
      timer = setTimeout(() => void flush(), Math.max(100, 2000 - (performance.now() - lastAttempt)));
    }
  }

  function background(phase) {
    record("lifecycle", {phase});
    collect();
    if (!enabled) return;
    // Beacon acceptance is not a server receipt. Keep the batch for an
    // acknowledged retry; the device deduplicates it by batchId.
    for (const item of queue.values()) {
      if (!navigator.sendBeacon?.(PATH, new Blob([item.raw], {type: "application/json"}))) break;
    }
  }

  window.webDiagnostics = {
    record,
    count(key, amount = 1) {
      if (fields.has(key) && Number.isFinite(amount)) counts[key] = (counts[key] || 0) + amount;
    },
    update(data) { context = {...context, ...select(data)}; },
    configure(status, provider) {
      snapshot = provider || snapshot;
      const wasEnabled = enabled;
      enabled = status.diagnostics?.web === PATH && location.protocol === "https:";
      context = {...context, ...select({instanceId: status.instanceId,
        version: status.app?.versionName, versionCode: status.app?.versionCode})};
      if (enabled && !wasEnabled) void flush();
      else if (!enabled) { reportStatus = "需要新版 HTTPS 服务"; render(); }
    },
    flush,
  };
  restore();
  record("lifecycle", {phase: "opened"});
  render();
  setInterval(() => void flush(), 30000);
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) background("hidden");
    else { record("lifecycle", {phase: "visible"}); void flush(); }
  });
  window.addEventListener("pagehide", () => background("pagehide"));
  window.addEventListener("pageshow", () => { record("lifecycle", {phase: "pageshow"}); void flush(); });
  window.addEventListener("online", () => { record("network", {phase: "online"}); void flush(); });
  window.addEventListener("offline", () => { record("network", {phase: "offline"}); collect(); reportStatus = "离线，已缓存"; render(); });
  window.addEventListener("error", (event) => record("error", {source: "window", reason: event.message}, true));
  window.addEventListener("unhandledrejection", (event) => record("error", {source: "promise", reason: event.reason?.message || event.reason?.name}, true));
})();
