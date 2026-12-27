import type { ImportReport, Track } from './api';
import { formatDurationMs } from './format';

export type SortKey = 'title' | 'artist' | 'album' | 'length' | 'added';

export const SORTS: Array<[SortKey | null, string]> = [
  [null, 'Default'],
  ['title', 'Title'],
  ['artist', 'Artist'],
  ['album', 'Album'],
  ['length', 'Length'],
  ['added', 'Date added'],
];

/** One line of a song list. The queue can hold a song twice, so the song id is not enough. */
export interface SongRow {
  key: string | number;
  track: Track;
}

const collator = new Intl.Collator(undefined, { sensitivity: 'base', numeric: true });

const COMPARE: Record<SortKey, (a: Track, b: Track) => number> = {
  title: (a, b) => collator.compare(a.title, b.title),
  artist: (a, b) => collator.compare(a.artist, b.artist),
  album: (a, b) => collator.compare(a.album ?? '', b.album ?? ''),
  length: (a, b) => a.duration_ms - b.duration_ms,
  added: (a, b) => b.created_at - a.created_at,
};

export function sortSongs(rows: SongRow[], key: SortKey | null): SongRow[] {
  if (!key) return rows;
  const compare = COMPARE[key];
  return [...rows].sort((a, b) => compare(a.track, b.track));
}

/** Drops case and accents, so "dvorak" finds "Dvořák". */
export function fold(text: string): string {
  return text.normalize('NFD').replace(/\p{M}/gu, '').toLowerCase();
}

/** True for texts that contain every word of the query. */
export function matcher(query: string): (text: string) => boolean {
  const words = fold(query).split(/\s+/).filter(Boolean);
  return (text) => {
    const folded = fold(text);
    return words.every((word) => folded.includes(word));
  };
}

const searchTexts = new WeakMap<Track, string>();

function searchText(track: Track): string {
  let text = searchTexts.get(track);
  if (text === undefined) {
    text = fold(`${track.title} ${track.artist} ${track.album ?? ''}`);
    searchTexts.set(track, text);
  }
  return text;
}

export function filterSongs(rows: SongRow[], query: string): SongRow[] {
  if (!query.trim()) return rows;
  const matches = matcher(query);
  return rows.filter((row) => matches(searchText(row.track)));
}

export function formatSize(bytes: number): string {
  const mb = bytes / 1_000_000;
  return mb < 1000 ? `${Math.round(mb)} MB` : `${(mb / 1000).toFixed(1)} GB`;
}

/** "42 / 2:40:00 / 272 MB" */
export function summary(rows: SongRow[]): string {
  let ms = 0;
  let bytes = 0;
  for (const { track } of rows) {
    ms += track.duration_ms;
    bytes += track.file_size;
  }
  return `${rows.length} / ${formatDurationMs(ms)} / ${formatSize(bytes)}`;
}

export function countOf(count: number, noun: string): string {
  return `${count} ${noun}${count === 1 ? '' : 's'}`;
}

/** "Artist - Album" */
export function artistAlbum(track: Track): string {
  return track.album ? `${track.artist} - ${track.album}` : track.artist;
}

/** For example "Imported 2 playlists, 5000 plays, 190 songs missing". */
export function importMessage({ playlists, songs, plays }: ImportReport): string {
  const missing = songs.total - songs.matched;
  const parts = [playlists > 0 && countOf(playlists, 'playlist'), plays.total > 0 && countOf(plays.total, 'play')].filter(Boolean);
  if (parts.length === 0) parts.push(countOf(songs.total, 'song'));
  if (missing > 0) parts.push(`${countOf(missing, 'song')} missing`);
  return `Imported ${parts.join(', ')}`;
}
