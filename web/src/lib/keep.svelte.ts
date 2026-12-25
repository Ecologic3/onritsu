import { api, ApiError, fromServer, setOffline, type Track, type UserInfo } from './api';
import { answer, type Snapshot } from './snapshot';
import { ui } from './ui.svelte';

// The service worker plays the songs from here, see public/sw.js.
const CACHE = 'onritsu-keep';
const SNAPSHOT = '/keep/snapshot';
const FILES = '/keep/files';
/** The id of the user whose songs are kept. */
const USER_KEY = 'onritsu.keep';
const PARALLEL = 3;
const SAVE_EVERY = 10;
const MIN_AGE_MS = 60_000;
const SYNC_MS = 15 * 60_000;

/** Which version of a song is here. */
interface Kept {
  size: number;
  cover: string | null;
}
type Files = Record<string, Kept>;

function readUser(): string | null {
  try {
    return localStorage.getItem(USER_KEY);
  } catch {
    return null;
  }
}

function writeUser(id: string | null) {
  try {
    if (id) localStorage.setItem(USER_KEY, id);
    else localStorage.removeItem(USER_KEY);
  } catch {
    // Without storage it lasts until the page is loaded again.
  }
}

async function read<T>(cache: Cache, key: string): Promise<T | undefined> {
  const res = await cache.match(key);
  return res && ((await res.json()) as T);
}

const write = (cache: Cache, key: string, value: unknown) => cache.put(key, Response.json(value));

const songPath = (id: string) => `/api/v1/tracks/${encodeURIComponent(id)}`;
const coverPath = (id: string, hash: string) => `${songPath(id)}/cover?v=${encodeURIComponent(hash)}`;

function isMetered(): boolean {
  const { connection } = navigator as Navigator & { connection?: { type?: string; saveData?: boolean } };
  return connection?.type === 'cellular' || connection?.saveData === true;
}

const isFull = (err: unknown) => err instanceof DOMException && err.name === 'QuotaExceededError';

/** Keeps every song of the server on this device, also those that are added later. */
class Keep {
  isOn = $state(false);
  /** How many songs are here while the rest is downloaded. */
  progress = $state.raw<{ done: number; total: number } | null>(null);

  private user: UserInfo | null = null;
  private running: AbortController | null = null;
  private again = false;
  private asked = false;
  private syncedAt = 0;
  private fullReported = false;
  private timer = 0;

  /** Browsers only have it over HTTPS and on this computer itself. */
  get isPossible(): boolean {
    return import.meta.env.PROD && 'caches' in window && 'serviceWorker' in navigator;
  }

  /** Lets the lists open without the server. */
  async open() {
    if (!this.isPossible || !readUser()) return;
    const known = await caches
      .open(CACHE)
      .then((cache) => read<Snapshot>(cache, SNAPSHOT))
      .catch(() => undefined);
    if (known) this.offer(known);
  }

  private offer(known: Snapshot) {
    setOffline(async (url) => {
      const song = /^(\/api\/v1\/tracks\/[^/]+)\/waveform$/.exec(url);
      return song ? read(await caches.open(CACHE), url) : answer(known, url);
    });
  }

  start(user: UserInfo) {
    if (!this.isPossible) return;
    this.user = user;
    const kept = readUser();
    if (kept !== null && kept !== user.id) void this.forget();
    this.isOn = kept === user.id;
    this.timer = window.setInterval(() => void this.sync(0), SYNC_MS);
  }

  /** The session is over. The songs stay for the next one of the same user. */
  stop() {
    window.clearInterval(this.timer);
    this.running?.abort();
    this.user = null;
    this.isOn = false;
  }

  /** Removes everything from this device. */
  async forget() {
    writeUser(null);
    setOffline(null);
    this.running?.abort();
    await caches.delete(CACHE).catch(() => {});
    this.tellWorker();
  }

  async set(isOn: boolean) {
    if (!this.user) return;
    this.isOn = isOn;
    if (!isOn) return this.forget();
    writeUser(this.user.id);
    this.fullReported = false;
    // Otherwise the browser may delete the songs when the disk gets full.
    void navigator.storage?.persist?.().catch(() => {});
    if (isMetered()) ui.say('Waiting for Wi-Fi');
    this.asked = true;
    await this.sync(0);
  }

  private tellWorker() {
    navigator.serviceWorker.controller?.postMessage('keep');
  }

  /** Gets what is new on the server. Only the first time says how it went. */
  async sync(minAge = MIN_AGE_MS): Promise<void> {
    const { user } = this;
    if (!this.isOn || !user) return;
    if (this.running) {
      // What changed may not be in the answers it already has.
      this.again ||= minAge === 0;
      return;
    }
    if (Date.now() - this.syncedAt < minAge) return;
    this.syncedAt = Date.now();
    const run = new AbortController();
    this.running = run;
    const { asked } = this;
    this.asked = false;
    try {
      const known = await fromServer(() => this.look(user));
      if (!known || run.signal.aborted) return;
      const cache = await caches.open(CACHE);
      await write(cache, SNAPSHOT, known);
      this.offer(known);
      this.tellWorker();
      await this.fetchSongs(cache, known, asked, run.signal);
    } catch (err) {
      if (!run.signal.aborted && (asked || isFull(err))) this.report(err);
    } finally {
      this.running = null;
      this.progress = null;
      if (this.again) {
        this.again = false;
        void this.sync(0);
      }
    }
  }

  private report(err: unknown) {
    if (isFull(err)) {
      if (this.fullReported) return;
      this.fullReported = true;
    }
    ui.fail(isFull(err) ? new Error('Not enough storage') : err, 'Songs not kept');
  }

  private async look(user: UserInfo): Promise<Snapshot> {
    const [{ libraries }, tracks, { artists }, { albums }, { playlists }, { smart_playlists }] = await Promise.all([
      api.libraries(),
      api.allTracks(),
      api.artists(),
      api.albums(),
      api.playlists(),
      api.smartPlaylists(),
    ]);
    const songs: Record<string, string[]> = {};
    for (const { id } of playlists) songs[id] = (await api.getPlaylist(id)).tracks.map((t) => t.id);
    for (const { kind } of smart_playlists) songs[kind] = (await api.getSmartPlaylist(kind)).tracks.map((t) => t.id);
    return { user, libraries, tracks, artists, albums, playlists, smart: smart_playlists, songs };
  }

  private async fetchSongs(cache: Cache, known: Snapshot, asked: boolean, signal: AbortSignal) {
    const files = (await read<Files>(cache, FILES)) ?? {};
    const wanted = new Map(known.tracks.map((t) => [t.id, t]));
    // The songs of a disk that is not there right now come back.
    if (known.libraries.every((lib) => lib.available)) {
      for (const [id, kept] of Object.entries(files)) {
        if (wanted.has(id)) continue;
        await this.remove(cache, id, kept);
        delete files[id];
      }
      await write(cache, FILES, files);
    }
    const waiting = known.tracks.filter((t) => files[t.id]?.size !== t.file_size || files[t.id].cover !== t.cover_hash);
    if (waiting.length === 0 || isMetered()) return;

    const total = known.tracks.length;
    let done = total - waiting.length;
    let failed = 0;
    let reason: unknown = null;
    this.progress = { done, total };
    const work = async () => {
      for (let track = waiting.shift(); track; track = waiting.shift()) {
        try {
          await this.fetchSong(cache, track, files[track.id], signal);
          files[track.id] = { size: track.file_size, cover: track.cover_hash };
          done += 1;
          this.progress = { done, total };
          if (done % SAVE_EVERY === 0) await write(cache, FILES, files);
        } catch (err) {
          failed += 1;
          reason ??= err;
          // A song can be missing. Without the server or space the others fail too.
          if (err instanceof ApiError) continue;
          failed += waiting.length;
          waiting.length = 0;
        }
      }
    };
    await Promise.all(Array.from({ length: PARALLEL }, work));
    if (signal.aborted) return;
    await write(cache, FILES, files);
    if (failed > 0 && isFull(reason)) throw reason;
    if (!asked) return;
    if (failed === 0) ui.say(`Kept on this device: ${done}`);
    else ui.fail(reason, `Kept on this device: ${done} (${failed} failed)`);
  }

  private async fetchSong(cache: Cache, track: Track, kept: Kept | undefined, signal: AbortSignal) {
    const path = songPath(track.id);
    if (kept?.size !== track.file_size) {
      const res = await fetch(`${path}/file`, { signal });
      if (!res.ok) throw new ApiError(res.status, 'audio_file_missing');
      await cache.put(`${path}/stream`, res);
      const waveform = await fetch(`${path}/waveform`, { signal });
      if (waveform.ok) await cache.put(`${path}/waveform`, waveform);
    }
    if (kept?.cover === track.cover_hash) return;
    if (kept?.cover) await cache.delete(coverPath(track.id, kept.cover));
    if (!track.cover_hash) return;
    const cover = await fetch(api.coverUrl(track.id, 512, track.cover_hash), { signal });
    if (cover.ok) await cache.put(coverPath(track.id, track.cover_hash), cover);
  }

  private async remove(cache: Cache, id: string, kept: Kept) {
    const path = songPath(id);
    await cache.delete(`${path}/stream`);
    await cache.delete(`${path}/waveform`);
    if (kept.cover) await cache.delete(coverPath(id, kept.cover));
  }
}

export const keep = new Keep();
