import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { api, setOffline, setUnauthorizedHandler, type Track, type UserInfo } from './api';
import { keep } from './keep.svelte';
import { ui } from './ui.svelte';

class FakeCache {
  entries = new Map<string, Blob>();
  async match(key: string) {
    const body = this.entries.get(key);
    return body && new Response(body);
  }
  async put(key: string, res: Response) {
    this.entries.set(key, await res.blob());
  }
  async delete(key: string) {
    return this.entries.delete(key);
  }
}

const me: UserInfo = { id: 'u1', username: 'me', role: 'owner' };
const store = new Map<string, string>();
const listeners = new Map<string, (e: unknown) => void>();
let stores: Map<string, FakeCache>;
let songs: Track[];
let requests: string[];
let file: (id: string) => Response | Promise<Response>;

const kept = () =>
  [...(stores.get('onritsu-keep')?.entries.keys() ?? [])]
    .flatMap((key) => /tracks\/(\w+)\/stream$/.exec(key)?.[1] ?? [])
    .sort();
const files = () => requests.filter((url) => url.endsWith('/file')).length;
const flush = (ms = 50) => new Promise((resolve) => setTimeout(resolve, ms));

function serve(url: string): Response | Promise<Response> {
  const id = /tracks\/(\w+)\/file$/.exec(url)?.[1];
  if (id) return file(id);
  if (url.includes('/waveform')) return Response.json({ error: 'waveform_unavailable' }, { status: 404 });
  return Response.json({
    libraries: [{ id: 'l', available: true }],
    tracks: songs,
    artists: [],
    albums: [],
    playlists: [],
    smart_playlists: [],
  });
}

beforeEach(() => {
  vi.stubEnv('PROD', true);
  stores = new Map();
  songs = Array.from({ length: 8 }, (_, i) => ({ id: `t${i}`, file_size: 3, cover_hash: null }) as Track);
  requests = [];
  file = () => new Response('abc');
  store.clear();
  let lock: Promise<unknown> = Promise.resolve();
  vi.stubGlobal('window', globalThis);
  vi.stubGlobal('addEventListener', (type: string, run: (e: unknown) => void) => listeners.set(type, run));
  vi.stubGlobal('removeEventListener', (type: string) => listeners.delete(type));
  vi.stubGlobal('navigator', {
    serviceWorker: { controller: null },
    locks: {
      request: (_name: string, _options: unknown, run: () => Promise<void>) => {
        const mine = lock.then(run);
        lock = mine.catch(() => {});
        return mine;
      },
    },
  });
  vi.stubGlobal('caches', {
    open: async (name: string) => stores.get(name) ?? stores.set(name, new FakeCache()).get(name),
    delete: async (name: string) => stores.delete(name),
  });
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => store.set(k, v),
    removeItem: (k: string) => store.delete(k),
  });
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    init?.signal?.throwIfAborted();
    requests.push(url);
    return serve(url);
  });
  keep.start(me);
});

afterEach(async () => {
  vi.useRealTimers();
  keep.stop();
  await keep.forget();
  await flush();
  setOffline(null);
  setUnauthorizedHandler(null);
  ui.clearMessages();
  vi.unstubAllEnvs();
  vi.unstubAllGlobals();
});

it('keeps all songs and removes them again', async () => {
  await keep.set(true);
  expect(kept()).toHaveLength(8);
  expect(ui.message?.text).toBe('Kept on this device: 8');
  songs = songs.slice(1);
  await keep.sync(0);
  expect(kept()).not.toContain('t0');
  expect(files()).toBe(8);
  await keep.set(false);
  expect(stores.has('onritsu-keep')).toBe(false);
});

it('waits for Wi-Fi unless mobile data is allowed', async () => {
  expect(keep.knowsMobileData).toBe(false);
  Object.assign(navigator, { connection: { type: 'cellular' } });
  expect(keep.knowsMobileData).toBe(true);
  await keep.set(true);
  expect(files()).toBe(0);
  expect(ui.message?.text).toBe('Waiting for Wi-Fi');
  await keep.setMobileData(true);
  expect(kept()).toHaveLength(8);
  await keep.setMobileData(false);
  songs = [...songs, { id: 't8', file_size: 3, cover_hash: null } as Track];
  await keep.sync(0);
  expect(kept()).toHaveLength(8);
});

it('goes on after a song that is missing or breaks off', async () => {
  const broken = () => new Response(new ReadableStream({ start: (c) => c.error(new TypeError('broken')) }));
  file = (id) => {
    if (id === 't1') return Response.json({ error: 'audio_file_missing' }, { status: 404 });
    return id === 't2' ? broken() : new Response('abc');
  };
  await keep.set(true);
  expect(kept()).toEqual(['t0', 't3', 't4', 't5', 't6', 't7']);
  expect(ui.message?.text).toBe('Kept on this device: 6 (2 failed): File is missing');
  file = () => new Response('abc');
  await keep.sync(0);
  expect(kept()).toHaveLength(8);
});

it('stops without the server', async () => {
  file = (id) => {
    if (id === 't0') return new Response('abc');
    throw new TypeError('Failed to fetch');
  };
  await keep.set(true);
  expect(files()).toBeLessThan(5);
  expect(ui.message?.text).toBe('Kept on this device: 1 (7 failed): Server unreachable');
});

it('stops when the session is over, and keeps what is there', async () => {
  await api.me();
  setUnauthorizedHandler(() => keep.stop());
  file = (id) => (id === 't0' ? new Response('abc') : Response.json({ error: 'unauthorized' }, { status: 401 }));
  await keep.set(true);
  expect(files()).toBeLessThan(5);
  expect(ui.message).toBeNull();
  expect(kept()).toEqual(['t0']);

  file = () => new Response('abc');
  keep.start(me);
  expect(keep.isOn).toBe(true);
  await keep.sync(0);
  expect(kept()).toHaveLength(8);
});

it('is turned off by another tab', async () => {
  const answers: Array<(res: Response) => void> = [];
  file = () => new Promise((resolve) => answers.push(resolve));
  void keep.set(true);
  await flush();
  expect(answers).toHaveLength(3);
  store.delete('onritsu.keep');
  stores.clear();
  listeners.get('storage')!({ key: 'onritsu.keep', newValue: null });
  expect(keep.isOn).toBe(false);
  for (const answer of answers) answer(new Response('abc'));
  await flush();
  requests = [];
  await keep.sync(0);
  expect(requests).toEqual([]);
  expect(stores.size).toBe(0);
});

it('removes the songs of another user', async () => {
  await keep.set(true);
  keep.stop();
  expect(kept()).toHaveLength(8);
  keep.start({ ...me, id: 'u2' });
  await flush();
  expect(keep.isOn).toBe(false);
  expect(stores.size).toBe(0);
  expect(store.has('onritsu.keep')).toBe(false);
});

it('soon knows what was changed here', async () => {
  await keep.set(true);
  vi.useFakeTimers();
  requests = [];
  await api.addFavorite('t1');
  await api.addFavorite('t2');
  await api.postNowPlaying({ track_id: null, position_ms: 0, speed: 1, playing: false });
  await vi.advanceTimersByTimeAsync(6_000);
  expect(requests.filter((url) => url === '/api/v1/playlists')).toHaveLength(1);
});
