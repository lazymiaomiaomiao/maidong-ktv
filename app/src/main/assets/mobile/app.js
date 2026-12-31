const $ = (selector) => document.querySelector(selector);
const $$ = (selector) => document.querySelectorAll(selector);
const uiState = {
  page: 1, query: "", searchMode: "song", busy: false,
  singerId: "", singerLoading: false, singerLoaded: false,
  hotPage: 1, hotPageSize: 10, hotBusy: false,
  visible: true, connected: false, eqEnabled: false,
  equalizer: null, searchAbort: null, searchKey: "",
  suggestAbort: null, suggestTimer: 0,
  queueSig: "", queueRefreshing: false
};

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, (char) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;", "'": "&#39;"
  }[char]));
}

function setConnected(connected) {
  uiState.connected = connected;
  $("#offline").classList.toggle("hidden", connected);
  $("#connection").innerHTML = connected
    ? "<span></span>已连接麦动 KTV"
    : "<span></span>正在连接麦动 KTV…";
}

async function api(path, options = {}) {
  const response = await fetch(path, {
    cache: "no-store",
    headers: { "Content-Type": "application/json" },
    ...options
  });
  const data = await response.json();
  if (!response.ok || data.ok === false) throw new Error(data.error || "操作失败");
  setConnected(true);
  return data;
}

function toast(text) {
  const element = $("#toast");
  element.textContent = text;
  element.classList.add("show");
  window.setTimeout(() => element.classList.remove("show"), 1600);
}

function songRow(song, queue = false, current = false, index = 0, ranking = false, queueLen = 0, firstWaitingIndex = 1) {
  const number = current ? "♪" : String(index + 1).padStart(2, "0");
  let actions = "";
  if (queue && !current) {
    const atTop = index <= firstWaitingIndex;
    const atBottom = index >= queueLen - 1;
    actions = `<div class="queue-ops">
      <button type="button" class="move-up" ${atTop ? "disabled" : ""}>上移</button>
      <button type="button" class="move-down" ${atBottom ? "disabled" : ""}>下移</button>
      <button type="button" class="top" ${atTop ? "disabled" : ""}>置顶</button>
      <button type="button" class="delete">删除</button>
    </div>`;
  } else if (!queue) {
    actions = '<button class="order">点歌</button>';
  }
  const lyricHtml = !queue && song.lyricSnippet
    ? `<div class="lyric-hit">“${escapeHtml(song.lyricSnippet)}”</div>`
    : "";
  return `<div class="song${queue && !current ? " queue-song" : ""}${ranking && index < 3 ? " podium" : ""}" data-id="${escapeHtml(song.id)}">
    <div class="song-main">
      <div class="song-index">${number}</div>
      <div class="info">${current ? '<span class="playing">正在播放</span>' : ""}<b>${escapeHtml(song.title)}</b><p>${escapeHtml(song.singer)}${song.language ? " · " + escapeHtml(song.language) : ""}</p>${lyricHtml}</div>
      ${!queue ? actions : ""}
    </div>
    ${queue && !current ? actions : ""}
  </div>`;
}

function openPage(name) {
  $$("nav button,.page").forEach((element) => element.classList.remove("active"));
  $(`nav button[data-page="${name}"]`)?.classList.add("active");
  $("#" + name)?.classList.add("active");
  if (name === "queue") loadQueue();
  if (name === "search" && !$("#hotList").children.length) loadHot(1);
  if (name === "search") updateSingerRecommend();
}

async function refresh() {
  try {
    const data = await api("/api/v1/state");
    const current = data.current || {};
    const count = data.queueSize || 0;
    $("#nowTitle").textContent = current.title || "暂无歌曲";
    $("#nowSinger").textContent = current.singer || "请先点一首喜欢的歌";
    $("#queueBadge b").textContent = count;
    $("#navCount").textContent = count;
    $("#navCount").classList.toggle("hidden", count === 0);
    $("#playButton span:last-child").textContent = data.playing ? "暂停" : "继续";
    $("#playButton").dataset.action = data.playing ? "pause" : "resume";
    $("#playButton .control-icon").textContent = data.playing ? "Ⅱ" : "▶";
    $("#musicVolume").value = data.musicVolume ?? 85;
    $("#micVolume").value = data.micVolume ?? 70;
    $("#musicValue").textContent = data.musicVolume ?? 85;
    // 麦克风音量由功放/混音器硬件调节(滑杆已禁用), 仅保留显示值。
    const micHw = $("#micValue");
    if (micHw) micHw.textContent = data.micVolume ?? 70;
    $("#original").classList.toggle("active", data.vocalMode === "original");
    $("#accompany").classList.toggle("active", data.vocalMode !== "original");
    $("#nextSong").textContent = data.next?.title || "队列为空";
    // 若正在浏览「已点」页且队列状态发生变化（切歌/他人点歌/改序），自动静默刷新已点列表。
    const nextSig = `${count}|${current.id || ""}|${data.next?.id || ""}|${data.stateVersion ?? ""}`;
    if (uiState.queueSig && uiState.queueSig !== nextSig && $("#queue")?.classList.contains("active") && !uiState.queueRefreshing) {
      loadQueue();
    }
    uiState.queueSig = nextSig;
    // 均衡器卡片默认收起: 收起时跳过 DOM 更新(避免每秒轮询重绘), 展开时再渲染一次。
    uiState.equalizer = data.equalizer;
    if (!$("#eqBody")?.classList.contains("hidden")) renderEqualizer(data.equalizer);
  } catch (_) {
    setConnected(false);
  }
}

// ─── 均衡器（与设备端 KtvEqualizer 同步，频段由设备真实能力决定）───
function renderEqualizer(eq) {
  if (!eq) return;
  uiState.eqEnabled = !!eq.enabled;
  const state = $("#eqState");
  if (state) state.textContent = eq.enabled ? (eq.preset || "自定义") : "已关闭";
  const toggle = $("#eqToggle");
  if (toggle) {
    toggle.textContent = eq.enabled ? "关闭均衡器" : "开启均衡器";
    toggle.classList.toggle("active", !!eq.enabled);
  }
  const hint = $("#eqHint");
  if (hint) {
    hint.textContent = eq.globalMix
      ? "当前作用于全局混音（会影响本机所有声音）"
      : "均衡器作用于本机播放输出，不改动系统音量";
  }
  const bands = Array.isArray(eq.bands) ? eq.bands : [];
  const container = $("#eqBands");
  if (container && container.childElementCount !== bands.length) {
    container.innerHTML = bands.map((band, index) => `<div class="eq-band"><span>${escapeHtml(band.label)}Hz</span><b><em id="eqValue${index}">${Number(band.level).toFixed(1)}</em>dB</b><input id="eqBand${index}" type="range" min="${eq.minDb}" max="${eq.maxDb}" step="1" value="${band.level}"></div>`).join("");
    bands.forEach((band, index) => {
      const input = $("#eqBand" + index);
      if (!input) return;
      attachThumbOnlyDrag(input);
      input.addEventListener("input", () => {
        const value = $("#eqValue" + index);
        if (value) value.textContent = Number(input.value).toFixed(1);
      });
      input.addEventListener("change", () => updateEqualizer({ levels: currentEqLevels() }));
    });
  } else if (container) {
    bands.forEach((band, index) => {
      const input = $("#eqBand" + index);
      // 正在拖动的那根滑杆不要被轮询覆盖。
      if (input && document.activeElement !== input) input.value = band.level;
      const value = $("#eqValue" + index);
      if (value) value.textContent = Number(band.level).toFixed(1);
    });
  }
  const presets = Array.isArray(eq.presets) ? eq.presets : [];
  const presetBox = $("#eqPresets");
  if (presetBox && presetBox.childElementCount !== presets.length) {
    presetBox.innerHTML = presets.map((name) => `<button type="button" class="eq-preset" data-preset="${escapeHtml(name)}">${escapeHtml(name)}</button>`).join("");
    presetBox.querySelectorAll(".eq-preset").forEach((button) => {
      button.addEventListener("click", () => updateEqualizer({ preset: button.dataset.preset }));
    });
  }
  presetBox?.querySelectorAll(".eq-preset").forEach((button) => {
    button.classList.toggle("active", button.dataset.preset === eq.preset);
  });
}

function currentEqLevels() {
  return Array.from($$("#eqBands input[type=range]")).map((input) => Number(input.value));
}

/**
 * 触控优化：滑块必须按住「控件点（滑块）」才能拖动，点轨道空白处不跳变数值。
 *
 * `<input type="range">` 默认点轨道任意位置都会跳值并开始拖动；这里在指针按下时先做
 * 命中判断 —— 命中滑块才放行浏览器原生拖动，否则 preventDefault 拦掉这次手势。
 * 只有粘性标记滑块处于按下状态时才放行，手指移出轨道仍可继续拖动（由原生处理）。
 */
function attachThumbOnlyDrag(input) {
  if (!input || input.dataset.thumbOnly === "1") return;
  input.dataset.thumbOnly = "1";
  const blocked = (event) => {
    const rect = input.getBoundingClientRect();
    const point = event.touches && event.touches.length ? event.touches[0] : event;
    const x = point.clientX;
    const y = point.clientY;
    // 粗略还原轨道几何：控件左右各留半个滑块宽度。
    const thumb = 32;
    const trackLeft = rect.left + thumb / 2;
    const trackRight = rect.right - thumb / 2;
    const span = trackRight - trackLeft;
    if (span <= 0 || y < rect.top - thumb || y > rect.bottom + thumb) return true;
    const min = Number(input.min || 0);
    const max = Number(input.max || 100);
    const ratio = (Number(input.value) - min) / (max - min || 1);
    const thumbX = trackLeft + ratio * span;
    // 命中滑块（含手指触控容差）→ 放行拖动；否则拦掉，避免点轨道跳值。
    return Math.abs(x - thumbX) > Math.max(thumb, 26);
  };
  const guard = (event) => { if (blocked(event)) event.preventDefault(); };
  input.addEventListener("pointerdown", guard, { passive: false });
  input.addEventListener("touchstart", guard, { passive: false });
  input.addEventListener("mousedown", guard);
}

async function updateEqualizer(values) {
  try {
    await api("/api/v1/player/equalizer", { method: "PATCH", body: JSON.stringify(values) });
    await refresh();
  } catch (error) { toast(error.message); }
}

async function playerAction(action) {
  try {
    await api("/api/v1/player/actions", { method: "POST", body: JSON.stringify({ action }) });
    await refresh();
  } catch (error) { toast(error.message); }
}

async function updateAudio(values) {
  try {
    await api("/api/v1/player/audio", { method: "PATCH", body: JSON.stringify(values) });
    await refresh();
  } catch (error) { toast(error.message); }
}

function enterSearchFocus() {
  if (!$("#search")?.classList.contains("active")) return;
  document.body.classList.add("search-focus");
  $("#exitSearchFocus")?.classList.remove("hidden");
  window.scrollTo(0, 0);
}

function exitSearchFocus() {
  document.body.classList.remove("search-focus");
  $("#exitSearchFocus")?.classList.add("hidden");
  hideSuggest();
  $("#query")?.blur();
}

function hideSuggest() {
  const box = $("#suggestBox");
  if (box) { box.classList.add("hidden"); box.innerHTML = ""; }
  if (uiState.suggestTimer) { window.clearTimeout(uiState.suggestTimer); uiState.suggestTimer = 0; }
  if (uiState.suggestAbort) { uiState.suggestAbort.abort(); uiState.suggestAbort = null; }
}

function highlightMatch(text, keyword) {
  const raw = String(text ?? "");
  const q = String(keyword ?? "").trim();
  if (!q) return escapeHtml(raw);
  const idx = raw.toLowerCase().indexOf(q.toLowerCase());
  if (idx < 0) return escapeHtml(raw);
  return escapeHtml(raw.slice(0, idx)) +
    `<em class="hl">${escapeHtml(raw.slice(idx, idx + q.length))}</em>` +
    escapeHtml(raw.slice(idx + q.length));
}

async function fetchSuggest(keyword) {
  const q = keyword.trim();
  if (!q) { hideSuggest(); return; }
  if (uiState.suggestAbort) uiState.suggestAbort.abort();
  uiState.suggestAbort = new AbortController();
  const signal = uiState.suggestAbort.signal;
  try {
    const data = await api(`/api/v1/suggest?q=${encodeURIComponent(q)}`, { signal });
    if ($("#query").value.trim() !== q) return;
    const items = Array.isArray(data.items) ? data.items : [];
    const box = $("#suggestBox");
    if (!box) return;
    if (!items.length) { box.classList.add("hidden"); box.innerHTML = ""; return; }
    box.innerHTML = items.map((item) => {
      const badge = item.tag
        ? `<span class="s-tag ${escapeHtml(item.badgeType || "")}">${escapeHtml(item.tag)}</span>`
        : "";
      const sub = item.subtitle ? `<span class="s-sub">${escapeHtml(item.subtitle)}</span>` : "";
      return `<button type="button" class="suggest-item" data-sq="${escapeHtml(item.searchQuery || item.text)}" data-st="${escapeHtml(item.searchType || "song")}">
        <span class="s-ico">⌕</span>
        <span class="s-main"><span class="s-text">${highlightMatch(item.text, q)}</span>${badge}</span>
        ${sub}
      </button>`;
    }).join("");
    box.classList.remove("hidden");
  } catch (_) {
    // 输入中断或网络波动静默忽略，不打扰打字体验
  }
}

function setSearchMode(mode, clearInput = true) {
  uiState.singerId = "";
  uiState.searchMode = mode;
  $$('[data-search-mode]').forEach((item) => item.classList.toggle("active", item.dataset.searchMode === mode));
  $("#query").placeholder = mode === "lyric"
    ? "输入一句歌词，如：我每天都"
    : mode === "singer" ? "输入歌手名或拼音" : "输入歌名、拼音或一句歌词";
  updateSingerRecommend();
  if (clearInput) {
    $("#query").value = "";
    $("#clearQuery")?.classList.add("hidden");
    $("#results").innerHTML = "";
    $("#searchResultBlock").classList.add("hidden");
    $("#more").classList.add("hidden");
    hideSuggest();
    if (mode === "singer") {
      // 切到「歌手」先直接展示推荐歌手界面，不自动弹搜索框键盘挡住头像网格
      exitSearchFocus();
    } else {
      $("#query").focus();
    }
  }
}

function updateSingerRecommend() {
  const box = $("#singerRecommend");
  if (!box) return;
  const show = uiState.searchMode === "singer";
  box.classList.toggle("hidden", !show);
  if (show) loadRecommendedSingers();
}

async function loadRecommendedSingers() {
  if (uiState.singerLoading || uiState.singerLoaded) return;
  const grid = $("#singerGrid");
  if (!grid) return;
  uiState.singerLoading = true;
  try {
    const data = await api("/api/v1/singers?limit=12");
    const singers = data.singers || [];
    uiState.singerLoaded = true;
    grid.innerHTML = singers.map((singer) => {
      const name = escapeHtml(singer.name || "");
      const initial = escapeHtml((singer.name || "?").trim().slice(0, 1));
      const image = singer.image
        ? `<img src="${escapeHtml(singer.image)}" alt="" loading="lazy" referrerpolicy="no-referrer">`
        : "";
      return `<button type="button" class="singer-card" data-singer-id="${escapeHtml(singer.id || "")}" data-singer-name="${name}">` +
        `<span class="singer-avatar"><span class="singer-initial">${initial}</span>${image}</span>` +
        `<span class="singer-name">${name}</span><span class="singer-area">${escapeHtml(singer.area || "")}</span></button>`;
    }).join("") || '<div class="empty compact" style="grid-column:1/-1">暂无推荐歌手</div>';
    // 用 JS 事件替代内联 onerror（严格遵循 CSP script-src 'self'），加载失败平滑回退到首字头像
    grid.querySelectorAll(".singer-avatar img").forEach((img) => {
      img.addEventListener("error", () => img.remove());
    });
  } catch (_) {
    uiState.singerLoaded = false;
  } finally {
    uiState.singerLoading = false;
  }
}

async function search(reset = true) {
  exitSearchFocus();
  if (reset) {
    const nextQuery = $("#query").value.trim();
    if (!nextQuery && !uiState.singerId) {
      toast(uiState.searchMode === "lyric" ? "请输入一句歌词" : `请输入${uiState.searchMode === "singer" ? "歌手" : "歌曲"}名称`);
      $("#query").focus();
      return;
    }
    // 同一关键词+同一搜索方式且结果已渲染 → 不重复请求设备(设备端也要查 1GB 曲库)。
    const key = uiState.singerId ? `singer|${uiState.singerId}` : `${uiState.searchMode}|${nextQuery}`;
    if (key === uiState.searchKey && $("#results").childElementCount) {
      $("#searchResultBlock").scrollIntoView({ behavior: "smooth", block: "start" });
      return;
    }
    uiState.page = 1;
    uiState.query = nextQuery;
    uiState.searchKey = key;
    $("#results").innerHTML = "";
    $("#searchResultBlock").classList.remove("hidden");
    $("#resultTitle").textContent = uiState.singerId
      ? `${nextQuery} 的歌曲`
      : uiState.searchMode === "lyric"
        ? "歌词搜索结果"
        : uiState.searchMode === "singer" ? "歌手搜索结果" : "歌曲搜索结果";
    $("#resultSummary").textContent = uiState.singerId ? `正在加载“${nextQuery}”的歌曲` : `正在搜索“${uiState.query}”`;
    $("#more").classList.add("hidden");
    if (uiState.searchAbort) uiState.searchAbort.abort();
    uiState.searchAbort = new AbortController();
  }
  const signal = uiState.searchAbort ? uiState.searchAbort.signal : undefined;
  const requestedPage = uiState.page;
  uiState.busy = true;
  const singerParam = uiState.singerId ? `&singerId=${encodeURIComponent(uiState.singerId)}` : "";
  try {
    let data = await api(`/api/v1/songs?q=${encodeURIComponent(uiState.query)}&type=${uiState.searchMode}${singerParam}&page=${requestedPage}&pageSize=20`, { signal });
    // 在默认「歌曲」模式下直接输入歌词按搜索且本地歌名无命中时，自动无感转歌词反查！
    if (reset && uiState.searchMode === "song" && (!data.songs || !data.songs.length) && uiState.query.length >= 3) {
      const lyricData = await api(`/api/v1/songs?q=${encodeURIComponent(uiState.query)}&type=lyric&page=1&pageSize=20`, { signal });
      if (lyricData.songs && lyricData.songs.length) {
        data = lyricData;
        $("#resultTitle").textContent = "按歌词为你找到";
      }
    }
    const rows = (data.songs || []).map((song, index) => songRow(song, false, false, (requestedPage - 1) * 20 + index)).join("");
    if (rows) $("#results").insertAdjacentHTML("beforeend", rows);
    else if (reset) $("#results").innerHTML = '<div class="empty">没有找到相关歌曲<br><small>请更换关键词后重试</small></div>';
    $("#resultSummary").textContent = `“${uiState.query}”${data.hasMore ? "，还有更多" : ""}`;
    $("#more").classList.toggle("hidden", !data.hasMore);
    uiState.page = requestedPage + 1;
    // 预热下一页: 设备端会把它缓存下来, 用户点「更多」时基本瞬时。
    if (requestedPage === 1 && data.hasMore && uiState.searchMode !== "lyric") {
      window.setTimeout(() => {
        api(`/api/v1/songs?q=${encodeURIComponent(uiState.query)}&type=${uiState.searchMode}${singerParam}&page=2&pageSize=20`)
          .catch(() => {});
      }, 500);
    }
  } catch (error) {
    // 被下一次搜索取消属于正常情况, 不弹提示。
    if (error && error.name !== "AbortError") toast(error.message);
  } finally { uiState.busy = false; }
}

async function loadHot(page) {
  if (uiState.hotBusy || page < 1) return;
  uiState.hotBusy = true;
  $("#hotPrev").disabled = true;
  $("#hotNext").disabled = true;
  $("#hotSummary").textContent = "正在加载…";
  try {
    const data = await api(`/api/v1/hot?page=${page}&pageSize=${uiState.hotPageSize}`);
    uiState.hotPage = data.page || page;
    const songs = data.songs || [];
    $("#hotList").innerHTML = songs.map((song, index) =>
      songRow(song, false, false, (uiState.hotPage - 1) * uiState.hotPageSize + index, true)
    ).join("") || '<div class="empty compact">暂无热歌排行</div>';
    $("#hotPage").textContent = `第 ${uiState.hotPage} 页`;
    $("#hotSummary").textContent = songs.length ? `第 ${(uiState.hotPage - 1) * uiState.hotPageSize + 1}-${(uiState.hotPage - 1) * uiState.hotPageSize + songs.length} 名` : "暂无数据";
    $("#hotPrev").disabled = !data.hasPrevious;
    $("#hotNext").disabled = !data.hasMore;
    if (page > 1) $("#hot").scrollIntoView({ behavior: "smooth", block: "start" });
  } catch (error) {
    $("#hotList").innerHTML = '<div class="empty compact">热歌排行加载失败</div>';
    $("#hotSummary").textContent = "请点击翻页重试";
    $("#hotPrev").disabled = uiState.hotPage <= 1;
    $("#hotNext").disabled = false;
    toast(error.message);
  } finally { uiState.hotBusy = false; }
}

function renderQueue(queue) {
  const list = Array.isArray(queue) ? queue : [];
  $("#queueCount").textContent = `${list.length} 首`;
  const shuffleBtn = $("#shuffleQueue");
  if (shuffleBtn) shuffleBtn.disabled = list.length < 3;
  $("#queueList").innerHTML = list.map((song, index) =>
    songRow(song, true, index === 0, index, false, list.length, 1)
  ).join("") || '<div class="empty">还没有点歌<br><small>去曲库选一首喜欢的歌吧</small></div>';
}

async function loadQueue() {
  try {
    const data = await api("/api/v1/queue");
    renderQueue(data.queue || []);
    return true;
  } catch (error) {
    toast(error.message);
    return false;
  }
}

// 「已点」页下拉手势刷新（监听全屏含底部空白区，首帧拦截微信内置浏览器灰条回弹）
function setupQueuePullToRefresh() {
  const queuePage = $("#queue");
  const indicator = $("#queuePull");
  if (!queuePage || !indicator) return;
  const label = indicator.querySelector("span");
  const threshold = 52;
  const maxPull = 84;
  let startY = 0;
  let startX = 0;
  let pulling = false;
  let pullDistance = 0;

  const isAtTop = () => (window.scrollY || document.documentElement.scrollTop || document.body.scrollTop || 0) <= 2;

  const resetIndicator = () => {
    indicator.style.height = "0px";
    indicator.classList.remove("ready", "loading");
    if (label) label.textContent = "↓ 下拉刷新歌单";
  };

  document.addEventListener("touchstart", (event) => {
    if (uiState.queueRefreshing || !queuePage.classList.contains("active") || event.touches.length !== 1) return;
    if (event.target.closest("nav, button, input")) return;
    if (!isAtTop()) { pulling = false; return; }
    startY = event.touches[0].clientY;
    startX = event.touches[0].clientX;
    pullDistance = 0;
    pulling = true;
    indicator.classList.add("dragging");
  }, { passive: true });

  document.addEventListener("touchmove", (event) => {
    if (!pulling || uiState.queueRefreshing || event.touches.length !== 1) return;
    const dy = event.touches[0].clientY - startY;
    const dx = Math.abs(event.touches[0].clientX - startX);
    if (dy <= 0 || dx > dy * 1.2 || !isAtTop()) {
      pulling = false;
      indicator.classList.remove("dragging");
      resetIndicator();
      return;
    }
    // 第一时间拦截，防止微信 WebView 接管成顶部灰色回弹。
    if (event.cancelable) event.preventDefault();
    pullDistance = Math.min(maxPull, Math.round(dy * 0.55));
    indicator.style.height = `${pullDistance}px`;
    const ready = pullDistance >= threshold;
    indicator.classList.toggle("ready", ready);
    if (label) label.textContent = ready ? "↑ 松开立即刷新" : "↓ 下拉刷新歌单";
  }, { passive: false });

  const finishPull = async () => {
    if (!pulling) return;
    pulling = false;
    indicator.classList.remove("dragging");
    if (pullDistance < threshold) {
      resetIndicator();
      return;
    }
    await triggerQueueRefresh();
  };

  document.addEventListener("touchend", finishPull, { passive: true });
  document.addEventListener("touchcancel", () => {
    pulling = false;
    indicator.classList.remove("dragging");
    if (!uiState.queueRefreshing) resetIndicator();
  }, { passive: true });
}

async function triggerQueueRefresh() {
  if (uiState.queueRefreshing) return;
  const indicator = $("#queuePull");
  const label = indicator?.querySelector("span");
  const btn = $("#refreshQueue");
  uiState.queueRefreshing = true;
  if (btn) { btn.disabled = true; btn.textContent = "⟳ 刷新中…"; }
  if (indicator) {
    indicator.classList.remove("ready");
    indicator.classList.add("loading");
    indicator.style.height = "42px";
  }
  if (label) label.textContent = "⟳ 正在刷新歌单…";
  try {
    const [ok] = await Promise.all([loadQueue(), refresh()]);
    if (label) label.textContent = ok ? "✓ 已同步最新歌单" : "刷新失败，请重试";
    if (ok) toast("已刷新歌单");
  } finally {
    window.setTimeout(() => {
      uiState.queueRefreshing = false;
      if (btn) { btn.disabled = false; btn.textContent = "↻ 刷新歌单"; }
      if (indicator) {
        indicator.style.height = "0px";
        indicator.classList.remove("ready", "loading");
      }
      if (label) label.textContent = "↓ 下拉刷新歌单";
    }, 360);
  }
}

document.addEventListener("click", async (event) => {
  if (!event.target.closest(".search-wrap")) hideSuggest();
  const button = event.target.closest("button");
  if (!button) return;
  if (button.classList.contains("suggest-item")) {
    const sq = button.dataset.sq || "";
    const st = button.dataset.st || "song";
    setSearchMode(st, false);
    $("#query").value = sq;
    $("#clearQuery")?.classList.toggle("hidden", !sq);
    uiState.searchKey = "";
    search(true);
    return;
  }
  if (button.dataset.page) openPage(button.dataset.page);
  if (button.dataset.action) playerAction(button.dataset.action);
  if (button.dataset.vocal) updateAudio({ vocalMode: button.dataset.vocal });
  if (button.dataset.searchMode) {
    setSearchMode(button.dataset.searchMode, true);
  }
  const row = button.closest(".song");
  if (row && button.classList.contains("order")) {
    try {
      await api("/api/v1/queue", { method: "POST", body: JSON.stringify({ songId: row.dataset.id }) });
      button.textContent = "已点"; button.disabled = true; toast("已加入歌单"); refresh();
    } catch (error) { toast(error.message); }
  }
  if (row && button.classList.contains("move-up")) {
    try {
      const data = await api("/api/v1/queue/" + encodeURIComponent(row.dataset.id), {
        method: "PATCH",
        body: JSON.stringify({ action: "up" })
      });
      toast(data.message || "已上移");
      if (data.queue) renderQueue(data.queue); else loadQueue();
      refresh();
    } catch (error) { toast(error.message); }
  }
  if (row && button.classList.contains("move-down")) {
    try {
      const data = await api("/api/v1/queue/" + encodeURIComponent(row.dataset.id), {
        method: "PATCH",
        body: JSON.stringify({ action: "down" })
      });
      toast(data.message || "已下移");
      if (data.queue) renderQueue(data.queue); else loadQueue();
      refresh();
    } catch (error) { toast(error.message); }
  }
  if (row && button.classList.contains("top")) {
    try {
      const data = await api("/api/v1/queue/" + encodeURIComponent(row.dataset.id), {
        method: "PATCH",
        body: JSON.stringify({ action: "top" })
      });
      toast(data.message || "已置顶为下一首");
      if (data.queue) renderQueue(data.queue); else loadQueue();
      refresh();
    } catch (error) { toast(error.message); }
  }
  if (row && button.classList.contains("delete")) {
    try {
      const data = await api("/api/v1/queue/" + encodeURIComponent(row.dataset.id), { method: "DELETE" });
      toast("已从歌单移除");
      if (data.queue) renderQueue(data.queue); else loadQueue();
      refresh();
    } catch (error) { toast(error.message); }
  }
});

$("#shuffleQueue")?.addEventListener("click", async () => {
  try {
    const data = await api("/api/v1/queue/shuffle", { method: "POST", body: "{}" });
    toast(data.message || "已随机打乱");
    if (data.queue) renderQueue(data.queue); else loadQueue();
    refresh();
  } catch (error) { toast(error.message); }
});
$("#refreshQueue")?.addEventListener("click", () => triggerQueueRefresh());

$("#singerGrid")?.addEventListener("click", (event) => {
  const card = event.target.closest(".singer-card");
  if (!card) return;
  const id = card.dataset.singerId || "";
  const name = card.dataset.singerName || "";
  if (!id || !name) return;
  uiState.searchMode = "singer";
  $$('[data-search-mode]').forEach((item) => item.classList.toggle("active", item.dataset.searchMode === "singer"));
  uiState.singerId = id;
  uiState.searchKey = "";
  $("#query").value = name;
  $("#clearQuery")?.classList.remove("hidden");
  hideSuggest();
  search(true);
  $("#searchResultBlock")?.scrollIntoView({ behavior: "smooth", block: "start" });
});
$("#searchForm").addEventListener("submit", (event) => { event.preventDefault(); search(); });
$("#query").addEventListener("focus", () => {
  enterSearchFocus();
  const val = $("#query").value.trim();
  if (val) fetchSuggest(val);
});
$("#exitSearchFocus")?.addEventListener("click", () => exitSearchFocus());
$("#query").addEventListener("input", () => {
  uiState.singerId = "";
  const val = $("#query").value.trim();
  $("#clearQuery")?.classList.toggle("hidden", !val);
  if (uiState.suggestTimer) window.clearTimeout(uiState.suggestTimer);
  if (!val) { hideSuggest(); return; }
  uiState.suggestTimer = window.setTimeout(() => fetchSuggest(val), 200);
});
$("#clearQuery")?.addEventListener("click", () => {
  $("#query").value = "";
  $("#clearQuery").classList.add("hidden");
  hideSuggest();
  $("#query").focus();
});
$("#more").addEventListener("click", () => search(false));
$("#hotPrev").addEventListener("click", () => loadHot(uiState.hotPage - 1));
$("#hotNext").addEventListener("click", () => loadHot(uiState.hotPage + 1));
// 音乐音量可调; 麦克风音量由功放硬件控制, 不再向设备发送无效果请求。
attachThumbOnlyDrag($("#musicVolume"));
$("#musicVolume").addEventListener("input", (event) => { $("#musicValue").textContent = event.target.value; });
$("#musicVolume").addEventListener("change", (event) => updateAudio({ musicVolume: Number(event.target.value) }));
// 均衡器入口(与设备端弹窗等价): 开关 / 恢复标准
$("#eqToggle")?.addEventListener("click", () => updateEqualizer({ enabled: !uiState.eqEnabled }));
$("#eqReset")?.addEventListener("click", () => updateEqualizer({ preset: "标准" }));
// 均衡器文字栏作为折叠按钮: 默认收起; 展开后在同一次页面会话内保持, 重新加载页面回到收起态。
$("#eqCollapse")?.addEventListener("click", () => {
  const body = $("#eqBody");
  if (!body) return;
  const collapsed = body.classList.toggle("hidden");
  $("#eqCollapse").setAttribute("aria-expanded", collapsed ? "false" : "true");
  // 展开时补一次渲染(收起期间轮询跳过了 EQ 的 DOM 更新)。
  if (!collapsed) renderEqualizer(uiState.equalizer);
});
document.addEventListener("visibilitychange", () => { uiState.visible = !document.hidden; if (uiState.visible) refresh(); });
// 搜索进行中暂停状态轮询: 避免与设备端 1GB 曲库查询抢 I/O。
window.setInterval(() => { if (uiState.visible && !uiState.busy) refresh(); }, 1000);
setupQueuePullToRefresh();
refresh();
loadHot(1);
