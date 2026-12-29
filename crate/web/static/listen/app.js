// crate: search the library and YouTube Music together, play, add to
// playlists, and watch downloads, all on one page. No build step. Anything
// from the network goes in with textContent or attributes, never innerHTML:
// YouTube titles are not ours.

const $ = (sel, el = document) => el.querySelector(sel);

function h(tag, props = {}, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v == null || v === false) continue;
    if (k === "class") el.className = v;
    else if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else el.setAttribute(k, v === true ? "" : v);
  }
  for (const kid of kids.flat()) {
    if (kid == null || kid === false) continue;
    el.append(kid.nodeType ? kid : document.createTextNode(kid));
  }
  return el;
}

const ICON = {
  play: "M8 5v14l11-7L8 5Z",
  pause: "M7 5h4v14H7V5Zm6 0h4v14h-4V5Z",
  plus: "M11 5h2v6h6v2h-6v6h-2v-6H5v-2h6V5Z",
  back: "M15 5l-7 7 7 7",
  up: "M12 7l-6 6 1.4 1.4L12 9.8l4.6 4.6L18 13l-6-6Z",
  down: "M12 17l6-6-1.4-1.4L12 14.2 7.4 9.6 6 11l6 6Z",
  close: "M6 6l12 12M18 6 6 18",
};
function icon(name, stroke = false) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
  path.setAttribute("d", ICON[name]);
  if (stroke) {
    for (const [k, v] of Object.entries({ fill: "none", stroke: "currentColor", "stroke-width": "2.2", "stroke-linecap": "round", "stroke-linejoin": "round" })) path.setAttribute(k, v);
  }
  svg.append(path);
  return svg;
}

async function api(path, opts = {}) {
  const { timeout, ...rest } = opts;
  const ctl = timeout ? new AbortController() : null;
  const timer = timeout ? setTimeout(() => ctl.abort(), timeout) : null;
  let res;
  try {
    res = await fetch(path, {
      headers: { "Content-Type": "application/json" },
      ...rest,
      signal: ctl?.signal,
      body: rest.body ? JSON.stringify(rest.body) : undefined,
    });
  } catch (err) {
    // Timed out or the network dropped: the caller may try again.
    const e = new Error("Couldn't reach crate. Check your connection.");
    e.retryable = true;
    throw e;
  } finally {
    clearTimeout(timer);
  }
  // Signed out, or the session ran out. 401 only happens with accounts on.
  if (res.status === 401) location.assign("/login");
  if (!res.ok) {
    let detail = "";
    try { detail = (await res.json()).detail; } catch { /* not json */ }
    throw new Error(detail || `Something went wrong (${res.status})`);
  }
  return res.json();
}
const L = (path, opts) => api(`/listen/api${path}`, opts);

const fmt = (s) => {
  if (!isFinite(s) || s < 0) s = 0;
  return `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, "0")}`;
};

// --- state ---------------------------------------------------------------

const state = {
  queue: [],
  index: -1,
  playing: false,
  fetching: false,
  shuffle: localStorage.getItem("shuffle") === "1",
  repeat: localStorage.getItem("repeat") || "off", // off | all | one
  played: new Set(), // queue entries already heard in this shuffle round
  adds: new Map(), // video_id -> {status, message, slug, title}
  jobs: new Map(), // playlist pull jobs: id -> {slug, status, current, total, message, title}
  playlists: [],
  sheetTrack: null,
  youtube: false, // whether crate has YouTube switched on
};

let toastTimer;
function toast(text) {
  const el = $("#toast");
  el.textContent = text;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (el.hidden = true), 3400);
}

// --- overlays and the back button -------------------------------------------
// The phone's back gesture closes the top overlay instead of leaving the app.

const overlays = [];
let ignorePops = 0;
function openOverlay(name, show, hide) {
  show();
  overlays.push({ name, hide });
  history.pushState({ o: name }, "");
}
function closeTop() { if (overlays.length) history.back(); }
function closeAllOverlays() {
  const n = overlays.length;
  while (overlays.length) overlays.pop().hide();
  if (n) { ignorePops += 1; history.go(-n); }
}
window.addEventListener("popstate", () => {
  if (ignorePops) { ignorePops -= 1; return; }
  const top = overlays.pop();
  if (top) top.hide();
});

// --- art ----------------------------------------------------------------------

function art(url, cls = "art") {
  const blank = () => h("span", { class: `${cls} noart` });
  if (!url) return blank();
  const img = h("img", { class: cls, alt: "", loading: "lazy", decoding: "async", src: url });
  img.addEventListener("error", () => img.replaceWith(blank()));
  return img;
}
const BLANK = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";
function setImg(img, url) {
  img.classList.toggle("noart", !url);
  img.onerror = () => { img.onerror = null; img.src = BLANK; img.classList.add("noart"); };
  img.src = url || BLANK;
}

// --- chips: the state of a YouTube song being added ----------------------------

const CHIP_TEXT = { queued: "Queued", matching: "Checking library", downloading: "Downloading", added: "Added", error: "Failed" };

function chipFor(videoId) {
  const add = state.adds.get(videoId);
  return add ? h("span", { class: `chip chip-${add.status}`, title: add.message || "" }, CHIP_TEXT[add.status] || add.status) : null;
}

function setAdd(videoId, patch) {
  state.adds.set(videoId, { ...(state.adds.get(videoId) || {}), ...patch });
  for (const slot of document.querySelectorAll(`[data-chip="${videoId}"]`)) {
    slot.replaceChildren(...[chipFor(videoId)].filter(Boolean));
  }
  refreshActivity();
}

// --- rows and cards ----------------------------------------------------------------

const subtitle = (t) => [t.artist, t.album].filter(Boolean).join(" · ");

function songRow(track, list, i, from) {
  const slot = h("span", { class: "chip-slot", "data-chip": track.video_id || "" });
  if (track.video_id) slot.append(...[chipFor(track.video_id)].filter(Boolean));
  return h(
    "li",
    { class: "row" },
    h(
      "button",
      { class: "row-main", onclick: () => playList(list, i) },
      art(track.art),
      h(
        "span",
        { class: "row-text" },
        h("b", {}, track.title),
        h("span", {}, track.owned && track.source !== "crate" ? h("i", { class: "own" }, "In library") : null,
          [subtitle(track), track.duration_ms ? fmt(track.duration_ms / 1000) : ""].filter(Boolean).join(" · ")),
      ),
    ),
    slot,
    h("button", { class: "icon-btn add-btn", "aria-label": "Song options", onclick: () => openSheet(track, track.removable ? from : null) }, icon("plus")),
  );
}

const songList = (tracks, from) => h("ul", { class: "rows" }, tracks.map((t, i) => songRow(t, tracks, i, from)));

function albumCard(a) {
  return h("button", { class: "card", onclick: () => openAlbum(a) }, art(a.art, "art sq"), h("b", {}, a.title),
    h("span", {}, [a.artist, a.year].filter(Boolean).join(" · ")), a.owned ? h("span", { class: "tag" }, "● in library") : null);
}
function artistCard(a) {
  return h("button", { class: "card artist", onclick: () => { $("#q").value = a.name; runSearch(a.name); } }, art(a.art, "art round"), h("b", {}, a.name));
}

// --- pick up where you left off --------------------------------------------------
// Kept on this device, per account: the queue, where the song was, and what was
// played lately. A phone drops a background web app whenever it likes.

let storeKey = "crate:";
function load(name, fallback) {
  try { return JSON.parse(localStorage.getItem(storeKey + name)) ?? fallback; }
  catch { return fallback; }
}
function store(name, value) {
  try { localStorage.setItem(storeKey + name, JSON.stringify(value)); }
  catch { /* full or blocked: resuming is a nicety */ }
}
// A YouTube song's cached audio can be cleared, so it is fetched again.
const keep = (t) => (t.source === "youtube" ? { ...t, src: null } : t);

let savedQueue = "";
function saveQueue() {
  const at = state.resume ? state.resume.at : state.fetching ? 0 : Math.floor(audio.currentTime || 0);
  // A very long queue is cut around the song that is on.
  const from = Math.max(0, state.index - 100);
  const data = { queue: state.queue.slice(from, from + 500).map(keep), index: state.index - from, at };
  const text = JSON.stringify(data);
  if (text === savedQueue) return;
  savedQueue = text;
  store("queue", data);
}

function restoreQueue() {
  const data = load("queue", null);
  if (!data?.queue?.[data.index]) return;
  state.queue = data.queue;
  state.index = data.index;
  state.resume = { track: current(), at: data.at || 0 };
  paintTrack();
}

function remember(track) {
  store("recent", [keep(track), ...load("recent", []).filter((t) => t.id !== track.id)].slice(0, 20));
}

// The search tab before you type: what you played last and your playlists.
async function showHome() {
  const box = $("#results");
  const seq = ++searchSeq;
  const paint = (lists) => {
    const recent = load("recent", []).slice(0, 8);
    const parts = [];
    if (recent.length) parts.push(h("h2", {}, "Jump back in"), songList(recent));
    if (lists.length) parts.push(h("h2", {}, "Your playlists"), h("div", { class: "shelf" }, lists.map((p) =>
      h("button", { class: "card", onclick: () => openPlaylist(p) }, art(p.cover, "art sq"), h("b", {}, p.title)))));
    box.replaceChildren(...(parts.length ? parts : [h("p", { class: "hint" }, hint())]));
  };
  paint(state.playlists);
  try { state.playlists = await L("/playlists"); } catch { return; }
  if (seq === searchSeq) paint(state.playlists);
}

// --- search ---------------------------------------------------------------------------

const hint = () => (state.youtube ? "Search your library and YouTube Music together. Songs you already own come first." : "Search your library.");
let searchSeq = 0;
async function runSearch(term) {
  term = term.trim();
  const box = $("#results");
  if (term.length < 2) { showHome(); return; }
  const seq = ++searchSeq;
  box.replaceChildren(h("p", { class: "hint" }, "searching…"));
  let data;
  try { data = await L(`/search?q=${encodeURIComponent(term)}`); }
  catch (err) { if (seq === searchSeq) box.replaceChildren(h("p", { class: "hint error" }, err.message)); return; }
  if (seq !== searchSeq) return;
  const parts = [];
  if (data.unavailable.length) {
    const names = { library: "Your library", youtube: "YouTube Music" };
    parts.push(h("p", { class: "hint warn" }, `${data.unavailable.map((u) => names[u]).join(" and ")} didn't answer, so these results are partial.`));
  }
  const found = data.songs.length + data.albums.length + data.artists.length;
  if (data.songs.length) parts.push(h("h2", {}, "Songs"), songList(data.songs));
  if (data.albums.length) parts.push(h("h2", {}, "Albums"), h("div", { class: "shelf" }, data.albums.map(albumCard)));
  if (data.artists.length) parts.push(h("h2", {}, "Artists"), h("div", { class: "shelf" }, data.artists.map(artistCard)));
  if (!found) parts.push(h("p", { class: "hint" }, "Nothing found."));
  box.replaceChildren(...parts);
}
let searchTimer;
$("#search-form").addEventListener("submit", (e) => { e.preventDefault(); clearTimeout(searchTimer); runSearch($("#q").value); $("#q").blur(); });
$("#q").addEventListener("input", (e) => { clearTimeout(searchTimer); searchTimer = setTimeout(() => runSearch(e.target.value), 400); });

// --- detail pages (album, playlist) -----------------------------------------------------

function openDetail({ title, sub, cover, tracks, extra, below, from }) {
  const el = $("#detail");
  el.replaceChildren(
    h("header", { class: "detail-top" }, h("button", { class: "icon-btn", "aria-label": "Back", onclick: closeTop }, icon("back", true)), h("span", {}, title)),
    h("div", { class: "hero" },
      art(cover, "art sq hero-art"), h("h1", {}, title), h("p", {}, sub || ""),
      h("div", { class: "hero-actions" },
        tracks.length ? h("button", { class: "ghost on", onclick: () => playList(tracks, 0) }, "Play") : null,
        tracks.length ? h("button", { class: "ghost", onclick: () => playList(tracks, -1, true) }, "Shuffle") : null,
        tracks.length ? h("button", { class: "ghost", onclick: () => { enqueue(tracks); toast(`${tracks.length} added to the queue`); } }, "Queue all") : null,
        extra)),
    below ?? document.createDocumentFragment(),
    tracks.length ? songList(tracks, from) : h("p", { class: "hint" }, "Nothing here yet."),
  );
  if ($("#detail").hidden) openOverlay("detail", () => { el.hidden = false; }, () => { el.hidden = true; });
  el.scrollTop = 0;
}

async function openAlbum(a) {
  try {
    const d = await L(`/album/${encodeURIComponent(a.id)}`);
    openDetail({ title: d.title, sub: [d.artist, d.year].filter(Boolean).join(" · "), cover: d.art, tracks: d.songs });
  } catch (err) { toast(err.message); }
}

async function openPlaylist(p) {
  try {
    const tracks = await L(`/playlists/${encodeURIComponent(p.slug)}/tracks`);
    const extra = [];
    const recBox = h("div", { class: "recs" });
    if (tracks.length && state.youtube) extra.push(h("button", { class: "ghost on", onclick: () => showRecommendations(p, recBox, false) }, "Recommended"));
    const upkeep = h("div", { class: "hero-actions upkeep", hidden: openPlaylist.more !== p.slug });
    extra.push(h("button", { class: "ghost", "aria-expanded": openPlaylist.more === p.slug, onclick: (e) => {
      upkeep.hidden = !upkeep.hidden;
      openPlaylist.more = upkeep.hidden ? null : p.slug;
      e.currentTarget.setAttribute("aria-expanded", !upkeep.hidden);
    } }, "More"));
    if (!p.local && state.youtube) {
      upkeep.append(
        h("button", { class: `ghost${p.synced ? " on" : ""}`, onclick: async () => {
          try { await api(`/playlists/${p.slug}/sync`, { method: "POST", body: { enabled: !p.synced } }); p.synced = !p.synced; toast(p.synced ? "Auto-sync on" : "Auto-sync off"); openPlaylist(p); }
          catch (err) { toast(err.message); }
        } }, `Auto-sync ${p.synced ? "on" : "off"}`),
        h("button", { class: "ghost", onclick: async () => {
          try { const j = await api(`/playlists/${p.slug}/check`, { method: "POST" }); state.jobs.set(j.id, { slug: p.slug, status: "running", title: p.title, message: "" }); refreshActivity(); toast("Checking for new songs"); }
          catch (err) { toast(err.message); }
        } }, "Check now"),
      );
    }
    upkeep.append(h("button", { class: "ghost", onclick: async () => {
      if (!confirm(`Remove “${p.title}” from crate? Songs stay on disk.`)) return;
      try { await api(`/playlists/${p.slug}`, { method: "DELETE" }); closeTop(); renderPlaylists(); }
      catch (err) { toast(err.message); }
    } }, "Remove"));
    const sub = [`${tracks.length} song${tracks.length === 1 ? "" : "s"}`, p.local ? "made here" : p.synced ? "synced" : "one-off",
      !p.local && p.last_checked && `checked ${p.last_checked}`.replace("checked never checked", "never checked")].filter(Boolean).join(" · ");
    openDetail({ title: p.title, sub, cover: p.cover, tracks, extra, below: h("div", {}, upkeep, recBox), from: p });
  } catch (err) { toast(err.message); }
}

// --- recommendations: songs that fit a playlist ---------------------------------------------------------

async function showRecommendations(p, box, refresh) {
  box.replaceChildren(h("h2", {}, "Recommended"), h("p", { class: "hint" }, "asking YouTube Music…"));
  box.scrollIntoView({ block: "start", behavior: "smooth" });
  let songs;
  try { songs = (await L(`/playlists/${encodeURIComponent(p.slug)}/recommendations${refresh ? "?refresh=1" : ""}`)).songs; }
  catch (err) { box.replaceChildren(h("h2", {}, "Recommended"), h("p", { class: "hint error" }, err.message)); return; }
  if (!songs.length) { box.replaceChildren(h("h2", {}, "Recommended"), h("p", { class: "hint" }, "Nothing new to suggest right now.")); return; }
  box.replaceChildren(
    h("h2", {}, `Recommended · ${songs.length}`),
    h("div", { class: "hero-actions rec-actions" },
      h("button", { class: "ghost on", onclick: () => playList(songs, 0) }, "Play"),
      h("button", { class: "ghost", onclick: () => { enqueue(songs); toast(`${songs.length} added to the queue`); } }, "Queue all"),
      h("button", { class: "ghost", onclick: () => showRecommendations(p, box, true) }, "Refresh"),
      h("button", { class: "ghost", onclick: () => box.replaceChildren() }, "Hide")),
    songList(songs),
  );
}

// --- playlists tab --------------------------------------------------------------------------------

async function renderPlaylists() {
  const box = $("#playlists");
  if (!box.childElementCount) box.replaceChildren(h("p", { class: "hint wide" }, "loading…"));
  try { state.playlists = await L("/playlists"); }
  catch (err) { box.replaceChildren(h("p", { class: "hint error" }, err.message)); return; }
  for (const p of state.playlists) {
    if (p.active_job && !state.jobs.has(p.active_job.id)) {
      state.jobs.set(p.active_job.id, { slug: p.slug, title: p.title, status: p.active_job.status, current: p.active_job.current, total: p.active_job.total, message: p.active_job.message });
    }
  }
  box.replaceChildren(
    ...state.playlists.map((p) =>
      h("button", { class: "card tile", onclick: () => openPlaylist(p) }, art(p.cover, "art sq"), h("b", {}, p.title),
        h("span", {}, `${p.track_count} song${p.track_count === 1 ? "" : "s"} · ${p.local ? "made here" : p.synced ? "synced" : "one-off"}`))),
    h("button", { class: "card tile new", onclick: newPlaylistFromTab }, h("span", { class: "plus" }, "+"), h("span", {}, "new playlist")),
    ...(state.playlists.length ? [] : [h("p", { class: "hint wide" }, state.youtube ? "No playlists yet. Paste a YouTube playlist link above to bring one in, or make an empty one." : "No playlists yet.")]),
  );
  refreshActivity();
}

// --- FLAC upgrade picks (top of the playlists tab) ------------------------------------------------------

const ago = (d) => (d == null ? "" : d === 0 ? "today" : d === 1 ? "yesterday" : `${d}d ago`);

function upgradeRow(u, buttons) {
  const facts = [`${u.plays_all} plays`, u.last_played_days != null ? `last ${ago(u.last_played_days)}` : "", u.quality]
    .filter(Boolean).join(", ");
  return h("li", { class: "row upgrade" },
    h("span", { class: "row-main static" }, art(u.art),
      h("span", { class: "row-text" }, h("b", {}, u.title), h("span", {}, u.artist || ""), h("span", {}, facts))),
    h("span", { class: "upgrade-actions" }, buttons));
}

async function decideUpgrade(u, action) {
  try {
    renderUpgrades(await L(`/upgrades/${u.video_id}/${action}`, { method: "POST" }));
  } catch (err) { toast(err.message); }
}

const REQUEST_TEXT = { requested: "Looking up", confirm: "Check match", searching: "Searching", fetched: "Downloaded", done: "Swapped", needs_manual: "Needs you" };
const REQUEST_CHIP = { requested: "downloading", searching: "downloading", fetched: "downloading", done: "added", needs_manual: "error", confirm: "queued" };

async function sendUpgrade(u, action, body) {
  try {
    renderUpgrades(await L(`/upgrades/${u.video_id}/${action}`, { method: "POST", body }));
  } catch (err) { toast(err.message); }
}

function requestRow(u) {
  const links = Object.entries(u.links || {}).map(([k, href]) =>
    h("a", { class: "ghost", href, target: "_blank", rel: "noopener" }, k === "lidarr" ? "Lidarr" : "MusicBrainz"));
  let buttons = [];
  if (u.status === "confirm") {
    buttons = [h("button", { class: "ghost", onclick: () => sendUpgrade(u, "confirm", { accept: true }) }, "Yes, get it"),
      h("button", { class: "ghost", onclick: () => sendUpgrade(u, "confirm", { accept: false }) }, "No")];
  } else if (u.status === "needs_manual") {
    buttons = [h("button", { class: "ghost", onclick: () => sendUpgrade(u, "get") }, "Try again"),
      h("button", { class: "ghost", onclick: () => sendUpgrade(u, "retry") }, "Back to list"), ...links];
  } else if (u.status !== "done") {
    buttons = links;
  }
  const row = upgradeRow(u, buttons);
  row.querySelector(".row-text").append(
    h("span", { class: `chip chip-${REQUEST_CHIP[u.status]}` }, REQUEST_TEXT[u.status] || u.status),
    u.note ? h("span", {}, u.note) : null);
  return row;
}

let upgradeTimer;
function renderUpgrades(data) {
  const box = $("#upgrades");
  clearTimeout(upgradeTimer);
  const alert = $("#upgrades-alert");
  if (!data || !data.enabled) { box.hidden = alert.hidden = true; return; }
  box.hidden = false;
  // The picks sit under the playlists, so anything waiting on a person is
  // announced at the top.
  const waiting = data.requests.filter((u) => u.status === "confirm" || u.status === "needs_manual").length;
  alert.hidden = !waiting;
  alert.textContent = `${waiting} FLAC request${waiting === 1 ? " needs" : "s need"} you. Show`;
  // While a request is running, look again every so often.
  if (data.requests.some((u) => ["requested", "searching", "fetched"].includes(u.status))) {
    upgradeTimer = setTimeout(() => { if (!$("#view-playlists").hidden) loadUpgrades(); }, 15000);
  }
  const decide = (u) => [
    data.can_request ? h("button", { class: "ghost on", onclick: () => sendUpgrade(u, "get") }, "Get FLAC") : null,
    h("button", { class: "ghost", onclick: () => decideUpgrade(u, "snooze") }, "Not now"),
    h("button", { class: "ghost", onclick: () => decideUpgrade(u, "ignore") }, "Never"),
  ];
  const parts = [];
  if (data.requests.length) {
    parts.push(h("h2", {}, "FLAC requests"), h("ul", { class: "rows" }, data.requests.map(requestRow)));
  }
  const picks = parts.length;
  if (data.picks.length) {
    parts.push(h("p", { class: "hint" }, "You play these a lot, and crate only has them from YouTube."));
    parts.push(h("ul", { class: "rows" }, data.picks.map((u) => upgradeRow(u, decide(u)))));
  } else {
    parts.push(h("p", { class: "hint" }, data.refreshed_at
      ? `Nothing to upgrade right now. A song shows up here after ${data.threshold} plays.`
      : "Waiting for the first look at your play counts."));
  }
  // The picks start closed, and stay as they were across the refreshes.
  const fold = h("details", { class: "fold", open: $("#upgrades .fold")?.open },
    h("summary", {}, `Today's upgrade picks (${data.picks.length})`), parts.splice(picks));
  parts.push(fold);
  if (data.candidates.length) {
    fold.append(h("details", {}, h("summary", {}, `All candidates (${data.candidates.length})`),
      h("ul", { class: "rows" }, data.candidates.map((u) => upgradeRow(u, decide(u))))));
  }
  const back = (u) => [h("button", { class: "ghost", onclick: () => decideUpgrade(u, "restore") }, "Bring back")];
  if (data.snoozed.length) {
    fold.append(h("details", {}, h("summary", {}, `Not now (${data.snoozed.length})`),
      h("ul", { class: "rows" }, data.snoozed.map((u) => upgradeRow(u, back(u))))));
  }
  if (data.hidden.length) {
    fold.append(h("details", {}, h("summary", {}, `Hidden (${data.hidden.length})`),
      h("ul", { class: "rows" }, data.hidden.map((u) => upgradeRow(u, back(u))))));
  }
  box.replaceChildren(...parts);
}

$("#upgrades-alert").addEventListener("click", () => $("#upgrades").scrollIntoView({ behavior: "smooth" }));

async function loadUpgrades() {
  try { renderUpgrades(await L("/upgrades")); }
  catch { $("#upgrades").hidden = true; }
}

async function newPlaylistFromTab() {
  const name = prompt("Name for the new playlist");
  if (!name) return;
  try { await L("/playlists", { method: "POST", body: { title: name } }); renderPlaylists(); }
  catch (err) { toast(err.message); }
}

$("#import-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  const input = $("#import-url");
  const links = input.value.split(/\s+/).filter(Boolean);
  if (!links.length) return;
  const left = [];
  let problem;
  for (const url of links) {
    try {
      const { id } = await api("/jobs", { method: "POST", body: { url } });
      state.jobs.set(id, { slug: null, title: "Importing playlist", status: "pending", message: url });
    } catch (err) { left.push(url); problem = err.message; }
  }
  // Links that were refused stay in the box, to be fixed or tried again.
  input.value = left.join(" ");
  toast(problem || (links.length > 1 ? `${links.length} imports started. Watch them under Activity.` : "Import started. Watch it under Activity."));
  refreshActivity();
});
// A one-line box drops line breaks, which would glue a pasted list together.
$("#import-url").addEventListener("paste", (e) => {
  const text = e.clipboardData.getData("text");
  if (!/\n/.test(text.trim())) return;
  e.preventDefault();
  e.target.setRangeText(text.trim().split(/\s+/).join(" ") + " ", e.target.selectionStart, e.target.selectionEnd, "end");
});

// --- activity tab: downloads and the play queue ----------------------------------------------------

const busyCount = () => [...state.adds.values()].filter((a) => !["added", "error"].includes(a.status)).length
  + [...state.jobs.values()].filter((j) => ["pending", "running"].includes(j.status)).length;

function refreshActivity() {
  const busy = busyCount();
  const badge = $("#queue-badge");
  badge.hidden = !busy;
  badge.textContent = busy;
  if (!$("#view-activity").hidden) renderActivity();
}

function meter(current, total, running) {
  const segs = 24;
  const on = total ? Math.round((current / total) * segs) : running ? 3 : 0;
  return h("div", { class: `meter${running ? " pulse" : ""}` }, Array.from({ length: segs }, (_, i) => h("i", { class: i < on ? "on" : "" })));
}

// Scheduled jobs, for admins. Anyone else gets a refusal and sees nothing.
let healthData = null;
let trashData = [];
async function loadHealth() {
  try { [healthData, trashData] = await Promise.all([L("/jobs"), L("/trash")]); } catch { return; }
  if (!$("#view-activity").hidden) renderActivity();
}

const since = (at) => {
  const m = Math.floor((Date.now() / 1000 - at) / 60);
  return m < 1 ? "just now" : m < 60 ? `${m}m ago` : m < 1440 ? `${Math.floor(m / 60)}h ago` : `${Math.floor(m / 1440)}d ago`;
};

async function restoreSong(t, button) {
  button.disabled = true;
  try {
    const { playlists } = await L(`/trash/${t.id}/restore`, { method: "POST" });
    toast(`Back on ${playlists.join(", ")}`);
  } catch (err) { toast(err.message); }
  loadHealth();
}

function trashSection() {
  if (!trashData.length) return [];
  return [h("details", { class: "held trash", open: $(".trash")?.open },
    h("summary", {}, `Trash (${trashData.length})`),
    trashData.map((t) => h("div", { class: "job" },
      h("div", { class: "job-head" }, h("b", {}, [t.title, t.artist].filter(Boolean).join(" · ")),
        h("button", { class: "ghost", onclick: (e) => restoreSong(t, e.currentTarget) }, "Restore")),
      h("p", {}, `${t.reason === "swapped" ? "Swapped for a library copy" : "Pruned"}. Gone for good in ${t.days_left} day${t.days_left === 1 ? "" : "s"}.`))))];
}

function healthSection() {
  if (!healthData?.jobs.length) return [];
  const parts = [h("h2", {}, "Scheduled jobs"), ...healthData.jobs.map((j) =>
    h("div", { class: "job" },
      h("div", { class: "job-head" }, h("b", {}, j.label),
        h("span", { class: `chip chip-${j.ok ? "added" : "error"}` }, `${j.ok ? "OK" : "Failed"} ${since(j.at)}`)),
      j.detail ? h("p", {}, j.detail) : null))];
  if (healthData.held.length) {
    parts.push(h("details", { class: "held kept", open: $(".kept")?.open },
      h("summary", {}, `Songs kept as they are (${healthData.held.length})`),
      healthData.held.map((s) => h("div", { class: "job" },
        h("div", { class: "job-head" }, h("b", {}, [s.title, s.artist].filter(Boolean).join(" · "))),
        h("p", {}, s.reason)))));
  }
  return parts;
}

function renderActivity() {
  const box = $("#queue");
  const parts = [];
  const jobs = [...state.jobs.entries()].reverse();
  const adds = [...state.adds.entries()].reverse();
  if (jobs.length || adds.length) {
    parts.push(h("h2", {}, "Downloads"));
    for (const [, j] of jobs) {
      const running = ["pending", "running"].includes(j.status);
      parts.push(h("div", { class: "job" },
        h("div", { class: "job-head" }, h("b", {}, j.title || j.slug || "Playlist"),
          h("span", { class: `chip chip-${running ? "downloading" : j.status === "error" ? "error" : "added"}` }, running ? (j.total ? `${j.current}/${j.total}` : "Working") : j.status === "error" ? "Failed" : "Done")),
        running || j.total ? meter(j.current || 0, j.total || 0, running) : null,
        j.message ? h("p", {}, j.message.slice(0, 160)) : null));
    }
    for (const [vid, a] of adds) {
      parts.push(h("div", { class: "job" }, h("div", { class: "job-head" }, h("b", {}, a.title || "Unknown song"), chipFor(vid)),
        h("p", {}, [a.message, a.at && since(a.at)].filter(Boolean).join(" · "))));
    }
  }
  parts.push(h("h2", {}, "Up next"));
  if (!state.queue.length) parts.push(h("p", { class: "hint" }, "The queue is empty. Tap a song to start, or use a song's + button to play it next."));
  else {
    parts.push(h("button", { class: "ghost", onclick: () => { stopPlayback(); state.queue = []; state.index = -1; renderActivity(); } }, "Clear queue"));
    parts.push(h("ul", { class: "rows" }, state.queue.map((t, i) =>
      h("li", { class: `row${i === state.index ? " current" : ""}` },
        h("button", { class: "row-main", onclick: () => play(i) }, art(t.art), h("span", { class: "row-text" }, h("b", {}, t.title), h("span", {}, subtitle(t)))),
        h("span", { class: "q-actions" },
          h("button", { class: "icon-btn", "aria-label": "Move up", disabled: i === 0, onclick: () => moveInQueue(i, -1) }, icon("up")),
          h("button", { class: "icon-btn", "aria-label": "Move down", disabled: i === state.queue.length - 1, onclick: () => moveInQueue(i, 1) }, icon("down")),
          h("button", { class: "icon-btn", "aria-label": "Remove", onclick: () => removeFromQueue(i) }, icon("close", true)))))));
  }
  box.replaceChildren(...parts, ...healthSection(), ...trashSection());
}

// --- queue operations ---------------------------------------------------------------------------------

function enqueue(tracks) { state.queue.push(...tracks); if (state.index < 0) play(0); else refreshActivity(); }
function playNext(track) {
  if (state.index < 0) { playList([track], 0); return; }
  state.queue.splice(state.index + 1, 0, track);
  refreshActivity();
}
function moveInQueue(i, d) {
  const j = i + d;
  if (j < 0 || j >= state.queue.length) return;
  [state.queue[i], state.queue[j]] = [state.queue[j], state.queue[i]];
  if (state.index === i) state.index = j; else if (state.index === j) state.index = i;
  renderActivity();
}
function removeFromQueue(i) {
  const [gone] = state.queue.splice(i, 1);
  state.played.delete(gone);
  if (i < state.index) state.index -= 1;
  else if (i === state.index) {
    if (state.queue.length) play(Math.min(i, state.queue.length - 1)); else { stopPlayback(); state.index = -1; hidePlayerUi(); }
  }
  renderActivity();
}

// --- song options sheet ------------------------------------------------------------------------------------

async function openSheet(track, from = null) {
  state.sheetTrack = track;
  state.sheetFrom = from;
  $("#act-remove").hidden = !from;
  $("#sheet-song").textContent = `${track.title}${track.artist ? " · " + track.artist : ""}`;
  const sheet = $("#sheet");
  if (sheet.hidden) openOverlay("sheet", () => { sheet.hidden = false; }, () => { sheet.hidden = true; });
  const list = $("#sheet-list");
  list.replaceChildren(h("li", { class: "hint" }, "loading…"));
  try {
    const lists = await L("/playlists");
    state.playlists = lists;
    list.replaceChildren(...lists.map((p) =>
      h("li", {}, h("button", { class: "sheet-item", onclick: () => addTo(p) }, art(p.cover, "art"),
        h("span", { class: "row-text" }, h("b", {}, p.title), h("span", {}, `${p.track_count} songs`))))));
    if (!lists.length) list.replaceChildren(h("li", { class: "hint" }, "No playlists yet. Make one below."));
  } catch (err) { list.replaceChildren(h("li", { class: "hint error" }, err.message)); }
}
$("#sheet-back").addEventListener("click", closeTop);
$("#act-next").addEventListener("click", () => { const t = state.sheetTrack; closeTop(); if (t) { playNext(t); toast("Playing next"); } });
$("#act-queue").addEventListener("click", () => { const t = state.sheetTrack; closeTop(); if (t) { enqueue([t]); toast("Added to the queue"); } });

$("#act-remove").addEventListener("click", async () => {
  const track = state.sheetTrack, p = state.sheetFrom;
  closeTop();
  if (!track || !p) return;
  try {
    await L(`/playlists/${encodeURIComponent(p.slug)}/remove`, { method: "POST", body: track.item_id ? { item_id: track.item_id } : { video_id: track.video_id } });
    toast(`Removed from ${p.title}`);
    openPlaylist(p);
    renderPlaylists();
  } catch (err) { toast(err.message); }
});

async function addTo(playlist) {
  const track = state.sheetTrack;
  closeTop();
  if (!track) return;
  const body = track.item_id ? { item_id: track.item_id } : { video_id: track.video_id };
  if (!body.item_id && !body.video_id) { toast("That song can't be added."); return; }
  if (body.video_id) body.title = track.title;
  try {
    const res = await L(`/playlists/${encodeURIComponent(playlist.slug)}/add`, { method: "POST", body });
    if (res.status === "queued") {
      setAdd(track.video_id, { status: "queued", message: `to ${playlist.title}`, slug: playlist.slug, title: track.title, at: Date.now() / 1000 });
      toast(`Queued for ${playlist.title}`);
    } else toast(res.status === "already" ? `Already in ${playlist.title}` : `Added to ${playlist.title}`);
  } catch (err) { toast(err.message); }
}

$("#sheet-new").addEventListener("submit", async (e) => {
  e.preventDefault();
  const name = $("#sheet-name").value.trim();
  if (!name) return;
  try {
    const created = await L("/playlists", { method: "POST", body: { title: name } });
    $("#sheet-name").value = "";
    await addTo(created);
  } catch (err) { toast(err.message); }
});

// --- playback: one <audio> element, YouTube songs fetched first ------------------------------------------------
// A plain audio element is what lets playback continue with the screen off
// and gives lock-screen controls (Media Session below).

const audio = $("#audio");
const SILENT = "data:audio/wav;base64,UklGRiQAAABXQVZFZm10IBAAAAABAAEAQB8AAIA+AAACABAAZGF0YQAAAAA=";
let playToken = 0;

const current = () => state.queue[state.index];

function stopPlayback() {
  playToken += 1;
  audio.loop = false;
  audio.pause();
  audio.removeAttribute("src");
  setFetching(false);
  setPlaying(false);
}

function setFetching(on) {
  state.fetching = on;
  state.fetchStart = Date.now();
  document.body.classList.toggle("fetching", on);
  $("#player-note").textContent = on ? "fetching from youtube… 0s" : "";
  paintToggles();
  paintMiniSub();
}

// The big and mini buttons show a spinner while crate fetches a song.
function paintToggles() {
  for (const b of [$("#toggle"), $("#mini-toggle")]) {
    b.replaceChildren(state.fetching ? h("span", { class: "spin", "aria-label": "Fetching" }) : icon(state.playing ? "pause" : "play"));
  }
}

async function play(i) {
  if (i < 0 || i >= state.queue.length) return;
  state.index = i;
  state.played.add(state.queue[i]);
  const t = current();
  if (state.resume && state.resume.track !== t) state.resume = null;
  remember(t);
  const token = ++playToken;
  audio.loop = false;
  paintTrack();
  refreshActivity();
  if (t.src) {
    setFetching(false);
    audio.src = t.src;
    audio.play().catch(() => {});
    prefetchNext();
    return;
  }
  // A YouTube song: crate fetches the audio first. The silent loop keeps the
  // element "playing", so the browser lets the real audio start afterwards
  // even though the tap that began it was seconds ago.
  setFetching(true);
  audio.loop = true;
  audio.src = SILENT;
  audio.play().catch(() => {});
  try {
    const src = await fetchSong(t.video_id, token);
    if (src == null || token !== playToken) return;
    t.src = src;
    audio.loop = false;
    audio.src = src;
    setFetching(false);
    await audio.play().catch(() => {});
    prefetchNext();
  } catch (err) {
    if (token !== playToken) return;
    audio.loop = false;
    audio.pause();
    setFetching(false);
    setPlaying(false);
    $("#player-note").textContent = err.message;
    toast(err.message);
  }
}

// Start the fetch, then poll until crate says it is ready. Short requests
// instead of one long one, so a slow YouTube never looks like a hung page.
// Returns null if the listener has moved on to another song.
async function fetchSong(videoId, token) {
  const started = Date.now();
  // Each request is short (30s cap) and is tried up to three times, so one
  // slow hop through the proxy never leaves the page spinning silently.
  const ask = async (path, opts) => {
    for (let attempt = 1; ; attempt++) {
      try { return await L(path, { ...opts, timeout: 30000 }); }
      catch (err) {
        if (!err.retryable || attempt >= 3) throw err;
        toast("Slow connection, trying again…");
      }
    }
  };
  let st = await ask(`/fetch/${encodeURIComponent(videoId)}`, { method: "POST" });
  while (st.status === "fetching") {
    if (Date.now() - started > 180000) throw new Error("YouTube is taking too long. Try again in a moment.");
    await new Promise((r) => setTimeout(r, 700));
    if (token !== playToken) return null;
    st = await ask(`/fetch/${encodeURIComponent(videoId)}`);
  }
  if (st.status !== "ready") throw new Error(st.error || "Couldn't fetch that song from YouTube.");
  return st.src;
}

// Warm the next YouTube song while this one plays, so skipping is instant.
function prefetchNext() {
  if (state.shuffle) return;
  const n = state.queue[state.index + 1];
  if (n && !n.src && n.source === "youtube") {
    L(`/fetch/${encodeURIComponent(n.video_id)}`, { method: "POST" }).then((r) => { if (r.status === "ready") n.src = r.src; }).catch(() => {});
  }
}

function playList(tracks, i, shuffle = false) {
  state.queue = tracks.slice();
  state.played = new Set();
  if (shuffle) { state.shuffle = true; localStorage.setItem("shuffle", "1"); paintModes(); i = Math.floor(Math.random() * tracks.length); }
  play(i);
  openPlayer();
}

function nextIndex() {
  const n = state.queue.length;
  if (!n) return -1;
  if (state.repeat === "one") return state.index;
  if (state.shuffle) {
    let pool = state.queue.map((_, i) => i).filter((i) => !state.played.has(state.queue[i]));
    if (!pool.length) {
      if (state.repeat !== "all") return -1;
      state.played = new Set([current()]);
      pool = state.queue.map((_, i) => i).filter((i) => i !== state.index);
      if (!pool.length) return state.index;
    }
    return pool[Math.floor(Math.random() * pool.length)];
  }
  if (state.index + 1 < n) return state.index + 1;
  return state.repeat === "all" ? 0 : -1;
}

const history_ = [];
function next(auto = false) {
  const i = nextIndex();
  if (i < 0) { setPlaying(false); return; }
  if (state.index >= 0) history_.push(state.index);
  play(i);
}
function prev() {
  if (audio.currentTime > 4) { audio.currentTime = 0; return; }
  const back = state.shuffle ? history_.pop() : state.index - 1;
  if (back != null && back >= 0 && back < state.queue.length) play(back);
  else audio.currentTime = 0;
}
function toggle() {
  if (!current() || state.fetching) return;
  // Restored after a reload: nothing is loaded into the player yet.
  if (!audio.getAttribute("src")) { play(state.index); return; }
  if (audio.paused) audio.play().catch(() => {}); else audio.pause();
}

// Back to where the restored song was. Not on the silent placeholder.
audio.addEventListener("loadedmetadata", () => {
  if (!state.resume || state.fetching) return;
  audio.currentTime = state.resume.at;
  state.resume = null;
});
setInterval(saveQueue, 3000);
window.addEventListener("pagehide", saveQueue);
audio.addEventListener("pause", saveQueue);

audio.addEventListener("play", () => { if (!state.fetching) setPlaying(true); });
audio.addEventListener("pause", () => { if (!state.fetching) setPlaying(false); });
audio.addEventListener("ended", () => {
  if (state.fetching) return;
  if (sleep.mode === "song") { setSleep("off"); setPlaying(false); return; }
  next(true);
});
audio.addEventListener("error", async () => {
  const src = audio.getAttribute("src");
  if (state.fetching || !src) return;
  setPlaying(false);
  // Say why: ask the same URL what it answers, and show the browser's own code.
  let why = "";
  try {
    const r = await fetch(src, { headers: { Range: "bytes=0-0" } });
    if (!r.ok) {
      const body = await r.json().catch(() => ({}));
      why = `server said ${r.status}${body.detail ? ": " + body.detail : ""}`;
    }
  } catch { why = "can't reach crate"; }
  if (!why && audio.error) why = ["", "aborted", "network error", "can't decode this file", "format not supported"][audio.error.code] || "";
  toast(`Couldn't play that song${why ? ` (${why})` : ""}.`);
});

function setPlaying(on) {
  state.playing = on;
  paintToggles();
  if ("mediaSession" in navigator) navigator.mediaSession.playbackState = on ? "playing" : "paused";
}

function paintMiniSub() {
  const t = current();
  if (!t) return;
  $("#mini-artist").textContent = state.fetching ? "fetching…" : t.artist || "";
}

function paintTrack() {
  const t = current();
  if (!t) return;
  $("#mini").hidden = false;
  document.body.classList.add("has-mini");
  setImg($("#mini-art"), t.art);
  setImg($("#player-art"), t.art);
  $("#mini-title").textContent = $("#player-title").textContent = t.title;
  $("#player-artist").textContent = [t.artist, t.album].filter(Boolean).join(" · ");
  paintMiniSub();
  if ("mediaSession" in navigator) {
    navigator.mediaSession.metadata = new MediaMetadata({
      title: t.title, artist: t.artist || "", album: t.album || "",
      artwork: t.art ? [{ src: new URL(t.art, location.href).href, sizes: "512x512" }] : [],
    });
  }
}
function hidePlayerUi() {
  $("#mini").hidden = true;
  document.body.classList.remove("has-mini");
  if (!$("#player").hidden) closeTop();
}

if ("mediaSession" in navigator) {
  const set = (a, f) => { try { navigator.mediaSession.setActionHandler(a, f); } catch { /* not supported */ } };
  set("play", toggle);
  set("pause", toggle);
  set("previoustrack", prev);
  set("nexttrack", () => next());
  set("seekto", (d) => { if (d.seekTime != null) audio.currentTime = d.seekTime; });
  set("seekbackward", () => { audio.currentTime = Math.max(0, audio.currentTime - 10); });
  set("seekforward", () => { audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + 10); });
}

// --- sleep timer -------------------------------------------------------------
// Checked against the clock, not counted down: a phone slows timers when the
// screen is off, but keeps reporting playback progress.

const SLEEP = ["off", "15", "30", "60", "song"];
const sleep = { mode: "off", until: 0 };
function setSleep(mode) {
  sleep.mode = mode;
  sleep.until = Number(mode) ? Date.now() + Number(mode) * 60000 : 0;
  paintSleep();
}
function paintSleep() {
  const left = sleep.until ? Math.max(1, Math.ceil((sleep.until - Date.now()) / 60000)) : 0;
  const text = sleep.mode === "off" ? "Sleep" : sleep.mode === "song" ? "After song" : `${left} min`;
  $("#player-sleep span").textContent = text;
  $("#player-sleep").classList.toggle("on", sleep.mode !== "off");
  $("#player-sleep").setAttribute("aria-label", `Sleep timer: ${sleep.mode === "off" ? "off" : text}`);
}
function checkSleep() {
  if (!sleep.until) return;
  if (Date.now() < sleep.until) { paintSleep(); return; }
  setSleep("off");
  // A song still being fetched is dropped, so it can't start after bedtime.
  if (state.fetching) stopPlayback(); else audio.pause();
}
$("#player-sleep").addEventListener("click", () => setSleep(SLEEP[(SLEEP.indexOf(sleep.mode) + 1) % SLEEP.length]));

// --- progress, seek, modes, volume -----------------------------------------------------------------------------

let seeking = false;
function tick() {
  checkSleep();
  if (state.fetching && current()) {
    const n = Math.floor((Date.now() - state.fetchStart) / 1000);
    $("#player-note").textContent = `fetching from youtube… ${n}s`;
    $("#mini-artist").textContent = `fetching… ${n}s`;
    return;
  }
  if (!current()) return;
  const d = audio.duration, p = audio.currentTime;
  $("#mini-bar").style.width = d ? `${(p / d) * 100}%` : "0";
  if (!$("#player").hidden && !seeking) {
    $("#seek").value = d ? Math.round((p / d) * 1000) : 0;
    $("#t-pos").textContent = fmt(p);
    $("#t-dur").textContent = fmt(d);
  }
  if ("mediaSession" in navigator && navigator.mediaSession.setPositionState && isFinite(d) && d > 0) {
    try { navigator.mediaSession.setPositionState({ duration: d, position: Math.min(p, d), playbackRate: audio.playbackRate }); } catch { /* ignore */ }
  }
}
audio.addEventListener("timeupdate", tick);
setInterval(tick, 500);

$("#seek").addEventListener("input", () => { seeking = true; $("#t-pos").textContent = fmt((audio.duration || 0) * $("#seek").value / 1000); });
$("#seek").addEventListener("change", () => { if (audio.duration) audio.currentTime = audio.duration * $("#seek").value / 1000; seeking = false; });

function paintModes() {
  $("#shuffle").classList.toggle("on", state.shuffle);
  $("#shuffle").setAttribute("aria-pressed", state.shuffle);
  $("#repeat").classList.toggle("on", state.repeat !== "off");
  $("#repeat").setAttribute("aria-label", `Repeat: ${state.repeat}`);
  $("#repeat-one").hidden = state.repeat !== "one";
}
$("#shuffle").addEventListener("click", () => { state.shuffle = !state.shuffle; state.played = new Set(current() ? [current()] : []); localStorage.setItem("shuffle", state.shuffle ? "1" : "0"); paintModes(); });
$("#repeat").addEventListener("click", () => { state.repeat = { off: "all", all: "one", one: "off" }[state.repeat]; localStorage.setItem("repeat", state.repeat); paintModes(); });

const vol = $("#volume");
vol.value = localStorage.getItem("volume") ?? "100";
audio.volume = vol.value / 100;
vol.addEventListener("input", () => { audio.volume = vol.value / 100; localStorage.setItem("volume", vol.value); });

for (const id of ["toggle", "mini-toggle"]) $(`#${id}`).addEventListener("click", toggle);
$("#next").addEventListener("click", () => next());
$("#mini-next").addEventListener("click", () => next());
$("#mini-prev").addEventListener("click", prev);
$("#prev").addEventListener("click", prev);
$("#player-add").addEventListener("click", () => current() && openSheet(current()));
$("#player-playlist").addEventListener("click", () => current() && openSheet(current()));
$("#player-queue").addEventListener("click", () => { closeAllOverlays(); show("activity"); });

function openPlayer() {
  const el = $("#player");
  if (el.hidden) openOverlay("player", () => { el.hidden = false; }, () => { el.hidden = true; });
}
$("#mini-open").addEventListener("click", openPlayer);
$("#player-close").addEventListener("click", closeTop);

// --- tabs ---------------------------------------------------------------------------------------------------------

function show(view) {
  for (const v of document.querySelectorAll(".view")) v.hidden = v.id !== `view-${view}`;
  for (const b of document.querySelectorAll("#nav button")) {
    b.classList.toggle("on", b.dataset.view === view);
    if (b.dataset.view === view) b.setAttribute("aria-current", "page"); else b.removeAttribute("aria-current");
  }
  if (view === "search" && $("#q").value.trim().length < 2) showHome();
  if (view === "playlists") { renderPlaylists(); loadUpgrades(); }
  if (view === "activity") { renderActivity(); loadHealth(); }
  window.scrollTo(0, 0);
}
$("#nav").addEventListener("click", (e) => {
  const b = e.target.closest("button[data-view]");
  if (!b) return;
  closeAllOverlays();
  show(b.dataset.view);
});

// --- keyboard (desktop) -------------------------------------------------------

document.addEventListener("keydown", (e) => {
  if (e.ctrlKey || e.metaKey || e.altKey) return;
  if (e.key === "Escape") { if (overlays.length) closeTop(); return; }
  if (e.target.closest("input, textarea, button, a, summary")) return;
  if (e.key === " " && current()) { e.preventDefault(); toggle(); }
  else if (e.key === "/") { e.preventDefault(); closeAllOverlays(); show("search"); $("#q").focus(); }
});

// --- live updates -----------------------------------------------------------------------------------------------------

function listenForEvents() {
  const es = new EventSource("/events");
  es.onmessage = (m) => {
    let ev;
    try { ev = JSON.parse(m.data); } catch { return; }
    if (ev.type === "add") {
      const known = state.adds.get(ev.video_id) || {};
      setAdd(ev.video_id, { status: ev.status, message: ev.message, slug: ev.slug, title: known.title || ev.title, at: known.at || Date.now() / 1000 });
      if (ev.status === "added") { toast(ev.message); if (!$("#view-playlists").hidden) renderPlaylists(); }
      if (ev.status === "error") toast(`Couldn't add that song: ${ev.message}`);
    } else if (ev.type === "job") {
      const known = state.jobs.get(ev.id) || {};
      const title = known.title && known.title !== "Importing playlist" ? known.title : state.playlists.find((p) => p.slug === ev.slug)?.title || known.title || ev.slug || "Playlist";
      state.jobs.set(ev.id, { ...known, slug: ev.slug, status: ev.status, current: ev.current ?? known.current, total: ev.total ?? known.total, message: ev.message, title });
      if (ev.status === "success") toast(ev.message || "Playlist updated");
      refreshActivity();
    } else if (ev.type === "playlist" && !$("#view-playlists").hidden) {
      renderPlaylists();
    }
  };
}

async function showAccount() {
  try {
    const me = await api("/auth/me");
    state.admin = me.admin;
    $("#extras").hidden = !me.admin;
    if (me.mode === "off") return;
    storeKey = `crate:${me.name}:`;
    $("#account").hidden = false;
    $("#account-name").textContent = me.name;
    // The proxy owns the sign-in, so there is nothing to sign out of here.
    $("#sign-out").hidden = me.mode !== "server";
  } catch { /* shown only when crate says who you are */ }
}
$("#sign-out").addEventListener("click", async () => {
  try {
    await api("/auth/logout", { method: "POST" });
    // Don't leave this person's listening behind for the next one.
    state.queue = []; state.index = -1; state.resume = null;
    for (const name of ["queue", "recent"]) localStorage.removeItem(storeKey + name);
    location.assign("/login");
  }
  catch (err) { toast(err.message); }
});

// --- phones and extras ---------------------------------------------------------

function openPanel(title, ...parts) {
  const el = $("#detail");
  el.replaceChildren(
    h("header", { class: "detail-top" }, h("button", { class: "icon-btn", "aria-label": "Back", onclick: closeTop }, icon("back", true)), h("span", {}, title)),
    h("div", { class: "panel" }, h("h1", {}, title), ...parts));
  if (el.hidden) openOverlay("detail", () => { el.hidden = false; }, () => { el.hidden = true; });
  el.scrollTop = 0;
}

async function connectPhone() {
  let phones;
  try { phones = await L("/devices"); } catch (err) { toast(err.message); return; }
  const box = h("div", {}, h("button", { class: "ghost on", onclick: () => showCode() }, "Show a code"));
  const showCode = async () => {
    let made;
    try { made = await L("/devices/code", { method: "POST" }); } catch (err) { toast(err.message); return; }
    box.replaceChildren(
      h("img", { class: "qr", src: made.qr, alt: "Code to scan with the phone's camera", width: 220, height: 220 }),
      h("p", {}, "Scan this with the phone's camera, or in the app open Settings, then Crate server, and type:"),
      h("p", { class: "pair-code" }, made.code),
      h("p", { class: "hint" }, `Address: ${made.address}. The code works once, for ten minutes.`),
      h("p", {}, h("a", { class: "ghost on", href: made.link }, "Open the app on this phone")));
  };
  openPanel("Connect phone",
    h("p", {}, "Gives the crate app on your phone access to the extras on this server. The app plays from your music server without it."),
    h("p", {}, "In the app, open Settings, then Crate server, and type this page's address. It knows you by your music server account."),
    h("p", { class: "hint" }, "If that doesn't work, for example because your account has no password, use a code."),
    box,
    phones.length ? h("h2", {}, "Connected phones") : null,
    ...phones.map((d) => h("div", { class: "job" }, h("div", { class: "job-head" }, h("b", {}, d.name),
      h("button", { class: "ghost", onclick: async () => {
        if (!confirm(`Disconnect ${d.name}?`)) return;
        try { await L(`/devices/${d.id}`, { method: "DELETE" }); connectPhone(); } catch (err) { toast(err.message); }
      } }, "Disconnect")),
      h("p", {}, d.seen ? `Last used ${since(d.seen)}` : "Not used yet"))));
}

function openExtras() {
  const box = h("input", { type: "checkbox", id: "yt-switch", checked: state.youtube });
  box.addEventListener("change", async () => {
    try { applyIntegrations(await L("/integrations/youtube", { method: "POST", body: { on: box.checked } })); }
    catch (err) { box.checked = !box.checked; toast(err.message); }
  });
  openPanel("Extras",
    h("label", { class: "job extra", for: "yt-switch" }, h("span", {}, h("b", {}, "YouTube"),
      h("span", {}, "Search, play and keep songs from YouTube Music, and import playlists. Switching it off pauses playlist syncs and daily mixes. Songs you already have stay.")), box));
}

// --- downloads the library already has (admins) ---------------------------------
//
// The list and the swap are separate calls, and the swap carries the token of
// the list it was shown. If the library changed in between, the server refuses.

const mb = (bytes) => `${(bytes / 1048576).toFixed(1)} MB`;

async function openSwaps() {
  const box = h("div", {}, h("p", { class: "hint" }, "Checking your library…"));
  openPanel("Library copies",
    h("p", {}, "Songs crate downloaded that your own library also has. Swapping points the playlists at your copy and moves the download to the trash, where Activity can restore it until it empties."),
    box);
  let plan;
  try { plan = await api("/reconcile/preview", { timeout: 300000 }); }
  catch (err) { box.replaceChildren(h("p", { class: "hint error" }, err.message)); return; }
  showSwaps(box, plan);
}

function showSwaps(box, plan) {
  const notes = [];
  if (plan.lookup_failures) notes.push(h("p", { class: "hint error" }, `${plan.lookup_failures} song${plan.lookup_failures === 1 ? "" : "s"} could not be looked up, so this list is incomplete.`));
  const index = plan.fingerprint_index;
  if (index?.enabled && index.state === "indexing") notes.push(h("p", { class: "hint" }, `Still listening through your library (${index.indexed} of ${index.total}). More matches may appear later.`));
  if (!plan.proposals.length) {
    box.replaceChildren(...notes, h("p", {}, "No download has a copy in your library."));
    return;
  }

  const ready = plan.proposals.filter((p) => p.ready);
  const chosen = new Set();
  const boxes = new Map();
  const go = h("button", { class: "ghost on", onclick: () => swap() });
  const all = h("button", { class: "ghost", onclick: () => {
    const on = chosen.size < ready.length;
    for (const p of ready) { boxes.get(p.video_id).checked = on; if (on) chosen.add(p.video_id); else chosen.delete(p.video_id); }
    count();
  } });
  const count = () => {
    const freed = ready.filter((p) => chosen.has(p.video_id)).reduce((n, p) => n + p.bytes_reclaimed, 0);
    go.disabled = !chosen.size;
    go.textContent = chosen.size ? `Swap ${chosen.size} (${mb(freed)})` : "Swap";
    all.textContent = chosen.size === ready.length ? "Clear" : "Select all";
  };
  const swap = async () => {
    if (!confirm(`Swap ${chosen.size} song${chosen.size === 1 ? "" : "s"} for your library's copy? The downloads go to the trash.`)) return;
    go.disabled = all.disabled = true;
    for (const b of boxes.values()) b.disabled = true;
    go.textContent = "Swapping…";
    let done;
    try { done = await api("/reconcile/apply", { method: "POST", timeout: 300000, body: { plan_token: plan.plan_token, video_ids: [...chosen] } }); }
    catch (err) { toast(err.message); openSwaps(); return; }
    const failed = done.failed || [];
    const title = (id) => plan.proposals.find((p) => p.video_id === id)?.title || id;
    box.replaceChildren(
      h("p", {}, `${done.applied.length} swapped.`),
      ...failed.map((f) => h("p", { class: "hint error" }, `${title(f.video_id)} was left as it is: ${f.error}`)),
      h("button", { class: "ghost", onclick: openSwaps }, "Check again"));
    loadHealth();
  };

  const row = (p) => {
    const tick = h("input", { type: "checkbox", id: `swap-${p.video_id}`, disabled: !p.ready });
    boxes.set(p.video_id, tick);
    tick.addEventListener("change", () => { if (tick.checked) chosen.add(p.video_id); else chosen.delete(p.video_id); count(); });
    const from = [p.pool_container, p.pool_bitrate_kbps && `${p.pool_bitrate_kbps}k`].filter(Boolean).join(" ");
    return h("label", { class: `job extra swap${p.ready ? "" : " waiting"}`, for: `swap-${p.video_id}` },
      h("span", {},
        h("b", {}, [p.title, p.artist].filter(Boolean).join(" · ")),
        h("span", {}, `${from || "download"} becomes ${p.server_container || "your copy"}. In ${p.playlists.join(", ") || "no playlist"}.`),
        h("span", {}, `Your copy: ${p.server_path}`),
        p.match_detail ? h("span", {}, `Matched by: ${p.match_detail}`) : null,
        p.blocked_reason ? h("span", { class: "why" }, `Can't be swapped: ${p.blocked_reason}`) : null),
      tick);
  };
  box.replaceChildren(...notes, ready.length ? h("div", { class: "hero-actions" }, go, all) : null, ...plan.proposals.map(row));
  count();
}

function applyIntegrations(on) {
  state.youtube = on.youtube;
  $("#import-form").hidden = !on.youtube;
  $("#swaps").hidden = !(on.youtube && state.admin);
  if (!$("#q").value) showHome();
}
$("#connect-phone").addEventListener("click", connectPhone);
$("#extras").addEventListener("click", openExtras);
$("#swaps").addEventListener("click", openSwaps);

// "Share to crate" from the YouTube app (see share_target in the manifest).
// Only fills in the box: a link alone must never start a download.
const YT_LINK = /https?:\/\/(?:[\w-]+\.)*(?:youtube\.com|youtu\.be)\/[^\s"<>]+/i;
function takeShared() {
  const params = new URLSearchParams(location.search);
  const shared = [params.get("url"), params.get("text"), params.get("title")].filter(Boolean).join(" ");
  if (!shared) return;
  history.replaceState(history.state, "", location.pathname);
  const link = shared.match(YT_LINK)?.[0];
  if (!state.youtube) return;
  if (!link) { toast("That wasn't a YouTube link."); return; }
  show("playlists");
  $("#import-url").value = link;
  toast("Press Pull to add it.");
}

async function boot() {
  paintModes();
  setPlaying(false);
  await showAccount();
  restoreQueue();
  try { applyIntegrations(await L("/integrations")); } catch { showHome(); }
  try {
    for (const j of (await L("/adds")).reverse()) state.adds.set(j.video_id, { status: j.status, message: j.message, slug: j.slug, title: j.title, at: j.at });
    state.playlists = await L("/playlists");
    for (const p of state.playlists) {
      if (p.active_job) state.jobs.set(p.active_job.id, { slug: p.slug, title: p.title, status: p.active_job.status, current: p.active_job.current, total: p.active_job.total, message: p.active_job.message });
    }
    refreshActivity();
  } catch { /* the page still works without history */ }
  listenForEvents();
  takeShared();
  if ("serviceWorker" in navigator) navigator.serviceWorker.register("/listen-sw.js", { scope: "/" }).catch(() => {});
}
boot();
