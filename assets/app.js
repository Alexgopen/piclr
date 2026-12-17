(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const MAX_COMPRESSED = 32 * 1024 * 1024;
  const MAX_DECODED_IMAGE = 96 * 1024 * 1024;
  let maxCacheBytes = 256 * 1024 * 1024;
  let lookahead = 8;
  const LOOKBEHIND = 2;
  const WORKERS = 2;

  let state = null;
  let serial = Promise.resolve();
  let queue = [];
  let running = 0;
  let wanted = new Set();
  let pending = new Map();
  let cache = new Map();
  let failures = new Map();
  let currentObjectUrl = "";
  let currentId = "";
  let lastRenderedId = "";
  let dimensions = "";
  let resumeSelectedId = "";
  let swipeBusy = false;
  let pointerStart = null;
  let pendingSourcePath = "";
  let statusTimer = 0;
  let lastStateStatus = "";
  let pollTimer = 0;

  async function api(path, method = "GET", body) {
    const options = { method, credentials: "same-origin", headers: {} };
    if (body !== undefined) {
      options.headers["Content-Type"] = "application/json";
      options.body = JSON.stringify(body);
    }
    const response = await fetch(path, options);
    const result = await response.json().catch(() => ({}));
    if (!response.ok || result.ok === false) {
      const error = new Error(result.error || result.outcome?.error || (result.errors || []).join(" ") || `Request failed (${response.status})`);
      error.payload = result;
      throw error;
    }
    return result;
  }

  function enqueue(path, method = "POST", body) {
    serial = serial.then(() => api(path, method, body)).then(() => refresh()).catch((error) => {
      setStatus(error.message);
      return refresh();
    });
    return serial;
  }

  async function refresh() {
    try {
      state = await api("/api/state");
      render();
    } catch (error) {
      setStatus(error.message);
    }
  }

  function formatBytes(bytes) {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
    return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
  }

  function setStatus(message, duration = 5000) {
    if (statusTimer) window.clearTimeout(statusTimer);
    $("status").textContent = message;
    $("status").hidden = !message;
    if (message && duration > 0) {
      statusTimer = window.setTimeout(() => { $("status").hidden = true; }, duration);
    }
  }

  function invalidateImageCache() {
    for (const controller of pending.values()) controller.abort();
    pending.clear();
    queue = [];
    wanted.clear();
    for (const item of cache.values()) URL.revokeObjectURL(item.url);
    cache.clear();
    failures.clear();
    currentObjectUrl = "";
    currentId = "";
    dimensions = "";
  }

  function render() {
    if (!state) return;
    $("source-value").textContent = state.source ? leafName(state.source) : "Choose image folder";
    $("source-value").title = state.source || "Choose a folder of images";
    $("target-value").textContent = state.target ? leafName(state.target) : "Choose save location";
    $("target-value").title = state.target || "Choose where the new folder should go";
    $("position").textContent = state.current
      ? `${state.index} of ${state.total} photos`
      : state.applying ? "Saving your photos…" : state.finished ? "All caught up" : state.total ? "All photos reviewed" : "Choose a source folder to begin";
    renderRecovery();
    $("save-button").disabled = state.applying || state.apply_preparing || swipeBusy || state.finished;
    $("save-button").textContent = state.applying ? "Saving…" : "Save";
    $("browse-source").disabled = state.applying || state.apply_preparing;
    const targetLocked = state.destination_ready;
    $("browse-target").disabled = state.applying || state.apply_preparing || targetLocked;
    $("apply-indicator").hidden = !state.applying;
    if (state.applying) $("apply-indicator").textContent = `Saving ${state.apply_total} photos in the background…`;
    updateCurrentImage();
    updatePreloads();
    const currentFailure = state.current && failures.get(state.current.id);
    if (currentFailure) setStatus(`Couldn’t open ${leafName(state.current.path)}: ${currentFailure}`, 9000);
    else if (state.status && state.status !== lastStateStatus && !state.applying) {
      lastStateStatus = state.status;
      setStatus(state.status);
    }
    if (pollTimer) window.clearTimeout(pollTimer);
    if (state.applying) pollTimer = window.setTimeout(refresh, 450);
  }

  function leafName(path) {
    const normalized = String(path).replace(/[\\/]+$/, "");
    return normalized.split(/[\\/]/).pop() || normalized;
  }

  function renderRecovery() {
    const recovery = state.recovery || [];
    if (recovery.length) {
      const item = recovery[0];
      resumeSelectedId = item.id;
    } else resumeSelectedId = "";
  }

  function updateCurrentImage() {
    const image = state.current;
    const element = $("current-image");
    const empty = $("empty");
    const loading = $("loading");
    const heart = $("like-current");
    const meta = $("image-meta");
    if (!image) {
      lastRenderedId = "";
      $("image-card").classList.remove("swipe-left", "swipe-right", "image-arrive");
      element.hidden = true;
      loading.hidden = true;
      meta.hidden = true;
      heart.hidden = true;
      empty.hidden = false;
      const headline = empty.querySelector("strong");
      const detail = empty.querySelector("span:last-child");
      if (headline && detail) {
        headline.textContent = state.applying ? "Your photos are being saved." : state.finished ? "That’s everything." : state.total ? "All photos reviewed." : "One image at a time.";
        detail.textContent = state.applying
          ? "You can keep sorting while this batch finishes."
          : state.finished ? "Choose a source folder to start another sort." : state.total ? "Choose a source folder to start another sort." : "Choose a source folder and PICLR will bring them here.";
      }
      return;
    }
    markImageArrival(image.id);
    if (currentId !== image.id) dimensions = "";
    const failure = failures.get(image.id);
    $("filename").textContent = leafName(image.path);
    $("filename").title = image.path;
    $("image-details").textContent = `${formatBytes(image.size)}${dimensions ? ` · ${dimensions}` : ""}`;
    meta.hidden = false;
    heart.hidden = false;
    heart.setAttribute("aria-pressed", String(Boolean(image.liked)));
    heart.setAttribute("aria-label", image.liked ? "Remove this image from liked" : "Mark this image as liked");
    heart.title = image.liked ? "Remove like" : "Save this image in the liked folder";
    if (failure) {
      element.hidden = true;
      loading.hidden = true;
      empty.hidden = false;
      const headline = empty.querySelector("strong");
      const detail = empty.querySelector("span:last-child");
      if (headline) headline.textContent = "This photo couldn’t be opened.";
      if (detail) detail.textContent = "Use the down arrow to skip it, or choose another folder.";
      currentId = image.id;
      currentObjectUrl = "";
      dimensions = "";
      $("image-details").textContent = formatBytes(image.size);
      heart.disabled = true;
      return;
    }
    empty.hidden = true;
    const cached = cache.get(image.id);
    if (cached) {
      cached.lastUsed = Date.now();
      if (currentId !== image.id || currentObjectUrl !== cached.url) {
        element.src = cached.url;
        element.hidden = false;
        currentId = image.id;
        currentObjectUrl = cached.url;
        dimensions = `${cached.width} × ${cached.height}`;
        $("image-details").textContent = `${formatBytes(image.size)} · ${dimensions}`;
      }
      loading.hidden = true;
    } else {
      element.hidden = true;
      loading.hidden = false;
      if (currentId !== image.id) {
        currentId = image.id;
        currentObjectUrl = "";
        dimensions = "";
      }
    }
    const ready = Boolean(cached && image.sha256_ready);
    heart.disabled = !ready || state.apply_preparing || state.finished || swipeBusy;
  }

  function markImageArrival(id) {
    if (lastRenderedId === id) return;
    lastRenderedId = id;
    const card = $("image-card");
    card.classList.remove("swipe-left", "swipe-right", "image-arrive");
    void card.offsetWidth;
    card.classList.add("image-arrive");
    window.setTimeout(() => card.classList.remove("image-arrive"), 240);
  }

  function updatePreloads() {
    if (!state || state.images.length === 0) {
      wanted.clear();
      for (const controller of pending.values()) controller.abort();
      pending.clear();
      queue = [];
      for (const item of cache.values()) URL.revokeObjectURL(item.url);
      cache.clear();
      failures.clear();
      currentObjectUrl = "";
      currentId = "";
      dimensions = "";
      return;
    }
    const available = new Set(state.images.map((image) => image.id));
    for (const [id, item] of cache) {
      if (!available.has(id)) {
        URL.revokeObjectURL(item.url);
        cache.delete(id);
      }
    }
    for (const id of failures.keys()) if (!available.has(id)) failures.delete(id);
    const center = state.index - 1;
    const ids = [];
    for (let offset = 0; offset <= lookahead; offset++) {
      const image = state.images[center + offset];
      if (image) ids.push(image.id);
    }
    for (let offset = 1; offset <= LOOKBEHIND; offset++) {
      const image = state.images[center - offset];
      if (image) ids.push(image.id);
    }
    wanted = new Set(ids);
    for (const [id, controller] of pending) {
      if (!wanted.has(id)) controller.abort();
    }
    queue = ids.filter((id) => !cache.has(id) && !pending.has(id) && !failures.has(id));
    pumpQueue();
    evictCache(state.current?.id || "");
  }

  function pumpQueue() {
    while (running < WORKERS && queue.length) {
      const id = queue.shift();
      if (!wanted.has(id) || cache.has(id) || pending.has(id) || failures.has(id)) continue;
      const controller = new AbortController();
      pending.set(id, controller);
      running++;
      loadAsset(id, controller.signal).then((asset) => {
        if (!asset) return;
        if (!wanted.has(id)) {
          URL.revokeObjectURL(asset.url);
          return;
        }
        asset.lastUsed = Date.now();
        asset.position = state?.images.findIndex((image) => image.id === id) ?? 0;
        cache.set(id, asset);
        evictCache(state?.current?.id || "");
        if (state?.current?.id === id) {
          render();
          if (!state.current.sha256_ready) refresh();
        }
      }).catch((error) => {
        if (error.name !== "AbortError") {
          failures.set(id, error.message || "image loading failed");
          if (state?.current?.id === id) {
            setStatus(`Could not load ${state.current.path}: ${error.message}`);
            render();
          }
        }
      }).finally(() => {
        if (pending.get(id) === controller) pending.delete(id);
        running--;
        if (wanted.has(id) && !cache.has(id) && !failures.has(id) && !queue.includes(id)) {
          if (state?.current?.id === id) queue.unshift(id);
          else queue.push(id);
        }
        pumpQueue();
      });
    }
  }

  async function loadAsset(id, signal) {
    const response = await fetch(`/image/${encodeURIComponent(id)}`, { credentials: "same-origin", signal });
    if (!response.ok) throw new Error(`image request returned ${response.status}`);
    const blob = await response.blob();
    if (blob.size > MAX_COMPRESSED) throw new Error("image is larger than 32 MiB");
    const url = URL.createObjectURL(blob);
    const image = new Image();
    image.decoding = "async";
    image.src = url;
    try {
      await image.decode();
    } catch (error) {
      URL.revokeObjectURL(url);
      throw error;
    }
    const decodedBytes = image.naturalWidth * image.naturalHeight * 4;
    if (!image.naturalWidth || !image.naturalHeight || decodedBytes > MAX_DECODED_IMAGE) {
      URL.revokeObjectURL(url);
      throw new Error("decoded image exceeds the 96 MiB display limit");
    }
    return { url, blobBytes: blob.size, decodedBytes, width: image.naturalWidth, height: image.naturalHeight, lastUsed: 0 };
  }

  function evictCache(protectedId) {
    const totalBytes = () => Array.from(cache.values()).reduce((total, item) => total + item.blobBytes + item.decodedBytes, 0);
    while (totalBytes() > maxCacheBytes && cache.size > 1) {
      const center = (state?.index || 1) - 1;
      const candidates = Array.from(cache.entries())
        .filter(([id]) => id !== protectedId)
        .sort((left, right) => {
          const leftIndex = left[1].position ?? 0;
          const rightIndex = right[1].position ?? 0;
          return Math.abs(rightIndex - center) - Math.abs(leftIndex - center) || left[1].lastUsed - right[1].lastUsed;
        });
      const candidate = candidates[0];
      if (!candidate) break;
      URL.revokeObjectURL(candidate[1].url);
      cache.delete(candidate[0]);
    }
  }

  async function loadSource(path) {
    if (!path || path === state?.source) return;
    if (state?.pending_staged > 0 || state?.can_undo || state?.can_redo || state?.destination_ready) {
      pendingSourcePath = path;
      const message = state.pending_staged > 0
        ? "Your unsaved choices will be cleared. Your photos will stay where they are."
        : "Your saved photos will stay in their target folder. This will start a new sorting session.";
      $("source-change-dialog").querySelector("p").textContent = message;
      $("source-change-dialog").showModal();
      return;
    }
    await applySource(path);
  }

  async function applySource(path) {
    await serial;
    invalidateImageCache();
    try {
      await api("/api/source", "POST", { path });
      lastStateStatus = "";
      await refresh();
    } catch (error) {
      setStatus(error.message, 9000);
    }
  }

  async function selectSourceDialog() {
    const invoke = window.__TAURI__?.core?.invoke;
    if (typeof invoke !== "function") {
      setStatus("Folder picking is available in the desktop app.");
      return;
    }
    try {
      const path = await invoke("pick_directory");
      if (path) await loadSource(path);
    } catch (error) {
      setStatus(`Couldn’t open the folder picker: ${error.message || error}`, 9000);
    }
  }

  async function selectTargetDialog() {
    const invoke = window.__TAURI__?.core?.invoke;
    if (typeof invoke !== "function") {
      setStatus("Save location picking is available in the desktop app.");
      return;
    }
    try {
      const path = await invoke("pick_target");
      if (path) await setTarget(path);
    } catch (error) {
      setStatus(`Couldn’t choose that save location: ${error.message || error}`, 9000);
    }
  }

  async function setTarget(path) {
    if (!path || path === state?.target) return;
    await serial;
    try {
      await api("/api/target", "POST", { path });
      lastStateStatus = "";
      await refresh();
    } catch (error) {
      setStatus(error.message, 9000);
    }
  }

  async function reviewApply() {
    resumeSelectedId = "";
    await serial;
    try {
      const result = await api("/api/preflight", "POST", {});
      showApplyDialog(result.summary, []);
    } catch (error) {
      showApplyDialog(error.payload?.summary || null, error.payload?.errors || [error.message]);
    }
  }

  function renderStagedList() {
    if (!$("staged-review").open || !state) return;
    const list = $("staged-list");
    list.replaceChildren();
    for (const item of state.staged) {
      const row = document.createElement("li");
      row.dataset.side = item.side;
      row.dataset.liked = String(item.liked);
      row.textContent = `${item.path}${item.in_flight ? " · Saving…" : ""}`;
      list.append(row);
    }
    if (!state.staged.length) {
      const row = document.createElement("li");
      row.textContent = "No unsaved choices.";
      list.append(row);
    }
  }

  function showApplyDialog(summary, errors) {
    const lines = [];
    if (summary) {
      if (resumeSelectedId) {
        lines.push(`Continue saving to ${summary.target}.`);
      } else {
        const count = summary.left + summary.right;
        lines.push(`Save ${count} ${count === 1 ? "photo" : "photos"} to ${summary.target}.`);
        lines.push(`${summary.left} left · ${summary.right} right${summary.liked ? ` · ${summary.liked} liked` : ""}.`);
        lines.push(`${summary.unclassified} unclassified ${summary.unclassified === 1 ? "photo stays" : "photos stay"} where they are.`);
      }
      lines.push("The save runs in the background. You can keep sorting.");
    }
    $("apply-summary").textContent = lines.join("\n");
    const list = $("apply-errors");
    list.replaceChildren();
    for (const error of errors) {
      const item = document.createElement("li");
      item.textContent = error;
      list.append(item);
    }
    $("apply-title").textContent = resumeSelectedId ? "Continue the interrupted save?" : "Save these photos?";
    $("confirm-apply").disabled = !summary || errors.length > 0;
    $("confirm-apply").textContent = resumeSelectedId ? "Continue save" : "Save photos";
    renderStagedList();
    $("apply-dialog").showModal();
  }

  async function confirmApply() {
    $("confirm-apply").disabled = true;
    $("cancel-apply").disabled = true;
    try {
      if (resumeSelectedId) {
        await api(`/api/recovery/${encodeURIComponent(resumeSelectedId)}/resume`, "POST", {});
      } else {
        await api("/api/apply", "POST", {});
      }
      $("apply-dialog").close();
      await refresh();
    } catch (error) {
      $("apply-dialog").close();
      setStatus(error.message, 9000);
      await refresh();
    } finally {
      $("cancel-apply").disabled = false;
    }
  }

  function reviewRecovery() {
    const item = (state?.recovery || []).find((candidate) => candidate.id === resumeSelectedId);
    if (!item) return;
    showApplyDialog({ target: item.target }, []);
  }

  function inspectCurrentImage() {
    const image = state?.current;
    const cached = image && cache.get(image.id);
    if (!cached) return;
    $("full-size-image").src = cached.url;
    $("full-size-image").alt = `Full-size ${image.path}`;
    $("image-dialog").showModal();
  }

  function classifyWithSwipe(side) {
    const image = state?.current;
    if (!image || !image.sha256_ready || !cache.has(image.id) || state.apply_preparing || state.finished || swipeBusy) return;
    swipeBusy = true;
    $("save-button").disabled = true;
    $("like-current").disabled = true;
    const card = $("image-card");
    const stamp = $("swipe-stamp");
    stamp.dataset.side = side;
    stamp.textContent = side === "left" ? "LEFT" : "RIGHT";
    card.classList.remove("swipe-left", "swipe-right", "image-arrive");
    void card.offsetWidth;
    card.classList.add(`swipe-${side}`);
    window.setTimeout(() => {
      card.classList.remove(`swipe-${side}`);
      swipeBusy = false;
      enqueue("/api/classify", "POST", { side });
    }, 380);
  }

  function toggleLike() {
    const image = state?.current;
    if (!image || !image.sha256_ready || !cache.has(image.id) || state.apply_preparing || state.finished || swipeBusy) return;
    image.liked = !image.liked;
    updateCurrentImage();
    enqueue("/api/like", "POST", { liked: image.liked });
  }

  $("browse-source").addEventListener("click", selectSourceDialog);
  $("browse-target").addEventListener("click", selectTargetDialog);
  $("save-button").addEventListener("click", () => {
    if (state?.pending_staged > 0) reviewApply();
    else if (resumeSelectedId) reviewRecovery();
    else if (!state?.source) setStatus("Choose a Source folder first.");
    else if (!state?.target) setStatus("Choose a Target location for your new folder.");
    else setStatus("Swipe at least one photo left or right before saving.");
  });
  $("like-current").addEventListener("click", toggleLike);
  $("cancel-apply").addEventListener("click", () => $("apply-dialog").close());
  $("confirm-apply").addEventListener("click", confirmApply);
  $("staged-review").addEventListener("toggle", renderStagedList);
  $("cancel-source-change").addEventListener("click", () => {
    pendingSourcePath = "";
    $("source-change-dialog").close();
  });
  $("confirm-source-change").addEventListener("click", async () => {
    const path = pendingSourcePath;
    pendingSourcePath = "";
    $("source-change-dialog").close();
    if (path) await applySource(path);
  });
  $("image-card").addEventListener("dblclick", (event) => {
    if (!event.target.closest("button")) inspectCurrentImage();
  });
  $("close-image-dialog").addEventListener("click", () => $("image-dialog").close());

  $("image-card").addEventListener("pointerdown", (event) => {
    if (event.button !== 0 || event.target.closest("button") || !state?.current || swipeBusy) return;
    pointerStart = { x: event.clientX, y: event.clientY, pointerId: event.pointerId };
    event.currentTarget.setPointerCapture(event.pointerId);
  });
  $("image-card").addEventListener("pointerup", (event) => {
    if (!pointerStart || pointerStart.pointerId !== event.pointerId) return;
    const dx = event.clientX - pointerStart.x;
    const dy = event.clientY - pointerStart.y;
    pointerStart = null;
    if (Math.abs(dx) >= 70 && Math.abs(dx) > Math.abs(dy) * 1.25) {
      event.preventDefault();
      classifyWithSwipe(dx < 0 ? "left" : "right");
    }
  });
  $("image-card").addEventListener("pointercancel", () => { pointerStart = null; });

  document.addEventListener("keydown", (event) => {
    const target = event.target;
    const editing = target instanceof HTMLInputElement || target instanceof HTMLTextAreaElement || target?.isContentEditable;
    if (editing || $("apply-dialog").open || $("source-change-dialog").open || $("image-dialog").open) return;
    if (event.ctrlKey && event.key.toLowerCase() === "z") {
      event.preventDefault();
      enqueue(event.shiftKey ? "/api/redo" : "/api/undo");
      return;
    }
    if (event.ctrlKey || event.altKey || event.metaKey) return;
    if (event.key === "ArrowLeft") {
      event.preventDefault();
      classifyWithSwipe("left");
    } else if (event.key === "ArrowRight") {
      event.preventDefault();
      classifyWithSwipe("right");
    } else if (event.key === "ArrowUp") {
      event.preventDefault();
      if (!swipeBusy) enqueue("/api/navigate", "POST", { direction: "previous" });
    } else if (event.key === "ArrowDown") {
      event.preventDefault();
      if (!swipeBusy) enqueue("/api/navigate", "POST", { direction: "next" });
    }
  });

  window.addEventListener("beforeunload", invalidateImageCache);
  refresh();
})();
