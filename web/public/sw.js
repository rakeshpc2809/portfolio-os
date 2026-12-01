const CACHE_NAME = "portfolio-os-shell-v2";
const SHELL_URLS = ["/", "/index.html", "/manifest.json"];
const MAX_ASSET_CACHE_ENTRIES = 30;

async function trimAssetCache(cache) {
  const keys = await cache.keys();
  const assetKeys = keys.filter((req) => new URL(req.url).pathname.startsWith("/assets/"));
  if (assetKeys.length > MAX_ASSET_CACHE_ENTRIES) {
    const toDelete = assetKeys.slice(0, assetKeys.length - MAX_ASSET_CACHE_ENTRIES);
    await Promise.all(toDelete.map((req) => cache.delete(req)));
  }
}

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches
      .open(CACHE_NAME)
      .then((cache) => cache.addAll(SHELL_URLS))
      .then(() => self.skipWaiting()),
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) =>
        Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k))),
      )
      .then(() => self.clients.claim()),
  );
});

self.addEventListener("fetch", (event) => {
  const req = event.request;
  if (req.method !== "GET") return;

  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  // Never cache /api/** — live ledger & rebalance state must always hit Core Node
  if (url.pathname.startsWith("/api/")) return;

  // Network-first for SPA shell & /assets/*
  if (
    url.pathname === "/" ||
    url.pathname === "/index.html" ||
    url.pathname.startsWith("/assets/") ||
    url.pathname === "/manifest.json"
  ) {
    event.respondWith(
      fetch(req)
        .then((res) => {
          if (res?.ok) {
            const clone = res.clone();
            caches.open(CACHE_NAME).then(async (cache) => {
              await cache.put(req, clone);
              await trimAssetCache(cache);
            });
          }
          return res;
        })
        .catch(() =>
          caches.match(req).then((cached) => {
            if (cached) return cached;
            if (url.pathname.startsWith("/assets/")) {
              return Response.error();
            }
            if (req.mode === "navigate" || url.pathname === "/" || url.pathname === "/index.html") {
              return caches.match("/index.html");
            }
            return Response.error();
          }),
        ),
    );
  }
});
