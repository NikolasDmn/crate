// Keeps the page shell installable and quick to open. Music, search and the
// API are never cached: they must always be live.
const SHELL = "crate-listen-shell-v2";
const FILES = ["/", "/static/listen/app.js", "/static/listen/style.css", "/static/icon.svg"];

self.addEventListener("install", (e) => {
  e.waitUntil(caches.open(SHELL).then((c) => c.addAll(FILES).catch(() => {})));
  self.skipWaiting();
});

self.addEventListener("activate", (e) => {
  e.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== SHELL).map((k) => caches.delete(k)))),
  );
  self.clients.claim();
});

self.addEventListener("fetch", (e) => {
  const url = new URL(e.request.url);
  const shell = e.request.method === "GET" && url.origin === location.origin &&
    (url.pathname === "/" || url.pathname.startsWith("/static/listen/"));
  if (!shell) return;
  // Network first, so an upgrade shows up on the next open; the cache is
  // only the fallback when the server can't be reached.
  e.respondWith(
    fetch(e.request)
      .then((res) => {
        // Not the sign-in page, which a signed-out visit is redirected to.
        if (res.ok && !res.redirected) {
          const copy = res.clone();
          caches.open(SHELL).then((c) => c.put(e.request, copy));
        }
        return res;
      })
      .catch(() => caches.match(e.request, { ignoreSearch: true })),
  );
});
