(() => {
  "use strict";

  const DEFAULT_FRAME_INTERVAL_MS = 200;
  const FRAME_INTERVAL_STORAGE_KEY = "phone-control-frame-interval-ms";
  const FRAME_INTERVAL_OPTIONS = new Set([200, 300, 500, 800, 1000, 1500, 2000]);
  const DEFAULT_JPEG_QUALITY = 60;
  const SWIPE_MODE_STORAGE_KEY = "phone-control-swipe-mode";
  const DRAG_DURATION_MS = 120;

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
    frameInterval: document.querySelector("#frameInterval"),
    jpegQuality: document.querySelector("#jpegQuality"),
    jpegQualityValue: document.querySelector("#jpegQualityValue"),
    errorMessage: document.querySelector("#errorMessage"),
    screenShell: document.querySelector("#screenShell"),
    screenImage: document.querySelector("#screenImage"),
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
  };

  const state = {
    instanceId: null,
    generation: 0,
    frame: null,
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
    captureReady: false,
    uiReady: false,
    focusAvailable: false,
    pollingUi: false,
    tvActionBusy: false,
    ui: null,
    tvNodes: [],
    unlockAvailable: false,
    unlockBusy: false,
  };

  function loadSwipeMode() {
    try {
      const stored = localStorage.getItem(SWIPE_MODE_STORAGE_KEY);
      return stored === "swipe" || stored === "drag" ? stored : "drag";
    } catch {
      return "drag";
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
    if (state.instanceId) {
      state.generation += 1;
      clearLocalPointer();
      if (state.drag) clearDrag(state.drag);
      state.frame = null;
      state.frameEtag = null;
      state.ui = null;
      state.tvNodes = [];
      state.captureReady = false;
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
      const response = await fetch(path, {
        ...options,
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

  async function readProblem(response) {
    try {
      const problem = await response.json();
      return problem.detail || problem.code || `HTTP ${response.status}`;
    } catch {
      return `HTTP ${response.status}`;
    }
  }

  function setError(message = "", source = "frame") {
    state.errors[source] = message;
    elements.errorMessage.textContent =
      state.errors.action || state.errors.config || state.errors.ui || state.errors.frame || state.errors.status || "";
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
    try {
      const response = await apiFetch("/api/v1/status");
      if (!response.ok) {
        throw new Error(await readProblem(response));
      }
      const status = await response.json();
      observeInstance(status.instanceId);
      const shellFrameFresh = status.controlBackend !== "adb_shell" ||
        status.capture?.mode === "on_demand" ||
        status.capture?.frameAgeMs === undefined ||
        (status.capture?.frameAgeMs !== null && status.capture.frameAgeMs <=
          Math.max(10000, 5 * (status.capture.effectiveFrameIntervalMs || status.capture.config?.frameIntervalMs || 200)));
      const captureReady = Boolean(status.capture && status.capture.available && shellFrameFresh);
      const controlReady = Boolean(status.controlConnected ?? status.accessibilityConnected);
      state.captureReady = captureReady;
      state.isTv = status.deviceType === "tv";
      state.controlBackend = status.controlBackend;
      state.uiReady = Boolean(status.uiAvailable);
      state.focusAvailable = Boolean(status.capabilities?.focusNavigation);
      state.gestureAvailable = Boolean(status.capabilities?.coordinateGestures);
      state.dragAvailable = Boolean(status.dragAvailable);
      state.maxTouchPoints = Math.max(1, status.capabilities?.maxTouchPoints || 1);
      state.maxTouchStarts = status.capabilities?.maxTouchStarts ?? null;
      state.unlockAvailable = !state.isTv && Boolean(status.capabilities?.unlockToHome);
      if (!state.dragAvailable && state.gestureAvailable && !state.drag) state.swipeMode = "swipe";
      renderDeviceMode();
      renderDragControls();
      const drag = state.drag;
      if (drag && !controlReady) {
        clearDrag(drag, "控制服务已断开，拖动已结束");
      } else if (drag && (!captureReady || status.capture.screenEpoch !== drag.screenEpoch)) {
        requestDragEnd(true);
      } else if (drag && drag.started && !drag.busy) {
        await observeDrag(drag);
      }
      elements.captureStatus.textContent = captureReady
        ? (status.capture?.mode === "on_demand" ? "按需采集" : "运行中")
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
      const ready = state.isTv ? state.focusAvailable && controlReady : captureReady && controlReady;
      elements.connection.dataset.ready = String(ready);
      elements.connectionText.textContent = ready ? "可控制" : "等待设备授权";
      if (state.isTv) await pollTvUi();
      setError("", "status");
    } catch (error) {
      if (error.code === "service_restarted") return;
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

  function updateFrameRate(now) {
    state.displayedFrameTimes = state.displayedFrameTimes.filter((time) => now - time < 3000);
    const times = state.displayedFrameTimes;
    const fps = times.length > 1
      ? (times.length - 1) * 1000 / (now - times[0])
      : 0;
    elements.frameRateStatus.textContent = `${fps.toFixed(1)} FPS`;
  }

  async function fetchFrame() {
    if (document.hidden || state.pointerStart?.mode === "swipe") {
      return;
    }
    if (state.isTv && !state.captureReady) return;
    const startedAt = performance.now();
    let nextObjectUrl = null;
    try {
      const response = await apiFetch("/api/v1/screen/latest.jpg", {
        headers: state.frameEtag ? {"If-None-Match": state.frameEtag} : {},
      });
      if (response.status === 304) {
        updateFrameRate(performance.now());
        setError();
        return;
      }
      if (response.status === 503) {
        state.frame = null;
        state.frameEtag = null;
        elements.screenImage.hidden = true;
        elements.screenEmpty.hidden = false;
        elements.frameRateStatus.textContent = "0.0 FPS";
        return;
      }
      if (!response.ok) {
        throw new Error(await readProblem(response));
      }
      const frame = JSON.parse(response.headers.get("X-Frame-Metadata"));
      const generation = state.generation;
      const blob = await response.blob();
      nextObjectUrl = URL.createObjectURL(blob);
      const decodedImage = new Image();
      decodedImage.src = nextObjectUrl;
      await decodedImage.decode();
      if (generation !== state.generation) return;
      if (document.hidden || state.pointerStart?.mode === "swipe") {
        return;
      }
      const previousObjectUrl = state.objectUrl;

      state.frame = frame;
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
      elements.frameStatus.textContent = `#${frame.frameId}`;
      elements.frameSizeStatus.textContent = formatBytes(frame.image.bytes);
      const now = performance.now();
      elements.frameLatencyStatus.textContent = `${Math.round(now - startedAt)} ms`;
      state.displayedFrameTimes.push(now);
      updateFrameRate(now);
      if (previousObjectUrl) {
        URL.revokeObjectURL(previousObjectUrl);
      }
      setError();
    } catch (error) {
      if (error.code === "service_restarted") return;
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
    if (document.hidden) {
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
    if (!state.frame || elements.screenImage.hidden) {
      return null;
    }
    const bounds = elements.screenImage.getBoundingClientRect();
    const imageRatio = state.frame.image.width / state.frame.image.height;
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
    return {left, top, width, height};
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
    return {x: Math.max(0, Math.min(1, x)), y: Math.max(0, Math.min(1, y))};
  }

  function showTouchMarker(point, keepVisible = false) {
    const rect = imageContentRect();
    const shellRect = elements.screenShell.getBoundingClientRect();
    if (!rect) {
      return;
    }
    elements.touchMarker.style.left =
      `${rect.left - shellRect.left + point.x * rect.width}px`;
    elements.touchMarker.style.top =
      `${rect.top - shellRect.top + point.y * rect.height}px`;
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
    const continuous = state.swipeMode === "drag";
    elements.swipeMode.value = state.swipeMode;
    elements.swipeMode.disabled = Boolean(drag) || !state.gestureAvailable;
    elements.swipeMode.querySelector('[value="drag"]').disabled = !state.dragAvailable;
    elements.releaseDrag.hidden = !continuous;
    elements.releaseDrag.disabled = !drag || (drag.wantEnd && !drag.releaseFailed);
    elements.dragStatus.hidden = !continuous;
    elements.dragStatus.textContent = !drag ? "未开始"
      : drag.releaseFailed ? "松开未确认"
        : drag.wantEnd ? "正在松开"
          : !drag.started ? "正在按下"
            : drag.busy ? "移动中" : "按住中";
    elements.swipeHelp.textContent = !state.gestureAvailable
      ? "当前设备无法使用触摸手势，请检查设备能力与授权；电视请使用控件和方向导航。"
      : !continuous
      ? "拖动后松开鼠标，设备执行整段滑动；轻点可点击。"
      : !state.dragAvailable
        ? "持续拖动不可用，请检查无障碍权限或更新手机远控。"
        : `按住鼠标或手指移动，触屏最多支持 ${state.maxTouchPoints} 指同时操作；抬起一指不影响其余手指。${state.maxTouchStarts === null ? "" : `一次连续操作最多累计按下 ${state.maxTouchStarts} 次，全部松开后重置。`}按 Esc 或“松开”结束全部触点，30 秒未操作会自动松开。`;
    document.querySelectorAll("[data-global-action]").forEach((button) => {
      button.disabled = Boolean(drag) || state.unlockBusy;
    });
    renderUnlockControls();
  }

  function renderUnlockControls() {
    elements.unlockPhone.hidden = state.isTv;
    elements.unlockStatus.hidden = state.isTv;
    elements.unlockPhone.disabled = !state.unlockAvailable || state.unlockBusy || Boolean(state.drag);
    elements.unlockPhone.textContent = state.unlockBusy ? "正在唤醒…" : "一键唤醒";
    elements.unlockPhone.setAttribute("aria-busy", String(state.unlockBusy));
    elements.unlockPhone.title = state.unlockAvailable
      ? "唤醒、解锁并回到主屏幕"
      : "当前设备不支持一键唤醒，请检查无障碍连接或更新手机远控";
  }

  async function unlockPhone() {
    if (!state.unlockAvailable || state.unlockBusy || state.drag || state.pointerStart) return;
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
      elements.unlockStatus.textContent = "已唤醒并进入主屏幕";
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
      button.disabled = !state.focusAvailable || state.tvActionBusy;
    });
    const node = selectedTvNode();
    elements.tvNode.disabled = !state.uiReady || state.tvActionBusy;
    document.querySelectorAll("[data-node-action]").forEach((button) => {
      const operation = button.dataset.nodeAction;
      const supported = operation === "FOCUS" ? node?.focusable
        : operation === "CLICK" ? node?.clickable : node?.scrollable;
      button.disabled = !state.uiReady || state.tvActionBusy || !node?.enabled || !supported;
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
    if (state.tvActionBusy || !state.uiReady) return;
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

  function clearDrag(drag, notice = "") {
    if (state.drag !== drag) {
      return;
    }
    clearLocalPointer();
    state.drag = null;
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

  function queueDragSnapshot(drag, boundary = false) {
    const pointers = [...drag.localPointers].map(([id, point]) => ({id, point: {...point}}));
    if (!pointers.length) return;
    const last = drag.pending.at(-1);
    // Coalesce movement, but never discard a press/release between responses.
    if (last && !last.boundary && !boundary) last.pointers = pointers;
    else drag.pending.push({pointers, boundary});
    void pumpDrag(drag);
  }

  async function postDrag(drag, phase, pointers = null) {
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
      Object.assign(body, {frameId: frame.frameId, space: "normalized"});
      if (drag.multiTouch) body.pointers = pointers;
      else body.point = pointers[0].point;
      if (phase === "move") body.durationMs = DRAG_DURATION_MS;
    }
    const response = await apiFetch("/api/v1/actions/drag", {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify(body),
      keepalive: phase === "end",
    });
    const result = await response.json();
    if (!response.ok) {
      const error = new Error(result.detail || `HTTP ${response.status}`);
      error.code = result.code;
      error.drag = result.drag;
      throw error;
    }
    scheduleNextFramePoll(0);
    if (!pointers) return [];
    return drag.multiTouch ? result.drag.pointers : [{id: pointers[0].id, point: result.drag.point}];
  }

  async function endRemoteDrag(drag) {
    try {
      await postDrag(drag, "end");
    } catch (error) {
      if (error.code !== "drag_not_active") throw error;
    }
    clearDrag(drag);
  }

  async function pumpDrag(drag) {
    if (state.drag !== drag || drag.busy || drag.releaseFailed || drag.exitRelease) {
      return;
    }
    drag.busy = true;
    renderDragControls();
    try {
      if (!drag.started) {
        drag.pointers = await postDrag(drag, "start", drag.startPointers);
        drag.started = true;
      } else {
        const next = drag.skipPendingMove ? null : drag.pending.shift();
        if (next) {
          if (!sameDragPointers(drag, drag.pointers, next.pointers)) {
            drag.pointers = await postDrag(drag, "move", next.pointers);
          }
        } else if (drag.wantEnd) {
          await endRemoteDrag(drag);
        }
      }
      if (state.drag === drag) setError("", "action");
    } catch (error) {
      if (state.drag !== drag || error.code === "service_restarted") return;
      if (error.code === "touch_limit_reached" && error.drag?.pointers) {
        drag.pointers = error.drag.pointers;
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
      drag.busy = false;
      if (state.drag === drag) {
        renderDragControls();
        if (!drag.releaseFailed && !drag.exitRelease &&
            (drag.wantEnd || drag.pending.length)) {
          void pumpDrag(drag);
        }
      } else if (drag.exitRelease && drag.instanceId === state.instanceId) {
        // A start response may arrive after the page-exit release request.
        // Release again after that late start, without ever starting a new session.
        void endRemoteDrag(drag).catch(() => {});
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
        clearDrag(drag, drag.wantEnd ? "" : "拖动已结束，空闲 30 秒或屏幕变化会自动松开");
      }
    } catch (error) {
      setError(error.message, "status");
    }
  }

  function releaseDragOnExit() {
    const drag = state.drag;
    if (!drag || drag.exitRelease) return;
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
    if (!state.gestureAvailable || state.unlockBusy || event.button !== 0 ||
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
      frameId: state.frame.frameId,
      rect: imageContentRect(),
      mode: state.swipeMode,
    };
    showTouchMarker(point, true);
    setError("", "action");
    if (state.swipeMode === "drag") {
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
      };
      state.drag = drag;
      void pumpDrag(drag);
    } else state.pointerStart = start;
  });

  elements.screenShell.addEventListener("pointermove", (event) => {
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
    const drag = state.drag;
    if (drag?.localPointers.has(event.pointerId)) {
      event.preventDefault();
      const end = normalizedPoint(event, true, drag.rect);
      drag.localPointers.set(event.pointerId, end);
      queueDragSnapshot(drag);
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
          frameId: start.frameId,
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
          frameId: start.frameId,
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
    state.displayedFrameTimes = [];
    if (!document.hidden) {
      pollStatus();
      scheduleNextFramePoll(0);
    } else {
      releaseDragOnExit();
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
    if (event.key === "Escape" && state.drag) {
      event.preventDefault();
      requestDragEnd(true);
    }
    const direction = {ArrowUp: "UP", ArrowDown: "DOWN", ArrowLeft: "LEFT", ArrowRight: "RIGHT", Enter: "CENTER"}[event.key];
    if (state.isTv && state.focusAvailable && direction &&
        !event.target.closest("input, select, textarea, button, [contenteditable]")) {
      event.preventDefault();
      if (!event.repeat) void tvAction("/api/v1/actions/focus", {direction});
    }
  });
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
  window.addEventListener("pagehide", releaseDragOnExit);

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
    stopFrameTimer();
    window.clearTimeout(state.configTimer);
    window.clearTimeout(state.touchMarkerTimer);
    if (state.objectUrl) {
      URL.revokeObjectURL(state.objectUrl);
    }
  });

  async function startPolling() {
    await pollStatus(false);
    state.pendingConfig = {frameIntervalMs: state.frameIntervalMs, ...state.pendingConfig};
    state.updatingConfig = true;
    await flushCaptureConfig();
    await pollFrame();
    scheduleNextFramePoll();
    window.setInterval(pollStatus, 2000);
  }

  renderDragControls();
  startPolling();
})();
