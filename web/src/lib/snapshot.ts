import type {
  AlbumSummary,
  ArtistSummary,
  FolderListing,
  LibraryRecord,
  PlaylistSummary,
  SmartPlaylistSummary,
  Track,
  UserInfo,
} from './api';

/** What the lists show, as the server last knew it. */
export interface Snapshot {
  user: UserInfo;
  libraries: LibraryRecord[];
  tracks: Track[];
  artists: ArtistSummary[];
  albums: AlbumSummary[];
  playlists: PlaylistSummary[];
  smart: SmartPlaylistSummary[];
  /** The ids of their songs, by the id or the kind of the playlist. */
  songs: Record<string, string[]>;
}

function songsOf({ tracks }: Snapshot, query: URLSearchParams): Track[] {
  const artist = query.get('artist')?.toLowerCase();
  const albumArtist = query.get('album_artist');
  const album = query.get('album');
  const found = tracks.filter((t) => {
    if (artist && !(t.artists ?? [t.artist]).some((name) => name.toLowerCase() === artist)) return false;
    if (albumArtist && (t.album_artist || t.artist) !== albumArtist) return false;
    if (query.has('no_album')) return !t.album?.trim();
    return !album || t.album === album;
  });
  // Songs an artist made alone come before the ones with others.
  if (artist) found.sort((a, b) => Number(Boolean(a.artists)) - Number(Boolean(b.artists)));
  const from = Number(query.get('offset') ?? 0);
  return found.slice(from, from + Number(query.get('limit') ?? found.length));
}

function folderOf({ tracks }: Snapshot, path: string): FolderListing {
  const prefix = path ? `${path}/` : '';
  const counts = new Map<string, number>();
  const songs: Track[] = [];
  for (const track of tracks) {
    if (!track.rel_path.startsWith(prefix)) continue;
    const rest = track.rel_path.slice(prefix.length);
    const end = rest.indexOf('/');
    if (end < 0) songs.push(track);
    else counts.set(rest.slice(0, end), (counts.get(rest.slice(0, end)) ?? 0) + 1);
  }
  const byName = new Intl.Collator(undefined, { sensitivity: 'accent' }).compare;
  return {
    path,
    folders: [...counts]
      .map(([name, track_count]) => ({ name, path: prefix + name, track_count }))
      .sort((a, b) => byName(a.name, b.name)),
    tracks: songs.sort((a, b) => byName(a.rel_path, b.rel_path)),
  };
}

/** What the server would answer to a request for a list, or undefined for anything else. */
export function answer(known: Snapshot, url: string): unknown {
  const { pathname, searchParams } = new URL(url, 'http://localhost');
  const [kind, id] = pathname.replace('/api/v1/', '').split('/').map(decodeURIComponent);
  const songs = () => {
    const byId = new Map(known.tracks.map((t) => [t.id, t]));
    return (known.songs[id] ?? []).flatMap((track) => byId.get(track) ?? []);
  };
  switch (`${kind}${id === undefined ? '' : '/'}`) {
    case 'setup/':
      return { setup_required: false, default_music_dir: null };
    case 'auth/':
      return id === 'me' ? { user: known.user } : undefined;
    case 'libraries':
      return { libraries: known.libraries };
    case 'tracks': {
      const tracks = songsOf(known, searchParams);
      return { tracks, count: tracks.length };
    }
    case 'artists':
      return { artists: known.artists };
    case 'albums':
      return { albums: known.albums };
    case 'folders':
      return folderOf(known, searchParams.get('path') ?? '');
    case 'playlists':
      return { playlists: known.playlists };
    case 'playlists/': {
      const playlist = known.playlists.find((p) => p.id === id);
      return playlist && { playlist, tracks: songs() };
    }
    case 'smart-playlists':
      return { smart_playlists: known.smart };
    case 'smart-playlists/':
      return { kind: id, name: known.smart.find((s) => s.kind === id)?.name, tracks: songs() };
    default:
      return undefined;
  }
}
