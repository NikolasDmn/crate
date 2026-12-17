// crate listen: search the library and YouTube Music together, play, and add
// to playlists. No build step. Everything from the network goes in with
// textContent / attributes, never innerHTML, since YouTube titles are not ours.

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
  check: "m5 12.5 4.5 4.5L19 7.5",
  back: "M15 5l-7 7 7 7",
};
function icon(name, stroke = false) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
  path.setAttribute("d", ICON[name]);
  if (stroke) {
    path.setAttribute("fill", "none");
    path.setAttribute("stroke", "currentColor");
    path.setAttribute("stroke-width", "2.4");
    path.setAttribute("stroke-linecap", "round");
    path.setAttribute("stroke-linejoin", "round");
  }
  svg.append(path);
  return svg;
}

async function api(path, opts = {}) {
  const res = await fetch(`/listen/api${path}`, {
    headers: { "Content-Type": "application/json" },
    ...opts,
    body: opts.body ? JSON.stringify(opts.body) : undefined,
  });
  if (!res.ok) {
    let detail = "";
    try { detail = (await res.json()).detail; } catch { /* not json */ }
    throw new Error(detail || `Something went wrong (${res.status})`);
  }
  return res.json();
}

const fmt = (s) => {
  if (!isFinite(s) || s < 0) s = 0;
  return `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, "0")}`;
};

// --- state ---------------------------------------------------------------

const state = {
  queue: [],
  index: -1,
  playing: false,
  adds: new Map(), // video_id -> {status, message, slug, title}
  addTarget: null, // the track the add sheet is open for
};

// --- toast ---------------------------------------------------------------

let toastTimer;
function toast(text) {
  const el = $("#toast");
  el.textContent = text;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (el.hidden = true), 3200);
}

// --- art -------------------------------------------------------------------

function art(url, cls = "art") {
  // No image (or one that fails) is a plain placeholder block, not a broken-image icon.
  const blank = () => h("span", { class: `${cls} noart` });
  if (!url) return blank();
  const img = h("img", { class: cls, alt: "", loading: "lazy", decoding: "async", src: url });
  img.addEventListener("error", () => img.replaceWith(blank()));
  return img;
}

// --- chips: the status of a YouTube song being added ------------------------

const CHIP_TEXT = {
  queued: "Queued",
  matching: "Checking library",
  downloading: "Downloading",
  added: "Added",
  error: "Failed",
};

function chipFor(videoId) {
  const add = state.adds.get(videoId);
  if (!add) return null;
  return h("span", { class: `chip chip-${add.status}`, title: add.message || "" }, CHIP_TEXT[add.status] || add.status);
}

function refreshChips(videoId) {
  for (const slot of document.querySelectorAll(`[data-chip="${videoId}"]`)) {
    slot.replaceChildren(...[chipFor(videoId)].filter(Boolean));
  }
  renderQueueBadge();
  if (!$("#view-queue").hidden) renderQueue();
}

function setAdd(videoId, patch) {
  state.adds.set(videoId, { ...(state.adds.get(videoId) || {}), ...patch });
  refreshChips(videoId);
}

// --- rows and cards ----------------------------------------------------------

function subtitle(t) {
  return [t.artist, t.album].filter(Boolean).join(" · ");
}

function songRow(track, list, i) {
  const slot = h("span", { class: "chip-slot", "data-chip": track.video_id || "" });
  if (track.video_id) slot.append(...[chipFor(track.video_id)].filter(Boolean));
  return h(
    "li",
    { class: "row", "data-id": track.id },
    h(
      "button",
      { class: "row-main", onclick: () => playList(list, i) },
      art(track.art),
      h(
        "span",
        { class: "row-text" },
        h("b", {}, track.title),
        h(
          "span",
          {},
          track.owned && track.source !== "crate" ? h("i", { class: "own" }, "In library") : null,
          [subtitle(track), track.duration_ms ? fmt(track.duration_ms / 1000) : ""].filter(Boolean).join(" · "),
        ),
      ),
    ),
    slot,
    h("button", { class: "icon-btn add-btn", "aria-label": "Add to playlist", onclick: () => openSheet(track) }, icon("plus")),
  );
}

function songList(tracks) {
  return h("ul", { class: "rows" }, tracks.map((t, i) => songRow(t, tracks, i)));
}

function albumCard(a) {
  return h(
    "button",
    { class: "card", onclick: () => openAlbum(a) },
    art(a.art, "art sq"),
    h("b", {}, a.title),
    h("span", {}, [a.artist, a.year].filter(Boolean).join(" · ")),
    a.owned ? h("span", { class: "badge small" }, "In library") : null,
  );
}

function artistCard(a) {
  return h(
    "button",
    { class: "card artist", onclick: () => { $("#q").value = a.name; runSearch(a.name); } },
    art(a.art, "art round"),
    h("b", {}, a.name),
  );
}

// --- search ---------------------------------------------------------------------

let searchSeq = 0;
async function runSearch(term) {
  term = term.trim();
  const box = $("#results");
  if (term.length < 2) {
    box.replaceChildren(h("p", { class: "hint" }, "Search your library and YouTube Music together. Songs you already own come first."));
    return;
  }
  const seq = ++searchSeq;
  box.replaceChildren(h("p", { class: "hint" }, "Searching…"));
  let data;
  try {
    data = await api(`/search?q=${encodeURIComponent(term)}`);
  } catch (err) {
    if (seq === searchSeq) box.replaceChildren(h("p", { class: "hint error" }, err.message));
    return;
  }
  if (seq !== searchSeq) return;
  const parts = [];
  if (data.unavailable.length) {
    const names = { library: "Your library", youtube: "YouTube Music" };
    parts.push(h("p", { class: "hint warn" }, `${data.unavailable.map((u) => names[u]).join(" and ")} didn't answer, so these results are partial.`));
  }
  if (data.songs.length) parts.push(h("h2", {}, "Songs"), songList(data.songs));
  if (data.albums.length) parts.push(h("h2", {}, "Albums"), h("div", { class: "shelf" }, data.albums.map(albumCard)));
  if (data.artists.length) parts.push(h("h2", {}, "Artists"), h("div", { class: "shelf" }, data.artists.map(artistCard)));
  if (!parts.length || (data.unavailable.length && parts.length === 1)) parts.push(h("p", { class: "hint" }, "Nothing found."));
  box.replaceChildren(...parts);
}

let searchTimer;
$("#search-form").addEventListener("submit", (e) => { e.preventDefault(); runSearch($("#q").value); $("#q").blur(); });
$("#q").addEventListener("input", (e) => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(() => runSearch(e.target.value), 380);
});

// --- detail pages (album, playlist) ------------------------------------------------------

function openDetail({ title, sub, cover, tracks, extra }) {
  const el = $("#detail");
  el.replaceChildren(
    h("header", { class: "top detail-top" }, h("button", { class: "icon-btn", "aria-label": "Back", onclick: closeDetail }, icon("back", true)), h("span", {}, title)),
    h(
      "div",
      { class: "hero" },
      art(cover, "art sq hero-art"),
      h("h1", {}, title),
      h("p", {}, sub || ""),
      tracks.length ? h("button", { class: "play-all", onclick: () => playList(tracks, 0) }, icon("play"), "Play") : null,
      extra,
    ),
    tracks.length ? songList(tracks) : h("p", { class: "hint" }, "Nothing here yet."),
  );
  el.hidden = false;
  el.scrollTop = 0;
}
function closeDetail() { $("#detail").hidden = true; }

async function openAlbum(a) {
  try {
    const data = await api(`/album/${encodeURIComponent(a.id)}`);
    openDetail({ title: data.title, sub: [data.artist, data.year].filter(Boolean).join(" · "), cover: data.art, tracks: data.songs });
  } catch (err) { toast(err.message); }
}

async function openPlaylist(p) {
  try {
    const tracks = await api(`/playlists/${encodeURIComponent(p.slug)}/tracks`);
    openDetail({ title: p.title, sub: `${tracks.length} song${tracks.length === 1 ? "" : "s"}`, cover: p.cover, tracks });
  } catch (err) { toast(err.message); }
}

// --- playlists view ------------------------------------------------------------------

async function renderPlaylists() {
  const box = $("#playlists");
  let lists;
  try { lists = await api("/playlists"); } catch (err) { box.replaceChildren(h("p", { class: "hint error" }, err.message)); return; }
  box.replaceChildren(
    ...lists.map((p) =>
      h("button", { class: "card tile", onclick: () => openPlaylist(p) }, art(p.cover, "art sq"), h("b", {}, p.title), h("span", {}, `${p.track_count} song${p.track_count === 1 ? "" : "s"}`)),
    ),
    h("button", { class: "card tile new", onclick: newPlaylistFromTab }, h("span", { class: "plus" }, icon("plus")), h("b", {}, "New playlist")),
  );
}

async function newPlaylistFromTab() {
  const name = prompt("Name for the new playlist");
  if (!name) return;
  try { await api("/playlists", { method: "POST", body: { title: name } }); renderPlaylists(); }
  catch (err) { toast(err.message); }
}

// --- queue view ----------------------------------------------------------------------------

function renderQueueBadge() {
  const busy = [...state.adds.values()].filter((a) => !["added", "error"].includes(a.status)).length;
  const badge = $("#queue-badge");
  badge.hidden = !busy;
  badge.textContent = busy;
}

function renderQueue() {
  const box = $("#queue");
  const parts = [];
  const adds = [...state.adds.entries()];
  if (adds.length) {
    parts.push(
      h("h2", {}, "Adding to playlists"),
      h(
        "ul",
        { class: "rows" },
        adds.reverse().map(([vid, a]) =>
          h("li", { class: "row" }, h("div", { class: "row-main static" }, h("span", { class: "row-text" }, h("b", {}, a.title || vid), h("span", {}, a.message || "")), chipFor(vid))),
        ),
      ),
    );
  }
  if (state.queue.length) {
    parts.push(
      h("h2", {}, "Up next"),
      h(
        "ul",
        { class: "rows" },
        state.queue.map((t, i) =>
          h("li", { class: `row${i === state.index ? " current" : ""}` }, h("button", { class: "row-main", onclick: () => play(i) }, art(t.art), h("span", { class: "row-text" }, h("b", {}, t.title), h("span", {}, subtitle(t))))),
        ),
      ),
    );
  }
  if (!parts.length) parts.push(h("p", { class: "hint" }, "Nothing queued. Tap a song to start."));
  box.replaceChildren(...parts);
}

// --- add to playlist sheet --------------------------------------------------------------------------

async function openSheet(track) {
  state.addTarget = track;
  $("#sheet-song").textContent = `${track.title}${track.artist ? " · " + track.artist : ""}`;
  $("#sheet").hidden = false;
  const list = $("#sheet-list");
  list.replaceChildren(h("li", { class: "hint" }, "Loading…"));
  try {
    const lists = await api("/playlists");
    list.replaceChildren(
      ...lists.map((p) =>
        h("li", {}, h("button", { class: "sheet-item", onclick: () => addTo(p) }, art(p.cover, "art"), h("span", { class: "row-text" }, h("b", {}, p.title), h("span", {}, `${p.track_count} songs`)))),
      ),
    );
    if (!lists.length) list.replaceChildren(h("li", { class: "hint" }, "No playlists yet. Make one below."));
  } catch (err) { list.replaceChildren(h("li", { class: "hint error" }, err.message)); }
}
function closeSheet() { $("#sheet").hidden = true; }
$("#sheet-back").addEventListener("click", closeSheet);

async function addTo(playlist) {
  const track = state.addTarget;
  closeSheet();
  if (!track) return;
  const body = track.item_id ? { item_id: track.item_id } : { video_id: track.video_id };
  try {
    const res = await api(`/playlists/${encodeURIComponent(playlist.slug)}/add`, { method: "POST", body });
    if (res.status === "queued") {
      setAdd(track.video_id, { status: "queued", message: `to ${playlist.title}`, slug: playlist.slug, title: track.title });
      toast(`Queued for ${playlist.title}`);
    } else {
      toast(res.status === "already" ? `Already in ${playlist.title}` : `Added to ${playlist.title}`);
    }
  } catch (err) { toast(err.message); }
}

$("#sheet-new").addEventListener("submit", async (e) => {
  e.preventDefault();
  const name = $("#sheet-name").value.trim();
  if (!name) return;
  try {
    const created = await api("/playlists", { method: "POST", body: { title: name } });
    $("#sheet-name").value = "";
    await addTo(created);
  } catch (err) { toast(err.message); }
});

// --- playback ------------------------------------------------------------------------------------------

const audio = $("#audio");
let yt = null; // YT.Player
let ytReady = null;

function loadYT() {
  if (ytReady) return ytReady;
  ytReady = new Promise((resolve, reject) => {
    window.onYouTubeIframeAPIReady = () => resolve();
    const s = h("script", { src: "https://www.youtube.com/iframe_api" });
    s.addEventListener("error", () => { ytReady = null; reject(new Error("YouTube's player didn't load")); });
    document.head.append(s);
  });
  return ytReady;
}

function current() { return state.queue[state.index]; }

function stopAll() {
  audio.pause();
  audio.removeAttribute("src");
  if (yt && yt.stopVideo) yt.stopVideo();
}

async function play(i) {
  if (i < 0 || i >= state.queue.length) return;
  state.index = i;
  const t = current();
  stopAll();
  paintTrack();
  if (t.source === "youtube") {
    try {
      await loadYT();
      if (state.queue[state.index] !== t) return; // moved on while loading
      if (!yt) {
        yt = new YT.Player("yt-host", {
          width: "100%", height: "100%", videoId: t.video_id,
          playerVars: { playsinline: 1, autoplay: 1, rel: 0, origin: location.origin },
          events: { onReady: (e) => e.target.playVideo(), onStateChange: onYtState, onError: onYtError },
        });
      } else {
        yt.loadVideoById(t.video_id);
      }
    } catch (err) { toast(err.message); }
  } else {
    audio.src = t.src;
    audio.play().catch(() => toast("Couldn't play that song."));
  }
  if (!$("#view-queue").hidden) renderQueue();
}

function playList(tracks, i) {
  state.queue = tracks.slice();
  play(i);
  openPlayer();
}

function onYtState(e) {
  if (current()?.source !== "youtube") return;
  if (e.data === 1) setPlaying(true);
  else if (e.data === 2) setPlaying(false);
  else if (e.data === 0) next();
}
function onYtError() { toast("YouTube won't play that one here. Add it to a playlist to hear it."); next(); }

function next() { if (state.index + 1 < state.queue.length) play(state.index + 1); else setPlaying(false); }
function prev() {
  if (pos() > 4) return seekTo(0);
  if (state.index > 0) play(state.index - 1);
}

const isYt = () => current()?.source === "youtube";
const pos = () => (isYt() ? (yt?.getCurrentTime?.() ?? 0) : audio.currentTime || 0);
const dur = () => (isYt() ? (yt?.getDuration?.() ?? 0) : audio.duration || 0);
function seekTo(s) { if (isYt()) yt?.seekTo?.(s, true); else audio.currentTime = s; }
function toggle() {
  if (!current()) return;
  if (isYt()) { state.playing ? yt?.pauseVideo?.() : yt?.playVideo?.(); }
  else if (audio.paused) audio.play(); else audio.pause();
}

audio.addEventListener("play", () => setPlaying(true));
audio.addEventListener("pause", () => { if (!isYt()) setPlaying(false); });
audio.addEventListener("ended", next);
audio.addEventListener("error", () => { if (audio.src) { toast("Couldn't play that song."); } });

function setPlaying(on) {
  state.playing = on;
  for (const b of [$("#toggle"), $("#mini-toggle")]) b.replaceChildren(icon(on ? "pause" : "play"));
  if ("mediaSession" in navigator) navigator.mediaSession.playbackState = on ? "playing" : "paused";
}

function paintTrack() {
  const t = current();
  if (!t) return;
  $("#mini").hidden = false;
  document.body.classList.add("has-mini");
  for (const [id, img] of [["mini-art", t.art], ["player-art", t.art]]) {
    const el = $(`#${id}`);
    el.classList.toggle("noart", !img);
    if (img) el.src = img; else el.removeAttribute("src");
    el.onerror = () => { el.removeAttribute("src"); el.classList.add("noart"); };
  }
  $("#mini-title").textContent = $("#player-title").textContent = t.title;
  $("#mini-artist").textContent = $("#player-artist").textContent = t.artist || "";
  $("#player-note").textContent = t.source === "youtube" ? "Playing from YouTube while this page is open. Add it to a playlist to keep it." : "";
  document.body.classList.toggle("yt-playing", t.source === "youtube");
  if ("mediaSession" in navigator) {
    navigator.mediaSession.metadata = new MediaMetadata({
      title: t.title, artist: t.artist || "", album: t.album || "",
      artwork: t.art ? [{ src: new URL(t.art, location.href).href }] : [],
    });
  }
}

if ("mediaSession" in navigator) {
  navigator.mediaSession.setActionHandler("play", toggle);
  navigator.mediaSession.setActionHandler("pause", toggle);
  navigator.mediaSession.setActionHandler("previoustrack", prev);
  navigator.mediaSession.setActionHandler("nexttrack", next);
}

setInterval(() => {
  const d = dur(), p = pos();
  if (!current()) return;
  $("#mini-bar").style.width = d ? `${(p / d) * 100}%` : "0";
  if (!$("#player").hidden && !seeking) {
    $("#seek").value = d ? Math.round((p / d) * 1000) : 0;
    $("#t-pos").textContent = fmt(p);
    $("#t-dur").textContent = fmt(d);
  }
}, 500);

let seeking = false;
$("#seek").addEventListener("input", () => { seeking = true; $("#t-pos").textContent = fmt((dur() * $("#seek").value) / 1000); });
$("#seek").addEventListener("change", () => { seekTo((dur() * $("#seek").value) / 1000); seeking = false; });
for (const id of ["toggle", "mini-toggle"]) $(`#${id}`).addEventListener("click", toggle);
$("#next").addEventListener("click", next);
$("#prev").addEventListener("click", prev);
$("#player-add").addEventListener("click", () => current() && openSheet(current()));

function openPlayer() { $("#player").hidden = false; document.body.classList.add("player-open"); }
function closePlayer() { $("#player").hidden = true; document.body.classList.remove("player-open"); }
$("#mini-open").addEventListener("click", openPlayer);
$("#player-close").addEventListener("click", closePlayer);

// --- navigation ------------------------------------------------------------------------------------------

function show(view) {
  for (const v of document.querySelectorAll(".view")) v.hidden = v.id !== `view-${view}`;
  for (const b of document.querySelectorAll("#nav button")) b.classList.toggle("on", b.dataset.view === view);
  closeDetail();
  if (view === "playlists") renderPlaylists();
  if (view === "queue") renderQueue();
}
$("#nav").addEventListener("click", (e) => {
  const b = e.target.closest("button[data-view]");
  if (b) { closePlayer(); show(b.dataset.view); }
});

// --- live updates ---------------------------------------------------------------------------------------------

function listenForJobs() {
  const es = new EventSource("/events");
  es.onmessage = (m) => {
    let ev;
    try { ev = JSON.parse(m.data); } catch { return; }
    if (ev.type !== "add") return;
    const known = state.adds.get(ev.video_id) || {};
    setAdd(ev.video_id, { status: ev.status, message: ev.message, slug: ev.slug, title: known.title });
    if (ev.status === "added") toast(ev.message);
    if (ev.status === "error") toast(`Couldn't add that song: ${ev.message}`);
  };
}

async function boot() {
  try {
    for (const j of (await api("/adds")).reverse()) {
      state.adds.set(j.video_id, { status: j.status, message: j.message, slug: j.slug });
    }
    renderQueueBadge();
  } catch { /* the page still works without history */ }
  listenForJobs();
  setPlaying(false);
  if ("serviceWorker" in navigator) navigator.serviceWorker.register("/listen-sw.js", { scope: "/listen" }).catch(() => {});
}
boot();
