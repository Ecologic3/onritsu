import { addToPlaylist } from './addToPlaylist';
import { api, type LibraryRecord, type PlaylistSummary, type Track, type UserInfo } from './api';

export const ROLES: Record<UserInfo['role'], string> = { owner: 'Owner', admin: 'Admin', member: 'Member' };

export const SMART_PLAYLISTS: Record<string, string> = {
  favorites: 'Favorites',
  'recently-added': 'Recently added',
  'most-played': 'Most played',
  'never-played': 'Never played',
};

/** What the server offers the signed-in user. */
class Library {
  user = $state.raw<UserInfo | null>(null);
  libraries = $state.raw<LibraryRecord[]>([]);
  /** False until the libraries are known. */
  loaded = $state(false);
  playlists = $state.raw<PlaylistSummary[]>([]);
  /** null until it is known, like `songs`. */
  favorites = $state<number | null>(null);

  isAdmin = $derived(this.user?.role === 'owner' || this.user?.role === 'admin');
  writable = $derived(this.libraries.filter((lib) => lib.can_write));
  songs = $derived(this.loaded ? this.libraries.reduce((sum, lib) => sum + lib.track_count, 0) : null);

  private playlistSeq = 0;
  private writes: Promise<unknown> = Promise.resolve();

  /** Forgets everything of the last user. */
  reset(user: UserInfo | null) {
    this.user = user;
    this.libraries = [];
    this.loaded = false;
    this.playlists = [];
    this.favorites = null;
  }

  canEdit(track: Track): boolean {
    return this.writable.some((lib) => lib.id === track.library_id);
  }

  async loadLibraries() {
    const { user } = this;
    const res = await api.libraries();
    if (user !== this.user) return;
    this.libraries = res.libraries;
    this.loaded = true;
  }

  async loadPlaylists() {
    const { user } = this;
    const seq = ++this.playlistSeq;
    const [own, smart] = await Promise.all([api.playlists(), api.smartPlaylists()]);
    if (seq !== this.playlistSeq || user !== this.user) return;
    this.playlists = own.playlists;
    this.favorites = smart.smart_playlists.find((s) => s.kind === 'favorites')?.track_count ?? 0;
  }

  /** Loads what may have changed elsewhere, after the changes made here. */
  refresh() {
    if (!this.user) return;
    void this.inOrder(() => Promise.all([this.loadPlaylists(), this.loadLibraries()])).catch(() => {});
  }

  /** Runs playlist changes one after another, so the server ends with the last one. */
  inOrder<T>(run: () => Promise<T>): Promise<T> {
    const result = this.writes.then(run);
    this.writes = result.catch(() => {});
    return result;
  }

  async movePlaylist(from: number, to: number) {
    const next = moved(this.playlists, from, to);
    if (!next) return;
    this.playlistSeq += 1;
    this.playlists = next;
    const seq = this.playlistSeq;
    try {
      await this.inOrder(() => api.reorderPlaylists(next.map((p) => p.id)));
    } finally {
      if (seq === this.playlistSeq) await this.loadPlaylists();
    }
  }

  async renamePlaylist(id: string, name: string) {
    await api.renamePlaylist(id, name);
    await this.loadPlaylists();
  }

  async deletePlaylist(id: string) {
    await this.inOrder(() => api.deletePlaylist(id));
    await this.loadPlaylists();
  }

  /** Creates a playlist, with all of the songs or not at all. */
  async createPlaylist(name: string, tracks: Track[] = []): Promise<PlaylistSummary> {
    const { playlist } = await api.createPlaylist(name);
    try {
      if (tracks.length > 0) await addToPlaylist(playlist.id, tracks);
    } catch (err) {
      await api.deletePlaylist(playlist.id).catch(() => {});
      throw err;
    } finally {
      await this.loadPlaylists().catch(() => {});
    }
    return playlist;
  }
}

export function moved<T>(list: T[], from: number, to: number): T[] | null {
  if (!list[from] || !list[to]) return null;
  const next = [...list];
  const [item] = next.splice(from, 1);
  next.splice(to, 0, item);
  return next;
}

export const library = new Library();
