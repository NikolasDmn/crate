const SEGMENTS = 20;

function buildMeter(el) {
  if (el.childElementCount === SEGMENTS) return;
  el.innerHTML = "";
  for (let i = 0; i < SEGMENTS; i++) {
    const seg = document.createElement("span");
    seg.className = "seg";
    el.appendChild(seg);
  }
}

function setMeter(el, current, total) {
  buildMeter(el);
  const frac = total > 0 ? current / total : 0;
  const on = Math.round(frac * SEGMENTS);
  [...el.children].forEach((seg, i) => seg.classList.toggle("on", i < on));
}

async function pollJob(jobId, deck, { onDone } = {}) {
  const meter = deck.querySelector(".meter");
  const message = deck.querySelector(".deck-message");
  const counter = deck.querySelector(".counter");

  const resp = await fetch(`/jobs/${jobId}`);
  const job = await resp.json();

  if (job.total) {
    counter.textContent = `${String(job.current || 0).padStart(3, "0")}/${String(job.total).padStart(3, "0")}`;
    setMeter(meter, job.current || 0, job.total);
    meter.classList.toggle("pulse", job.status === "running");
  }
  if (job.message) message.textContent = job.message;
  message.className = "deck-message";

  if (job.status === "pending" || job.status === "running") {
    setTimeout(() => pollJob(jobId, deck, { onDone }), 1200);
    return;
  }

  message.classList.add(job.status === "error" ? "error" : "success");
  if (job.total) setMeter(meter, job.total, job.total);
  meter.classList.remove("pulse");
  if (onDone) onDone(job);
}

// --- submit form (single url, or a batch -- one per line) ---

const form = document.getElementById("submit-form");
const urlInput = document.getElementById("url-input");
const submitDeck = document.getElementById("submit-deck");
const bulkQueue = document.getElementById("bulk-queue");

urlInput.addEventListener("input", () => {
  const lines = urlInput.value.split("\n").length;
  urlInput.rows = Math.min(Math.max(lines, 1), 6);
});

async function submitOne(url) {
  const resp = await fetch("/jobs", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ url }),
  });
  if (!resp.ok) return null;
  return (await resp.json()).id;
}

async function runSingle(url) {
  submitDeck.hidden = false;
  document.getElementById("submit-deck-title").textContent = "resolving playlist…";
  document.getElementById("submit-deck-counter").textContent = "000/000";
  document.getElementById("submit-deck-message").textContent = "";
  document.getElementById("submit-deck-message").className = "deck-message";
  setMeter(document.getElementById("submit-deck-meter"), 0, SEGMENTS);

  const jobId = await submitOne(url);
  if (!jobId) {
    document.getElementById("submit-deck-message").textContent = "Couldn't submit that -- check the url.";
    document.getElementById("submit-deck-message").className = "deck-message error";
    return;
  }

  pollJob(jobId, submitDeck, {
    onDone: (job) => {
      document.getElementById("submit-deck-title").textContent =
        job.status === "success" ? "done" : "failed";
      if (job.status === "success") {
        setTimeout(() => location.reload(), 900);
      }
    },
  });
}

async function runBatch(urls) {
  bulkQueue.hidden = false;
  bulkQueue.innerHTML = "";
  const items = urls.map((url) => {
    const li = document.createElement("li");
    li.className = "bulk-item";
    li.innerHTML = `<span class="led led-off"></span><span class="bulk-item-url">${url}</span><span class="bulk-item-status">queued</span>`;
    bulkQueue.appendChild(li);
    return { url, li, status: li.querySelector(".bulk-item-status"), led: li.querySelector(".led") };
  });

  // Sequential on purpose: keeps this simple, avoids hammering yt-dlp/CPU
  // with N simultaneous downloads from one paste.
  for (const item of items) {
    item.status.textContent = "starting…";
    item.led.className = "led led-on";
    const jobId = await submitOne(item.url);
    if (!jobId) {
      item.status.textContent = "couldn't submit";
      item.li.className = "bulk-item error";
      continue;
    }
    await new Promise((resolve) => {
      pollJob(jobId, _wrapForPoll(item), {
        onDone: (job) => {
          item.status.textContent = job.message || (job.status === "success" ? "done" : "failed");
          item.li.className = `bulk-item ${job.status === "success" ? "success" : "error"}`;
          item.led.className = "led led-off";
          resolve();
        },
      });
    });
  }
  setTimeout(() => location.reload(), 900);
}

// pollJob expects .meter/.deck-message/.counter under the element it's
// given -- bulk items don't have those, so give it an invisible scratch
// node instead of rebuilding pollJob just for this one caller.
function _wrapForPoll(item) {
  if (!item._scratch) {
    item._scratch = document.createElement("div");
    item._scratch.style.display = "none";
    item._scratch.innerHTML =
      '<span class="deck-title"></span><span class="counter"></span><div class="meter"></div><p class="deck-message"></p>';
    item.li.appendChild(item._scratch);
  }
  return item._scratch;
}

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  const urls = urlInput.value
    .split("\n")
    .map((u) => u.trim())
    .filter(Boolean);
  if (urls.length === 0) return;

  urlInput.value = "";
  urlInput.rows = 1;

  if (urls.length === 1) {
    runSingle(urls[0]);
  } else {
    runBatch(urls);
  }
});

// --- per-playlist sync toggle + check now ---

document.querySelectorAll(".sync-toggle").forEach((toggle) => {
  toggle.addEventListener("change", async (e) => {
    const li = e.target.closest(".spine");
    const slug = li.dataset.slug;
    await fetch(`/playlists/${slug}/sync`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ enabled: e.target.checked }),
    });
    li.dataset.synced = e.target.checked ? "true" : "false";
    applyShelfView();
  });
});

document.querySelectorAll(".check-now").forEach((btn) => {
  btn.addEventListener("click", async (e) => {
    const li = e.target.closest(".spine");
    const slug = li.dataset.slug;
    const deck = li.querySelector(".deck-inline");
    const lastChecked = li.querySelector(".last-checked");

    btn.disabled = true;
    btn.textContent = "checking…";
    deck.hidden = false;
    deck.querySelector(".deck-title").textContent = "checking for new tracks…";
    deck.querySelector(".deck-message").textContent = "";
    deck.querySelector(".deck-message").className = "deck-message";
    setMeter(deck.querySelector(".meter"), 0, SEGMENTS);

    const resp = await fetch(`/playlists/${slug}/check`, { method: "POST" });
    const { id } = await resp.json();

    pollJob(id, deck, {
      onDone: (job) => {
        btn.disabled = false;
        btn.textContent = "check now";
        if (job.status === "success") {
          lastChecked.textContent = "just now";
          if (!job.total) {
            // Nothing new to download -- collapse the bar instead of
            // leaving an empty, permanently "finished" progress box.
            deck.hidden = true;
            return;
          }
        }
        deck.querySelector(".deck-title").textContent =
          job.status === "success" ? "up to date" : "check failed";
      },
    });
  });
});

document.querySelectorAll(".remove-playlist").forEach((btn) => {
  btn.addEventListener("click", async (e) => {
    const li = e.target.closest(".spine");
    const slug = li.dataset.slug;
    const title = li.querySelector(".spine-title").textContent;
    if (!confirm(`Stop tracking "${title}"? Downloaded files are kept.`)) return;

    btn.disabled = true;
    const resp = await fetch(`/playlists/${slug}`, { method: "DELETE" });
    if (resp.ok) {
      li.remove();
    } else {
      btn.disabled = false;
    }
  });
});

// --- live updates: SSE for scheduler-triggered activity + cross-tab state,
// plus resuming an in-flight job's progress on page reload. Purely additive
// on top of the polling above -- doesn't touch the submit/check-now flows,
// which keep handling their own initiator's feedback directly. ---

function humanizeClient(iso) {
  if (!iso) return "never checked";
  const seconds = (Date.now() - new Date(iso).getTime()) / 1000;
  if (seconds < 60) return "just now";
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
  if (seconds < 86400) return `${Math.floor(seconds / 3600)}h ago`;
  if (seconds < 30 * 86400) return `${Math.floor(seconds / 86400)}d ago`;
  return new Date(iso).toLocaleDateString(undefined, { day: "2-digit", month: "short", year: "numeric" });
}

setInterval(() => {
  document.querySelectorAll(".last-checked[data-checked-iso]").forEach((el) => {
    if (el.dataset.checkedIso) el.textContent = humanizeClient(el.dataset.checkedIso);
  });
}, 30000);

function renderJobIntoDeck(li, job) {
  const deck = li.querySelector(".deck-inline");
  const btn = li.querySelector(".check-now");

  const finished = job.status === "success" || job.status === "error";

  if (finished && job.status === "success") {
    li.querySelector(".last-checked").textContent = "just now";
  }

  if (finished && job.status === "success" && !job.total) {
    // Nothing new found -- don't leave an empty, permanently "finished"
    // progress box sitting under the playlist.
    deck.hidden = true;
    btn.disabled = false;
    btn.textContent = "check now";
    return;
  }

  deck.hidden = false;

  const meter = deck.querySelector(".meter");
  const message = deck.querySelector(".deck-message");
  const counter = deck.querySelector(".counter");
  const title = deck.querySelector(".deck-title");

  if (job.total) {
    counter.textContent = `${String(job.current || 0).padStart(3, "0")}/${String(job.total).padStart(3, "0")}`;
    setMeter(meter, job.current || 0, job.total);
  }
  if (job.message) message.textContent = job.message;

  meter.classList.toggle("pulse", !finished);
  title.textContent = finished
    ? job.status === "success"
      ? "done"
      : "failed"
    : job.total
      ? "downloading…"
      : "checking for new tracks…";
  message.className = "deck-message" + (finished ? ` ${job.status === "error" ? "error" : "success"}` : "");

  btn.disabled = !finished;
  btn.textContent = finished ? "check now" : "syncing…";
}

function upsertSpineFromPlaylist(p) {
  const li = document.querySelector(`.spine[data-slug="${p.slug}"]`);
  if (!li) return; // new playlist appearing for another tab -- picked up on next reload
  li.querySelector(".spine-meta .counter").textContent = String(p.track_count).padStart(3, "0");
  const lastChecked = li.querySelector(".last-checked");
  lastChecked.dataset.checkedIso = p.last_checked_iso || "";
  lastChecked.textContent = p.last_checked;
  li.querySelector(".sync-toggle").checked = p.synced;

  li.dataset.trackCount = p.track_count;
  li.dataset.lastCheckedIso = p.last_checked_iso || "";
  li.dataset.synced = p.synced ? "true" : "false";
  applyShelfView();
}

if (window.EventSource) {
  const source = new EventSource("/events");
  source.onmessage = (e) => {
    const event = JSON.parse(e.data);
    if (event.type === "job" && event.slug) {
      const li = document.querySelector(`.spine[data-slug="${event.slug}"]`);
      if (li) renderJobIntoDeck(li, event);
    } else if (event.type === "playlist") {
      upsertSpineFromPlaylist(event);
    }
  };
}

// Resume any job that was already running when this page loaded (server
// stamped it onto the spine's data-job-* attributes) -- SSE carries it
// forward from here.
document.querySelectorAll(".spine[data-job-id]").forEach((li) => {
  renderJobIntoDeck(li, {
    status: li.dataset.jobStatus,
    current: Number(li.dataset.jobCurrent) || 0,
    total: Number(li.dataset.jobTotal) || 0,
    message: li.dataset.jobMessage || "",
  });
});

// --- sort / filter / group-by-sync-state ---

const shelfSearch = document.getElementById("shelf-search");
const shelfSort = document.getElementById("shelf-sort");
const playlistList = document.getElementById("playlist-list");

function shelfCompare(sortKey) {
  return (a, b) => {
    if (sortKey === "title") return a.dataset.title.localeCompare(b.dataset.title);
    if (sortKey === "tracks") return Number(b.dataset.trackCount) - Number(a.dataset.trackCount);
    if (sortKey === "checked") {
      return new Date(b.dataset.lastCheckedIso || 0) - new Date(a.dataset.lastCheckedIso || 0);
    }
    return new Date(b.dataset.createdAt) - new Date(a.dataset.createdAt); // "added" (default)
  };
}

function applyShelfView() {
  if (!playlistList) return;
  const spines = [...playlistList.querySelectorAll(".spine")];
  if (spines.length === 0) return;

  const query = (shelfSearch?.value || "").trim().toLowerCase();
  const compare = shelfCompare(shelfSort?.value || "added");

  spines.forEach((li) => {
    li.hidden = query && !li.dataset.title.toLowerCase().includes(query);
  });

  const synced = spines.filter((li) => li.dataset.synced === "true").sort(compare);
  const oneOff = spines.filter((li) => li.dataset.synced !== "true").sort(compare);

  playlistList.querySelectorAll(".shelf-divider").forEach((el) => el.remove());

  const frag = document.createDocumentFragment();
  const addGroup = (label, items) => {
    if (items.length === 0) return;
    const divider = document.createElement("li");
    divider.className = "shelf-divider";
    divider.textContent = `${label} (${items.length})`;
    frag.appendChild(divider);
    items.forEach((li) => frag.appendChild(li));
  };
  addGroup("synced", synced);
  addGroup("one-off", oneOff);
  playlistList.appendChild(frag);
}

shelfSearch?.addEventListener("input", applyShelfView);
shelfSort?.addEventListener("change", applyShelfView);
applyShelfView();
