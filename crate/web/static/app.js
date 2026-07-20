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

// --- submit form ---

const form = document.getElementById("submit-form");
const urlInput = document.getElementById("url-input");
const submitDeck = document.getElementById("submit-deck");

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  const url = urlInput.value.trim();
  if (!url) return;

  submitDeck.hidden = false;
  document.getElementById("submit-deck-title").textContent = "resolving playlist…";
  document.getElementById("submit-deck-counter").textContent = "000/000";
  document.getElementById("submit-deck-message").textContent = "";
  document.getElementById("submit-deck-message").className = "deck-message";
  setMeter(document.getElementById("submit-deck-meter"), 0, SEGMENTS);

  const resp = await fetch("/jobs", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ url }),
  });
  if (!resp.ok) {
    document.getElementById("submit-deck-message").textContent = "Couldn't submit that -- check the url.";
    document.getElementById("submit-deck-message").className = "deck-message error";
    return;
  }
  const { id } = await resp.json();

  pollJob(id, submitDeck, {
    onDone: (job) => {
      document.getElementById("submit-deck-title").textContent =
        job.status === "success" ? "done" : "failed";
      if (job.status === "success") {
        urlInput.value = "";
        setTimeout(() => location.reload(), 900);
      }
    },
  });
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
        deck.querySelector(".deck-title").textContent =
          job.status === "success" ? "up to date" : "check failed";
        if (job.status === "success") lastChecked.textContent = "just now";
      },
    });
  });
});
