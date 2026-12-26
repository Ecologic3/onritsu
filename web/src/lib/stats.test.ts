import { describe, expect, it } from 'vitest';
import type { StatsRange } from './api';
import { barOf, dateName, formatListened, periodsOf, recordsOf, tilesOf, wallOf, type Share, type Tile } from './stats';
import vectors from './stats.vectors.json';

const rounded = (tiles: Tile[]) =>
  tiles.map(({ track, plays, x, y, w, h }) => [track, plays, ...[x, y, w, h].map((n) => Math.round(n * 1000) / 1000)]);
const shares = (plays: number[]): Share[] => plays.map((n, i) => [i, n]);

describe('stats', () => {
  it('arranges covers as on Android', () => {
    for (const { plays, width, height, tiles } of vectors.bars) {
      expect(rounded(barOf(shares(plays), width, height))).toEqual(tiles);
    }
    for (const { plays, height, tiles } of vectors.walls) {
      const wall = wallOf(shares(plays));
      expect(wall.height).toBe(height);
      expect(rounded(wall.tiles)).toEqual(tiles);
    }
  });

  it('puts plays into periods as on Android', () => {
    for (const { range, today, days, unit, periods, records } of vectors.periods) {
      const given = days as Parameters<typeof periodsOf>[0];
      expect(periodsOf(given, range as StatsRange, today)).toEqual({ unit, periods });
      expect(recordsOf(given)).toEqual(records);
    }
  });

  it('fills the whole area, each play with the same share', () => {
    const plays = [36, 30, 8, 8, 7, 7, 5, 5, 4, 1, 1];
    const all = plays.reduce((a, b) => a + b);
    const tiles = tilesOf(shares(plays), 300, 170);
    for (const { plays: own, x, y, w, h } of tiles) {
      expect((w * h) / own).toBeCloseTo((300 * 170) / all);
      expect(Math.min(x, y)).toBeGreaterThanOrEqual(0);
      expect(x + w).toBeLessThan(300.001);
      expect(y + h).toBeLessThan(170.001);
    }
    expect(tiles).toHaveLength(plays.length);
    expect(tilesOf([], 10, 10)).toEqual([]);
  });

  it('names days and times', () => {
    expect(dateName('2026-12-06', '2026-12-26')).toBe('6 Dec');
    expect(dateName('2025-12-06', '2026-12-26')).toBe('6 Dec 2025');
    expect(formatListened(59_999)).toBe('0m');
    expect(formatListened(43_500_000)).toBe('12h 5m');
  });
});
