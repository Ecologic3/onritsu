import { ApiError, type LibraryImport } from './api';
import { zipEntries } from './zip';

/** The rest of the data is personal and not read at all. */
const FILES = /(playlist|yourlibrary|streaming_?history|endsong)[^/]*\.json$/i;
/** The players of Onritsu do not store shorter ones either. */
const MIN_LISTENED_MS = 8_000;
const LOCAL = 'spotify:local:';

type Json = Record<string, unknown>;

const isObject = (value: unknown): value is Json => typeof value === 'object' && value !== null && !Array.isArray(value);
const objects = (value: unknown): Json[] => (Array.isArray(value) ? value.filter(isObject) : []);
const text = (value: unknown): string => (typeof value === 'string' ? value.trim() : '');

class Collector {
  readonly data: LibraryImport = { songs: [], playlists: [], favorites: [], plays: [] };
  private known = new Map<string, number>();

  /** The place of a song, or null without a name. The first name of a song stays. */
  private song(title: string, artist: string, album: string, uri: string): number | null {
    if (!title || !artist) return null;
    const name = `${artist}\n${title}`;
    let at = (uri ? this.known.get(uri) : undefined) ?? this.known.get(name);
    if (at === undefined) {
      at = this.data.songs.length;
      this.data.songs.push([title, artist, album || null]);
      this.known.set(name, at);
    }
    if (uri) this.known.set(uri, at);
    this.data.songs[at][2] ??= album || null;
    return at;
  }

  private entry(item: Json): number | null {
    const track = isObject(item.track) ? item.track : item;
    const local = isObject(item.localTrack) ? text(item.localTrack.uri) : '';
    if (local.startsWith(LOCAL)) {
      const [artist, album, title] = local.slice(LOCAL.length).split(':').map(decode);
      return this.song(title ?? '', artist, album ?? '', local);
    }
    return this.song(text(track.trackName), text(track.artistName), text(track.albumName), text(track.trackUri));
  }

  addPlaylists(playlists: Json[]) {
    for (const playlist of playlists) {
      const songs = objects(playlist.items ?? playlist.tracks).map((item) => this.entry(item)).filter((at) => at !== null);
      const name = text(playlist.name);
      if (name && songs.length > 0) this.data.playlists.push({ name, songs });
    }
  }

  addFavorites(tracks: Json[]) {
    for (const { track, artist, album, uri } of tracks) {
      const at = this.song(text(track), text(artist), text(album), text(uri));
      if (at !== null) this.data.favorites.push(at);
    }
  }

  addPlays(plays: Json[]) {
    for (const play of plays) {
      // The list of the last year has no seconds and says nothing about the end.
      const isShort = 'endTime' in play;
      const at = isShort
        ? this.song(text(play.trackName), text(play.artistName), '', '')
        : this.song(
            text(play.master_metadata_track_name),
            text(play.master_metadata_album_artist_name),
            text(play.master_metadata_album_album_name),
            text(play.spotify_track_uri),
          );
      const ended = Date.parse(isShort ? `${text(play.endTime).replace(' ', 'T')}Z` : text(play.ts));
      const listened = Number(isShort ? play.msPlayed : play.ms_played);
      if (at === null || Number.isNaN(ended) || !(listened >= MIN_LISTENED_MS)) continue;
      this.data.plays.push([at, Math.floor(ended / 1000), Math.round(listened), endOf(play)]);
    }
  }
}

function endOf({ reason_end, skipped }: Json): 0 | 1 | 2 {
  if (reason_end === 'trackdone') return 1;
  return skipped === true || reason_end === 'fwdbtn' || reason_end === 'backbtn' ? 2 : 0;
}

function parse(json: string): unknown {
  try {
    return JSON.parse(json.replace(/^\uFEFF/, ''));
  } catch {
    throw new ApiError(0, 'unsupported_format');
  }
}

function decode(part: string): string {
  try {
    return decodeURIComponent(part.replaceAll('+', ' ')).trim();
  } catch {
    return part;
  }
}

/** Playlists, liked songs and plays from the data that Spotify gives its users, zipped or not. */
export async function readSpotify(files: File[]): Promise<LibraryImport> {
  const playlists: Json[] = [];
  const favorites: Json[] = [];
  const plays: Json[] = [];
  for (const file of files) {
    const entries = /\.json$/i.test(file.name) ? [{ name: file.name, text: () => file.text() }] : await zipEntries(file);
    for (const entry of entries.filter(({ name }) => FILES.test(name)).sort((a, b) => (a.name < b.name ? -1 : 1))) {
      const content = parse(await entry.text());
      if (Array.isArray(content)) {
        for (const play of objects(content)) plays.push(play);
      } else if (isObject(content)) {
        for (const playlist of objects(content.playlists)) playlists.push(playlist);
        for (const track of objects(content.tracks)) favorites.push(track);
      }
    }
  }
  // The names in playlists are better than those of the plays, which name the artist of the album.
  const found = new Collector();
  found.addPlaylists(playlists);
  found.addFavorites(favorites);
  found.addPlays(plays);
  if (found.data.songs.length === 0) throw new Error('No Spotify data');
  return found.data;
}
