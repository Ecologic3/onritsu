import {
  api,
  type AlbumSummary,
  type ArtistSummary,
  type FolderListing,
  type StatsRange,
  type Track,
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
  type SongRow,
  type SortKey,
} from './songs';
import { ui } from './ui.svelte';

const EMPTY_FOLDER: FolderListing = { path: '', folders: [], tracks: [] };

/** One line of the artist, album and folder lists. */
export interface Group {
  key: string;
  title: string;
  sub?: string;
  coverId: string | null;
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
  loading = $state(false);
  error = $state<unknown>(null);
  /** Keys of the selected rows, or null while not selecting. */
  selected = $state.raw<Set<string | number> | null>(null);
  statsRange = $state<StatsRange>('month');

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

  summary = $derived.by(() => {
    const empty = this.rows.length === 0 && this.groups.length === 0;
    if (this.error || (this.loading && empty)) return '';
    const { tab } = this.route;
    const folders = tab === 'folders' && this.groups.length > 0;
    if (this.hasSongs && !folders) return summary(this.rows);
    if (tab === 'artists' || tab === 'albums' || tab === 'folders') {
      return countOf(this.groups.length, tab.slice(0, -1));
    }
    return '';
  });

  private sorts = $state.raw<Record<string, SortKey | null>>({});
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
  /** Changes made during a load. Its answer can be older than they are. */
  private changes: Array<(track: Track) => Track | null> = [];

  private titleOf(route: Route): string {
    if (route.artist !== undefined) return route.artist;
    if (route.album) return route.album.name ?? 'Singles';
    if (route.folder) return route.folder.split('/').at(-1)!;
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

  setSort(key: SortKey | null) {
    this.sorts = { ...this.sorts, [this.id]: key };
  }

  /** Shows a route. A new filter on the same page loads nothing, unless it is opened again. */
  open(route: Route, again = false): Promise<void> {
    const samePage = pageOf(route) === this.id;
    this.route = route;
    if (samePage) return again ? this.load() : Promise.resolve();
    this.selected = null;
    this.tracks = [];
    this.folder = EMPTY_FOLDER;
    return this.load();
  }

  close() {
    this.latest.abort();
    this.route = { tab: 'songs' };
    this.sorts = {};
    this.statsRange = 'month';
    this.selected = null;
    this.tracks = [];
    this.artists = [];
    this.albums = [];
    this.folder = EMPTY_FOLDER;
    this.error = null;
  }

  async load(): Promise<void> {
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
      if (!load.signal.aborted) this.error = err;
    } finally {
      if (this.latest === load) {
        this.loading = false;
        this.morePages = false;
      }
    }
  }

  private async fetchPage({ tab, artist, album, folder, playlist }: Route, signal: AbortSignal) {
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
      const res = SMART_PLAYLISTS[playlist]
        ? await api.getSmartPlaylist(playlist)
        : await library.inOrder(() => api.getPlaylist(playlist));
      if (!signal.aborted) this.tracks = this.changed(res.tracks);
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

  async moveTrack(track: Track, delta: number) {
    const from = this.tracks.findIndex((t) => t.id === track.id);
    const next = moved(this.tracks, from, from + delta);
    if (!next) return;
    const ids = next.map((t) => t.id);
    await this.savePlaylist(next, (id) => api.replacePlaylistTracks(id, ids), 'Order not saved');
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
