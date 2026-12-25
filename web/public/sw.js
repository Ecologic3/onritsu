// The build id and asset list are filled in by vite.config.ts.
const CACHE_PREFIX = 'onritsu-shell-';
const CACHE_NAME = CACHE_PREFIX + '__BUILD__';
const SHELL_URLS = [
  '/',
  '/theme.js',
  '/manifest.webmanifest',
  '/icon.svg',
  '/icon-192.png',
  '/icon-512.png',
];
const ASSET_URLS = ['__ASSETS__'];

self.addEventListener('install', (event) => {
  // A failed download keeps the previous version and its cache in place.
  event.waitUntil(
    caches
      .open(CACHE_NAME)
      .then((cache) =>
        cache.addAll(
          [...SHELL_URLS, ...ASSET_URLS].map((url) => new Request(url, { cache: 'reload' })),
        ),
      )
      .then(() => self.skipWaiting()),
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) =>
        Promise.all(
          keys
            .filter((k) => k.startsWith(CACHE_PREFIX) && k !== CACHE_NAME)
            .map((k) => caches.delete(k)),
        ),
      )
      .then(() => self.clients.claim()),
  );
});

function fromCache(url) {
  return caches.open(CACHE_NAME).then((cache) => cache.match(url));
}

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;

  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  // Never intercept or cache API calls, audio streams, covers, or auth endpoints.
  if (url.pathname === '/api' || url.pathname.startsWith('/api/')) return;

  // Navigation: network-first, the cached shell only when the server is unreachable.
  if (req.mode === 'navigate') {
    event.respondWith(
      fetch(req).catch(() =>
        fromCache('/').then((m) => m || new Response('Offline', { status: 503 })),
      ),
    );
    return;
  }

  // Files of this build never change: cache-first.
  if (ASSET_URLS.includes(url.pathname) || SHELL_URLS.includes(url.pathname)) {
    event.respondWith(fromCache(url.pathname).then((cached) => cached || fetch(req)));
  }
});
