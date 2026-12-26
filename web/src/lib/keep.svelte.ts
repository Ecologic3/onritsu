import { api, ApiError, fromServer, isUnreachable, setOffline, type Track, type UserInfo } from './api';
import { answer, type Snapshot } from './snapshot';
import { ui } from './ui.svelte';

// The service worker plays the songs from here, see public/sw.js.
const CACHE = 'onritsu-keep';
const SNAPSHOT = '/keep/snapshot';
const FILES = '/keep/files';
/** The id of the user whose songs are kept. */
const USER_KEY = 'onritsu.keep';
/** Set while songs may also come over mobile data. */
const MOBILE_KEY = 'onritsu.keep.mobile';
const PARALLEL = 3;
const SAVE_EVERY = 10;
const MIN_AGE_MS = 60_000;
const SYNC_MS = 15 * 60_000;
/** Changes made here often come in a row. */
const CHANGED_MS = 5_000;

/** Which version of a song is here. */
interface Kept {
  size: number;
  cover: string | null;
}
type Files = Record<string, Kept>;

function readKey(key: string): string | null {
  try {
    return localStorage.getItem(key);
  } catch {
    return null;
  }
}

function writeKey(key: string, value: string | null) {
  try {
    if (value) localStorage.setItem(key, value);
    else localStorage.removeItem(key);
  } catch {
    // Without storage it lasts until the page is loaded again.
  }
}

async function read<T>(cache: Cache, key: string): Promise<T | undefined> {
  const res = await cache.match(key);
  return res && ((await res.json()) as T);
}

// Response.json() is missing in Safari before 17.
const write = (cache: Cache, key: string, value: unknown) => cache.put(key, new Response(JSON.stringify(value)));

const songPath = (id: string) => `/api/v1/tracks/${encodeURIComponent(id)}`;
const coverPath = (id: string, hash: string) => `${songPath(id)}/cover?v=${encodeURIComponent(hash)}`;

const connection = () =>
  (navigator as Navigator & { connection?: { type?: string; saveData?: boolean } }).connection;

const isFull = (err: unknown) => err instanceof DOMException && err.name === 'QuotaExceededError';

/** Keeps every song of the server on this device, also those that are added later. */
class Keep {
  isOn = $state(false);
  onMobileData = $state(readKey(MOBILE_KEY) !== null);
  /** How many songs are here while the rest is downloaded. */
  progress = $state.raw<{ done: number; total: number } | null>(null);

  private user: UserInfo | null = null;
  private running: AbortController | null = null;
  private again = false;
  private asked = false;
  private syncedAt = 0;
  private fullReported = false;
  private timer = 0;
  private changeTimer = 0;

  /** Browsers only have it over HTTPS and on this computer itself. */
  get isPossible(): boolean {
    return import.meta.env.PROD && 'caches' in window && 'serviceWorker' in navigator;
  }

  /** Only browsers on phones say whether it is mobile data. */
  get knowsMobileData(): boolean {
    return connection()?.type !== undefined;
  }

  private get waitsForWifi(): boolean {
    const network = connection();
    return !this.onMobileData && (network?.type === 'cellular' || network?.saveData === true);
  }

  /** Lets the lists open without the server. */
  async open() {
    if (!this.isPossible || !readKey(USER_KEY)) return;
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
    }, this.handleChange);
  }

  /** What was changed here has to be there without the server too. */
  private handleChange = (url: string) => {
    if (!/^\/api\/v1\/(favorites|playlists|tracks)\b/.test(url)) return;
    window.clearTimeout(this.changeTimer);
    this.changeTimer = window.setTimeout(() => void this.sync(0), CHANGED_MS);
  };

  /** Another tab turned it on or off. */
  private handleStorage = (e: StorageEvent) => {
    if (e.key === MOBILE_KEY) this.onMobileData = e.newValue !== null;
    if (e.key !== USER_KEY || !this.user) return;
    this.isOn = e.newValue === this.user.id;
    if (this.isOn) {
      void this.sync(0);
    } else {
      setOffline(null);
      this.running?.abort();
    }
  };

  start(user: UserInfo) {
    if (!this.isPossible) return;
    this.user = user;
    this.isOn = readKey(USER_KEY) === user.id;
    // Also what is left of another user.
    if (!this.isOn) void this.forget();
    this.timer = window.setInterval(() => void this.sync(0), SYNC_MS);
    window.addEventListener('storage', this.handleStorage);
  }

  /** The session is over. The songs stay for the next one of the same user. */
  stop() {
    window.clearInterval(this.timer);
    window.clearTimeout(this.changeTimer);
    window.removeEventListener('storage', this.handleStorage);
    this.running?.abort();
    this.user = null;
    this.isOn = false;
  }

  /** Removes everything from this device. */
  async forget() {
    writeKey(USER_KEY, null);
    setOffline(null);
    this.running?.abort();
    await caches.delete(CACHE).catch(() => {});
    this.tellWorker();
  }

  async set(isOn: boolean) {
    if (!this.user) return;
    this.isOn = isOn;
    if (!isOn) return this.forget();
    writeKey(USER_KEY, this.user.id);
    this.fullReported = false;
    // Otherwise the browser may delete the songs when the disk gets full.
    void navigator.storage?.persist?.().catch(() => {});
    if (this.waitsForWifi) ui.say('Waiting for Wi-Fi');
    this.asked = true;
    await this.sync(0);
  }

  async setMobileData(isOn: boolean) {
    this.onMobileData = isOn;
    writeKey(MOBILE_KEY, isOn ? '1' : null);
    if (isOn) await this.sync(0);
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
      // Another tab waits until this one is done.
      await navigator.locks.request(CACHE, { signal: run.signal }, () => this.update(user, asked, run.signal));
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

  private async update(user: UserInfo, asked: boolean, signal: AbortSignal) {
    const known = await fromServer(() => this.look(user));
    if (!known || signal.aborted) return;
    const cache = await caches.open(CACHE);
    // It was turned off in the meantime.
    if (signal.aborted) return;
    this.offer(known);
    this.tellWorker();
    const files = (await read<Files>(cache, FILES)) ?? {};
    await this.removeOld(cache, known, files);
    await write(cache, SNAPSHOT, known);
    if (!signal.aborted) await this.fetchSongs(cache, known, files, asked, signal);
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

  private async removeOld(cache: Cache, known: Snapshot, files: Files) {
    // The songs of a disk that is not there right now come back.
    if (!known.libraries.every((lib) => lib.available)) return;
    const wanted = new Set(known.tracks.map((t) => t.id));
    const old = Object.entries(files).filter(([id]) => !wanted.has(id));
    if (old.length === 0) return;
    for (const [id, kept] of old) {
      await this.remove(cache, id, kept);
      delete files[id];
    }
    await write(cache, FILES, files);
  }

  private async fetchSongs(cache: Cache, known: Snapshot, files: Files, asked: boolean, signal: AbortSignal) {
    const waiting = known.tracks.filter((t) => files[t.id]?.size !== t.file_size || files[t.id].cover !== t.cover_hash);
    if ((waiting.length === 0 && !asked) || this.waitsForWifi) return;

    const total = known.tracks.length;
    let done = total - waiting.length;
    let failed = 0;
    let reason: unknown = null;
    this.progress = { done, total };
    const work = async () => {
      while (waiting.length > 0 && !this.waitsForWifi) {
        const track = waiting.shift()!;
        try {
          await this.fetchSong(cache, track, files[track.id], signal);
          files[track.id] = { size: track.file_size, cover: track.cover_hash };
          done += 1;
          this.progress = { done, total };
          if (done % SAVE_EVERY === 0) await write(cache, FILES, files);
        } catch (err) {
          failed += 1;
          // A song can be missing or broken. Without the server or space the others fail too.
          if (err instanceof ApiError && !isUnreachable(err)) {
            reason ??= err;
            continue;
          }
          reason = err;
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
    if (failed > 0) ui.fail(reason, `Kept on this device: ${done} (${failed} failed)`);
    else ui.say(waiting.length > 0 ? 'Waiting for Wi-Fi' : `Kept on this device: ${done}`);
  }

  private async fetchSong(cache: Cache, track: Track, kept: Kept | undefined, signal: AbortSignal) {
    const path = songPath(track.id);
    const save = async (url: string, key: string) => {
      const res = await api.download(url, signal);
      await cache.put(key, res).catch((err: unknown) => {
        throw isFull(err) || signal.aborted ? err : new ApiError(res.status, 'bad_response');
      });
    };
    // A song is kept without its waveform or cover too.
    const saveExtra = (url: string, key: string) =>
      save(url, key).catch((err: unknown) => {
        if (!(err instanceof ApiError) || (isUnreachable(err) && err.code !== 'waveform_busy')) throw err;
      });
    if (kept?.size !== track.file_size) {
      await save(`${path}/file`, `${path}/stream`);
      await saveExtra(`${path}/waveform`, `${path}/waveform`);
    }
    if (kept?.cover === track.cover_hash) return;
    if (kept?.cover) await cache.delete(coverPath(track.id, kept.cover));
    if (track.cover_hash) {
      await saveExtra(api.coverUrl(track.id, 512, track.cover_hash), coverPath(track.id, track.cover_hash));
    }
  }

  private async remove(cache: Cache, id: string, kept: Kept) {
    const path = songPath(id);
    await cache.delete(`${path}/stream`);
    await cache.delete(`${path}/waveform`);
    if (kept.cover) await cache.delete(coverPath(id, kept.cover));
  }
}

export const keep = new Keep();
