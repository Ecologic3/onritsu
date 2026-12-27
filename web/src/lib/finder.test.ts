import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { finder } from './finder.svelte';
import { library } from './library.svelte';
import { page } from './page.svelte';
import { player } from './player.svelte';
import { ui } from './ui.svelte';

const SEARCH = '/api/v1/importers/side/search?q=';
let importers: Array<{ id: string; name: string; enabled: boolean }>;
let items: unknown[];
let jobs: unknown[];
let status: Record<string, number>;
let readsLibrary: string[];
let imports: Array<Record<string, unknown>>;
let said: string[];
let taken: Array<[string, unknown]>;

beforeEach(async () => {
  vi.useFakeTimers();
  importers = [{ id: 'off', name: 'Off', enabled: false }, { id: 'side', name: 'Side', enabled: true }];
  items = [{ id: 'a&1', title: 'Glass', artist: 'Vela', has_cover: true }, { id: 'b', title: 'Copper' }, { id: 'b', title: 'Copper' }];
  jobs = [];
  status = {};
  readsLibrary = [];
  imports = [];
  said = [];
  taken = [];
  vi.stubGlobal('window', { setTimeout, clearTimeout });
  vi.spyOn(ui, 'say').mockImplementation((text) => void said.push(text));
  vi.spyOn(ui, 'fail').mockImplementation((err, what) => void said.push(`${what}: ${(err as Error).message}`));
  vi.spyOn(page, 'refresh').mockImplementation(() => {});
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    const what = url.split('?')[0].split('/').at(-1)!;
    if (status[what]) return new Response('{"error":"importer_unreachable"}', { status: status[what] });
    if (what === 'track') {
      taken.push([url, JSON.parse(init!.body as string)]);
      return new Response(null, { status: 204 });
    }
    if (what === 'import') {
      imports.push(JSON.parse(init!.body as string) as Record<string, unknown>);
      return new Response(JSON.stringify({ job_id: `j${imports.length}` }));
    }
    if (what === 'capabilities') {
      const id = url.split('/').at(-2)!;
      if (id === 'dead') return new Response('{"error":"importer_unreachable"}', { status: 502 });
      return new Response(JSON.stringify({ supports_library: readsLibrary.includes(id) }));
    }
    const libraries = [
      { id: 'gone', can_write: true, available: false, track_count: 0 },
      { id: 'music', can_write: true, available: true, track_count: 0 },
    ];
    return new Response(JSON.stringify({ importers, items, jobs, libraries, playlists: [], smart_playlists: [], id: 't1' }));
  });
  library.reset({ id: 'u1', username: 'adam', role: 'owner' });
  page.route = { tab: 'add' };
  await library.loadLibraries();
  await finder.load();
});

afterEach(() => {
  finder.reset();
  library.reset(null);
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

const states = () => finder.songs?.map((song) => song.state);
const wait = (ms = 2500) => vi.advanceTimersByTimeAsync(ms);

async function search(text: string) {
  finder.query = text;
  await finder.search();
}

it('searches with an importer that is on, and shows every result once', async () => {
  expect([finder.importer?.id, finder.ready, finder.asked]).toEqual(['side', true, false]);
  await search('  ');
  expect(finder.asked).toBe(false);
  await search(' glass ');
  expect(finder.songs?.map((song) => [song.title, song.cover])).toEqual([
    ['Glass', '/api/v1/importers/side/cover?id=a%261'],
    ['Copper', undefined],
  ]);
  finder.clear();
  expect([finder.query, finder.asked]).toEqual(['', false]);
});

it('adds a song, says so once, and plays it with the next tap', async () => {
  const playList = vi.spyOn(player, 'playList').mockImplementation(() => {});
  await search('glass');
  finder.open(finder.songs![0]);
  finder.open(finder.songs![0]);
  await wait(0);
  expect(imports).toEqual([{ id: 'a&1', library_id: 'music' }]);
  expect(states()).toEqual(['adding', 'new']);

  jobs = [{ id: 'j1', status: 'running' }];
  await wait();
  expect(states()).toEqual(['adding', 'new']);
  jobs = [{ id: 'j1', status: 'done', track_id: 't1' }];
  await wait();
  expect([states(), said]).toEqual([['added', 'new'], ['Glass added']]);
  expect(page.refresh).toHaveBeenCalledWith(0);
  await wait(60_000);
  expect(said).toHaveLength(1);

  expect(playList).not.toHaveBeenCalled();
  finder.open(finder.songs![0]);
  await wait(0);
  expect(playList).toHaveBeenCalledWith([expect.objectContaining({ id: 't1' })]);
});

it('says so when the server no longer knows which song it was', async () => {
  const fail = vi.spyOn(ui, 'fail').mockImplementation(() => {});
  await search('glass');
  finder.open(finder.songs![0]);
  await wait(0);
  jobs = [{ id: 'j1', status: 'done' }];
  await wait();
  finder.open(finder.songs![0]);
  expect(fail).toHaveBeenCalledWith(null, 'Song not loaded');
  fail.mockRestore();
});

it('keeps track of a song after another search', async () => {
  await search('glass');
  finder.open(finder.songs![0]);
  await wait(0);
  await search('something else');
  expect(states()).toEqual(['adding', 'new']);
  finder.clear();
  jobs = [{ id: 'j1', status: 'done', track_id: 't1' }];
  await wait();
  expect(said).toEqual(['Glass added']);
  await search('glass');
  expect(states()).toEqual(['added', 'new']);
});

it('says why a song was not added, and tries again', async () => {
  await search('glass');
  finder.open(finder.songs![0]);
  finder.open(finder.songs![1]);
  await wait(0);
  page.route = { tab: 'songs' };
  // The importer was restarted and knows nothing about the second one.
  jobs = [{ id: 'j1', status: 'error', error: 'not available' }];
  await wait();
  expect(finder.songs).toMatchObject([
    { state: 'failed', error: 'Not available' },
    { state: 'failed', error: 'Importer stopped' },
  ]);
  expect(said).toEqual(['Glass not added: Not available', 'Copper not added: Importer stopped']);

  status.import = 502;
  finder.open(finder.songs![0]);
  await wait(0);
  expect(finder.songs![0]).toMatchObject({ state: 'failed', error: 'Importer unreachable' });
  delete status.import;
  finder.open(finder.songs![0]);
  await wait(0);
  expect(states()).toEqual(['adding', 'failed']);
});

it('waits longer for an importer that does not answer', async () => {
  await search('glass');
  finder.open(finder.songs![0]);
  await wait(0);
  status.jobs = 502;
  await wait(20_000);
  expect(states()).toEqual(['adding', 'new']);
  delete status.jobs;
  jobs = [{ id: 'j1', status: 'done' }];
  await wait(30_000);
  expect(states()).toEqual(['added', 'new']);

  finder.open(finder.songs![1]);
  await wait(0);
  status.jobs = 404;
  await wait();
  expect(states()).toEqual(['added', 'failed']);
});

it('adds a link right away under the title the importer finds', async () => {
  await search('https://example.com/song');
  expect(imports).toEqual([{ url: 'https://example.com/song', library_id: 'music' }]);
  expect(finder.songs).toMatchObject([{ title: 'https://example.com/song', state: 'adding' }]);
  jobs = [{ id: 'j1', status: 'done', title: 'Harbor', track_id: 't1' }];
  await wait();
  expect(finder.songs).toMatchObject([{ title: 'Harbor', state: 'added' }]);
  expect(said).toEqual(['Harbor added']);
});

it('drops the answer of an earlier search and shows that one failed', async () => {
  const answers: Array<(res: Response) => void> = [];
  const { fetch } = globalThis;
  vi.stubGlobal('fetch', (url: string, init?: RequestInit) =>
    url.startsWith(SEARCH) ? new Promise((resolve) => answers.push(resolve)) : fetch(url, init));
  const first = search('one');
  const second = search('two');
  answers[1](new Response('{"items":[{"id":"2","title":"Two"}]}'));
  await second;
  answers[0](new Response('{"items":[{"id":"1","title":"One"}]}'));
  await first;
  expect(finder.songs?.map((song) => song.title)).toEqual(['Two']);

  const third = search('three');
  expect([finder.searching, finder.songs]).toEqual([true, null]);
  answers[2](new Response('{"error":"importer_unreachable"}', { status: 502 }));
  await third;
  expect([finder.searching, (finder.error as Error).message]).toEqual([false, 'Importer unreachable']);
});

it('shows what else the importer works on', async () => {
  jobs = [{ id: 'x', status: 'running', title: 'Other' }, { id: 'y', status: 'done' }, { id: 'z', status: 'error', error: 'no' }];
  await finder.load();
  await wait(0);
  expect(finder.others.map((job) => job.id)).toEqual(['x', 'z']);
  jobs = [{ id: 'x', status: 'done' }];
  await wait();
  expect(finder.others).toEqual([]);
  expect([said, vi.mocked(page.refresh).mock.calls]).toEqual([[], [[0]]]);
});

it('forgets everything with the user', async () => {
  await search('glass');
  finder.open(finder.songs![0]);
  await wait(0);
  finder.reset();
  library.reset(null);
  jobs = [{ id: 'j1', status: 'done' }];
  await wait(60_000);
  expect([finder.songs, finder.ready, said]).toEqual([null, false, []]);
});

it('puts an added song in the place of the missing one', async () => {
  const iron = { id: 'w1', title: 'Iron', artist: 'Vela', album: null, is_favorite: false, plays: 3 };
  finder.searchFor(iron);
  await wait(0);
  expect([finder.query, finder.wanted, finder.songs?.length]).toEqual(['Vela Iron', iron, 2]);
  const [glass, copper] = finder.songs!;
  await finder.add(glass);
  expect(finder.wanted).toBe(null);
  await finder.add(copper);

  // It fails first. The second try is still for the missing song.
  jobs = [{ id: 'j1', status: 'failed', error: 'Gone' }, { id: 'j2', status: 'done', track_id: 't2' }];
  await wait();
  expect([states(), taken]).toEqual([['failed', 'added'], []]);
  await finder.add(finder.songs![0]);
  jobs = [{ id: 'j3', status: 'done', track_id: 't3' }];
  status.track = 404;
  await wait();
  expect(states()).toEqual(['added', 'added']);
  expect(said.filter((text) => text.includes('missing'))).toEqual([]);
});

it('says when an added song is still missing', async () => {
  finder.searchFor({ id: 'w 1', title: 'Iron', artist: 'Vela', album: null, is_favorite: false, plays: 3 });
  await wait(0);
  await finder.add(finder.songs![0]);
  jobs = [{ id: 'j1', status: 'done', track_id: 't1' }];
  await wait();
  expect(taken).toEqual([['/api/v1/wanted-songs/w%201/track', { track_id: 't1' }]]);

  finder.searchFor({ id: 'w2', title: 'Zinc', artist: 'Vela', album: null, is_favorite: false, plays: 3 });
  await wait(0);
  await finder.add(finder.songs![1]);
  jobs = [{ id: 'j2', status: 'done', track_id: 't2' }];
  status.track = 500;
  await wait();
  expect(said.at(-1)).toMatch(/^Copper still missing: /);
});

it('knows which importers read the export of their service', async () => {
  await wait(0);
  expect(finder.readers).toEqual([]);
  importers = ['off', 'side', 'dead', 'reader'].map((id) => ({ id, name: id, enabled: id !== 'off' }));
  readsLibrary = ['off', 'reader'];
  await finder.load();
  await wait(0);
  expect(finder.readers.map((imp) => imp.id)).toEqual(['reader']);
  finder.reset();
  expect(finder.readers).toEqual([]);
});
