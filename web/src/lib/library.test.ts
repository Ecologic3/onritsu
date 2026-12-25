import { afterEach, expect, it, vi } from 'vitest';
import type { Track } from './api';
import { library } from './library.svelte';

afterEach(() => {
  library.reset(null);
  vi.unstubAllGlobals();
});

it('has no counts before they are loaded', async () => {
  let answer: unknown = { libraries: [] };
  vi.stubGlobal('fetch', async () => new Response(JSON.stringify(answer)));
  library.reset({ id: 'u1', username: 'adam', role: 'owner' });
  expect([library.loaded, library.songs, library.favorites]).toEqual([false, null, null]);

  await library.loadLibraries();
  expect([library.loaded, library.songs]).toEqual([true, 0]);
  answer = { libraries: [{ id: 'a', track_count: 2 }, { id: 'b', track_count: 3 }] };
  await library.loadLibraries();
  expect(library.songs).toBe(5);

  answer = { playlists: [], smart_playlists: [{ kind: 'favorites', track_count: 4 }] };
  await library.loadPlaylists();
  expect(library.favorites).toBe(4);
});

it('leaves no empty playlist behind when its songs cannot be added', async () => {
  const calls: string[] = [];
  let canAdd = false;
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    const call = `${init?.method ?? 'GET'} ${url.replace('/api/v1/', '')}`;
    calls.push(call);
    if (call === 'POST playlists') return new Response(JSON.stringify({ playlist: { id: 'p1', name: 'Mix' } }));
    if (call.endsWith('/tracks')) return new Response(JSON.stringify({ added: 1 }), { status: canAdd ? 200 : 500 });
    if (call.startsWith('DELETE')) return new Response(null, { status: 204 });
    return new Response('{}', { status: 503 });
  });
  const songs = [{ id: 't1' } as Track];
  await expect(library.createPlaylist('Mix', songs)).rejects.toThrow();
  expect(calls).toContain('DELETE playlists/p1');

  // That the list cannot be loaded again does not undo it.
  canAdd = true;
  calls.length = 0;
  await expect(library.createPlaylist('Mix', songs)).resolves.toMatchObject({ id: 'p1' });
  expect(calls).not.toContain('DELETE playlists/p1');
});
