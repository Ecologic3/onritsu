import { afterEach, expect, it, vi } from 'vitest';
import { api, fromServer, setOffline, type AlbumSummary, type Track } from './api';
import { answer, type Snapshot } from './snapshot';

const song = (id: string, artist: string, rel_path: string, more: Partial<Track> = {}) =>
  ({ id, title: id, artist, rel_path, album: null, album_artist: null, ...more }) as Track;

const known: Snapshot = {
  user: { id: 'u', username: 'me', role: 'owner' },
  libraries: [],
  // As the server sorts them.
  tracks: [
    song('duet', 'Ana & Bo', 'b/duet.opus', { artists: ['Ana', 'Bo'], album: 'Two' }),
    song('one', 'ana', 'a/1/one.opus', { album: 'First' }),
    song('two', 'Ana', 'a/two.opus', { album: ' ' }),
    song('three', 'Bo', 'top.opus', { album: 'Two', album_artist: 'Various' }),
  ],
  artists: [],
  albums: [{ name: 'Two' } as AlbumSummary],
  playlists: [{ id: 'p 1', name: 'Mix' } as Snapshot['playlists'][number]],
  smart: [{ kind: 'favorites', name: 'Favorites', description: '', track_count: 1 }],
  songs: { 'p 1': ['three', 'gone', 'one'], favorites: ['two'] },
};

const ids = (url: string) => (answer(known, `/api/v1/${url}`) as { tracks: Track[] }).tracks.map((t) => t.id);

afterEach(() => {
  setOffline(null);
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it('answers like the server', () => {
  expect(ids('tracks?limit=5000')).toEqual(['duet', 'one', 'two', 'three']);
  expect(ids('tracks?limit=2&offset=1')).toEqual(['one', 'two']);
  expect(ids('tracks?artist=Ana&limit=5000')).toEqual(['one', 'two', 'duet']);
  expect(ids('tracks?album=Two&album_artist=Various')).toEqual(['three']);
  expect(ids('tracks?album_artist=Ana&no_album=true')).toEqual(['two']);
  expect(ids('playlists/p%201')).toEqual(['three', 'one']);
  expect(ids('smart-playlists/favorites')).toEqual(['two']);
  expect(answer(known, '/api/v1/folders?path=a')).toMatchObject({
    path: 'a',
    folders: [{ name: '1', path: 'a/1', track_count: 1 }],
    tracks: [{ id: 'two' }],
  });
  expect(ids('folders')).toEqual(['three']);
  expect(answer(known, '/api/v1/auth/me')).toEqual({ user: known.user });
  for (const other of ['stats?range=month', 'tracks/one', 'playlists/none', 'auth/api-keys', 'importers']) {
    expect(answer(known, `/api/v1/${other}`), other).toBeUndefined();
  }
});

it('answers from this device only without the server', async () => {
  vi.useFakeTimers();
  const calls: string[] = [];
  let server: () => Promise<Response> = async () => Response.json({ albums: [] });
  vi.stubGlobal('fetch', (url: string, init: RequestInit) => {
    calls.push(url);
    return Promise.race([
      server(),
      new Promise<never>((_, reject) => init.signal?.addEventListener('abort', () => reject(new Error('aborted')))),
    ]);
  });
  setOffline(async (url) => answer(known, url));
  expect(await fromServer(() => api.albums())).toEqual({ albums: [] });

  // A proxy in front of it, and after that nobody asks it for a while.
  server = async () => new Response('', { status: 502 });
  expect(await api.albums()).toEqual({ albums: known.albums });
  calls.length = 0;
  expect(await fromServer(() => api.albums())).toBeNull();
  expect(calls).toEqual([]);
  await expect(api.stats()).rejects.toThrow();
  await expect(api.addFavorite('one')).rejects.toThrow();

  // It takes the connection and stays silent.
  vi.advanceTimersByTime(31_000);
  server = () => new Promise(() => {});
  const late = api.albums();
  await vi.advanceTimersByTimeAsync(5_000);
  expect(await late).toEqual({ albums: known.albums });

  // Who left the page waits for nothing.
  vi.advanceTimersByTime(31_000);
  const page = new AbortController();
  const left = api.tracks({}, page.signal);
  page.abort();
  await expect(left).rejects.toThrow('aborted');

  // Its own errors count.
  vi.advanceTimersByTime(31_000);
  server = async () => Response.json({ error: 'internal_error' }, { status: 500 });
  await expect(api.albums()).rejects.toThrow('Server error');
});
