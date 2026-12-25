/*
 * tesmaps offline shell, scoped to ./
 * The phone that serves the page also runs the stream, so the network copy wins: a cached page would be one app
 * update behind. Only hashed ./assets/ files, which never change, come from the cache first.
 */
const CACHE_NAME = "tesmaps-shell-v4";
const NETWORK_TIMEOUT_MS = 3000;
const STATIC_PRECACHE_URLS = [
  "./",
  "./index.html",
  "./audio-worklet.js",
  "./manifest.webmanifest",
  "./favicon.svg"
];

/**
 * Extract relative ./assets/* script, stylesheet and font URLs referenced by index.html
 * so first-load offline launch caches hashed Vite bundles immediately during install.
 */
function extractBundleAssetUrls(html) {
  const urls = new Set();
  const re = /(?:src|href)=["'](\.\/assets\/[^"']+)["']/g;
  let match = re.exec(html);
  while (match !== null) {
    urls.add(match[1]);
    match = re.exec(html);
  }
  return Array.from(urls);
}

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches
      .open(CACHE_NAME)
      .then(async (cache) => {
        await cache.addAll(STATIC_PRECACHE_URLS);
        try {
          const indexResp = await cache.match("./index.html");
          if (indexResp) {
            const html = await indexResp.text();
            const assets = extractBundleAssetUrls(html);
            if (assets.length > 0) {
              await cache.addAll(assets);
            }
          }
        } catch {
          // Best-effort asset discovery
        }
      })
      .then(() => self.skipWaiting())
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) =>
        Promise.all(
          keys
            .filter((key) => key.startsWith("tesmaps-shell-") && key !== CACHE_NAME)
            .map((key) => caches.delete(key))
        )
      )
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  const req = event.request;
  if (req.method !== "GET") return;

  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;
  // Live answers from the phone app: a cached copy would undo a transport switch or refuse a new code.
  if (url.pathname.endsWith("/transport.json") || url.pathname.endsWith("/code.json")) return;

  event.respondWith(
    caches.open(CACHE_NAME).then(async (cache) => {
      const cached = await cache.match(req, { ignoreSearch: req.mode === "navigate" });
      if (cached && url.pathname.includes("/assets/")) return cached;

      const networkFetch = fetch(req)
        .then((resp) => {
          if (resp && resp.ok && resp.type === "basic") {
            void cache.put(req, resp.clone());
          }
          return resp;
        })
        .catch(() => null);
      event.waitUntil(networkFetch);

      const fresh = await (cached
        ? Promise.race([networkFetch, new Promise((resolve) => setTimeout(resolve, NETWORK_TIMEOUT_MS, null))])
        : networkFetch);
      if (fresh && (fresh.ok || !cached)) return fresh;
      if (cached) return cached;

      if (req.mode === "navigate") {
        const fallback = await cache.match("./index.html");
        if (fallback) return fallback;
      }

      return new Response("Offline", { status: 503, statusText: "Offline" });
    })
  );
});
