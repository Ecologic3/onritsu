import type { Track } from './api';
import { library } from './library.svelte';
import { nav } from './nav.svelte';
import { page } from './page.svelte';
import { player } from './player.svelte';
import { countOf, SORTS, type SongRow } from './songs';
import { ui, type MenuEntry } from './ui.svelte';

export function playNext(tracks: Track[]) {
  player.playNext(tracks);
  ui.say(tracks.length === 1 ? 'Plays next' : `${countOf(tracks.length, 'song')} play next`);
}

export function addToQueue(tracks: Track[]) {
  player.enqueue(tracks);
  ui.say(`Added ${countOf(tracks.length, 'song')} to the queue`);
}

function moveEntries(index: number, count: number, move: (delta: number) => void): MenuEntry[] {
  return [
    { icon: 'up', label: 'Move up', stays: true, disabled: index <= 0, run: () => move(-1) },
    {
      icon: 'down',
      label: 'Move down',
      stays: true,
      disabled: index < 0 || index >= count - 1,
      run: () => move(1),
    },
  ];
}

function placeEntries({ key, track }: SongRow): MenuEntry[] {
  const canMove = !page.sort && !page.route.query;
  if (page.route.tab === 'queue') {
    const index = player.entries.findIndex((e) => e.key === key);
    const move = (delta: number) => player.moveQueueItem(index, index + delta);
    return [
      null,
      ...(canMove ? moveEntries(index, player.entries.length, move) : []),
      { icon: 'remove', label: 'Remove from queue', run: () => player.removeFromQueue(index) },
    ];
  }
  if (!page.playlist) return [];
  const index = page.tracks.findIndex((t) => t.id === track.id);
  const move = (delta: number) => void page.moveTrack(track, delta);
  return [
    null,
    ...(canMove ? moveEntries(index, page.tracks.length, move) : []),
    {
      icon: 'remove',
      label: `Remove from "${page.playlist.name}"`,
      run: () => void page.removeFromPlaylist(track),
    },
  ];
}

/** `row` is null for the song that is playing, outside of any list. */
export function openSongMenu(at: Element | DOMRect, track: Track, row: SongRow | null) {
  ui.openMenu(at, `${track.artist} - ${track.title}`, () => [
    { icon: 'next1', label: 'Play next', run: () => playNext([track]) },
    { icon: 'queue', label: 'Add to queue', run: () => addToQueue([track]) },
    { icon: 'plus', label: 'Add to playlist', run: () => { ui.picking = [track]; } },
    {
      icon: 'heart',
      label: track.is_favorite ? 'Remove from favorites' : 'Add to favorites',
      active: track.is_favorite,
      run: () => void page.toggleFavorite(track),
    },
    null,
    ...(track.artists ?? [track.artist]).map((artist): MenuEntry => ({
      icon: 'artist',
      label: track.artists ? `Go to ${artist}` : 'Go to artist',
      run: () => nav.go({ tab: 'artists', artist }),
    })),
    {
      icon: 'album',
      label: 'Go to album',
      run: () =>
        nav.go({
          tab: 'albums',
          album: { artist: track.album_artist || track.artist, name: track.album },
        }),
    },
    library.canEdit(track) && { icon: 'edit', label: 'Edit tags', run: () => { ui.editing = track; } },
    ...(row ? placeEntries(row) : []),
  ]);
}

async function withSongs(run: (tracks: Track[]) => void) {
  const songs = await page.songs();
  if (songs) run(songs);
}

async function renamePlaylist(id: string, name: string) {
  const next = await ui.prompt('Rename playlist', 'Rename', name);
  if (!next || next === name) return;
  try {
    await library.renamePlaylist(id, next);
  } catch (err) {
    ui.fail(err, 'Playlist not renamed');
  }
}

async function deletePlaylist(id: string, name: string) {
  if (!(await ui.confirm(`Delete "${name}"?`, 'Delete'))) return;
  try {
    await library.deletePlaylist(id);
    nav.forget({ tab: 'playlists', playlist: id });
  } catch (err) {
    ui.fail(err, `"${name}" not deleted`);
  }
}

async function saveQueue() {
  const name = await ui.prompt('Save queue as playlist', 'Save');
  if (!name) return;
  try {
    const playlist = await library.createPlaylist(name, player.queue);
    ui.say(`Saved "${playlist.name}"`);
  } catch (err) {
    ui.fail(err, 'Playlist not created');
  }
}

export async function newPlaylist() {
  const name = await ui.prompt('New playlist', 'Create');
  if (!name) return;
  try {
    const playlist = await library.createPlaylist(name);
    nav.go({ tab: 'playlists', playlist: playlist.id });
  } catch (err) {
    ui.fail(err, 'Playlist not created');
  }
}

export function openListMenu(at: Element) {
  const { playlist } = page;
  if (page.route.tab === 'queue') {
    ui.openMenu(at, page.title, () => [
      { icon: 'list', label: 'Save as playlist', run: () => void saveQueue() },
      { icon: 'close', label: 'Clear queue', run: () => player.clearQueue() },
    ]);
    return;
  }
  const { source } = page;
  ui.openMenu(at, page.title, () => [
    ...(page.rows.length > 0
      ? ([
          {
            icon: 'shuffle',
            label: 'Shuffle',
            run: () => void withSongs((songs) => player.playShuffled(songs, source)),
          },
          { icon: 'next1', label: 'Play next', run: () => void withSongs(playNext) },
          { icon: 'queue', label: 'Add to queue', run: () => void withSongs(addToQueue) },
          {
            icon: 'plus',
            label: 'Add to playlist',
            run: () => void withSongs((songs) => { ui.picking = songs; }),
          },
        ] satisfies MenuEntry[])
      : []),
    ...(playlist
      ? ([
          page.rows.length > 0 && null,
          {
            icon: 'edit',
            label: 'Rename',
            run: () => void renamePlaylist(playlist.id, playlist.name),
          },
          ...moveEntries(
            library.playlists.findIndex((p) => p.id === playlist.id),
            library.playlists.length,
            (delta) => {
              library
                .movePlaylist(playlist.id, delta)
                .catch((err: unknown) => ui.fail(err, 'Order not saved'));
            },
          ),
          {
            icon: 'remove',
            label: 'Delete',
            danger: true,
            run: () => void deletePlaylist(playlist.id, playlist.name),
          },
        ] satisfies MenuEntry[])
      : []),
  ]);
}

export function openSortMenu(at: Element) {
  ui.openMenu(at, 'Sort by', () =>
    SORTS.filter(([key]) => key || !page.defaultSort).map(([key, label]) => ({
      label,
      active: page.sort === key,
      run: () => page.setSort(key),
    })),
  );
}
