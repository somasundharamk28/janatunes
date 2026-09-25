// Service worker: lets JanaTunes install as an app, and shows a friendly page when there's no internet.
// Music and song data always come live from the network; nothing else is cached.
const CACHE = "janatunes-offline-v1";
const OFFLINE_FILES = ["/offline.html", "/icons/icon-192.png"];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(CACHE).then((cache) => cache.addAll(OFFLINE_FILES)));
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
  );
  self.clients.claim();
});

self.addEventListener("fetch", (event) => {
  if (event.request.mode !== "navigate") return; // everything except page loads goes straight to the network
  event.respondWith(fetch(event.request).catch(() => caches.match("/offline.html")));
});
