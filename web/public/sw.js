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

// Songs that are kept on this device, see src/lib/keep.svelte.ts.
const KEEP = 'onritsu-keep';
const ANSWER_MS = 4000;
// Until it is known, so that the first song of a page without the server is not missed.
let keeping = true;

function checkKeep() {
  return caches.has(KEEP).then((has) => {
    keeping = has;
  });
}
void checkKeep();
self.addEventListener('message', (event) => {
  if (event.data === 'keep') event.waitUntil(checkKeep());
});

/** The answer of the server, or what is here when it does not come. */
function orKept(req, kept) {
  if (!kept) return fetch(req);
  const late = new Promise((_, reject) => setTimeout(reject, ANSWER_MS));
  return Promise.race([fetch(req), late])
    .then((res) => (res.status >= 502 && res.status <= 504 ? kept : res))
    .catch(() => kept);
}

function keptCover(req, url) {
  const key = `${url.pathname}?v=${encodeURIComponent(url.searchParams.get('v') ?? '')}`;
  return caches.match(key, { cacheName: KEEP }).then((kept) => orKept(req, kept));
}

/** Players ask for parts of a song. */
async function keptSong(req, url) {
  const kept = await caches.match(url.pathname, { cacheName: KEEP });
  if (!kept) return fetch(req);
  const song = await kept.blob();
  const headers = { 'Accept-Ranges': 'bytes', 'Content-Type': kept.headers.get('Content-Type') ?? '' };
  const range = /^bytes=(\d+)-(\d*)$/.exec(req.headers.get('Range') ?? '');
  if (!range) return new Response(song, { headers: { ...headers, 'Content-Length': song.size } });
  const from = Number(range[1]);
  const to = Math.min(range[2] ? Number(range[2]) : Infinity, song.size - 1);
  if (from > to) return new Response(null, { status: 416, headers: { 'Content-Range': `bytes */${song.size}` } });
  return new Response(song.slice(from, to + 1), {
    status: 206,
    headers: { ...headers, 'Content-Range': `bytes ${from}-${to}/${song.size}`, 'Content-Length': to - from + 1 },
  });
}

function fromCache(url) {
  return caches.open(CACHE_NAME).then((cache) => cache.match(url));
}

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;

  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  const song = keeping && /^\/api\/v1\/tracks\/[^/]+\/(stream|cover)$/.exec(url.pathname);
  if (song) {
    event.respondWith(song[1] === 'stream' ? keptSong(req, url) : keptCover(req, url));
    return;
  }

  // Nothing else of the API is intercepted.
  if (url.pathname === '/api' || url.pathname.startsWith('/api/')) return;

  // Navigation: network-first, the cached shell only when the server is unreachable.
  if (req.mode === 'navigate') {
    event.respondWith(
      fromCache('/').then((shell) =>
        orKept(req, shell).catch(() => new Response('Offline', { status: 503 })),
      ),
    );
    return;
  }

  // Files of this build never change: cache-first.
  if (ASSET_URLS.includes(url.pathname) || SHELL_URLS.includes(url.pathname)) {
    event.respondWith(fromCache(url.pathname).then((cached) => cached || fetch(req)));
  }
});
