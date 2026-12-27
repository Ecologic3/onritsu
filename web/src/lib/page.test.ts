import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Track } from './api';
import { library } from './library.svelte';
import { page } from './page.svelte';
import { player } from './player.svelte';

const stored = new Map<string, string>();
const songs = ['a', 'b', 'c'].map((id) => ({ id, title: id }) as Track);
const mix = { id: 'mix', name: 'Mix', track_count: 3 } as (typeof library.playlists)[number];
let requests: Array<[string, unknown]>;
let status = 200;

beforeEach(() => {
  stored.clear();
  requests = [];
  status = 200;
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => stored.get(key) ?? null,
    setItem: (key: string, value: string) => stored.set(key, value),
    removeItem: (key: string) => stored.delete(key),
  });
  vi.stubGlobal('window', { setTimeout, clearTimeout });
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (init?.method === 'PUT') requests.push([url, JSON.parse(init.body as string)]);
    else return new Response(JSON.stringify({ playlist: mix, playlists: [mix], tracks: songs }));
    return new Response('{}', { status });
  });
});

afterEach(() => {
  page.close();
  library.reset(null);
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('remembers the order of every list for each user', async () => {
  page.start('u1');
  await page.open({ tab: 'songs' });
  page.setSort('title');
  await page.open({ tab: 'playlists', playlist: 'mix' });
  expect(page.sort).toBe(null);
  page.setSort('length');

  page.close();
  page.start('u2');
  expect(page.sort).toBe('artist');

  page.start('u1');
  expect(page.sort).toBe('title');
  await page.open({ tab: 'playlists', playlist: 'mix' });
  expect(page.sort).toBe('length');
  page.setSort(null);
  expect(JSON.parse(stored.get('onritsu.sorts.u1')!)).toEqual({ '#/songs': 'title' });
});

it('ignores saved orders it does not know', () => {
  for (const broken of ['{"#/songs":"color"}', '{"#/songs":null}', '[1]', 'null', '{']) {
    stored.set('onritsu.sorts.u1', broken);
    page.start('u1');
    expect(page.sort).toBe('artist');
  }
});

it('moves a song of an own playlist at once and saves the new order', async () => {
  library.playlists = [mix];
  await page.open({ tab: 'playlists', playlist: 'mix' });
  expect(page.canReorder).toBe(true);
  page.moveSong(0, 2);
  expect(page.tracks.map((t) => t.id)).toEqual(['b', 'c', 'a']);
  await vi.waitFor(() => expect(requests).toEqual([
    ['/api/v1/playlists/mix/tracks', { track_ids: ['b', 'c', 'a'] }],
  ]));
});

it('brings the saved order back when saving fails', async () => {
  library.playlists = [mix];
  await page.open({ tab: 'playlists', playlist: 'mix' });
  status = 500;
  page.moveSong(2, 0);
  expect(page.tracks[0].id).toBe('c');
  await vi.waitFor(() => expect(page.tracks.map((t) => t.id)).toEqual(['a', 'b', 'c']));
});

it('loads the page again on return, but not at once and not while songs are moved', async () => {
  library.playlists = [mix];
  await page.open({ tab: 'playlists', playlist: 'mix' });
  const load = vi.spyOn(page, 'load');
  page.refresh();
  vi.spyOn(Date, 'now').mockReturnValue(Date.now() + 31_000);
  page.reordering = true;
  page.refresh();
  expect(load).not.toHaveBeenCalled();
  page.reordering = false;
  vi.stubGlobal('fetch', async () => { throw new TypeError('offline'); });
  page.refresh();
  expect(load).toHaveBeenCalledOnce();
  await load.mock.results[0].value;
  expect([page.error, page.loading, page.tracks.length]).toEqual([null, false, 3]);
});

it('only the queue and own playlists can be reordered', async () => {
  library.playlists = [mix];
  for (const route of [{ tab: 'songs' }, { tab: 'playlists', playlist: 'favorites' }] as const) {
    await page.open(route, true);
    expect([page.tracks.length, page.canReorder]).toEqual([3, false]);
  }
  const move = vi.spyOn(player, 'moveQueueItem').mockImplementation(() => {});
  vi.spyOn(player, 'entries', 'get').mockReturnValue(songs.map((track, key) => ({ key, track })));
  await page.open({ tab: 'queue' });
  expect(page.canReorder).toBe(true);
  page.moveSong(1, 0);
  expect(move).toHaveBeenCalledWith(1, 0);
});

it('shows the missing songs of a playlist, and all of them on their own page', async () => {
  const wanted = [{ id: 'w1', title: 'Iron', artist: 'Vela' }, { id: 'w2', title: 'Zinc', artist: 'Moss' }];
  const calls: string[] = [];
  let broken = false;
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    calls.push(`${init?.method ?? 'GET'} ${url} ${(init?.body as string | undefined) ?? ''}`.trim());
    if (url.includes('wanted') && broken) return new Response('{}', { status: 500 });
    return new Response(JSON.stringify({ playlist: mix, playlists: [mix], smart_playlists: [], tracks: songs, songs: wanted }));
  });
  library.reset({ id: 'u1', username: 'adam', role: 'member' });
  await library.loadPlaylists();
  page.start('u1');
  await page.open({ tab: 'playlists', playlist: 'mix' });
  expect(calls.at(-1)).toBe('GET /api/v1/wanted-songs?playlist=mix');
  expect(page.shownMissing.map((s) => s.id)).toEqual(['w1', 'w2']);
  await page.removeMissing(page.missing[0]);
  expect(calls.at(-1)).toBe('DELETE /api/v1/playlists/mix/tracks {"track_ids":["w1"]}');
  expect(page.missing.map((s) => s.id)).toEqual(['w2']);

  await page.open({ tab: 'add', missing: true, query: 'moss' });
  expect([page.title, page.summary, page.shownMissing.map((s) => s.id)]).toEqual(['Missing', '1 song', ['w2']]);
  await page.removeMissing(page.shownMissing[0]);
  expect(calls.at(-1)).toBe('DELETE /api/v1/wanted-songs/w2');

  // A playlist is of use without them, their own page is not.
  broken = true;
  await page.open({ tab: 'playlists', playlist: 'mix' });
  expect([page.tracks.length, page.missing, page.error]).toEqual([3, [], null]);
  await page.open({ tab: 'add', missing: true });
  expect(page.error).not.toBe(null);
});
