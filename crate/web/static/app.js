const form = document.getElementById("submit-form");
const urlInput = document.getElementById("url-input");
const statusEl = document.getElementById("submit-status");

function setStatus(text, kind) {
  statusEl.textContent = text;
  statusEl.hidden = !text;
  statusEl.className = "status" + (kind ? " " + kind : "");
}

async function pollJob(jobId, onDone) {
  const resp = await fetch(`/jobs/${jobId}`);
  const job = await resp.json();
  if (job.status === "pending" || job.status === "running") {
    setTimeout(() => pollJob(jobId, onDone), 1500);
    return;
  }
  onDone(job);
}

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  const url = urlInput.value.trim();
  if (!url) return;

  setStatus("Submitting...", "");
  const resp = await fetch("/jobs", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ url }),
  });
  if (!resp.ok) {
    setStatus("Failed to submit job.", "error");
    return;
  }
  const { id } = await resp.json();
  setStatus("Downloading...", "");

  pollJob(id, (job) => {
    if (job.status === "success") {
      setStatus(job.message || "Done.", "success");
      urlInput.value = "";
      location.reload();
    } else {
      setStatus(job.message || "Job failed.", "error");
    }
  });
});

document.querySelectorAll(".sync-toggle").forEach((toggle) => {
  toggle.addEventListener("change", async (e) => {
    const li = e.target.closest(".playlist");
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
    const li = e.target.closest(".playlist");
    const slug = li.dataset.slug;
    const lastChecked = li.querySelector(".last-checked");
    btn.disabled = true;
    btn.textContent = "Checking...";

    const resp = await fetch(`/playlists/${slug}/check`, { method: "POST" });
    const { id } = await resp.json();

    pollJob(id, (job) => {
      btn.disabled = false;
      btn.textContent = "Check now";
      if (job.status === "success") {
        lastChecked.textContent = "just now";
      }
    });
  });
});
