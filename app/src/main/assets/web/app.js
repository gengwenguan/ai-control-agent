(() => {
  "use strict";
  const diagnostics = window.webDiagnostics;

  const DEFAULT_FRAME_INTERVAL_MS = 200;
  const FRAME_INTERVAL_STORAGE_KEY = "phone-control-frame-interval-ms";
  const FRAME_INTERVAL_OPTIONS = new Set([200, 300, 500, 800, 1000, 1500, 2000]);
  const DEFAULT_JPEG_QUALITY = 60;
  const SWIPE_MODE_STORAGE_KEY = "phone-control-swipe-mode";
  const SCREEN_MODE_STORAGE_KEY = "phone-control-screen-mode";
  const MOQ_MEDIA_STORAGE_KEY = "phone-control-moq-media-transport";
  const DRAG_DURATION_MS = 32;
  const DRAG_IDLE_MS = 30000;
  const DRAG_PATH = "/api/v1/actions/drag";
  const VIDEO_MAX_DELAY_MS = 450;
  const VIDEO_STALE_MS = 2000;
  const MOQ_KEY_TIMEOUT_MS = 2000;
  const VIDEO_FRAME_TIMEOUT_MS = 4000;
  const VIDEO_RETRY_DELAYS_MS = [500, 1000, 2000];
  const VIDEO_STABLE_MS = 5000;
  const METRICS_WINDOW_MS = 3000;
  const CLOCK_SAMPLE_LIFETIME_MS = 30000;
  const AUDIO_PREROLL_SECONDS = 0.05;
  const AUDIO_MAX_LEAD_SECONDS = 0.10;

  const elements = {
    connection: document.querySelector("#connection"),
    connectionText: document.querySelector("#connectionText"),
    captureStatus: document.querySelector("#captureStatus"),
    accessibilityStatus: document.querySelector("#accessibilityStatus"),
    resolutionStatus: document.querySelector("#resolutionStatus"),
    frameStatus: document.querySelector("#frameStatus"),
    frameSizeStatus: document.querySelector("#frameSizeStatus"),
    frameLatencyStatus: document.querySelector("#frameLatencyStatus"),
    frameRateStatus: document.querySelector("#frameRateStatus"),
    liveLatency: document.querySelector("#liveLatency"),
    liveFrameRate: document.querySelector("#liveFrameRate"),
    liveBitrate: document.querySelector("#liveBitrate"),
    endToEndStatus: document.querySelector("#endToEndStatus"),
    clockStatus: document.querySelector("#clockStatus"),
    bitrateStatus: document.querySelector("#bitrateStatus"),
    frameInterval: document.querySelector("#frameInterval"),
    jpegQuality: document.querySelector("#jpegQuality"),
    jpegQualityValue: document.querySelector("#jpegQualityValue"),
    errorMessage: document.querySelector("#errorMessage"),
    screenShell: document.querySelector("#screenShell"),
    screenImage: document.querySelector("#screenImage"),
    screenVideo: document.querySelector("#screenVideo"),
    screenMode: document.querySelector("#screenMode"),
    moqMediaRow: document.querySelector("#moqMediaRow"),
    moqMediaTransport: document.querySelector("#moqMediaTransport"),
    moqMediaStatus: document.querySelector("#moqMediaStatus"),
    moqRepairRow: document.querySelector("#moqRepairRow"),
    moqRepair: document.querySelector("#moqRepair"),
    videoStatus: document.querySelector("#videoStatus"),
    audioToggle: document.querySelector("#audioToggle"),
    audioStatus: document.querySelector("#audioStatus"),
    mediaVolumeRow: document.querySelector("#mediaVolumeRow"),
    mediaVolumeValue: document.querySelector("#mediaVolumeValue"),
    mediaVolumeStatus: document.querySelector("#mediaVolumeStatus"),
    volumeDown: document.querySelector("#volumeDown"),
    volumeUp: document.querySelector("#volumeUp"),
    screenEmpty: document.querySelector("#screenEmpty"),
    touchMarker: document.querySelector("#touchMarker"),
    swipeMode: document.querySelector("#swipeMode"),
    swipeHelp: document.querySelector("#swipeHelp"),
    dragStatus: document.querySelector("#dragStatus"),
    releaseDrag: document.querySelector("#releaseDrag"),
    brandTitle: document.querySelector("#brandTitle"),
    deviceTypeStatus: document.querySelector("#deviceTypeStatus"),
    tvControls: document.querySelector("#tvControls"),
    focusedNode: document.querySelector("#focusedNode"),
    tvNode: document.querySelector("#tvNode"),
    unlockPhone: document.querySelector("#unlockPhone"),
    unlockStatus: document.querySelector("#unlockStatus"),
    screenStage: document.querySelector("#screenStage"),
    panel: document.querySelector("#controlPanel"),
    openPanel: document.querySelector("#openPanel"),
    closePanel: document.querySelector("#closePanel"),
    focusMode: document.querySelector("#focusMode"),
    floatNav: document.querySelector("#floatNav"),
    floatNavToggle: document.querySelector("#floatNavToggle"),
    floatNavMenu: document.querySelector("#floatNavMenu"),
    floatOpenPanel: document.querySelector("#floatOpenPanel"),
    interceptBack: document.querySelector("#interceptBack"),
    restoreControls: document.querySelector("#restoreControls"),
    browserFullscreen: document.querySelector("#browserFullscreen"),
    modeSummary: document.querySelector("#modeSummary"),
    screenNotice: document.querySelector("#screenNotice"),
    modeNotice: document.querySelector("#modeNotice"),
    serviceStatus: document.querySelector("#serviceStatus"),
    latencyLabel: document.querySelector("#latencyLabel"),
    transportStatus: document.querySelector("#transportStatus"),
    jpegHint: document.querySelector("#jpegHint"),
    fullscreenHint: document.querySelector("#fullscreenHint"),
    tvNodes: document.querySelector("#tvNodes"),
  };

  const state = {
    instanceId: null,
    generation: 0,
    frame: null,
    displayRatio: null,
    viewRotation: 0,
    screenMode: "jpeg",
    preferredScreenMode: loadScreenMode(),
    autoVideoPending: true,
    video: null,
    videoRetryCount: 0,
    videoRetryTimer: null,
    moqRecoveryDeadline: 0,
    videoAvailable: false,
    moq: null,
    moqMediaPreference: loadMoqMediaTransport(),
    moqRepair: true,
    audioAvailable: false,
    audioReason: "",
    audioError: "",
    audioEnabled: true,
    audioContext: null,
    audio: null,
    mediaVolume: null,
    volumeQueue: [],
    volumeBusy: false,
    volumeRevision: 0,
    volumeError: "",
    objectUrl: null,
    pointerStart: null,
    framePollPromise: null,
    pollingStatus: false,
    frameIntervalMs: loadFrameInterval(),
    frameTimer: null,
    jpegQuality: DEFAULT_JPEG_QUALITY,
    configTimer: null,
    pendingConfig: null,
    updatingConfig: false,
    sendingConfig: false,
    frameEtag: null,
    displayedFrameTimes: [],
    mediaBytes: [],
    frameLatencies: [],
    metricsSince: performance.now(),
    metricsEpoch: 0,
    clockSamples: [],
    touchMarkerTimer: null,
    errors: {},
    swipeMode: loadSwipeMode(),
    gestureAvailable: false,
    dragAvailable: false,
    maxTouchPoints: 1,
    maxTouchStarts: null,
    drag: null,
    isTv: false,
    controlBackend: null,
    deviceState: null,
    control: null,
    captureReady: false,
    uiReady: false,
    focusAvailable: false,
    pollingUi: false,
    tvActionBusy: false,
    ui: null,
    tvNodes: [],
    unlockAvailable: false,
    unlockBusy: false,
    unlockNoticeTimer: null,
    modeNoticeTimer: null,
    statusConnected: false,
    controlReady: false,
    layoutBusy: false,
    panelTrigger: null,
    focusMode: false,
    landscapeView: false,
    orientationFocus: false,
  };

  function loadSwipeMode() {
    try {
      const stored = localStorage.getItem(SWIPE_MODE_STORAGE_KEY);
      return stored === "swipe" || stored === "drag" ? stored : "drag";
    } catch {
      return "drag";
    }
  }

  function loadMoqMediaTransport() {
    try {
      if (localStorage.getItem(MOQ_MEDIA_STORAGE_KEY) === "datagram") return "datagram";
    } catch { /* browser storage may be unavailable */ }
    return "stream";
  }

  function loadScreenMode() {
    try {
      const saved = localStorage.getItem(SCREEN_MODE_STORAGE_KEY);
      return saved === "jpeg" || saved === "moq" ? saved : "video";
    } catch {
      return "video";
    }
  }

  function loadFrameInterval() {
    try {
      const stored = Number.parseInt(
        localStorage.getItem(FRAME_INTERVAL_STORAGE_KEY),
        10,
      );
      return FRAME_INTERVAL_OPTIONS.has(stored)
        ? stored
        : DEFAULT_FRAME_INTERVAL_MS;
    } catch {
      return DEFAULT_FRAME_INTERVAL_MS;
    }
  }

  function storeFrameInterval(intervalMs) {
    try {
      localStorage.setItem(FRAME_INTERVAL_STORAGE_KEY, String(intervalMs));
    } catch {
      // The selected interval still applies for the current page session.
    }
  }

  function requestId() {
    if (globalThis.crypto && typeof globalThis.crypto.randomUUID === "function") {
      return globalThis.crypto.randomUUID();
    }
    return `web-${Date.now()}-${Math.random().toString(16).slice(2)}`;
  }

  function serviceRestartedError() {
    const error = new Error("控制服务已重启，请根据新页面重新操作");
    error.code = "service_restarted";
    return error;
  }

  function observeInstance(instanceId) {
    if (!instanceId || state.instanceId === instanceId) return;
    resetClock();
    resetLiveMetrics();
    if (state.instanceId) {
      stopControl(serviceRestartedError());
      stopVideo();
      state.videoRetryCount = 0;
      state.generation += 1;
      clearLocalPointer();
      if (state.drag) clearDrag(state.drag);
      state.frame = null;
      state.displayRatio = null;
      state.frameEtag = null;
      state.ui = null;
      state.tvNodes = [];
      state.captureReady = false;
      state.controlReady = false;
      state.deviceState = null;
      state.screenMode = "jpeg";
      state.autoVideoPending = true;
      elements.screenMode.value = "jpeg";
      elements.frameInterval.disabled = false;
      elements.jpegQuality.disabled = false;
      elements.videoStatus.textContent = "截图模式 · 服务已重启";
      state.gestureAvailable = false;
      state.dragAvailable = false;
      state.pendingConfig = null;
      state.updatingConfig = false;
      window.clearTimeout(state.configTimer);
      state.configTimer = null;
      state.displayedFrameTimes = [];
      elements.screenImage.hidden = true;
      elements.screenEmpty.hidden = false;
      elements.tvNode.replaceChildren(new Option("等待新页面", ""));
      elements.focusedNode.textContent = "等待新页面";
      elements.frameStatus.textContent = "未知";
      elements.frameRateStatus.textContent = "0.0 FPS";
      if (state.objectUrl) URL.revokeObjectURL(state.objectUrl);
      state.objectUrl = null;
      setError("控制服务已重启，请根据新页面重新操作", "action");
      renderDragControls();
      renderTvActions();
      fitScreen();
      scheduleNextFramePoll(0);
    }
    state.instanceId = instanceId;
  }

  async function apiFetch(path, options = {}, timeoutMs = 8000) {
    const controller = new AbortController();
    const timer = window.setTimeout(() => controller.abort(), timeoutMs);
    const generation = state.generation;
    if (options.method === "POST" && path.startsWith("/api/v1/actions/") && state.instanceId) {
      options = {...options, body: JSON.stringify({...JSON.parse(options.body), instanceId: state.instanceId})};
    }
    try {
      if (location.protocol === "https:" && !document.hidden && !options.controlHttp &&
          options.method === "POST" && path.startsWith("/api/v1/actions/")) {
        if (await ensureControl()) {
          if (generation !== state.generation) throw serviceRestartedError();
          return await sendControlAction(path, JSON.parse(options.body), timeoutMs);
        }
        // No action has been sent on this attempt; HTTP is safe only at this point.
        if (generation !== state.generation) throw serviceRestartedError();
      }
      const {controlHttp, ...httpOptions} = options;
      const response = await fetch(path, {
        ...httpOptions,
        signal: controller.signal,
        cache: "no-store",
      });
      // Consume the body under the same timeout; a stalled download must not stop polling.
      const blob = await response.blob();
      if (generation !== state.generation) throw serviceRestartedError();
      observeInstance(response.headers.get("X-Control-Instance-Id"));
      if (generation !== state.generation && options.method === "POST") throw serviceRestartedError();
      return {
        ok: response.ok,
        status: response.status,
        headers: response.headers,
        blob: async () => blob,
        json: async () => JSON.parse(await blob.text()),
      };
    } catch (error) {
      if (error.name === "AbortError") {
        throw new Error("请求超时，请检查手机连接");
      }
      throw error;
    } finally {
      window.clearTimeout(timer);
    }
  }

  function stopControl(error = new Error("控制连接已断开，未确认的动作请观察页面后重新操作")) {
    const control = state.control;
    if (!control) return;
    state.control = null;
    window.clearTimeout(control.openTimer);
    window.clearInterval(control.heartbeat);
    cancelClockProbe(control);
    state.clockSamples = state.clockSamples.filter((sample) => sample.source !== control.transport.type);
    state.frameLatencies = [];
    renderLiveMetrics();
    control.resolveReady(false);
    for (const pending of control.pending.values()) {
      window.clearTimeout(pending.timer);
      pending.reject(error);
    }
    control.pending.clear();
    if (state.drag?.control === control) clearDrag(state.drag, error.message);
    control.transport.close(error);
    renderViewerStatus();
  }

  function ensureControl() {
    if (location.protocol !== "https:" || !state.instanceId || document.hidden) return Promise.resolve(false);
    if (state.control) return state.control.readyPromise;
    if (state.screenMode === "moq") return Promise.resolve(false);
    const socket = new WebSocket(`wss://${location.host}/api/v1/control`);
    const control = beginControl({
      type: "wss",
      isOpen: () => socket.readyState === WebSocket.OPEN,
      busy: () => socket.bufferedAmount > 0,
      send: ({type, id, path, body}) =>
        socket.send(type === "clock" ? `clock:${id}` : type === "ping" ? "ping" : JSON.stringify({path, body})),
      close: () => socket.close(),
    }, 2000);
    socket.addEventListener("message", (event) => {
      if (state.control !== control) return;
      try { receiveControl(control, JSON.parse(event.data)); }
      catch (error) { stopControl(error); }
    });
    for (const event of ["close", "error"]) {
      socket.addEventListener(event, () => { if (state.control === control) stopControl(); });
    }
    return control.readyPromise;
  }

  function beginControl(transport, timeout) {
    const control = {transport, ready: false, pending: new Map(), clockPending: null, clockBurst: 0};
    control.readyPromise = new Promise((resolve) => { control.resolveReady = resolve; });
    state.control = control;
    control.openTimer = window.setTimeout(() => {
      if (state.control === control) stopControl();
    }, timeout);
    return control;
  }

  function receiveControl(control, message) {
    if (state.control !== control) return;
    const receivedAt = performance.now();
    observeInstance(message.instanceId);
    if (state.control !== control) return;
    const {transport} = control;
    if (message.type === "ready" && message.version === 1 && !control.ready) {
      control.ready = true;
      control.clockSync = message.clockSync === true;
      control.dragErrorsOnly = transport.type === "moq" && message.dragErrorsOnly === true;
      control.clockBurst = control.clockSync ? 4 : 0;
      window.clearTimeout(control.openTimer);
      control.heartbeat = window.setInterval(() => {
        try {
          if (!probeClock(control) && transport.isOpen()) transport.send({type: "ping"});
        } catch (error) { stopControl(error); }
      }, 2000);
      control.resolveReady(true);
      renderViewerStatus();
      probeClock(control);
    } else if (message.type === "clock") {
      const pending = control.clockPending;
      if (!pending || message.id !== pending.id) return;
      window.clearTimeout(pending.timer);
      control.clockPending = null;
      calibrateClock(message, pending.startedAt, receivedAt, transport.type);
      if (control.clockBurst > 0) control.clockTimer = window.setTimeout(() => probeClock(control), 75);
    } else if (message.type === "dragError" && control.dragErrorsOnly) {
      if (message.dragId !== control.lastDragId) return;
      const notice = message.body?.detail || "拖动失败，请观察画面后重新操作";
      const drag = state.drag;
      if (drag?.control === control && drag.id === message.dragId) clearDrag(drag, notice);
      else if (!drag) setError(notice, "action");
    } else if (message.type === "result") {
      const pending = control.pending.get(message.requestId);
      if (!pending) return;
      control.pending.delete(message.requestId);
      window.clearTimeout(pending.timer);
      const body = message.body;
      const blob = new Blob([JSON.stringify(body)], {type: "application/json"});
      pending.resolve({
        ok: message.httpStatus >= 200 && message.httpStatus < 300,
        status: message.httpStatus,
        transport: transport.type,
        headers: new Headers({"X-Control-Instance-Id": message.instanceId}),
        json: async () => body,
        blob: async () => blob,
      });
    } else throw new Error("控制连接协议无效");
  }

  function cancelClockProbe(control) {
    window.clearTimeout(control.clockTimer);
    window.clearTimeout(control.clockPending?.timer);
    control.clockPending = null;
    control.clockBurst = 0;
  }

  function probeClock(control) {
    if (state.control !== control || !control.ready || !control.clockSync || document.hidden ||
        state.drag?.control === control || control.clockPending || control.pending.size || control.transport.busy() ||
        !control.transport.isOpen()) return false;
    const id = requestId();
    const pending = {id, startedAt: performance.now()};
    pending.timer = window.setTimeout(() => cancelClockProbe(control), 2000);
    control.clockPending = pending;
    control.clockBurst = Math.max(0, control.clockBurst - 1);
    try {
      control.transport.send({type: "clock", id});
      return true;
    } catch (error) {
      stopControl(error);
      return false;
    }
  }

  function sendControlAction(path, body, timeoutMs) {
    const control = state.control;
    if (!control?.ready || !control.transport.isOpen()) {
      return Promise.reject(new Error("控制连接已断开，请重新操作"));
    }
    return new Promise((resolve, reject) => {
      if (control.pending.size >= 64) {
        stopControl(new Error("控制请求积压，拖动已结束，请重新操作"));
        reject(new Error("控制请求积压，请重新操作"));
        return;
      }
      const timer = window.setTimeout(() => {
        if (state.control === control) stopControl(new Error("控制回执超时，拖动正在清理，请观察页面确认结果"));
      }, timeoutMs);
      control.pending.set(body.requestId, {resolve, reject, timer});
      try {
        control.transport.send({type: "action", requestId: body.requestId, path, body});
      } catch (error) {
        stopControl(error);
      }
    });
  }

  async function readProblem(response) {
    try {
      const problem = await response.json();
      return problem.detail || problem.code || `HTTP ${response.status}`;
    } catch {
      return `HTTP ${response.status}`;
    }
  }

  function setError(message = "", source = "frame") {
    if (message && message !== state.errors[source] && (source === "frame" || source === "status")) {
      diagnostics?.record("error", {source, reason: message}, true);
    }
    state.errors[source] = message;
    elements.errorMessage.textContent =
      state.errors.action || state.errors.config || state.errors.ui || state.errors.frame || state.errors.status || "";
    renderViewerStatus();
  }

  function inVideoMode() {
    return state.screenMode !== "jpeg";
  }

  function canSelectMoqMediaTransport() {
    return inVideoMode() && state.moq?.mediaDatagrams === true;
  }

  function videoPictureStale() {
    return inVideoMode() && Boolean(state.video) &&
      performance.now() - state.video.lastFrame > VIDEO_STALE_MS;
  }

  function frameBlocked() {
    return !state.statusConnected || !state.controlReady || !state.captureReady ||
      !state.frame || Boolean(state.errors.frame) || videoPictureStale() || screenNeedsUnlock();
  }

  function screenNeedsUnlock() {
    return !state.isTv && (state.deviceState?.interactive === false ||
      state.deviceState?.keyguardLocked === true);
  }

  function screenWakeAvailable() {
    return screenNeedsUnlock() && state.statusConnected && state.controlReady &&
      state.unlockAvailable && !state.drag && !state.pointerStart;
  }

  function renderViewerStatus() {
    renderMediaVolume();
    const blocked = frameBlocked();
    const wakeAvailable = screenWakeAvailable();
    elements.screenShell.dataset.blocked = String(blocked);
    elements.screenShell.dataset.wake = String(wakeAvailable);
    elements.screenShell.setAttribute("aria-label", wakeAvailable ? "点按画面唤醒手机" : "远控画面操作区");
    const notice = !state.statusConnected ? "连接异常，画面已停留；请检查被控设备服务"
      : !state.controlReady ? "控制授权未连接，请在被控设备开启"
        : screenNeedsUnlock() ? (state.unlockBusy ? "正在唤醒手机…"
          : wakeAvailable ? (state.deviceState.keyguardSecure
            ? "点按画面唤醒；安全锁屏需在手机上解锁"
            : "点按画面，唤醒并进入主屏")
            : "手机已息屏或锁屏，当前无法一键唤醒")
        : !state.captureReady ? "画面采集不可用，请检查被控设备授权"
          : state.errors.frame ? "画面更新失败，已暂停画面操作"
            : inVideoMode() && blocked
              ? (state.videoRetryCount || videoPictureStale()
                ? "视频画面恢复中，已暂停画面操作" : "等待视频首帧，暂不可操作")
            : "";
    elements.screenNotice.textContent = notice;
    elements.screenNotice.hidden = !notice;
    const ready = state.statusConnected && state.controlReady &&
      (state.isTv ? state.focusAvailable : !blocked || wakeAvailable);
    elements.connection.dataset.ready = String(ready);
    elements.connectionText.textContent = !state.statusConnected ? "连接中断"
      : state.unlockBusy ? "正在唤醒" : wakeAvailable ? "可唤醒"
        : ready ? "可控制" : !state.controlReady ? "等待控制授权" : "等待画面";
    elements.serviceStatus.textContent = state.statusConnected ? "已连接" : "未连接";
    elements.modeSummary.textContent = state.screenMode === "moq" ? "MoQ" : inVideoMode() ? "视频" : "截图";
    elements.latencyLabel.textContent = inVideoMode() ? "收帧到绘制" : "请求到画面更新";
    elements.jpegHint.textContent = inVideoMode()
      ? "视频模式下，截图间隔与 JPEG 质量不作用于视频。" : "截图间隔与 JPEG 质量仅作用于截图模式。";
    const controlLabel = state.control?.ready ? (state.control.transport.type === "moq" ? "MoQ" : "WSS")
      : state.screenMode === "moq" ? "MoQ 连接中" : "HTTP";
    const moqMedia = state.video?.mediaTransport === "datagram" ? "MoQ Datagram"
      : state.video?.mediaTransport === "stream" ? "MoQ 可靠流" : "MoQ 连接中";
    elements.transportStatus.textContent = `控制：${controlLabel}；画面：` +
      (state.screenMode === "moq" ? moqMedia : inVideoMode() ? "WSS 视频" : "HTTP 截图");
    elements.moqMediaRow.hidden = !canSelectMoqMediaTransport();
    const switchingMedia = state.video?.switchingMedia;
    elements.moqMediaTransport.disabled = state.layoutBusy || state.unlockBusy || Boolean(switchingMedia) ||
      (state.screenMode === "moq" && !state.video?.mediaTransport);
    elements.moqMediaTransport.value = switchingMedia || state.moqMediaPreference;
    elements.moqRepairRow.hidden = state.moq?.videoDatagramRepair !== true || state.moqMediaPreference !== "datagram";
    elements.moqRepair.disabled = elements.moqMediaTransport.disabled;
    elements.moqRepair.checked = state.moqRepair;
    elements.moqMediaStatus.textContent = state.screenMode === "moq"
      ? switchingMedia ? "正在切换，等待新画面…" : (state.video?.mediaTransport ? `当前使用 ${moqMedia}` : moqMedia)
      : "当前使用 WSS 视频；此设置在切换到 MoQ 时生效。";
    document.querySelectorAll("[data-global-action]").forEach((button) => {
      button.disabled = !state.controlReady || !state.statusConnected ||
        Boolean(state.drag) || state.unlockBusy || state.layoutBusy;
    });
    for (const button of [elements.openPanel, elements.connection, elements.focusMode,
      elements.floatOpenPanel, elements.restoreControls, elements.browserFullscreen, document.querySelector("#openTvNodes")]) {
      if (button) button.disabled = state.layoutBusy || state.unlockBusy;
    }
  }

  function fitScreen() {
    const source = state.frame?.source;
    if (source?.width > 0 && source?.height > 0) state.displayRatio = source.width / source.height;
    const ratio = state.displayRatio ?? (state.isTv ? 16 / 9 : 9 / 20);
    const touchViewer = navigator.maxTouchPoints > 0 || window.matchMedia("(any-pointer: coarse)").matches;
    const landscape = touchViewer && (viewportOrientation.matches || state.displayRatio > 1);
    if (landscape !== state.landscapeView) {
      state.landscapeView = landscape;
      if (landscape && !state.focusMode) setFocusMode(true, true);
      else if (!landscape && state.orientationFocus) setFocusMode(false);
    }
    const rotation = state.focusMode && touchViewer && !viewportOrientation.matches && state.displayRatio > 1 ? 90 : 0;
    if (rotation !== state.viewRotation) {
      requestDragEnd(true);
      clearLocalPointer();
      state.viewRotation = rotation;
      document.body.classList.toggle("rotated-view", rotation === 90);
    }
    const bounds = elements.screenStage.getBoundingClientRect();
    const availableWidth = rotation ? bounds.height : bounds.width;
    const availableHeight = rotation ? bounds.width : bounds.height;
    const width = Math.min(availableWidth, availableHeight * ratio);
    elements.screenShell.style.width = `${width}px`;
    elements.screenShell.style.height = `${width / ratio}px`;
  }

  // No network wait without held touches: browser fullscreen keeps user activation.
  async function changeLayout(action) {
    if (state.layoutBusy || state.unlockBusy) return false;
    state.layoutBusy = true;
    renderViewerStatus();
    clearLocalPointer();
    try {
      if (state.drag) {
        const drag = state.drag;
        const released = new Promise((resolve) => { drag.releaseWaiter = resolve; });
        requestDragEnd(true);
        if (!await released) return false;
      }
      action();
      fitScreen();
      return true;
    } finally {
      state.layoutBusy = false;
      renderViewerStatus();
    }
  }

  function selectPanelTab(name, focus = true) {
    document.querySelectorAll("[data-panel-tab]").forEach((tab) => {
      const selected = tab.dataset.panelTab === name;
      tab.setAttribute("aria-selected", String(selected));
      tab.tabIndex = selected ? 0 : -1;
      document.querySelector(`#${tab.getAttribute("aria-controls")}`).hidden = !selected;
      if (selected && focus) tab.focus();
    });
  }

  function openPanel(name, trigger) {
    void changeLayout(() => {
      state.panelTrigger = trigger;
      elements.panel.showModal();
      selectPanelTab(name);
    });
  }

  const FLOAT_POS_STORAGE_KEY = "phone-control-float-pos";
  const INTERCEPT_BACK_STORAGE_KEY = "phone-control-intercept-back";
  let interceptBack = true;
  try { interceptBack = localStorage.getItem(INTERCEPT_BACK_STORAGE_KEY) !== "false"; } catch {}
  let backGuardActive = false;
  let releasingBackGuard = false;
  let floatMenuOpen = false;
  let floatCollapseTimer = 0;
  let floatPos = {side: "right", yRatio: 0.72};
  try {
    const saved = JSON.parse(localStorage.getItem(FLOAT_POS_STORAGE_KEY) || "null");
    if (saved && (saved.side === "left" || saved.side === "right") && Number.isFinite(saved.yRatio)) {
      floatPos = {side: saved.side, yRatio: Math.max(0.08, Math.min(0.92, saved.yRatio))};
    }
  } catch {}

  function applyFloatPos() {
    const nav = elements.floatNav;
    if (!nav) return;
    const vh = window.visualViewport?.height || window.innerHeight;
    const y = Math.max(16, Math.min(vh - 64, vh * floatPos.yRatio));
    nav.dataset.side = floatPos.side;
    nav.style.top = `${y}px`;
    nav.style.bottom = "auto";
    if (floatPos.side === "left") {
      nav.style.left = "max(10px, env(safe-area-inset-left))";
      nav.style.right = "auto";
    } else {
      nav.style.right = "max(10px, env(safe-area-inset-right))";
      nav.style.left = "auto";
    }
  }

  function setFloatMenuOpen(open) {
    floatMenuOpen = open;
    window.clearTimeout(floatCollapseTimer);
    if (!elements.floatNav || !elements.floatNavMenu || !elements.floatNavToggle) return;
    elements.floatNav.dataset.open = String(open);
    elements.floatNavMenu.hidden = !open;
    elements.floatNavToggle.setAttribute("aria-expanded", String(open));
    if (open) {
      floatCollapseTimer = window.setTimeout(() => setFloatMenuOpen(false), 4500);
    }
  }

  function syncBackGuard() {
    const want = interceptBack && state.focusMode;
    if (want && !backGuardActive) {
      try {
        history.pushState({remoteBackGuard: true}, "", location.href);
        backGuardActive = true;
      } catch {}
    } else if (!want && backGuardActive) {
      backGuardActive = false;
      if (history.state?.remoteBackGuard) {
        releasingBackGuard = true;
        history.back();
      }
    }
  }

  function setFocusMode(enabled, automatic = false) {
    state.focusMode = enabled;
    state.orientationFocus = enabled && automatic;
    document.body.classList.toggle("focus-mode", enabled);
    if (elements.floatNav) {
      elements.floatNav.hidden = !enabled;
      setFloatMenuOpen(false);
      if (enabled) applyFloatPos();
    }
    syncBackGuard();
    if (!enabled && document.fullscreenElement) {
      void document.exitFullscreen().catch(() => {});
    }
    if (!automatic) (enabled ? elements.floatNavToggle : elements.focusMode)?.focus();
  }

  function formatBytes(bytes) {
    if (!Number.isFinite(bytes) || bytes <= 0) {
      return "未知";
    }
    if (bytes < 1024) {
      return `${bytes} B`;
    }
    return `${Math.round(bytes / 1024)} KB`;
  }

  function syncJpegQuality(jpegQuality) {
    const quality = Number.parseInt(jpegQuality, 10);
    if (!Number.isFinite(quality)) {
      return;
    }
    state.jpegQuality = quality;
    elements.jpegQuality.value = String(quality);
    elements.jpegQualityValue.textContent = String(quality);
  }

  function syncCaptureConfig(config, syncInterval = true) {
    syncJpegQuality(config.jpegQuality);
    if (syncInterval && FRAME_INTERVAL_OPTIONS.has(config.frameIntervalMs)) {
      const changed = state.frameIntervalMs !== config.frameIntervalMs;
      state.frameIntervalMs = config.frameIntervalMs;
      elements.frameInterval.value = String(state.frameIntervalMs);
      storeFrameInterval(state.frameIntervalMs);
      if (changed) {
        scheduleNextFramePoll(0);
      }
    }
  }

  async function pollStatus(syncInterval = true) {
    if (state.pollingStatus || document.hidden) {
      return;
    }
    state.pollingStatus = true;
    const volumeRevision = state.volumeRevision;
    const volumeWasBusy = state.volumeBusy;
    try {
      const startedAt = performance.now();
      const response = await apiFetch("/api/v1/status");
      const receivedAt = performance.now();
      if (!response.ok) {
        throw new Error(await readProblem(response));
      }
      const status = await response.json();
      observeInstance(status.instanceId);
      diagnostics?.configure(status, () => ({
        mode: state.screenMode, transport: state.video?.type || state.control?.transport.type || "http",
        lastFrameAgeMs: state.video ? Math.round(performance.now() - state.video.lastFrame) : 0,
        lastTimestampUs: state.video?.lastTimestampUs || 0,
        decodeQueueSize: state.video?.decoder?.decodeQueueSize || 0,
        pendingActions: state.control?.pending.size || 0,
        feedbackAgeMs: state.video?.feedbackAt === undefined ? undefined
          : Math.round(performance.now() - state.video.feedbackAt),
        width: elements.screenVideo.width, height: elements.screenVideo.height,
      }));
      if (!document.hidden) calibrateClock(status.clock, startedAt, receivedAt);
      const shellFrameFresh = status.controlBackend !== "adb_shell" ||
        status.capture?.mode === "on_demand" ||
        status.capture?.frameAgeMs === undefined ||
        (status.capture?.frameAgeMs !== null && status.capture.frameAgeMs <=
          Math.max(10000, 5 * (status.capture.effectiveFrameIntervalMs || status.capture.config?.frameIntervalMs || 200)));
      const captureReady = Boolean(status.capture && status.capture.available && shellFrameFresh);
      const controlReady = Boolean(status.controlConnected ?? status.accessibilityConnected);
      state.statusConnected = true;
      state.controlReady = controlReady;
      state.captureReady = captureReady;
      state.isTv = status.deviceType === "tv";
      if (!volumeWasBusy && !state.volumeBusy && volumeRevision === state.volumeRevision) {
        state.mediaVolume = status.mediaVolume ?? null;
      }
      state.controlBackend = status.controlBackend;
      state.deviceState = status.deviceState ?? null;
      if (screenNeedsUnlock()) clearLocalPointer();
      state.uiReady = Boolean(status.uiAvailable);
      state.focusAvailable = Boolean(status.capabilities?.focusNavigation);
      state.gestureAvailable = Boolean(status.capabilities?.coordinateGestures);
      state.dragAvailable = Boolean(status.dragAvailable);
      state.maxTouchPoints = Math.max(1, status.capabilities?.maxTouchPoints || 1);
      state.maxTouchStarts = status.capabilities?.maxTouchStarts ?? null;
      state.unlockAvailable = !state.isTv && Boolean(status.capabilities?.unlockToHome);
      state.videoAvailable = !state.isTv && Boolean(status.video?.available) &&
        window.isSecureContext && location.protocol === "https:" && typeof VideoDecoder === "function";
      state.moq = state.videoAvailable && typeof WebTransport === "function" && status.moq?.available &&
        status.moq.protocolVersion === "moq-transport-22" ? status.moq : null;
      const audioWasAvailable = state.audioAvailable;
      state.audioAvailable = Boolean(status.audio?.available) && window.isSecureContext &&
        location.protocol === "https:" && typeof AudioDecoder === "function" && typeof AudioContext === "function";
      state.audioReason = status.audio?.reason ||
        (location.protocol !== "https:" ? "声音需要通过 HTTPS 地址打开"
          : typeof AudioDecoder !== "function" || typeof AudioContext !== "function" ? "当前浏览器不支持音频播放" : "");
      if (!state.audioAvailable && state.audio) stopAudio();
      if (state.audioAvailable && !audioWasAvailable) startAudio();
      renderAudioStatus();
      elements.screenMode.querySelector('[value="video"]').disabled = !state.videoAvailable;
      elements.screenMode.querySelector('[value="moq"]').disabled = !state.moq;
      if (state.autoVideoPending && state.preferredScreenMode !== "jpeg" && state.videoAvailable &&
          !state.drag && !state.pointerStart && !state.layoutBusy && !state.unlockBusy) {
        setScreenMode(state.preferredScreenMode === "moq" && !state.moq ? "video" : state.preferredScreenMode);
      }
      if (state.screenMode === "moq" && !state.moq && state.videoAvailable) recoverVideo("MoQ 服务不可用", false);
      if (state.screenMode !== "moq") void ensureControl();
      if (state.screenMode === "jpeg" && !elements.modeNotice.textContent) {
        elements.videoStatus.textContent = state.videoAvailable ? "视频已可用；可与截图对照操作。"
          : state.isTv ? "电视继续使用按需截图。"
            : location.protocol !== "https:" ? "视频需要通过已生效的 HTTPS 地址打开。"
              : typeof VideoDecoder !== "function" ? "当前浏览器不支持视频解码，请使用截图。"
                : "视频需要在被控手机确认录屏授权；可继续使用已授权的截图路径。";
      }
      if (inVideoMode() && !status.video?.available) videoFallback("手机录屏授权已停止");
      if (!state.dragAvailable && state.gestureAvailable && !state.drag) state.swipeMode = "swipe";
      renderDeviceMode();
      renderDragControls();
      const drag = state.drag;
      if (drag && !controlReady) {
        if (drag.control) requestDragEnd(true);
        else clearDrag(drag, "控制服务已断开，拖动已结束");
      } else if (drag && (!captureReady || screenNeedsUnlock() || status.capture.screenEpoch !== drag.screenEpoch)) {
        requestDragEnd(true);
      } else if (drag?.control) {
        if (performance.now() - drag.lastSentAt >= DRAG_IDLE_MS) requestDragEnd(true);
        else if (!drag.busy && performance.now() - drag.startedAt >= DRAG_IDLE_MS) await observeDrag(drag);
      } else if (drag?.started && !drag.busy && !drag.inFlight) {
        await observeDrag(drag);
      }
      elements.captureStatus.textContent = captureReady
        ? (inVideoMode() && status.video?.active ? "视频采集"
          : status.capture?.mode === "on_demand" ? "按需采集" : "运行中")
        : status.capture?.active ? "停止更新" : "未运行";
      elements.accessibilityStatus.textContent = status.controlBackend === "adb_shell"
        ? (controlReady ? "Shell 运行中" : "Shell 未连接")
        : (controlReady ? "已连接" : "未连接");
      if (status.capture && status.capture.sourceWidth > 0) {
        elements.resolutionStatus.textContent =
          `${status.capture.sourceWidth} × ${status.capture.sourceHeight}`;
      } else {
        elements.resolutionStatus.textContent = "未知";
      }
      if (status.capture && status.capture.config && !state.updatingConfig) {
        syncCaptureConfig(status.capture.config, syncInterval);
      }
      if (state.isTv) await pollTvUi();
      setError("", "status");
    } catch (error) {
      if (error.code === "service_restarted") return;
      state.statusConnected = false;
      resetClock();
      resetLiveMetrics();
      state.controlReady = false;
      state.deviceState = null;
      requestDragEnd(true);
      clearLocalPointer();
      elements.connection.dataset.ready = "false";
      elements.connectionText.textContent = "连接异常";
      state.focusAvailable = false;
      state.uiReady = false;
      state.gestureAvailable = false;
      state.dragAvailable = false;
      state.unlockAvailable = false;
      renderDragControls();
      renderTvActions();
      setError(error.message, "status");
    } finally {
      state.pollingStatus = false;
    }
  }

  function monotonicMs(value) {
    if (typeof value !== "string" || !/^\d+$/.test(value)) return null;
    const time = Number(value);
    return Number.isSafeInteger(time) ? time / 1000 : null;
  }

  function resetClock() {
    state.clockSamples = [];
    state.frameLatencies = [];
    renderLiveMetrics();
  }

  function calibrateClock(clock, startedAt, receivedAt, source = "http") {
    const receiveTime = monotonicMs(clock?.receiveTimeUs);
    const sendTime = monotonicMs(clock?.sendTimeUs);
    if (receiveTime === null || sendTime === null || sendTime < receiveTime) {
      state.clockSamples = state.clockSamples.filter((sample) => sample.source !== source);
      if (!bestClock(receivedAt)) state.frameLatencies = [];
      return;
    }
    const roundTrip = receivedAt - startedAt - (sendTime - receiveTime);
    if (roundTrip < 0) return;
    const previous = bestClock(receivedAt);
    const sample = {
      at: receivedAt,
      source,
      offset: (startedAt + receivedAt - receiveTime - sendTime) / 2,
      uncertainty: roundTrip / 2,
    };
    // Non-overlapping bounds indicate a changed clock, e.g. after device sleep.
    // Allow 1 ms for timestamp quantization.
    if (previous && Math.abs(previous.offset - sample.offset) >
        previous.uncertainty + sample.uncertainty + 1) resetClock();
    if (previous && previous.source !== source && source !== "http") state.frameLatencies = [];
    state.clockSamples.push(sample);
    for (const kind of ["wss", "moq", "http"]) {
      const samples = state.clockSamples.filter((item) => item.source === kind).slice(-16);
      state.clockSamples = state.clockSamples.filter((item) => item.source !== kind).concat(samples);
    }
  }

  function bestClock(now) {
    state.clockSamples = state.clockSamples.filter((sample) =>
      now - sample.at < CLOCK_SAMPLE_LIFETIME_MS);
    const live = state.clockSamples.filter((sample) => sample.source !== "http");
    return (live.length ? live : state.clockSamples).reduce((best, sample) =>
      !best || sample.uncertainty < best.uncertainty ? sample : best, null);
  }

  function resetLiveMetrics() {
    state.metricsEpoch += 1;
    state.metricsSince = performance.now();
    state.displayedFrameTimes = [];
    state.frameLatencies = [];
    state.mediaBytes = [];
    elements.frameLatencyStatus.textContent = "—";
    renderLiveMetrics();
  }

  function recordMediaBytes(bytes, now = performance.now()) {
    state.mediaBytes.push({at: now, bytes});
    state.mediaBytes = state.mediaBytes.filter((sample) => now - sample.at < METRICS_WINDOW_MS);
  }

  function recordDisplayedFrame(now, sampledAt) {
    state.displayedFrameTimes.push(now);
    state.displayedFrameTimes = state.displayedFrameTimes.filter((time) => now - time < METRICS_WINDOW_MS);
    const clock = bestClock(now);
    const sampledTime = monotonicMs(sampledAt);
    if (!clock || sampledTime === null) state.frameLatencies = [];
    if (clock && sampledTime !== null) {
      const latency = now - sampledTime - clock.offset;
      // Asymmetric transport can put an estimate just below zero. Values outside
      // the measured clock error cannot describe this displayed frame.
      if (latency >= -clock.uncertainty) {
        state.frameLatencies.push({at: now, latency: Math.max(0, latency)});
      }
    }
    state.frameLatencies = state.frameLatencies.filter((sample) => now - sample.at < METRICS_WINDOW_MS);
  }

  function renderLiveMetrics(now = performance.now()) {
    state.displayedFrameTimes = state.displayedFrameTimes.filter((time) => now - time < METRICS_WINDOW_MS);
    state.frameLatencies = state.frameLatencies.filter((sample) => now - sample.at < METRICS_WINDOW_MS);
    state.mediaBytes = state.mediaBytes.filter((sample) => now - sample.at < METRICS_WINDOW_MS);
    const times = state.displayedFrameTimes;
    const fps = times.length > 1 && now > times[0]
      ? (times.length - 1) * 1000 / (now - times[0])
      : 0;
    const bitrate = state.mediaBytes.reduce((total, sample) => total + sample.bytes, 0) * 8 /
      Math.max(1, Math.min(METRICS_WINDOW_MS, now - state.metricsSince));
    const bitrateText = bitrate >= 1000 ? `${(bitrate / 1000).toFixed(2)} Mbps`
      : `${Math.round(bitrate)} kbps`;
    const clock = bestClock(now);
    const latencies = state.frameLatencies.map((sample) => sample.latency).sort((a, b) => a - b);
    const middle = Math.floor(latencies.length / 2);
    const median = latencies.length % 2 ? latencies[middle] : (latencies[middle - 1] + latencies[middle]) / 2;
    const latencyText = clock && latencies.length ? `≈${Math.round(median)} ms` : "—";
    elements.liveLatency.textContent = elements.endToEndStatus.textContent = latencyText;
    elements.liveFrameRate.textContent = elements.frameRateStatus.textContent = `${fps.toFixed(1)} FPS`;
    elements.liveBitrate.textContent = elements.bitrateStatus.textContent = bitrateText;
    elements.clockStatus.textContent = clock
      ? `${clock.source.toUpperCase()} · 约 ±${Math.ceil(clock.uncertainty)} ms` : "等待校准";
    if (!times.length) elements.frameLatencyStatus.textContent = "—";
  }

  async function fetchFrame() {
    if (state.screenMode !== "jpeg" || document.hidden || state.pointerStart?.mode === "swipe") {
      return;
    }
    if (state.isTv && !state.captureReady) return;
    const startedAt = performance.now();
    const metricsEpoch = state.metricsEpoch;
    let nextObjectUrl = null;
    try {
      const response = await apiFetch("/api/v1/screen/latest.jpg", {
        headers: state.frameEtag ? {"If-None-Match": state.frameEtag} : {},
      });
      if (response.status === 304) {
        setError();
        return;
      }
      if (response.status === 503) {
        requestDragEnd(true);
        clearLocalPointer();
        state.frame = null;
        state.frameEtag = null;
        resetLiveMetrics();
        elements.screenImage.hidden = true;
        elements.screenEmpty.hidden = false;
        elements.frameRateStatus.textContent = "0.0 FPS";
        renderViewerStatus();
        return;
      }
      if (!response.ok) {
        throw new Error(await readProblem(response));
      }
      const frame = JSON.parse(response.headers.get("X-Frame-Metadata"));
      const generation = state.generation;
      const blob = await response.blob();
      if (metricsEpoch === state.metricsEpoch) recordMediaBytes(blob.size);
      nextObjectUrl = URL.createObjectURL(blob);
      const decodedImage = new Image();
      decodedImage.src = nextObjectUrl;
      await decodedImage.decode();
      if (generation !== state.generation) return;
      if (state.screenMode !== "jpeg" || document.hidden || state.pointerStart?.mode === "swipe") {
        return;
      }
      const previousObjectUrl = state.objectUrl;

      state.frame = frame;
      if (state.pointerStart && state.pointerStart.frameReference.screenEpoch !== frame.screenEpoch) clearLocalPointer();
      if (state.drag && state.drag.screenEpoch !== frame.screenEpoch) {
        requestDragEnd(true);
      }
      state.objectUrl = nextObjectUrl;
      state.frameEtag = response.headers.get("ETag");
      elements.screenImage.src = nextObjectUrl;
      nextObjectUrl = null;
      elements.screenImage.hidden = false;
      elements.screenEmpty.hidden = true;
      elements.screenShell.style.aspectRatio =
        `${frame.source.width} / ${frame.source.height}`;
      fitScreen();
      elements.frameStatus.textContent = `#${frame.frameId}`;
      elements.frameSizeStatus.textContent = formatBytes(frame.image.bytes);
      const displayedUrl = state.objectUrl;
      requestAnimationFrame(() => {
        if (generation !== state.generation || state.screenMode !== "jpeg" || document.hidden ||
            metricsEpoch !== state.metricsEpoch || displayedUrl !== state.objectUrl) return;
        const now = performance.now();
        elements.frameLatencyStatus.textContent = `${Math.round(now - startedAt)} ms`;
        recordDisplayedFrame(now, frame.sampledAtMonotonicUs);
      });
      if (previousObjectUrl) {
        URL.revokeObjectURL(previousObjectUrl);
      }
      setError();
    } catch (error) {
      if (error.code === "service_restarted") return;
      resetLiveMetrics();
      requestDragEnd(true);
      clearLocalPointer();
      setError(error.message);
    } finally {
      if (nextObjectUrl) {
        URL.revokeObjectURL(nextObjectUrl);
      }
    }
  }

  async function pollFrame() {
    if (!state.framePollPromise) {
      state.framePollPromise = fetchFrame().finally(() => {
        state.framePollPromise = null;
      });
    }
    return state.framePollPromise;
  }

  function stopFrameTimer() {
    if (state.frameTimer !== null) {
      window.clearTimeout(state.frameTimer);
      state.frameTimer = null;
    }
  }

  function scheduleNextFramePoll(delayMs = state.frameIntervalMs) {
    stopFrameTimer();
    if (document.hidden || state.screenMode !== "jpeg") {
      return;
    }
    state.frameTimer = window.setTimeout(async () => {
      state.frameTimer = null;
      const startedAt = performance.now();
      await pollFrame();
      if (state.frameTimer === null) {
        scheduleNextFramePoll(Math.max(0, state.frameIntervalMs - (performance.now() - startedAt)));
      }
    }, delayMs);
  }

  function imageContentRect() {
    const image = inVideoMode() ? elements.screenVideo : elements.screenImage;
    if (!state.frame || image.hidden) {
      return null;
    }
    const bounds = image.getBoundingClientRect();
    const ratio = state.frame.image.width / state.frame.image.height;
    const imageRatio = state.viewRotation ? 1 / ratio : ratio;
    const boundsRatio = bounds.width / bounds.height;
    let width;
    let height;
    let left;
    let top;
    if (imageRatio > boundsRatio) {
      width = bounds.width;
      height = width / imageRatio;
      left = bounds.left;
      top = bounds.top + (bounds.height - height) / 2;
    } else {
      height = bounds.height;
      width = height * imageRatio;
      top = bounds.top;
      left = bounds.left + (bounds.width - width) / 2;
    }
    return {left, top, width, height, rotation: state.viewRotation};
  }

  function normalizedPoint(event, clamp = false, rect = imageContentRect()) {
    if (!rect || rect.width <= 0 || rect.height <= 0) {
      return null;
    }
    const x = (event.clientX - rect.left) / rect.width;
    const y = (event.clientY - rect.top) / rect.height;
    if (!clamp && (x < 0 || x > 1 || y < 0 || y > 1)) {
      return null;
    }
    const u = Math.max(0, Math.min(1, x));
    const v = Math.max(0, Math.min(1, y));
    return rect.rotation === 90 ? {x: v, y: 1 - u} : {x: u, y: v};
  }

  function showTouchMarker(point, keepVisible = false) {
    const rect = imageContentRect();
    const shellRect = elements.screenShell.getBoundingClientRect();
    if (!rect) {
      return;
    }
    elements.touchMarker.style.left = rect.rotation === 90
      ? `${rect.top - shellRect.top + point.x * rect.height}px`
      : `${rect.left - shellRect.left + point.x * rect.width}px`;
    elements.touchMarker.style.top = rect.rotation === 90
      ? `${shellRect.right - rect.left - rect.width + point.y * rect.width}px`
      : `${rect.top - shellRect.top + point.y * rect.height}px`;
    elements.touchMarker.dataset.visible = "true";
    window.clearTimeout(state.touchMarkerTimer);
    if (!keepVisible) {
      state.touchMarkerTimer = window.setTimeout(() => {
        elements.touchMarker.dataset.visible = "false";
      }, 280);
    }
  }

  async function postAction(path, body) {
    const response = await apiFetch(path, {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify(body),
    });
    if (!response.ok) {
      throw new Error(await readProblem(response));
    }
    setError("", "action");
    scheduleNextFramePoll(0);
  }

  function renderDragControls() {
    const drag = state.drag;
    document.body.dataset.dragActive = String(Boolean(drag));
    const continuous = state.swipeMode === "drag";
    elements.swipeMode.value = state.swipeMode;
    elements.swipeMode.disabled = Boolean(drag) || !state.gestureAvailable;
    elements.swipeMode.querySelector('[value="drag"]').disabled = !state.dragAvailable;
    elements.releaseDrag.hidden = !drag;
    elements.releaseDrag.disabled = !drag || (drag.wantEnd && !drag.releaseFailed);
    elements.dragStatus.hidden = !drag;
    elements.dragStatus.dataset.error = String(Boolean(drag?.releaseFailed));
    elements.dragStatus.textContent = !drag ? "未开始"
      : drag.releaseFailed ? "松开未确认"
        : drag.wantEnd ? "正在松开"
          : !drag.started ? "正在按下"
            : drag.busy || drag.inFlight ? "移动中" : "按住中";
    elements.swipeHelp.textContent = !state.gestureAvailable
      ? "当前设备无法使用触摸手势，请检查设备能力与授权；电视请使用控件和方向导航。"
      : !continuous
      ? "拖动后松开鼠标，设备执行整段滑动；轻点可点击。"
      : !state.dragAvailable
        ? "持续拖动不可用，请检查无障碍权限或更新手机远控。"
        : `按住鼠标或手指移动，触屏最多支持 ${state.maxTouchPoints} 指同时操作；抬起一指不影响其余手指。${state.maxTouchStarts === null ? "" : `一次连续操作最多累计按下 ${state.maxTouchStarts} 次，全部松开后重置。`}按 Esc 或“松开”结束全部触点，30 秒未操作会自动松开。`;
    if (drag?.releaseFailed && drag.releaseWaiter) {
      drag.releaseWaiter(false);
      drag.releaseWaiter = null;
    }
    renderUnlockControls();
    renderViewerStatus();
  }

  function renderUnlockControls() {
    elements.unlockPhone.hidden = state.isTv;
    elements.unlockStatus.hidden = state.isTv;
    elements.unlockPhone.disabled = !state.controlReady || !state.unlockAvailable || state.unlockBusy || Boolean(state.drag);
    elements.unlockPhone.textContent = state.unlockBusy ? "正在唤醒…" : "唤醒并回到主屏幕";
    elements.unlockPhone.setAttribute("aria-busy", String(state.unlockBusy));
    elements.unlockPhone.title = state.unlockAvailable
      ? "唤醒、解锁并回到主屏幕"
      : "当前设备不支持一键唤醒，请检查无障碍连接或更新手机远控";
  }

  async function unlockPhone() {
    if (!state.unlockAvailable || state.unlockBusy || state.drag || state.pointerStart) return;
    window.clearTimeout(state.unlockNoticeTimer);
    state.unlockBusy = true;
    elements.unlockStatus.textContent = "正在唤醒、解锁并进入主屏幕…";
    elements.unlockStatus.dataset.error = "false";
    setError("", "action");
    renderDragControls();
    try {
      const response = await apiFetch("/api/v1/actions/unlock", {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: JSON.stringify({requestId: requestId()}),
      }, 15000);
      if (!response.ok) throw new Error(await readProblem(response));
      const result = await response.json();
      if (result.status !== "completed") throw new Error(result.detail || "尚未确认进入主屏幕");
      state.deviceState = result.deviceState ?? state.deviceState;
      elements.unlockStatus.textContent = "已唤醒并进入主屏幕";
      state.unlockNoticeTimer = window.setTimeout(() => {
        elements.unlockStatus.textContent = "";
      }, 2500);
    } catch (error) {
      elements.unlockStatus.textContent = error.message;
      elements.unlockStatus.dataset.error = "true";
      setError(error.message, "action");
    } finally {
      state.unlockBusy = false;
      renderDragControls();
      await pollStatus();
      scheduleNextFramePoll(0);
    }
  }

  function renderDeviceMode() {
    document.body.dataset.deviceType = state.isTv ? "tv" : "phone";
    document.title = state.isTv ? "电视远控" : "手机远控";
    elements.brandTitle.textContent = document.title;
    elements.deviceTypeStatus.textContent = state.isTv ? "电视" : "手机";
    document.querySelector(".gesture-controls").hidden = state.isTv && !state.gestureAvailable;
    elements.swipeHelp.hidden = state.isTv && !state.gestureAvailable;
    elements.tvControls.hidden = !state.isTv;
    elements.tvNodes.hidden = !state.isTv;
    elements.screenImage.alt = state.isTv ? "电视屏幕画面" : "手机屏幕画面";
    if (state.isTv && !state.captureReady) {
      state.frame = null;
      state.frameEtag = null;
      elements.screenImage.hidden = true;
      elements.screenEmpty.hidden = false;
      elements.screenEmpty.textContent = state.controlBackend === "adb_shell"
        ? "Shell 截图暂不可用，可使用方向键和页面控件；请检查电视服务状态"
        : "未授权屏幕捕获，可使用方向键和页面控件";
    } else {
      elements.screenEmpty.textContent = "等待屏幕画面";
    }
    renderTvActions();
    fitScreen();
  }

  function nodeLabel(node) {
    const ownLabel = node.text || node.contentDescription || node.hintText;
    if (ownLabel) return ownLabel;
    const descendants = state.ui?.nodes || [];
    const childLabel = descendants.find((child) =>
      child.id.startsWith(`${node.id}.`) && (child.text || child.contentDescription));
    return childLabel?.text || childLabel?.contentDescription || node.resourceId || node.className || "控件";
  }

  function selectedTvNode() {
    return state.tvNodes[Number.parseInt(elements.tvNode.value, 10)] || null;
  }

  function renderTvActions() {
    document.querySelectorAll("[data-focus-direction]").forEach((button) => {
      button.disabled = !state.statusConnected || !state.controlReady ||
        !state.focusAvailable || state.tvActionBusy;
    });
    const node = selectedTvNode();
    elements.tvNode.disabled = !state.statusConnected || !state.controlReady || !state.uiReady || state.tvActionBusy;
    document.querySelectorAll("[data-node-action]").forEach((button) => {
      const operation = button.dataset.nodeAction;
      const supported = operation === "FOCUS" ? node?.focusable
        : operation === "CLICK" ? node?.clickable : node?.scrollable;
      button.disabled = !state.statusConnected || !state.controlReady ||
        !state.uiReady || state.tvActionBusy || !node?.enabled || !supported;
    });
  }

  async function pollTvUi() {
    if (!state.isTv || state.pollingUi || document.hidden) return;
    if (!state.uiReady) {
      state.ui = null;
      state.tvNodes = [];
      elements.tvNode.replaceChildren(new Option("控件读取不可用", ""));
      elements.focusedNode.textContent = state.focusAvailable ? "可使用方向键导航" : "控制服务未连接";
      renderTvActions();
      return;
    }
    state.pollingUi = true;
    try {
      const response = await apiFetch("/api/v1/ui");
      if (!response.ok) throw new Error(await readProblem(response));
      const ui = await response.json();
      const previous = selectedTvNode();
      const previousSelector = previous ? JSON.stringify(nodeSelector(previous)) : null;
      state.ui = ui;
      state.tvNodes = ui.nodes.filter((node) => node.focusable || node.clickable || node.scrollable || node.editable);
      const focused = ui.nodes.find((node) => node.focused);
      elements.focusedNode.textContent = focused ? `当前焦点：${nodeLabel(focused)}` : "当前没有输入焦点，请先选择控件聚焦";
      elements.tvNode.replaceChildren(
        ...state.tvNodes.map((node, index) => new Option(`${node.focused ? "● " : ""}${nodeLabel(node)}`, String(index))),
      );
      if (!state.tvNodes.length) elements.tvNode.add(new Option("当前页面没有可操作控件", ""));
      const previousIndex = state.tvNodes.findIndex((node) => JSON.stringify(nodeSelector(node)) === previousSelector);
      const focusedIndex = state.tvNodes.findIndex((node) => node.focused);
      if (previousIndex >= 0) elements.tvNode.value = String(previousIndex);
      else if (focusedIndex >= 0) elements.tvNode.value = String(focusedIndex);
      if (!state.captureReady && ui.screen) {
        elements.resolutionStatus.textContent = `${ui.screen.width} × ${ui.screen.height}`;
      }
      renderTvActions();
      setError(ui.truncated ? "页面控件读取不完整，部分目标可能不可操作" : "", "ui");
    } catch (error) {
      if (error.code === "service_restarted") return;
      state.ui = null;
      state.tvNodes = [];
      elements.tvNode.replaceChildren(new Option("页面控件暂不可读", ""));
      elements.focusedNode.textContent = "当前焦点暂不可读";
      renderTvActions();
      setError(error.message, "ui");
    } finally {
      state.pollingUi = false;
    }
  }

  function nodeSelector(node) {
    const selector = {className: node.className, enabled: true, bounds: node.bounds};
    for (const key of ["resourceId", "text", "contentDescription"]) {
      if (node[key] !== null && node[key] !== undefined) selector[key] = node[key];
    }
    if (!selector.className) delete selector.className;
    selector.focusable = node.focusable;
    selector.clickable = node.clickable;
    return selector;
  }

  async function tvAction(path, body) {
    if (state.tvActionBusy || !state.statusConnected || !state.controlReady ||
        (path === "/api/v1/actions/focus" ? !state.focusAvailable : !state.uiReady)) return;
    state.tvActionBusy = true;
    renderTvActions();
    try {
      await postAction(path, {requestId: requestId(), ...body,
        ...(state.ui?.packageName ? {packageName: state.ui.packageName} : {})});
    } catch (error) {
      setError(error.message, "action");
    } finally {
      state.tvActionBusy = false;
      await pollTvUi();
      renderTvActions();
    }
  }

  function clearLocalPointer() {
    const pointer = state.pointerStart;
    state.pointerStart = null;
    const ids = [...(state.drag?.localPointers.keys() || [])];
    state.drag?.localPointers.clear();
    if (pointer) ids.push(pointer.pointerId);
    for (const id of ids) {
      if (elements.screenShell.hasPointerCapture(id)) elements.screenShell.releasePointerCapture(id);
    }
  }

  function clearDrag(drag, notice = "", released = false) {
    if (state.drag !== drag) {
      return;
    }
    clearLocalPointer();
    window.cancelAnimationFrame(drag.moveRaf);
    state.drag = null;
    drag.releaseWaiter?.(released);
    drag.releaseWaiter = null;
    elements.touchMarker.dataset.visible = "false";
    renderDragControls();
    if (notice) setError(notice, "action");
    scheduleNextFramePoll(0);
  }

  function sameDragPoint(drag, left, right) {
    return Math.round(left.x * (drag.width - 1)) === Math.round(right.x * (drag.width - 1))
      && Math.round(left.y * (drag.height - 1)) === Math.round(right.y * (drag.height - 1));
  }

  function sameDragPointers(drag, left, right) {
    return left.length === right.length && left.every((pointer) => {
      const other = right.find((item) => item.id === pointer.id);
      return other && sameDragPoint(drag, pointer.point, other.point);
    });
  }

  function queueDragSnapshot(drag, boundary = false, beforeLift = false) {
    const pointers = [...drag.localPointers].map(([id, point]) => ({id, point: {...point}}));
    if (!pointers.length) return;
    const last = drag.pending.at(-1);
    // Coalesce movement without discarding a press, a lift or its final target.
    if (last && !last.boundary && !boundary) last.pointers = pointers;
    else drag.pending.push({pointers, boundary, beforeLift});
    if (drag.live && !boundary) {
      if (!drag.moveRaf) drag.moveRaf = window.requestAnimationFrame(() => {
        drag.moveRaf = null;
        void pumpDrag(drag);
      });
    } else void pumpDrag(drag);
  }

  function dragBody(drag, phase, pointers, boundary) {
    if (drag.instanceId !== state.instanceId) throw serviceRestartedError();
    const body = {
      requestId: requestId(),
      dragId: drag.id,
      phase,
    };
    if (pointers) {
      const frame = phase === "start" ? drag.startFrame : state.frame;
      if (!frame || frame.screenEpoch !== drag.screenEpoch) {
        throw new Error("屏幕已变化，请结束拖动后重新操作");
      }
      Object.assign(body, frameReference(frame), {space: "normalized"});
      if (drag.multiTouch) body.pointers = pointers;
      else body.point = pointers[0].point;
      if (phase === "move") Object.assign(body, {durationMs: DRAG_DURATION_MS, boundary});
    }
    return body;
  }

  function pumpMoqDrag(drag) {
    const control = drag.control;
    const send = (phase, pointers, boundary, beforeLift) => {
      const body = dragBody(drag, phase, pointers, boundary);
      Object.assign(body, {instanceId: drag.instanceId, dragErrorsOnly: true});
      if (beforeLift && drag.lastMoveWasDatagram) body.beforeLift = true;
      drag.lastMoveWasDatagram = phase === "move" && !boundary && control.transport.sendMove(body);
      if (!drag.lastMoveWasDatagram) {
        control.transport.send({type: "action", requestId: body.requestId, path: DRAG_PATH, body});
      }
      drag.lastSentAt = performance.now();
    };
    try {
      if (state.control !== control || !control.transport.isOpen()) throw new Error("MoQ 控制连接已断开");
      if (!drag.started) {
        send("start", drag.startPointers);
        control.lastDragId = drag.id;
        drag.lastSentPointers = drag.startPointers;
        drag.started = true;
        drag.startedAt = drag.lastSentAt;
        renderDragControls();
      }
      if (!drag.skipPendingMove) {
        for (const {pointers, boundary, beforeLift} of drag.pending) {
          // A matching final position still has to be sent reliably after a datagram.
          if ((!boundary || !drag.lastMoveWasDatagram) &&
              sameDragPointers(drag, drag.lastSentPointers, pointers)) continue;
          send("move", pointers, boundary, beforeLift);
          drag.lastSentPointers = pointers;
        }
      }
      drag.pending.length = 0;
      if (drag.wantEnd) {
        if (drag.releaseWaiter) {
          // A layout change can close the transport. Confirm this release first.
          drag.busy = true;
          const body = {...dragBody(drag, "end"), instanceId: drag.instanceId};
          void sendControlAction(DRAG_PATH, body, 8000).then(async (response) => {
            if (!response.ok) {
              const result = await response.json();
              if (result.code !== "drag_not_active") {
                throw new Error(result.detail || `HTTP ${response.status}`);
              }
            }
            clearDrag(drag, "", true);
          }).catch((error) => {
            if (state.drag !== drag) return;
            drag.releaseFailed = true;
            setError(error.message, "action");
          }).finally(() => {
            drag.busy = false;
            if (state.drag === drag) renderDragControls();
          });
        } else {
          send("end");
          clearDrag(drag, "", true);
        }
      }
    } catch (error) {
      if (state.control === control) stopControl(error);
      else clearDrag(drag, error.message);
    }
  }

  async function postDrag(drag, phase, pointers = null, boundary = false) {
    const body = dragBody(drag, phase, pointers, boundary);
    const response = await apiFetch(DRAG_PATH, {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify(body),
      keepalive: phase === "end",
      controlHttp: phase === "end" && (drag.exitRelease || !state.control?.ready),
    });
    const result = await response.json();
    if (!response.ok) {
      const error = new Error(result.detail || `HTTP ${response.status}`);
      error.code = result.code;
      error.drag = result.drag;
      throw error;
    }
    if (phase === "start") drag.live = response.transport === "wss" || response.transport === "moq";
    scheduleNextFramePoll(0);
    if (result.status === "superseded") return null;
    if (!pointers) return [];
    return drag.multiTouch ? result.drag.pointers : [{id: pointers[0].id, point: result.drag.point}];
  }

  async function endRemoteDrag(drag) {
    try {
      await postDrag(drag, "end");
    } catch (error) {
      if (error.code !== "drag_not_active") throw error;
    }
    clearDrag(drag, "", true);
  }

  async function pumpDrag(drag) {
    if (state.drag !== drag || drag.busy || drag.recovering || drag.releaseFailed || drag.exitRelease) {
      return;
    }
    if (drag.control) {
      pumpMoqDrag(drag);
      return;
    }
    drag.busy = true;
    renderDragControls();
    try {
      if (!drag.started) {
        drag.pointers = await postDrag(drag, "start", drag.startPointers);
        drag.lastSentPointers = drag.pointers;
        drag.started = true;
      } else {
        const next = drag.skipPendingMove ? null : drag.pending.shift();
        if (next) {
          if (!sameDragPointers(drag, drag.lastSentPointers || drag.pointers, next.pointers)) {
            drag.lastSentPointers = next.pointers;
            const sequence = ++drag.sequence;
            if (drag.live && !next.boundary) {
              drag.inFlight++;
              void postDrag(drag, "move", next.pointers).then((pointers) => {
                if (state.drag === drag && pointers && sequence >= drag.ackSequence) {
                  drag.ackSequence = sequence;
                  drag.pointers = pointers;
                }
              }).catch((error) => handleDragFailure(drag, error)).finally(() => {
                drag.inFlight--;
                if (state.drag === drag) renderDragControls();
              });
            } else {
              const pointers = await postDrag(drag, "move", next.pointers, next.boundary);
              if (pointers) { drag.pointers = pointers; drag.ackSequence = sequence; }
            }
          }
        } else if (drag.wantEnd) {
          await endRemoteDrag(drag);
        }
      }
      if (state.drag === drag) setError("", "action");
    } catch (error) {
      await handleDragFailure(drag, error);
    } finally {
      drag.busy = false;
      if (state.drag === drag) {
        renderDragControls();
        if (!drag.releaseFailed && !drag.exitRelease &&
            (drag.wantEnd || drag.pending.length)) {
          void pumpDrag(drag);
        }
      } else if (drag.exitRelease && drag.instanceId === state.instanceId) {
        // A start response may arrive after the page-exit release request.
        void endRemoteDrag(drag).catch(() => {});
      }
    }
  }

  async function handleDragFailure(drag, error) {
    if (state.drag !== drag || drag.recovering || error.code === "service_restarted") return;
    drag.recovering = true;
    try {
      if (error.code === "touch_limit_reached" && error.drag?.pointers) {
        drag.pointers = error.drag.pointers;
        drag.lastSentPointers = drag.pointers;
        if (state.maxTouchStarts !== null) {
          drag.touchStarts = state.maxTouchStarts - error.drag.remainingTouchStarts;
        }
        for (const id of drag.localPointers.keys()) {
          if (drag.pointers.some((pointer) => pointer.id === id)) continue;
          drag.localPointers.delete(id);
          if (elements.screenShell.hasPointerCapture(id)) elements.screenShell.releasePointerCapture(id);
        }
        drag.pending = [];
        if (drag.localPointers.size && !drag.wantEnd) queueDragSnapshot(drag, true);
        else drag.wantEnd = true;
        setError(error.message, "action");
        return;
      }
      clearLocalPointer();
      // The first press may have reached the phone even if its response was lost.
      // Recovery must only release it, never submit another press.
      drag.started = true;
      drag.wantEnd = true;
      drag.skipPendingMove = true;
      setError(error.message, "action");
      try {
        await endRemoteDrag(drag);
      } catch {
        drag.releaseFailed = true;
        setError(`${error.message}；松开未确认，可重试“松开”，手机空闲 30 秒会自动松开`, "action");
      }
    } finally {
      drag.recovering = false;
      if (state.drag === drag) {
        renderDragControls();
        if (!drag.releaseFailed && !drag.exitRelease &&
            (drag.wantEnd || drag.pending.length)) {
          void pumpDrag(drag);
        }
      }
    }
  }

  function requestDragEnd(skipPendingMove = false) {
    const drag = state.drag;
    if (!drag) return;
    clearLocalPointer();
    drag.wantEnd = true;
    drag.skipPendingMove ||= skipPendingMove;
    drag.releaseFailed = false;
    renderDragControls();
    void pumpDrag(drag);
  }

  async function observeDrag(drag) {
    try {
      const response = await apiFetch("/api/v1/drag");
      if (!response.ok) throw new Error(await readProblem(response));
      const status = await response.json();
      if (state.drag !== drag || drag.busy) return;
      if (!status.active || status.drag?.dragId !== drag.id) {
        clearDrag(drag, drag.wantEnd ? "" : "拖动已结束，空闲 30 秒或屏幕变化会自动松开", true);
      }
    } catch (error) {
      setError(error.message, "status");
    }
  }

  function releaseDragOnExit() {
    const drag = state.drag;
    if (!drag || drag.exitRelease) return;
    if (drag.control) {
      requestDragEnd(true);
      return;
    }
    clearLocalPointer();
    drag.wantEnd = true;
    drag.skipPendingMove = true;
    drag.exitRelease = true;
    renderDragControls();
    // Send immediately, even if a segment response is still pending. The phone
    // serializes it after that segment; keepalive also works during page unload.
    void endRemoteDrag(drag).catch(() => {
      drag.exitRelease = false;
      drag.releaseFailed = true;
      renderDragControls();
    });
  }

  async function flushCaptureConfig() {
    if (state.sendingConfig || !state.pendingConfig) {
      return;
    }
    state.sendingConfig = true;
    try {
      while (state.pendingConfig) {
        const patch = state.pendingConfig;
        state.pendingConfig = null;
        const response = await apiFetch("/api/v1/config/capture", {
          method: "POST",
          headers: {"Content-Type": "application/json"},
          body: JSON.stringify(patch),
        });
        if (!response.ok) {
          throw new Error(await readProblem(response));
        }
        const config = await response.json();
        if (!state.pendingConfig) {
          syncCaptureConfig(config);
        }
      }
      setError("", "config");
      scheduleNextFramePoll(0);
    } catch (error) {
      setError(error.message, "config");
    } finally {
      state.sendingConfig = false;
      state.updatingConfig = Boolean(state.pendingConfig);
      if (state.pendingConfig && state.configTimer === null) {
        scheduleCaptureConfigUpdate({}, 0);
      }
    }
  }

  function scheduleCaptureConfigUpdate(patch, delayMs) {
    state.pendingConfig = {...state.pendingConfig, ...patch};
    state.updatingConfig = true;
    window.clearTimeout(state.configTimer);
    state.configTimer = window.setTimeout(() => {
      state.configTimer = null;
      flushCaptureConfig();
    }, delayMs);
  }

  elements.screenShell.addEventListener("pointerdown", (event) => {
    if (floatMenuOpen) setFloatMenuOpen(false);
    if (elements.panel.open || state.layoutBusy || state.unlockBusy || event.button !== 0) return;
    if (screenWakeAvailable()) {
      event.preventDefault();
      void unlockPhone();
      return;
    }
    if (frameBlocked() || !state.gestureAvailable ||
        !state.frame || state.pointerStart) {
      return;
    }
    if (state.drag?.wantEnd) return;
    if (state.swipeMode === "drag" && !state.dragAvailable) {
      setError("持续拖动不可用，请检查无障碍权限或更新手机远控", "action");
      return;
    }
    const point = normalizedPoint(event);
    if (!point) {
      return;
    }
    if (state.drag) {
      const drag = state.drag;
      if (drag.localPointers.has(event.pointerId)) return;
      if (drag.localPointers.size >= state.maxTouchPoints) {
        setError(`当前后端最多支持 ${state.maxTouchPoints} 个触点`, "action");
        return;
      }
      if (state.maxTouchStarts !== null && drag.touchStarts >= state.maxTouchStarts) {
        setError("本次连续操作的按下次数已达上限，请全部松开后重试", "action");
        return;
      }
      event.preventDefault();
      elements.screenShell.setPointerCapture(event.pointerId);
      drag.localPointers.set(event.pointerId, point);
      drag.touchStarts++;
      showTouchMarker(point, true);
      queueDragSnapshot(drag, true);
      return;
    }
    event.preventDefault();
    elements.screenShell.setPointerCapture(event.pointerId);
    const start = {
      pointerId: event.pointerId,
      point,
      clientX: event.clientX,
      clientY: event.clientY,
      startedAt: performance.now(),
      frameReference: frameReference(state.frame),
      rect: imageContentRect(),
      mode: state.swipeMode,
    };
    showTouchMarker(point, true);
    setError("", "action");
    if (state.swipeMode === "drag") {
      const control = state.control?.dragErrorsOnly && state.control.transport.isOpen() ? state.control : null;
      const drag = {
        instanceId: state.instanceId,
        id: requestId(),
        startFrame: state.frame,
        screenEpoch: state.frame.screenEpoch,
        width: state.frame.source.width,
        height: state.frame.source.height,
        multiTouch: state.maxTouchPoints > 1,
        rect: start.rect,
        startPointers: [{id: event.pointerId, point}],
        pointers: [{id: event.pointerId, point}],
        localPointers: new Map([[event.pointerId, point]]),
        touchStarts: 1,
        pending: [],
        started: false,
        busy: false,
        wantEnd: false,
        skipPendingMove: false,
        releaseFailed: false,
        exitRelease: false,
        control,
        live: Boolean(control),
        inFlight: 0,
        sequence: 0,
        ackSequence: 0,
        moveRaf: null,
        recovering: false,
      };
      state.drag = drag;
      void pumpDrag(drag);
    } else state.pointerStart = start;
  });

  elements.screenShell.addEventListener("keydown", (event) => {
    if ((event.key === "Enter" || event.key === " ") && !elements.panel.open &&
        !state.layoutBusy && screenWakeAvailable()) {
      event.preventDefault();
      if (!event.repeat) void unlockPhone();
    }
  });

  elements.screenShell.addEventListener("pointermove", (event) => {
    if (videoPictureStale()) {
      invalidateVideoPicture();
      renderViewerStatus();
      return;
    }
    const drag = state.drag;
    if (drag?.localPointers.has(event.pointerId) && !drag.wantEnd) {
      event.preventDefault();
      const point = normalizedPoint(event, true, drag.rect);
      drag.localPointers.set(event.pointerId, point);
      showTouchMarker(point, true);
      queueDragSnapshot(drag);
      return;
    }
    const start = state.pointerStart;
    if (!start || start.pointerId !== event.pointerId) {
      return;
    }
    event.preventDefault();
    const point = normalizedPoint(event, true, start.rect);
    showTouchMarker(point, true);
  });

  elements.screenShell.addEventListener("pointerup", async (event) => {
    if (videoPictureStale()) {
      invalidateVideoPicture();
      renderViewerStatus();
      return;
    }
    const drag = state.drag;
    if (drag?.localPointers.has(event.pointerId)) {
      event.preventDefault();
      const end = normalizedPoint(event, true, drag.rect);
      drag.localPointers.set(event.pointerId, end);
      queueDragSnapshot(drag, true, true);
      if (state.drag !== drag) return;
      drag.localPointers.delete(event.pointerId);
      if (elements.screenShell.hasPointerCapture(event.pointerId)) {
        elements.screenShell.releasePointerCapture(event.pointerId);
      }
      showTouchMarker(end, drag.localPointers.size > 0);
      if (drag.localPointers.size) queueDragSnapshot(drag, true);
      else requestDragEnd();
      return;
    }
    const start = state.pointerStart;
    if (!start || start.pointerId !== event.pointerId) {
      return;
    }
    state.pointerStart = null;
    const end = normalizedPoint(event, true, start.rect);
    if (!end) {
      return;
    }
    event.preventDefault();
    showTouchMarker(end);
    const distance = Math.hypot(
      event.clientX - start.clientX,
      event.clientY - start.clientY,
    );
    try {
      if (distance < 8) {
        await postAction("/api/v1/actions/tap", {
          requestId: requestId(),
          ...start.frameReference,
          space: "normalized",
          point: end,
        });
      } else {
        const durationMs = Math.max(
          80,
          Math.min(400, Math.round(performance.now() - start.startedAt)),
        );
        await postAction("/api/v1/actions/swipe", {
          requestId: requestId(),
          ...start.frameReference,
          space: "normalized",
          from: start.point,
          to: end,
          durationMs,
        });
      }
    } catch (error) {
      setError(error.message, "action");
      scheduleNextFramePoll(0);
    }
  });

  function cancelPointer(event) {
    if (state.drag?.localPointers.has(event.pointerId)) {
      requestDragEnd(true);
      return;
    }
    if (state.pointerStart && state.pointerStart.pointerId === event.pointerId) {
      state.pointerStart = null;
      elements.touchMarker.dataset.visible = "false";
      scheduleNextFramePoll(0);
    }
  }
  elements.screenShell.addEventListener("pointercancel", cancelPointer);
  elements.screenShell.addEventListener("lostpointercapture", cancelPointer);

  document.addEventListener("visibilitychange", () => {
    stopFrameTimer();
    resetClock();
    resetLiveMetrics();
    if (!document.hidden) {
      pollStatus();
      if (inVideoMode()) {
        state.videoRetryCount = 0;
        startVideo();
      }
      else scheduleNextFramePoll(0);
    } else {
      releaseDragOnExit();
      stopVideo();
      stopControl();
      clearLocalPointer();
      elements.touchMarker.dataset.visible = "false";
    }
  });

  elements.swipeMode.addEventListener("change", () => {
    state.swipeMode = elements.swipeMode.value === "drag" ? "drag" : "swipe";
    try {
      localStorage.setItem(SWIPE_MODE_STORAGE_KEY, state.swipeMode);
    } catch {
      // The choice still applies until this page is closed.
    }
    renderDragControls();
  });
  elements.releaseDrag.addEventListener("click", () => requestDragEnd(true));
  elements.unlockPhone.addEventListener("click", unlockPhone);
  document.addEventListener("keydown", (event) => {
    if (elements.panel.open) return;
    if (event.key === "Escape") {
      event.preventDefault();
      if (state.drag) requestDragEnd(true);
      else if (state.pointerStart) clearLocalPointer();
      else if (state.focusMode) void changeLayout(() => setFocusMode(false));
      return;
    }
    const direction = {ArrowUp: "UP", ArrowDown: "DOWN", ArrowLeft: "LEFT", ArrowRight: "RIGHT", Enter: "CENTER"}[event.key];
    if (state.isTv && state.focusAvailable && direction &&
        !event.target.closest("input, select, textarea, button, [contenteditable]")) {
      event.preventDefault();
      if (!event.repeat) void tvAction("/api/v1/actions/focus", {direction});
    }
  });
  elements.openPanel.addEventListener("click", () => openPanel("settings", elements.openPanel));
  elements.connection.addEventListener("click", () => openPanel("status", elements.connection));
  document.querySelector("#openTvNodes").addEventListener("click", (event) => openPanel("settings", event.currentTarget));
  elements.closePanel.addEventListener("click", () => elements.panel.close());
  elements.panel.addEventListener("close", () => state.panelTrigger?.focus());
  elements.panel.addEventListener("keydown", (event) => {
    if (event.key !== "Tab") return;
    const controls = [...elements.panel.querySelectorAll(
      'button:not(:disabled), select:not(:disabled), input:not(:disabled), summary, [tabindex="0"]',
    )].filter((control) => control.tabIndex >= 0 && control.getClientRects().length);
    const first = controls[0];
    const last = controls.at(-1);
    if (event.shiftKey && document.activeElement === first) {
      event.preventDefault();
      last?.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first?.focus();
    }
  });
  elements.panel.addEventListener("click", (event) => {
    const rect = elements.panel.getBoundingClientRect();
    if (event.target === elements.panel && (event.clientX < rect.left || event.clientX > rect.right ||
        event.clientY < rect.top || event.clientY > rect.bottom)) elements.panel.close();
  });
  document.querySelectorAll("[data-panel-tab]").forEach((tab) => {
    tab.addEventListener("click", () => selectPanelTab(tab.dataset.panelTab));
    tab.addEventListener("keydown", (event) => {
      const tabs = [...document.querySelectorAll("[data-panel-tab]")];
      const index = tabs.indexOf(tab);
      const next = event.key === "ArrowRight" ? (index + 1) % tabs.length
        : event.key === "ArrowLeft" ? (index + tabs.length - 1) % tabs.length
          : event.key === "Home" ? 0 : event.key === "End" ? tabs.length - 1 : null;
      if (next === null) return;
      event.preventDefault();
      selectPanelTab(tabs[next].dataset.panelTab);
    });
  });
  elements.focusMode.addEventListener("click", () => void changeLayout(() => setFocusMode(true)));
  elements.restoreControls.addEventListener("click", () => void changeLayout(() => setFocusMode(false)));
  elements.floatOpenPanel?.addEventListener("click", () => {
    setFloatMenuOpen(false);
    openPanel("settings", elements.floatNavToggle);
  });
  elements.floatNavMenu?.addEventListener("click", (event) => {
    if (event.target.closest("[data-global-action]")) {
      window.clearTimeout(floatCollapseTimer);
      floatCollapseTimer = window.setTimeout(() => setFloatMenuOpen(false), 4500);
    }
  });
  (() => {
    const nav = elements.floatNav;
    const ball = elements.floatNavToggle;
    if (!nav || !ball) return;
    let drag = null;
    ball.addEventListener("pointerdown", (event) => {
      if (event.button !== 0 && event.pointerType === "mouse") return;
      drag = {id: event.pointerId, startX: event.clientX, startY: event.clientY, rect: nav.getBoundingClientRect(), moved: false};
      ball.setPointerCapture(event.pointerId);
    });
    ball.addEventListener("pointermove", (event) => {
      if (!drag || event.pointerId !== drag.id) return;
      const dx = event.clientX - drag.startX;
      const dy = event.clientY - drag.startY;
      if (!drag.moved && Math.hypot(dx, dy) < 8) return;
      if (!drag.moved) {
        drag.moved = true;
        setFloatMenuOpen(false);
        nav.classList.add("dragging");
      }
      const vw = window.visualViewport?.width || window.innerWidth;
      const vh = window.visualViewport?.height || window.innerHeight;
      const x = Math.max(4, Math.min(vw - 50, drag.rect.left + dx));
      const y = Math.max(16, Math.min(vh - 64, drag.rect.top + dy));
      nav.style.left = `${x}px`;
      nav.style.right = "auto";
      nav.style.top = `${y}px`;
      nav.style.bottom = "auto";
    });
    const finish = (event) => {
      if (!drag || event.pointerId !== drag.id) return;
      const wasDrag = drag.moved;
      drag = null;
      nav.classList.remove("dragging");
      if (!wasDrag) {
        setFloatMenuOpen(!floatMenuOpen);
        return;
      }
      const vw = window.visualViewport?.width || window.innerWidth;
      const vh = window.visualViewport?.height || window.innerHeight;
      const rect = nav.getBoundingClientRect();
      floatPos = {
        side: (rect.left + rect.width / 2) < vw / 2 ? "left" : "right",
        yRatio: Math.max(0.08, Math.min(0.92, rect.top / Math.max(1, vh))),
      };
      try { localStorage.setItem(FLOAT_POS_STORAGE_KEY, JSON.stringify(floatPos)); } catch {}
      applyFloatPos();
    };
    ball.addEventListener("pointerup", finish);
    ball.addEventListener("pointercancel", finish);
  })();
  if (elements.interceptBack) {
    elements.interceptBack.checked = interceptBack;
    elements.interceptBack.addEventListener("change", () => {
      interceptBack = elements.interceptBack.checked;
      try { localStorage.setItem(INTERCEPT_BACK_STORAGE_KEY, String(interceptBack)); } catch {}
      syncBackGuard();
    });
  }
  window.addEventListener("popstate", () => {
    if (releasingBackGuard) {
      releasingBackGuard = false;
      return;
    }
    if (!backGuardActive) return;
    if (interceptBack && state.focusMode) {
      try { history.pushState({remoteBackGuard: true}, "", location.href); } catch {}
      if (elements.panel.open) {
        elements.panel.close();
        return;
      }
      if (state.statusConnected && state.controlReady && !state.drag && !state.unlockBusy) {
        void postAction("/api/v1/actions/global", {requestId: requestId(), action: "BACK"})
          .then(async () => { if (state.isTv) await pollTvUi(); })
          .catch((error) => setError(error.message, "action"));
      }
    } else {
      backGuardActive = false;
    }
  });
  elements.browserFullscreen.addEventListener("click", () => void changeLayout(() => {
    elements.panel.close();
    setFocusMode(true);
    if (document.fullscreenEnabled && document.documentElement.requestFullscreen) {
      void document.documentElement.requestFullscreen().catch(() => {
        showModeNotice("浏览器全屏未开启，已进入网页专注模式");
      });
    } else {
      showModeNotice("当前浏览器不支持全屏，已进入网页专注模式");
    }
  }));
  document.addEventListener("fullscreenchange", () => {
    elements.fullscreenHint.textContent = document.fullscreenElement
      ? "浏览器全屏已开启；“显示控制”恢复工具栏。"
      : "浏览器全屏已退出；网页专注仍可通过“显示控制”恢复。";
    fitScreen();
  });
  const viewportOrientation = window.matchMedia("(orientation: landscape)");
  function resizeViewport() {
    requestDragEnd(true);
    clearLocalPointer();
    document.documentElement.style.setProperty("--viewport-width", `${window.visualViewport?.width || window.innerWidth}px`);
    document.documentElement.style.setProperty("--viewport-height", `${window.visualViewport?.height || window.innerHeight}px`);
    fitScreen();
    applyFloatPos();
  }
  window.addEventListener("resize", resizeViewport);
  window.visualViewport?.addEventListener("resize", resizeViewport);
  viewportOrientation.addEventListener("change", resizeViewport);
  window.addEventListener("blur", () => {
    requestDragEnd(true);
    clearLocalPointer();
  });
  new ResizeObserver(fitScreen).observe(elements.screenStage);
  elements.tvNode.addEventListener("change", renderTvActions);
  document.querySelectorAll("[data-focus-direction]").forEach((button) => {
    button.addEventListener("click", () => tvAction("/api/v1/actions/focus", {direction: button.dataset.focusDirection}));
  });
  document.querySelectorAll("[data-node-action]").forEach((button) => {
    button.addEventListener("click", () => {
      const node = selectedTvNode();
      if (node) void tvAction("/api/v1/actions/node", {action: button.dataset.nodeAction, selector: nodeSelector(node)});
    });
  });
  window.addEventListener("pagehide", () => { releaseDragOnExit(); stopControl(); stopVideo(); });

  document.querySelectorAll("[data-global-action]").forEach((button) => {
    button.addEventListener("click", async () => {
      try {
        await postAction("/api/v1/actions/global", {
          requestId: requestId(),
          action: button.dataset.globalAction,
        });
        if (state.isTv) await pollTvUi();
      } catch (error) {
        setError(error.message, "action");
      }
    });
  });

  elements.frameInterval.value = String(state.frameIntervalMs);
  elements.frameInterval.addEventListener("change", () => {
    const intervalMs = Number.parseInt(elements.frameInterval.value, 10);
    if (!FRAME_INTERVAL_OPTIONS.has(intervalMs)) {
      return;
    }
    state.frameIntervalMs = intervalMs;
    storeFrameInterval(intervalMs);
    scheduleCaptureConfigUpdate({frameIntervalMs: intervalMs}, 0);
    scheduleNextFramePoll(0);
  });

  elements.jpegQuality.addEventListener("input", () => {
    const jpegQuality = Number.parseInt(elements.jpegQuality.value, 10);
    syncJpegQuality(jpegQuality);
    scheduleCaptureConfigUpdate({jpegQuality}, 300);
  });

  elements.jpegQuality.addEventListener("change", () => {
    const jpegQuality = Number.parseInt(elements.jpegQuality.value, 10);
    scheduleCaptureConfigUpdate({jpegQuality}, 0);
  });

  window.addEventListener("beforeunload", () => {
    releaseDragOnExit();
    stopVideo();
    stopFrameTimer();
    window.clearTimeout(state.configTimer);
    window.clearTimeout(state.touchMarkerTimer);
    if (state.objectUrl) {
      URL.revokeObjectURL(state.objectUrl);
    }
  });

  async function startPolling() {
    window.setInterval(renderLiveMetrics, 500);
    await pollStatus(false);
    state.pendingConfig = {frameIntervalMs: state.frameIntervalMs, ...state.pendingConfig};
    state.updatingConfig = true;
    await flushCaptureConfig();
    await pollFrame();
    scheduleNextFramePoll();
    window.setInterval(pollStatus, 2000);
  }

  function frameReference(frame) {
    return frame.frameId ? {frameId: frame.frameId} : {screenEpoch: frame.screenEpoch};
  }

  function invalidateVideoPicture() {
    resetLiveMetrics();
    requestDragEnd(true);
    clearLocalPointer();
    state.frame = null;
    elements.screenImage.hidden = true;
    elements.screenVideo.hidden = true;
    elements.screenEmpty.hidden = false;
  }

  function stopVideo(keepAudio = false) {
    const video = state.video;
    state.video = null;
    if (!keepAudio || video?.type === "moq" || state.screenMode === "moq") stopAudio();
    if (!keepAudio) {
      state.moqRecoveryDeadline = 0;
    }
    window.clearTimeout(state.videoRetryTimer);
    state.videoRetryTimer = null;
    if (video || inVideoMode()) resetLiveMetrics();
    if (video) {
      diagnostics?.record("video", {phase: "stopped", transport: video.type});
      clearInterval(video.heartbeat);
      clearInterval(video.watchdog);
      clearTimeout(video.openTimer);
      cancelAnimationFrame(video.animation);
      video.latest?.frame.close();
      if (video.decoder?.state !== "closed") video.decoder?.close();
      if (video.type === "moq" && state.control === video.control) stopControl();
      video.close?.();
    }
    elements.screenVideo.hidden = true;
    if (inVideoMode()) state.frame = null;
  }

  function videoFallback(reason) {
    diagnostics?.record("recovery", {phase: "fallback_jpeg", reason}, true);
    stopVideo();
    requestDragEnd(true);
    clearLocalPointer();
    state.frame = null;
    state.screenMode = "jpeg";
    elements.screenMode.value = "jpeg";
    elements.videoStatus.textContent = `已回到截图模式：${reason}`;
    showModeNotice(elements.videoStatus.textContent, true, 6000);
    elements.frameInterval.disabled = false;
    elements.jpegQuality.disabled = false;
    state.frameEtag = null;
    renderViewerStatus();
    scheduleNextFramePoll(0);
  }

  function recoverVideo(reason, retryMoq = true) {
    diagnostics?.record("recovery", {phase: "restart", reason, retryable: retryMoq}, true);
    const deadline = state.moqRecoveryDeadline ||
      (state.video?.lastFrame ?? performance.now()) + VIDEO_FRAME_TIMEOUT_MS;
    stopVideo(true);
    if (document.hidden || !inVideoMode()) return;
    invalidateVideoPicture();
    if (state.screenMode === "moq") {
      if (state.drag) clearDrag(state.drag, "MoQ 控制已断开，未确认的动作请观察画面");
      clearLocalPointer();
      const now = performance.now();
      state.moqRecoveryDeadline = deadline;
      if (retryMoq && state.videoRetryCount === 0 && now < state.moqRecoveryDeadline) {
        state.videoRetryCount = 1;
        elements.videoStatus.textContent = `正在重新连接 MoQ：${reason}`;
        showModeNotice(elements.videoStatus.textContent, false, 4000);
        const generation = state.generation;
        state.videoRetryTimer = window.setTimeout(() => {
          state.videoRetryTimer = null;
          if (generation === state.generation && !document.hidden && state.screenMode === "moq") startVideo();
        }, 150);
        renderViewerStatus();
        return;
      }
      state.moqRecoveryDeadline = 0;
      state.screenMode = "video";
      diagnostics?.record("recovery", {phase: "fallback_wss", reason}, true);
      state.videoRetryCount = 0;
      elements.screenMode.value = "video";
      showModeNotice(`MoQ 已断开，正在切换到 WSS：${reason}`, true, 6000);
      startVideo();
      void ensureControl();
      return;
    }
    if (state.videoRetryCount >= VIDEO_RETRY_DELAYS_MS.length) {
      videoFallback(`视频恢复失败：${reason}`);
      return;
    }
    const delay = VIDEO_RETRY_DELAYS_MS[state.videoRetryCount++];
    const generation = state.generation;
    elements.videoStatus.textContent = `正在恢复视频（${state.videoRetryCount}/${VIDEO_RETRY_DELAYS_MS.length}）：${reason}`;
    state.videoRetryTimer = window.setTimeout(() => {
      state.videoRetryTimer = null;
      if (generation === state.generation && !document.hidden && state.screenMode === "video") startVideo();
    }, delay);
    renderViewerStatus();
  }

  function resetVideoDecoder(video, request = true) {
    if (!video.decoder || video.configuring) {
      if (request && video.mediaTransport === "datagram") video.key?.();
      return;
    }
    video.decoder.reset();
    video.decoder.configure(video.config);
    video.metadata.clear();
    video.latest?.frame.close();
    video.latest = null;
    video.waitingForKey = true;
    if (request) video.key();
  }

  function acknowledgeVideo(video, sequence) {
    if (state.video === video && video.ack && sequence > video.acknowledged) {
      video.ack(sequence);
      diagnostics?.count("acknowledged");
      video.acknowledged = sequence;
    }
  }

  function startVideo() {
    stopVideo(true);
    if (document.hidden) return;
    if (!state.videoAvailable) return videoFallback("视频需要 HTTPS、浏览器解码支持和手机录屏授权");
    if (state.screenMode === "moq" && !state.moq) return recoverVideo("MoQ 服务不可用", false);
    stopFrameTimer();
    invalidateVideoPicture();
    elements.videoStatus.textContent = state.videoRetryCount
      ? `视频恢复中（${state.videoRetryCount}/${VIDEO_RETRY_DELAYS_MS.length}），等待首帧…`
      : "视频连接中，等待首帧…";
    const video = {type: state.screenMode === "moq" ? "moq" : "wss",
      decoder: null, generation: null, configuring: false,
      waitingForKey: true, metadata: new Map(), latest: null, animation: 0,
      acknowledged: -1, lastFrame: performance.now(), stableSince: 0, clockOffset: null, keyRequestedAt: 0};
    const budget = video.type === "moq" && state.moqRecoveryDeadline
      ? Math.max(0, state.moqRecoveryDeadline - performance.now()) : VIDEO_FRAME_TIMEOUT_MS;
    state.video = video;
    if (state.audioEnabled) state.audioError = "";
    diagnostics?.update({attemptId: requestId(), peerId: "", transport: video.type, mode: state.screenMode,
      feedbackSeq: 0, feedbackTimestampUs: ""});
    diagnostics?.record("video", {phase: "dialing"});
    if (video.type === "moq") {
      video.openTimer = window.setTimeout(() => {
        if (state.video !== video) return;
        diagnostics?.record("moq", {phase: "dial_timeout", stage: video.moqStage,
          stageMs: Math.round(performance.now() - video.lastFrame)}, true);
        recoverVideo("MoQ 连接或恢复超时", false);
      }, budget);
    }
    startAudio();
    video.watchdog = setInterval(() => {
      if (state.video !== video) return;
      if (video.switchingMedia) return;
      const idleMs = performance.now() - video.lastFrame;
      if (idleMs > VIDEO_STALE_MS && state.frame) {
        if (!video.keyRequestedAt) {
          requestDragEnd(true);
          clearLocalPointer();
        }
        renderViewerStatus();
      }
      if (video.type === "moq") {
        // The dial has its own four-second deadline. Recovery starts only
        // after a displayed picture stops, not while the first dial is pending.
        if (video.lastTimestampUs === undefined) return;
        if (idleMs > VIDEO_STALE_MS && video.key && !video.keyRequestedAt) {
          video.keyRequestedAt = performance.now();
          state.moqRecoveryDeadline ||= video.lastFrame + VIDEO_FRAME_TIMEOUT_MS;
          if (video.decoder && !video.configuring) resetVideoDecoder(video);
          else video.key();
        }
        if (state.moqRecoveryDeadline && performance.now() >= state.moqRecoveryDeadline) {
          recoverVideo("MoQ 画面恢复超时", false);
        } else if (video.keyRequestedAt && performance.now() - video.keyRequestedAt > MOQ_KEY_TIMEOUT_MS) {
          recoverVideo("MoQ 关键帧恢复超时");
        }
      } else {
        if (idleMs > VIDEO_STALE_MS && video.key && !video.keyRequestedAt) {
          video.keyRequestedAt = performance.now();
          if (video.decoder && !video.configuring) resetVideoDecoder(video);
          else video.key();
        }
        if (idleMs > VIDEO_FRAME_TIMEOUT_MS) recoverVideo("视频未收到可显示的画面");
      }
    }, 250);
    if (video.type === "moq") {
      void startMoq(video, state.moq);
      return;
    }
    const socket = new WebSocket(`wss://${location.host}/api/v1/screen/video`);
    socket.binaryType = "arraybuffer";
    const send = (value) => { if (socket.readyState === WebSocket.OPEN) socket.send(value); };
    video.close = () => socket.close();
    video.key = () => send("key");
    video.ack = (sequence) => send(`ack:${sequence}`);
    video.heartbeat = setInterval(() => send("ping"), 2000);
    socket.onerror = () => { if (state.video === video) recoverVideo("视频连接失败"); };
    socket.onclose = () => { if (state.video === video) recoverVideo("视频连接已断开"); };
    socket.onmessage = async (event) => {
      try {
        if (!(event.data instanceof ArrayBuffer)) throw new Error("视频数据格式错误");
        await consumeVideoPacket(video, new Uint8Array(event.data));
      } catch (error) {
        if (state.video === video) videoFallback(error.message);
      }
    };
  }

  async function startMoq(video, endpoint) {
    stopControl();
    const dial = new AbortController();
    const started = performance.now();
    video.moqStage = "module";
    const dialEvent = (event) => diagnostics?.record("moq", {
      stage: video.moqStage, stageMs: Math.round(performance.now() - started), ...event,
    });
    const fail = (error, retryable = error?.retryable !== false) => {
      if (state.video === video) {
        const reason = error?.message || "MoQ 连接已关闭";
        diagnostics?.record("moq", {phase: "failed", reason, code: error?.code,
          detail: error?.detail || error?.cause?.message, retryable, stage: video.moqStage,
          stageMs: Math.round(performance.now() - started), errorName: error?.name}, true);
        recoverVideo(reason, retryable);
      }
    };
    let session;
    video.close = () => { dial.abort(); session?.close(); };
    const control = beginControl({
      type: "moq",
      isOpen: () => Boolean(session) && !dial.signal.aborted,
      busy: () => false,
      send: (message) => session.send(message),
      sendMove: (body) => session.sendMove?.(body) ?? false,
      close: (error) => { video.close(); queueMicrotask(() => fail(error)); },
    }, state.moqRecoveryDeadline
      ? Math.max(0, state.moqRecoveryDeadline - performance.now()) : VIDEO_FRAME_TIMEOUT_MS);
    video.control = control;
    try {
      const {connectScreen} = await import("/moq.js").catch((error) => {
        error.retryable = false;
        throw error;
      });
      dial.signal.throwIfAborted();
      dialEvent({phase: "module_ready"});
      video.moqStage = "ticket";
      const response = await fetch("/api/v1/moq/ticket", {
        method: "POST", cache: "no-store", signal: dial.signal,
      });
      dialEvent({phase: "ticket_response", code: response.status});
      if (!response.ok) {
        const error = new Error(await readProblem(response));
        error.retryable = response.status >= 500;
        throw error;
      }
      const {ticket, instanceId} = await response.json();
      observeInstance(instanceId);
      if (state.video !== video) return;
      const url = new URL(endpoint.url, location.href);
      if (url.origin !== location.origin || !ticket || endpoint.namespace !== `ai-control/${instanceId}/screen`) {
        const error = new Error("MoQ 连接入口无效");
        error.retryable = false;
        throw error;
      }
      video.moqStage = "webtransport";
      if (endpoint.videoDatagramRepair === true && state.moqRepair) url.searchParams.set("videoRepair", "1");
      session = await connectScreen({url, namespace: endpoint.namespace, instanceId, ticket, signal: dial.signal,
        mediaTransport: endpoint.mediaDatagrams === true ? state.moqMediaPreference : "stream",
        allowMediaSwitch: endpoint.mediaDatagrams === true,
        diagnostic: (event) => {
          if (state.video !== video) return;
          if (event.phase.startsWith("webtransport_") || event.phase === "setup_ready") {
            dialEvent(event.phase.startsWith("webtransport_") ? {...event, stage: "webtransport"} : event);
            if (event.phase === "webtransport_ready" && video.moqStage === "webtransport") video.moqStage = "setup";
            if (event.phase === "setup_ready") video.moqStage = "catalog";
            return;
          }
          if (event.feedbackSeq !== undefined) video.feedbackAt = performance.now();
          diagnostics?.update({peerId: event.peerId, seq: event.seq,
            feedbackSeq: event.feedbackSeq, feedbackTimestampUs: event.feedbackTimestampUs});
          if (event.phase === "connected") {
            dialEvent(event);
            video.moqStage = "first_frame";
          } else if (event.commandType === "action") diagnostics?.record("moq", event);
        }});
      if (state.video !== video || dial.signal.aborted) { session.close(); return; }
      const setMedia = (transport) => {
        video.mediaTransport = transport;
        video.ack = transport === "stream"
          ? (timestamp) => session.send({type: "videoConsumed", timestampUs: String(timestamp)}) : null;
      };
      setMedia(session.mediaTransport || "stream");
      video.subscribeAudio = session.subscribeAudio ?? null;
      startAudio();
      video.key = () => session.requestKey();
      video.switchMediaTransport = session.switchMediaTransport;
      renderViewerStatus();
      void session.closed.then((reason) => fail(reason), fail);
      void session.catalogs().catch(fail);
      void session.readResults((message) => receiveControl(control, message)).catch(fail);
      await session.readVideo(async (packet, timestamp, first, transport) => {
        if (state.video !== video) return;
        if (transport && transport !== video.mediaTransport) {
          resetVideoDecoder(video, false);
          setMedia(transport);
        }
        diagnostics?.count("received");
        diagnostics?.count("bytes", packet.byteLength);
        try { await consumeVideoPacket(video, packet, timestamp, first); }
        catch (error) { error.retryable = false; throw error; }
      },
        (request) => resetVideoDecoder(video, request));
    } catch (error) {
      fail(error);
    }
  }

  async function consumeVideoPacket(video, packet, wireTimestamp, firstInGroup) {
    if (state.video !== video) return;
    if (packet.byteLength < 5) throw new Error("视频数据格式错误");
    const length = new DataView(packet.buffer, packet.byteOffset, packet.byteLength).getUint32(0);
    if (length > 4096 || length + 4 >= packet.byteLength) throw new Error("视频帧头格式错误");
    const meta = JSON.parse(new TextDecoder().decode(packet.subarray(4, 4 + length)));
    if (meta.version !== 1) throw new Error("视频协议版本不支持");
    const timestamp = Number(meta.timestampUs);
    if (!Number.isSafeInteger(timestamp) || timestamp < 0) throw new Error("视频时间戳错误");
    const isMoq = wireTimestamp !== undefined;
    const sequence = wireTimestamp ?? Number(meta.sequence);
    if (isMoq) {
      if (wireTimestamp !== timestamp || firstInGroup !== meta.keyFrame || meta.sequence !== undefined) {
        throw new Error("MoQ 视频分组格式错误");
      }
    } else if (!Number.isSafeInteger(sequence) || sequence <= 0) {
      throw new Error("视频帧序号错误");
    }
    const receivedAt = performance.now();
    observeInstance(meta.instanceId);
    if (state.video !== video) return;
    const data = packet.subarray(4 + length);
    recordMediaBytes(data.byteLength, receivedAt);
    const generation = `${meta.generation}:${meta.screenEpoch}:${meta.codec}:${meta.width}:${meta.height}`;
    if (generation !== video.generation) {
      video.clockOffset = receivedAt - timestamp / 1000;
      video.generation = generation;
      video.configuring = true;
      video.waitingForKey = true;
      video.metadata.clear();
      video.latest?.frame.close();
      video.latest = null;
      if (video.decoder?.state !== "closed") video.decoder?.close();
      invalidateVideoPicture();
      if (!isMoq) acknowledgeVideo(video, sequence);
      const config = {codec: meta.codec, codedWidth: meta.width, codedHeight: meta.height,
        optimizeForLatency: true};
      const support = await VideoDecoder.isConfigSupported(config);
      if (state.video !== video || video.generation !== generation) return;
      if (!support.supported) throw new Error(`浏览器不支持 ${meta.codec} 解码`);
      video.config = config;
      video.decoder = new VideoDecoder({
        error: (error) => {
          if (state.video === video) videoPlaybackFailed(video, `视频解码失败：${error.message}`);
        },
        output: (frame) => {
          diagnostics?.count("decoded");
          const metadata = video.metadata.get(frame.timestamp);
          video.metadata.delete(frame.timestamp);
          if (state.video !== video || !metadata) { frame.close(); return; }
          video.latest?.frame.close();
          video.latest = {frame, meta: metadata};
          if (!video.animation) video.animation = requestAnimationFrame(() => drawVideo(video));
        },
      });
      video.decoder.configure(config);
      video.configuring = false;
      // WSS can deliver more AUs during async setup. MoQ reads serially and retains this IDR.
      if (!isMoq) {
        video.key();
        return;
      }
    }
    // A recovery IDR anchors a fresh playback timeline. Keeping the old
    // minimum after a path delay change would reject every replacement IDR.
    if (video.waitingForKey && meta.keyFrame) video.clockOffset = receivedAt - timestamp / 1000;
    // Bound queued input and decode delay within the current playback timeline.
    video.clockOffset = Math.min(video.clockOffset, receivedAt - timestamp / 1000);
    const displayDeadline = Math.min(receivedAt + VIDEO_MAX_DELAY_MS,
      timestamp / 1000 + video.clockOffset + VIDEO_MAX_DELAY_MS);
    if (video.configuring) {
      acknowledgeVideo(video, sequence);
      return;
    }
    // Network bursts can enqueue several AUs before decoder callbacks run.
    // Bound real decode delay as well as count; do not reset a healthy burst.
    const oldest = video.metadata.values().next().value;
    if (video.decoder.decodeQueueSize >= 30 || (oldest && receivedAt > oldest.displayDeadline)) {
      resetVideoDecoder(video);
    }
    if (receivedAt > displayDeadline) {
      if (!video.waitingForKey) resetVideoDecoder(video);
      else if (meta.keyFrame) video.key();
      acknowledgeVideo(video, sequence);
      return;
    }
    if (video.waitingForKey && !meta.keyFrame) {
      acknowledgeVideo(video, sequence);
      return;
    }
    video.waitingForKey = false;
    video.metadata.set(timestamp, {...meta, sequence, bytes: data.byteLength, receivedAt, displayDeadline});
    if (video.metadata.size > 32) throw new Error("视频解码停滞");
    video.decoder.decode(new EncodedVideoChunk({type: meta.keyFrame ? "key" : "delta", timestamp, data}));
  }

  function videoPlaybackFailed(video, reason) {
    if (video.type === "moq") recoverVideo(reason, false);
    else videoFallback(reason);
  }

  function drawVideo(video) {
    video.animation = 0;
    const picture = video.latest;
    video.latest = null;
    if (!picture) return;
    const {frame, meta} = picture;
    try {
      if (state.video !== video || document.hidden) return;
      if (performance.now() > meta.displayDeadline && !(meta.keyFrame && !state.frame)) {
        resetVideoDecoder(video);
        acknowledgeVideo(video, meta.sequence);
        return;
      }
      const canvas = elements.screenVideo;
      if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
        canvas.width = frame.displayWidth;
        canvas.height = frame.displayHeight;
      }
      canvas.getContext("2d").drawImage(frame, 0, 0, canvas.width, canvas.height);
      if (video.moqStage === "first_frame") {
        diagnostics?.record("moq", {phase: "first_frame_draw", stage: video.moqStage,
          stageMs: Math.round(performance.now() - video.lastFrame)});
        video.moqStage = "streaming";
      }
      diagnostics?.count("drawn");
      acknowledgeVideo(video, meta.sequence);
      state.frame = {screenEpoch: meta.screenEpoch,
        source: {width: meta.sourceWidth, height: meta.sourceHeight},
        image: {width: canvas.width, height: canvas.height, bytes: meta.bytes}};
      canvas.hidden = false;
      elements.screenEmpty.hidden = true;
      elements.screenShell.style.aspectRatio = `${meta.sourceWidth} / ${meta.sourceHeight}`;
      fitScreen();
      elements.frameStatus.textContent = `视频 · ${meta.generation}`;
      elements.frameSizeStatus.textContent = formatBytes(meta.bytes);
      const now = performance.now();
      if (!video.stableSince || now - video.lastFrame > VIDEO_STALE_MS) video.stableSince = now;
      video.lastFrame = now;
      video.keyRequestedAt = 0;
      clearTimeout(video.openTimer);
      state.moqRecoveryDeadline = 0;
      video.lastTimestampUs = Number(meta.timestampUs);
      if (now - video.stableSince >= VIDEO_STABLE_MS) state.videoRetryCount = 0;
      elements.frameLatencyStatus.textContent = `${Math.round(now - meta.receivedAt)} ms`;
      recordDisplayedFrame(now, meta.timestampUs);
      elements.videoStatus.textContent = video.type === "moq" ? "MoQ 视频 · H.264" : "视频模式 · H.264";
      setError();
    } catch (error) {
      if (state.video === video) videoPlaybackFailed(video, error.message);
    } finally {
      frame.close();
    }
  }

  function audioWaitingForPlayback() {
    return state.audioEnabled && state.audioContext && state.audioContext.state !== "running" &&
      (state.video?.type === "wss" || Boolean(state.video?.subscribeAudio));
  }

  function renderAudioStatus() {
    const waiting = audioWaitingForPlayback();
    const missingTrack = state.video?.subscribeAudio === null;
    const disabled = !state.audioAvailable || !inVideoMode() || missingTrack;
    const enabled = !disabled && state.audioEnabled && !state.audioError && !waiting;
    elements.audioToggle.disabled = disabled;
    elements.audioToggle.setAttribute("aria-pressed", String(enabled));
    elements.audioToggle.textContent = enabled ? "静音" : "开启声音";
    if (!state.audio || waiting) {
      elements.audioStatus.textContent = state.audioReason || (!inVideoMode()
        ? "声音在视频模式播放" : missingTrack ? "此 MoQ 会话未提供声音"
          : state.audioError || (waiting ? "浏览器需要确认播放，请点击开启声音" : state.audioEnabled
            ? "声音等待视频连接…" : "已静音；只采集应用允许捕获的播放声音"));
    }
  }

  function stopAudio() {
    const audio = state.audio;
    state.audio = null;
    if (audio) {
      clearInterval(audio.heartbeat);
      clearInterval(audio.watchdog);
      audio.close();
      if (audio.decoder?.state !== "closed") audio.decoder?.close();
      audio.sources.forEach((source) => { source.onended = null; source.stop(); source.disconnect(); });
      audio.sources.clear();
    }
    if (!state.audioEnabled && state.audioContext) {
      const context = state.audioContext;
      state.audioContext = null;
      void context.close();
    }
    renderAudioStatus();
  }

  function audioFailure(message) {
    // The next MoQ session should honor the user's sound preference.
    if (state.video?.type !== "moq") state.audioEnabled = false;
    state.audioError = message;
    stopAudio();
  }

  function acknowledgeAudio(audio, sequence) {
    if (state.audio === audio && audio.ack && sequence > audio.acknowledged) {
      audio.ack(sequence);
      audio.acknowledged = sequence;
    }
  }

  function playAudio(audio, data) {
    // Audio output is ordered; decoder timestamps can round by a microsecond.
    const meta = audio.metadata.shift();
    try {
      if (state.audio !== audio || !meta) return;
      const context = state.audioContext;
      const video = state.video;
      if (document.hidden || context?.state !== "running" || !video?.lastTimestampUs) return;
      const now = performance.now();
      if (now - meta.receivedAt > 250 || now - video.lastFrame > VIDEO_STALE_MS) return;
      const displayAt = video.lastFrame + (meta.timestamp - video.lastTimestampUs) / 1000;
      if (now - displayAt > 250) return;
      const audioNow = context.currentTime;
      const videoLead = Math.max(0, (displayAt - now) / 1000);
      let start = audio.nextTime;
      if (start <= audioNow) {
        // Align on startup or underrun. Do not move queued audio with each video frame.
        const lead = start && audioNow - start > AUDIO_PREROLL_SECONDS ? 0.015 : AUDIO_PREROLL_SECONDS;
        start = audioNow + Math.max(lead, videoLead);
      }
      // Do not extend the queue indefinitely when delayed packets arrive in a burst.
      if (start - audioNow > Math.min(0.25, videoLead + AUDIO_MAX_LEAD_SECONDS) || audio.sources.size >= 16) return;
      const buffer = context.createBuffer(data.numberOfChannels, data.numberOfFrames, data.sampleRate);
      for (let channel = 0; channel < data.numberOfChannels; channel++) {
        data.copyTo(buffer.getChannelData(channel), {planeIndex: channel, format: "f32-planar"});
      }
      const source = context.createBufferSource();
      source.buffer = buffer;
      source.connect(context.destination);
      audio.sources.add(source);
      source.onended = () => { audio.sources.delete(source); source.disconnect(); };
      source.start(start);
      audio.nextTime = start + buffer.duration;
      elements.audioStatus.textContent = "声音已开启 · Opus；无声时请检查手机播放音量及应用捕获限制";
    } catch (error) {
      if (state.audio === audio) audioFailure(`声音播放失败：${error.message}`);
    } finally {
      data.close();
      if (meta) acknowledgeAudio(audio, meta.sequence);
    }
  }

  function startAudio() {
    const video = state.video;
    if (!state.audioEnabled || !state.audioAvailable || !video || document.hidden ||
        (video.type === "moq" && !video.subscribeAudio)) {
      renderAudioStatus();
      return;
    }
    try {
      const context = state.audioContext ||= new AudioContext({latencyHint: "interactive", sampleRate: 48000});
      if (context.state !== "running") {
        // Without a gesture the browser can leave resume() pending until playback is allowed.
        renderAudioStatus();
        void context.resume().then(() => {
          if (state.audioContext === context && context.state === "running") startAudio();
        }, renderAudioStatus);
        return;
      }
      if (!state.audio) connectAudio(video);
      else renderAudioStatus();
    } catch (error) {
      audioFailure(`浏览器无法开启声音：${error.message}`);
    }
  }

  function connectAudio(video) {
    const audio = {decoder: null, generation: null, configuring: false, sources: new Set(),
      metadata: [], acknowledged: 0, nextTime: 0, lastPacket: performance.now()};
    const failed = (message) => { if (state.audio === audio) audioFailure(message); };
    if (video.type === "moq") {
      const subscription = video.subscribeAudio((packet) => consumeAudioPacket(audio, packet));
      audio.close = subscription.close;
      void subscription.read().then(
        () => failed("MoQ 声音轨已停止，可重新开启声音"),
        (error) => failed(`MoQ 声音不可用：${error.message}`),
      );
    } else {
      const socket = new WebSocket(`wss://${location.host}/api/v1/screen/audio`);
      socket.binaryType = "arraybuffer";
      audio.close = () => socket.close();
      audio.ack = (sequence) => { if (socket.readyState === WebSocket.OPEN) socket.send(`ack:${sequence}`); };
      audio.heartbeat = setInterval(() => { if (socket.readyState === WebSocket.OPEN) socket.send("ping"); }, 2000);
      socket.onerror = () => failed("声音连接失败，请检查手机授权后重新开启");
      socket.onclose = () => failed("声音连接已断开，可重新开启");
      socket.onmessage = (event) => {
        if (event.data instanceof ArrayBuffer) void consumeAudioPacket(audio, new Uint8Array(event.data));
        else failed("声音数据格式错误");
      };
    }
    state.audio = audio;
    state.audioError = "";
    renderAudioStatus();
    elements.audioStatus.textContent = "声音连接中…";
    audio.watchdog = setInterval(() => {
      if (performance.now() - audio.lastPacket > 4000) failed("声音传输已停止，请重新开启声音");
    }, 500);
  }

  async function consumeAudioPacket(audio, packet) {
    if (state.audio !== audio) return;
    try {
      if (packet.byteLength < 5) throw new Error("声音数据格式错误");
      const length = new DataView(packet.buffer, packet.byteOffset, packet.byteLength).getUint32(0);
      if (length > 4096 || length + 4 >= packet.byteLength) throw new Error("声音帧头错误");
      const meta = JSON.parse(new TextDecoder().decode(packet.subarray(4, 4 + length)));
      const sequence = Number(meta.sequence), timestamp = Number(meta.timestampUs);
      if (meta.type !== "audio" || meta.version !== 1 || meta.codec !== "opus" ||
          meta.sampleRate !== 48000 || meta.channels !== 2 ||
          (audio.ack && (!Number.isSafeInteger(sequence) || sequence <= 0)) ||
          !Number.isSafeInteger(timestamp) || timestamp < 0) {
        throw new Error("声音协议不支持");
      }
      observeInstance(meta.instanceId);
      if (state.audio !== audio) return;
      audio.lastPacket = performance.now();
      if (meta.generation !== audio.generation) {
        audio.generation = meta.generation;
        audio.configuring = true;
        audio.metadata.length = 0;
        if (audio.decoder?.state !== "closed") audio.decoder?.close();
        acknowledgeAudio(audio, sequence);
        const support = await AudioDecoder.isConfigSupported({codec: "opus", sampleRate: 48000, numberOfChannels: 2});
        if (state.audio !== audio) return;
        if (!support.supported) throw new Error("浏览器不支持 Opus 解码");
        audio.decoder = new AudioDecoder({
          error: (error) => { if (state.audio === audio) audioFailure(`声音解码失败：${error.message}`); },
          output: (data) => playAudio(audio, data),
        });
        audio.decoder.configure(support.config);
        audio.configuring = false;
        return;
      }
      if (audio.configuring || audio.decoder.decodeQueueSize >= 8 || audio.metadata.length >= 8) {
        acknowledgeAudio(audio, sequence);
        return;
      }
      audio.metadata.push({timestamp, sequence, receivedAt: performance.now()});
      audio.decoder.decode(new EncodedAudioChunk({type: "key", timestamp,
        data: packet.subarray(4 + length)}));
    } catch (error) {
      if (state.audio === audio) audioFailure(error.message);
    }
  }

  elements.audioToggle.addEventListener("click", () => {
    // A click can unlock AudioContext before this handler runs.
    if (elements.audioToggle.getAttribute("aria-pressed") === "true") {
      state.audioEnabled = false;
      stopAudio();
      return;
    }
    state.audioError = "";
    state.audioEnabled = true;
    startAudio();
  });

  function renderMediaVolume() {
    const volume = state.mediaVolume;
    const visible = !state.isTv && volume !== null;
    elements.mediaVolumeRow.hidden = !visible;
    elements.mediaVolumeStatus.hidden = !visible;
    elements.mediaVolumeValue.textContent = Number.isInteger(volume?.level) && Number.isInteger(volume?.max)
      ? `${volume.level} / ${volume.max}` : "—";
    const available = visible && state.statusConnected && volume?.available;
    elements.volumeDown.disabled = !available || (!state.volumeBusy && volume.level <= volume.min);
    elements.volumeUp.disabled = !available || (!state.volumeBusy && volume.level >= volume.max);
    elements.mediaVolumeStatus.textContent = state.volumeError || (!state.statusConnected ? "连接中断，暂时无法调节"
      : volume?.reason) || "调整被控手机的媒体音量，每次一档。";
  }

  async function adjustMediaVolume(direction) {
    if (!state.statusConnected || state.isTv || !state.mediaVolume?.available) return;
    state.volumeQueue.push(direction);
    state.volumeRevision++;
    if (state.volumeBusy) return;
    state.volumeBusy = true;
    state.volumeError = "";
    const generation = state.generation;
    renderMediaVolume();
    try {
      while (state.volumeQueue.length) {
        if (generation !== state.generation) throw serviceRestartedError();
        const response = await apiFetch("/api/v1/actions/volume", {
          method: "POST",
          headers: {"Content-Type": "application/json"},
          body: JSON.stringify({requestId: requestId(), direction: state.volumeQueue.shift()}),
        });
        if (!response.ok) throw new Error(await readProblem(response));
        const result = await response.json();
        state.mediaVolume = result.mediaVolume;
        renderMediaVolume();
      }
    } catch (error) {
      // An unconfirmed adjustment must not be replayed, including queued clicks.
      state.volumeQueue.length = 0;
      state.volumeError = error.message;
    } finally {
      state.volumeBusy = false;
      renderMediaVolume();
    }
  }

  elements.volumeDown.addEventListener("click", () => void adjustMediaVolume("DOWN"));
  elements.volumeUp.addEventListener("click", () => void adjustMediaVolume("UP"));

  function showModeNotice(message, error = false, durationMs = 2500) {
    window.clearTimeout(state.modeNoticeTimer);
    elements.modeNotice.textContent = message;
    elements.modeNotice.hidden = !message;
    elements.modeNotice.dataset.error = String(error);
    if (message) state.modeNoticeTimer = window.setTimeout(() => {
      if (!error) elements.modeNotice.textContent = "";
      elements.modeNotice.hidden = true;
    }, durationMs);
  }

  function setScreenMode(nextMode) {
    state.autoVideoPending = false;
    state.videoRetryCount = 0;
    state.moqRecoveryDeadline = 0;
    state.screenMode = nextMode;
    elements.screenMode.value = nextMode;
    showModeNotice("");
    resetLiveMetrics();
    elements.frameInterval.disabled = inVideoMode();
    elements.jpegQuality.disabled = inVideoMode();
    if (inVideoMode()) startVideo();
    else {
      stopVideo();
      state.frame = null;
      state.frameEtag = null;
      elements.videoStatus.textContent = "截图模式";
      scheduleNextFramePoll(0);
    }
  }

  elements.screenMode.addEventListener("change", () => {
    const nextMode = elements.screenMode.value;
    elements.screenMode.value = state.screenMode;
    void changeLayout(() => {
      setScreenMode(nextMode);
      state.preferredScreenMode = nextMode;
      try {
        localStorage.setItem(SCREEN_MODE_STORAGE_KEY, nextMode);
      } catch {
        // Keep the selected mode for this page when browser storage is unavailable.
      }
    });
  });

  elements.moqMediaTransport.addEventListener("change", () => {
    const next = elements.moqMediaTransport.value;
    elements.moqMediaTransport.value = state.moqMediaPreference;
    const video = state.video;
    if (next === state.moqMediaPreference || !canSelectMoqMediaTransport() ||
        state.layoutBusy || state.unlockBusy || video?.switchingMedia) return;
    const save = () => {
      state.moqMediaPreference = next;
      try { localStorage.setItem(MOQ_MEDIA_STORAGE_KEY, next); }
      catch { /* keep the selection for this page */ }
    };
    if (state.screenMode !== "moq") {
      save();
      renderViewerStatus();
    } else if (video?.switchMediaTransport) {
      video.switchingMedia = next;
      renderViewerStatus();
      void Promise.resolve().then(() => video.switchMediaTransport(next)).then((ok) => {
        if (state.video !== video) return;
        if (ok) save();
        else showModeNotice("MoQ 媒体切换超时，已保留原传输方式", true);
      }).catch(() => {
        if (state.video === video) showModeNotice("无法切换 MoQ 媒体传输", true);
      }).finally(() => {
        video.switchingMedia = null;
        if (state.video === video) renderViewerStatus();
      });
    } else if (video?.mediaTransport) {
      // Older APKs only accept one media subscription per session.
      void changeLayout(() => { save(); setScreenMode("moq"); });
    }
  });

  elements.moqRepair.addEventListener("change", () => {
    const enabled = elements.moqRepair.checked;
    elements.moqRepair.checked = state.moqRepair;
    void changeLayout(() => {
      state.moqRepair = enabled;
      if (state.screenMode === "moq") setScreenMode("moq");
    });
  });

  resizeViewport();
  renderDragControls();
  startPolling();
})();
