import type { Rgb } from './accent';
import {
  api,
  type AlbumSummary,
  type ArtistSummary,
  type FolderListing,
  type StatsRange,
  type Track,
  type WantedSong,
} from './api';
import { library, moved, SMART_PLAYLISTS } from './library.svelte';
import { player, type PlaySource } from './player.svelte';
import { pageOf, type Route } from './route';
import {
  countOf,
  filterSongs,
  matcher,
  sortSongs,
  summary,
  SORTS,
  type SongRow,
  type SortKey,
} from './songs';
import { ui } from './ui.svelte';

const EMPTY_FOLDER: FolderListing = { path: '', folders: [], tracks: [] };
const REFRESH_MS = 30_000;

/** One line of the artist, album and folder lists. */
export interface Group {
  key: string;
  title: string;
  sub?: string;
  coverId: string | null;
  coverHash?: string | null;
  songs: number;
  route: Route;
}

/** The open page and what it shows. */
class Page {
  route = $state.raw<Route>({ tab: 'songs' });
  id = $derived(pageOf(this.route));
  // Raw: these can hold tens of thousands of songs.
  tracks = $state.raw<Track[]>([]);
  artists = $state.raw<ArtistSummary[]>([]);
  albums = $state.raw<AlbumSummary[]>([]);
  folder = $state.raw<FolderListing>(EMPTY_FOLDER);
  /** Songs of an import that are not there yet: those of the open playlist, or all of them. */
  missing = $state.raw<WantedSong[]>([]);
  loading = $state(false);
  error = $state<unknown>(null);
  /** Keys of the selected rows, or null while not selecting. */
  selected = $state.raw<Set<string | number> | null>(null);
  /** The rows have handles to move them. */
  reordering = $state(false);
  statsRange = $state<StatsRange>('month');
  /** The accent of this page, null for the one of the playing song. */
  accent = $state.raw<Rgb | null>(null);

  /** The own playlist that is open. */
  playlist = $derived(library.playlists.find((p) => p.id === this.route.playlist) ?? null);
  title = $derived.by(() => this.titleOf(this.route));
  source = $derived<PlaySource>({ page: this.id, name: this.title });

  /** Shows songs, not groups or settings. */
  hasSongs = $derived.by(() => {
    const { tab, artist, album } = this.route;
    if (tab === 'folders') return this.tracks.length > 0;
    return ['songs', 'playlists', 'queue'].includes(tab) || artist !== undefined || Boolean(album);
  });

  private allGroups = $derived.by<Group[]>(() => {
    const { tab, artist, album } = this.route;
    if (tab === 'artists' && artist === undefined) {
      return this.artists.map((a) => ({
        key: a.name,
        title: a.name,
        coverId: a.cover_track_id,
        coverHash: a.cover_hash,
        songs: a.track_count,
        route: { tab, artist: a.name },
      }));
    }
    if (tab === 'albums' && !album) {
      return this.albums.map((a) => ({
        key: `${a.artist}/${a.is_singles ? '' : a.name}`,
        title: a.is_singles ? 'Singles' : a.name,
        sub: a.artist,
        coverId: a.cover_track_id,
        coverHash: a.cover_hash,
        songs: a.track_count,
        route: { tab, album: { artist: a.artist, name: a.is_singles ? null : a.name } },
      }));
    }
    if (tab === 'folders') {
      return this.folder.folders.map((f) => ({
        key: f.path,
        title: f.name,
        coverId: null,
        songs: f.track_count,
        route: { tab, folder: f.path },
      }));
    }
    return [];
  });

  groups = $derived.by(() => {
    const { query } = this.route;
    if (!query) return this.allGroups;
    const matches = matcher(query);
    return this.allGroups.filter((g) => matches(`${g.title} ${g.sub ?? ''}`));
  });

  shownMissing = $derived.by(() => {
    const { query } = this.route;
    if (!query) return this.missing;
    const matches = matcher(query);
    return this.missing.filter((s) => matches(`${s.title} ${s.artist} ${s.album ?? ''}`));
  });

  summary = $derived.by(() => {
    const empty = this.rows.length === 0 && this.groups.length === 0;
    if (this.error || (this.loading && empty)) return '';
    const { tab, missing } = this.route;
    if (missing) return this.loading && this.missing.length === 0 ? '' : countOf(this.shownMissing.length, 'song');
    const folders = tab === 'folders' && this.groups.length > 0;
    if (this.hasSongs && !folders) return summary(this.rows);
    if (tab === 'artists' || tab === 'albums' || tab === 'folders') {
      return countOf(this.groups.length, tab.slice(0, -1));
    }
    return '';
  });

  private sorts = $state.raw<Record<string, SortKey | null>>({});
  private sortsKey = '';
  /** Lists without an order of their own go by artist. */
  defaultSort = $derived<SortKey | null>(
    this.route.tab === 'songs' || this.route.playlist === 'never-played' ? 'artist' : null,
  );
  sort = $derived(this.sorts[this.id] ?? this.defaultSort);

  // Apart from the filter, so that typing does not sort again.
  private sorted = $derived.by<SongRow[]>(() => {
    const all: SongRow[] =
      this.route.tab === 'queue'
        ? player.entries
        : this.tracks.map((track) => ({ key: track.id, track }));
    return sortSongs(all, this.sort);
  });

  /** The songs in the order they are shown. */
  rows = $derived(filterSongs(this.sorted, this.route.query ?? ''));

  selectedTracks = $derived(
    this.rows.filter((row) => this.selected?.has(row.key)).map((row) => row.track),
  );

  // Only the latest load may write its answer.
  private latest = new AbortController();
  private songsLoading: Promise<unknown> = Promise.resolve();
  private morePages = false;
  private loadedAt = 0;
  /** Changes made during a load. Its answer can be older than they are. */
  private changes: Array<(track: Track) => Track | null> = [];

  private titleOf(route: Route): string {
    if (route.artist !== undefined) return route.artist;
    if (route.album) return route.album.name ?? 'Singles';
    if (route.folder) return route.folder.split('/').at(-1)!;
    if (route.missing) return 'Missing';
    if (route.playlist) return SMART_PLAYLISTS[route.playlist] ?? this.playlist?.name ?? 'Playlist';
    const titles: Record<Exclude<Route['tab'], 'settings'>, string> = {
      songs: 'All songs',
      playlists: 'Playlists',
      queue: 'Queue',
      artists: 'Artists',
      albums: 'Albums',
      folders: 'Folders',
      stats: 'Stats',
      add: 'Add music',
    };
    if (route.tab !== 'settings') return titles[route.tab];
    const settings = {
      libraries: 'Libraries',
      status: 'Server status',
      users: 'Users',
      invites: 'Invites',
      keys: 'API keys',
    };
    return route.settings ? settings[route.settings] : 'Settings';
  }

  /** Every user of a browser has orders of their own. */
  start(userId: string) {
    this.sortsKey = `onritsu.sorts.${userId}`;
    this.sorts = {};
    try {
      const saved = JSON.parse(localStorage.getItem(this.sortsKey) ?? '{}') as Record<string, unknown>;
      const known = Object.entries(saved).flatMap(([id, key]) => {
        const sort = SORTS.find(([k]) => k !== null && k === key);
        return sort ? [[id, sort[0]] as const] : [];
      });
      this.sorts = Object.fromEntries(known);
    } catch {
      // Unreadable or no storage: every list starts with its default.
    }
  }

  setSort(key: SortKey | null) {
    this.reordering = false;
    const { [this.id]: _, ...others } = this.sorts;
    this.sorts = key === this.defaultSort ? others : { ...others, [this.id]: key };
    try {
      localStorage.setItem(this.sortsKey, JSON.stringify(this.sorts));
    } catch {
      // Without storage the order lasts until the page is loaded again.
    }
  }

  /** The songs have an order of their own, which can be changed. */
  canReorder = $derived(
    (this.route.tab === 'queue' ? player.entries.length : this.playlist ? this.tracks.length : 0) > 1,
  );

  /** Selecting or moving songs. Back ends it before it leaves the page. */
  get inMode(): boolean {
    return this.selected !== null || this.reordering;
  }

  endModes() {
    this.selected = null;
    this.reordering = false;
  }

  /** Shows a route. A new filter on the same page loads nothing, unless it is opened again. */
  open(route: Route, again = false): Promise<void> {
    const samePage = pageOf(route) === this.id;
    this.route = route;
    if (samePage) return again ? this.load() : Promise.resolve();
    this.endModes();
    this.tracks = [];
    this.missing = [];
    this.folder = EMPTY_FOLDER;
    return this.load();
  }

  close() {
    this.latest.abort();
    this.route = { tab: 'songs' };
    this.sorts = {};
    this.statsRange = 'month';
    this.endModes();
    this.tracks = [];
    this.missing = [];
    this.artists = [];
    this.albums = [];
    this.folder = EMPTY_FOLDER;
    this.error = null;
  }

  /** Loads what may have changed elsewhere since the page was loaded. */
  refresh(minAge = REFRESH_MS) {
    if (this.loading || this.inMode || Date.now() - this.loadedAt < minAge) return;
    void this.load(true);
  }

  /** A `quiet` load that fails leaves the page as it is. */
  async load(quiet = false): Promise<void> {
    this.loadedAt = Date.now();
    this.latest.abort();
    const load = new AbortController();
    this.latest = load;
    this.loading = true;
    this.error = null;
    this.morePages = false;
    this.changes = [];
    try {
      await this.fetchPage(this.route, load.signal);
    } catch (err) {
      if (!load.signal.aborted && !quiet) this.error = err;
    } finally {
      if (this.latest === load) {
        this.loading = false;
        this.morePages = false;
      }
    }
  }

  private async fetchPage({ tab, artist, album, folder, playlist, missing }: Route, signal: AbortSignal) {
    if (tab === 'songs') {
      await this.fetchSongs({}, signal);
    } else if (artist !== undefined) {
      await this.fetchSongs({ artist }, signal);
    } else if (album) {
      await this.fetchSongs(
        { album: album.name ?? undefined, no_album: album.name === null, album_artist: album.artist },
        signal,
      );
    } else if (playlist) {
      const isOwn = !SMART_PLAYLISTS[playlist];
      const res = isOwn
        ? await library.inOrder(() => api.getPlaylist(playlist))
        : await api.getSmartPlaylist(playlist);
      if (signal.aborted) return;
      this.tracks = this.changed(res.tracks);
      // The playlist is of use without them.
      if (isOwn) await this.fetchMissing(signal, playlist).catch(() => {});
    } else if (tab === 'add') {
      // Only their number is shown among everything else.
      await this.fetchMissing(signal).catch((err: unknown) => {
        if (missing) throw err;
      });
    } else if (tab === 'artists') {
      const res = await api.artists();
      if (!signal.aborted) this.artists = res.artists;
    } else if (tab === 'albums') {
      const res = await api.albums();
      if (!signal.aborted) this.albums = res.albums;
    } else if (tab === 'folders') {
      const res = await api.folders(folder);
      if (signal.aborted) return;
      this.folder = res;
      this.tracks = this.changed(res.tracks);
    }
  }

  private async fetchMissing(signal: AbortSignal, playlist?: string) {
    const songs = await api.wantedSongs(playlist);
    if (!signal.aborted) this.missing = songs;
  }

  private async fetchSongs(params: Parameters<typeof api.allTracks>[0], signal: AbortSignal) {
    const all = api.allTracks(
      params,
      (loaded) => {
        if (signal.aborted) return;
        this.morePages = true;
        if (loaded.length > this.tracks.length) this.tracks = this.changed(loaded);
      },
      signal,
    );
    this.songsLoading = all;
    const loaded = await all;
    if (!signal.aborted) this.tracks = this.changed(loaded);
  }

  /** All shown songs. Waits for the later parts of a big list; null when the page has changed. */
  async songs(): Promise<Track[] | null> {
    if (this.morePages) {
      const load = this.latest;
      await this.songsLoading.catch(() => {});
      if (load !== this.latest) return null;
    }
    return this.rows.map((row) => row.track);
  }

  async play(row: SongRow) {
    if (this.route.tab === 'queue') {
      player.playIndex(player.entries.findIndex((e) => e.key === row.key));
      return;
    }
    const songs = await this.songs();
    if (songs) player.playList(songs, this.rows.findIndex((r) => r.key === row.key), this.source);
  }

  changeTracks(change: (track: Track) => Track | null) {
    if (this.loading) this.changes.push(change);
    this.tracks = this.tracks.flatMap((t) => change(t) ?? []);
  }

  private changed(tracks: Track[]): Track[] {
    return this.changes.reduce((all, change) => all.flatMap((t) => change(t) ?? []), tracks);
  }

  /** Shows edited tags. The song may belong to another artist or album now. */
  updateTrack(updated: Track) {
    this.changeTracks((t) => (t.id === updated.id ? updated : t));
    if (this.route.artist !== undefined || this.route.album) void this.load();
  }

  private setFavorite(track: Track, value: boolean) {
    player.setFavorite(track.id, value);
    if (library.favorites !== null) library.favorites += value ? 1 : -1;
    const leaves = !value && this.route.playlist === 'favorites';
    this.changeTracks((t) => {
      if (t.id !== track.id) return t;
      return leaves ? null : { ...t, is_favorite: value };
    });
  }

  private favoriteBusy = new Set<string>();

  async toggleFavorite(track: Track) {
    if (this.favoriteBusy.has(track.id)) return;
    this.favoriteBusy.add(track.id);
    const next = !track.is_favorite;
    this.setFavorite(track, next);
    try {
      await library.inOrder(() => (next ? api.addFavorite(track.id) : api.removeFavorite(track.id)));
      // The song is not in the list yet.
      if (next && this.route.playlist === 'favorites') void this.load();
    } catch (err) {
      this.setFavorite(track, !next);
      if (this.route.playlist === 'favorites') void this.load();
      ui.fail(err, 'Favorite not saved');
    } finally {
      this.favoriteBusy.delete(track.id);
    }
  }

  /** Shows a playlist change at once and saves it. If saving fails, the saved list comes back. */
  private async savePlaylist(
    next: Track[],
    save: (id: string) => Promise<{ skipped?: string[] } | void>,
    what: string,
  ) {
    const id = this.playlist?.id;
    if (!id) return;
    const before = this.tracks;
    this.tracks = next;
    const stillOpen = () => this.route.playlist === id;
    try {
      const res = await library.inOrder(() => save(id));
      if (res?.skipped?.length && stillOpen()) await this.load();
    } catch (err) {
      ui.fail(err, what);
      if (!stillOpen()) return;
      this.tracks = before;
      await this.load();
    }
  }

  /** Moves a song of the queue or of an own playlist, shown in its own order. */
  moveSong(from: number, to: number) {
    if (this.route.tab === 'queue') player.moveQueueItem(from, to);
    else void this.moveTrack(from, to);
  }

  private async moveTrack(from: number, to: number) {
    const next = moved(this.tracks, from, to);
    if (!next) return;
    const ids = next.map((t) => t.id);
    await this.savePlaylist(next, (id) => api.replacePlaylistTracks(id, ids), 'Order not saved');
  }

  /** Takes a missing song out of the open playlist, or out of everything. */
  async removeMissing(song: WantedSong) {
    const { playlist } = this;
    try {
      await library.inOrder(() =>
        playlist ? api.removePlaylistTracks(playlist.id, [song.id]) : api.removeWanted(song.id),
      );
      this.missing = this.missing.filter((s) => s.id !== song.id);
    } catch (err) {
      ui.fail(err, `"${song.title}" not removed`);
    }
  }

  async removeFromPlaylist(track: Track) {
    await this.savePlaylist(
      this.tracks.filter((t) => t.id !== track.id),
      (id) => api.removePlaylistTracks(id, [track.id]),
      `Not removed from "${this.playlist?.name}"`,
    );
    await library.loadPlaylists().catch(() => {});
  }
}

export const page = new Page();
