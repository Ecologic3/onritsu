import { afterEach, expect, it, vi } from 'vitest';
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
