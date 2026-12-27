import { describe, expect, it } from 'vitest';
import type { Track } from './api';
import { filterSongs, formatSize, importMessage, sortSongs, summary, type SongRow, type SortKey } from './songs';

const row = (id: string, fields: Partial<Track> = {}): SongRow => ({
  key: id,
  track: { id, title: id, artist: 'x', album: null, duration_ms: 1000, file_size: 0, ...fields } as Track,
});
const keys = (rows: SongRow[]) => rows.map((r) => r.key).join('');

describe('song lists', () => {
  const rows = [
    row('a', { title: 'Zebra', artist: 'Dvořák', album: 'Humoresky', duration_ms: 90_000, created_at: 1 }),
    row('b', { title: 'élan', artist: 'Kite Season', duration_ms: 30_000, created_at: 3 }),
    row('c', { title: 'Echo 10', artist: 'kite season', album: 'Loom', duration_ms: 60_000, created_at: 2 }),
    row('d', { title: 'Echo 9', artist: 'Kite Season', album: 'loom', duration_ms: 60_000, created_at: 2 }),
  ];

  it('sorts without case or accents and keeps equal songs in order', () => {
    const sorted = (key: SortKey | null) => keys(sortSongs(rows, key));
    expect(sorted(null)).toBe('abcd');
    expect(sorted('title')).toBe('dcba');
    expect(sorted('artist')).toBe('abcd');
    expect(sorted('album')).toBe('bacd');
    expect(sorted('length')).toBe('bcda');
    expect(sorted('added')).toBe('bcda');
    expect(keys(rows)).toBe('abcd');
  });

  it('finds every word in title, artist or album', () => {
    const found = (query: string) => keys(filterSongs(rows, query));
    expect(found('  ')).toBe('abcd');
    expect(found('dvorak')).toBe('a');
    expect(found('ELAN')).toBe('b');
    expect(found('loom kite')).toBe('cd');
    expect(found('loom dvorak')).toBe('');
  });

  it('sums up length and size', () => {
    expect(summary(rows)).toBe('4 / 4:00 / 0 MB');
    expect(summary([row('a', { duration_ms: 9_600_000, file_size: 271_600_000 })])).toBe(
      '1 / 2:40:00 / 272 MB',
    );
    expect(formatSize(1_240_000_000)).toBe('1.2 GB');
  });

  it('says what an import brought and what is missing', () => {
    const told = (playlists: number, songs: [number, number], plays: number) =>
      importMessage({ playlists, songs: { matched: songs[0], total: songs[1] }, plays: { matched: 0, total: plays } });
    expect(told(2, [310, 500], 1)).toBe('Imported 2 playlists, 1 play, 190 songs missing');
    expect(told(0, [1, 1], 0)).toBe('Imported 1 song');
    expect(told(0, [2, 3], 0)).toBe('Imported 3 songs, 1 song missing');
  });
});
