import type { StatsRange, StatsResponse } from './api';

/** How the Stats page arranges plays. StatsLayout.kt does the same, and stats.vectors.json keeps the two alike. */

/** A song by its place in the list of tracks, and its plays. */
export type Share = readonly [track: number, plays: number, ...rest: number[]];

export interface Tile {
  /** Null for the songs that would be too small to see. */
  track: number | null;
  plays: number;
  x: number;
  y: number;
  w: number;
  h: number;
}

export type Unit = 'day' | 'week' | 'month' | 'year';

export interface Period {
  /** Under the bar: "21", "21 Dec", "Dec" or "2026". */
  label: string;
  /** Over the songs: "21 Dec", "21 to 27 Dec", "December 2026" or "2026". */
  name: string;
  plays: number;
  listenedMs: number;
  /** Place, plays and milliseconds listened, the most played song first. */
  songs: Array<[track: number, plays: number, listenedMs: number]>;
}

export interface Records {
  /** The song played most often in one day. */
  repeat: { track: number; plays: number; day: string } | null;
  busiest: { plays: number; day: string } | null;
}

/** A tile with less than this many square pixels is too small to see. */
const MIN_TILE = 90;
const MAX_BARS = 12;
const DAY_MS = 86_400_000;
const MONTHS = [
  'January', 'February', 'March', 'April', 'May', 'June',
  'July', 'August', 'September', 'October', 'November', 'December',
];

/** Fills an area with tiles as square as possible, each as large as its share of the plays. */
export function tilesOf(songs: readonly Share[], width: number, height: number): Tile[] {
  const tiles: Tile[] = [];
  let [x, y, w, h] = [0, 0, width, height];
  let left = songs.reduce((sum, song) => sum + song[1], 0);
  let from = 0;
  while (from < songs.length && left > 0) {
    const perPlay = (w * h) / left;
    const side = Math.min(w, h);
    let to = from;
    let plays = 0;
    let worst = Infinity;
    // One more song in the row, as long as that makes its tiles more square.
    while (to < songs.length) {
      const next = plays + songs[to][1];
      const depth = (next * perPlay) / side;
      let ratio = 1;
      for (let i = from; i <= to; i += 1) {
        const length = (songs[i][1] * perPlay) / depth;
        ratio = Math.max(ratio, depth / length, length / depth);
      }
      if (ratio > worst) break;
      worst = ratio;
      plays = next;
      to += 1;
    }
    const depth = (plays * perPlay) / side;
    let at = 0;
    for (; from < to; from += 1) {
      const [track, own] = songs[from];
      const length = (own * perPlay) / depth;
      tiles.push(
        w >= h
          ? { track, plays: own, x, y: y + at, w: depth, h: length }
          : { track, plays: own, x: x + at, y, w: length, h: depth },
      );
      at += length;
    }
    if (w >= h) [x, w] = [x + depth, w - depth];
    else [y, h] = [y + depth, h - depth];
    left -= plays;
  }
  return tiles;
}

/** The tiles of a bar. Songs too small to see share one tile at its end. */
export function barOf(songs: readonly Share[], width: number, height: number): Tile[] {
  const all = songs.reduce((sum, song) => sum + song[1], 0);
  const shown = songs.filter((song) => (song[1] / all) * width * height >= MIN_TILE);
  const rest = all - shown.reduce((sum, song) => sum + song[1], 0);
  if (rest === 0) return tilesOf(shown, width, height);
  return tilesOf([...shown, [-1, rest]], width, height).map((tile) => (tile.track === -1 ? { ...tile, track: null } : tile));
}

/** A wall 100 wide, as high as it takes to cut the least off the covers. */
export function wallOf(songs: readonly Share[]): { height: number; tiles: Tile[] } {
  let best = { height: 0, tiles: [] as Tile[] };
  let least = Infinity;
  const lowest = Math.min(90, 30 + 15 * songs.length);
  const highest = Math.min(140, 50 + 15 * songs.length);
  for (let height = lowest; songs.length > 0 && height <= highest; height += 2) {
    const tiles = tilesOf(songs, 100, height);
    const cut = tiles.reduce((sum, { w, h }) => sum + w * h * Math.abs(Math.log(w / h)), 0) / height;
    // Not for a difference that is only a rounding error.
    if (cut < least - 1e-6) {
      least = cut;
      best = { height, tiles };
    }
  }
  return best;
}

const toDay = (text: string) => Date.parse(`${text}T00:00:00Z`) / DAY_MS;
const fromDay = (day: number) => new Date(day * DAY_MS);

/** The first day of the period `day` is in, and of the one `steps` later. */
function startOf(unit: Unit, day: number, steps = 0): number {
  if (unit === 'day') return day + steps;
  // Day 0 was a Thursday.
  if (unit === 'week') return day - ((((day + 3) % 7) + 7) % 7) + 7 * steps;
  const date = fromDay(day);
  return unit === 'month'
    ? Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + steps, 1) / DAY_MS
    : Date.UTC(date.getUTCFullYear() + steps, 0, 1) / DAY_MS;
}

/** "26 Dec", with the year when it is not the one of `today`. */
function dayName(day: number, today: number): string {
  const date = fromDay(day);
  const year = date.getUTCFullYear();
  const name = `${date.getUTCDate()} ${MONTHS[date.getUTCMonth()].slice(0, 3)}`;
  return year === fromDay(today).getUTCFullYear() ? name : `${name} ${year}`;
}

export function dateName(day: string, today: string): string {
  return dayName(toDay(day), toDay(today));
}

function namesOf(unit: Unit, start: number, today: number): Pick<Period, 'label' | 'name'> {
  const date = fromDay(start);
  const year = String(date.getUTCFullYear());
  const month = MONTHS[date.getUTCMonth()];
  if (unit === 'year') return { label: year, name: year };
  if (unit === 'month') return { label: month.slice(0, 3), name: `${month} ${year}` };
  if (unit === 'day') return { label: String(date.getUTCDate()), name: dayName(start, today) };
  const end = fromDay(start + 6);
  const sameMonth = end.getUTCMonth() === date.getUTCMonth();
  const sameYear = end.getUTCFullYear() === date.getUTCFullYear();
  const first = sameMonth ? String(date.getUTCDate()) : dayName(start, sameYear ? start : today);
  return { label: `${date.getUTCDate()} ${month.slice(0, 3)}`, name: `${first} to ${dayName(start + 6, today)}` };
}

/** One bar for each day, or for longer periods when there would be too many. */
export function periodsOf(days: StatsResponse['days'], range: StatsRange, today: string): { unit: Unit; periods: Period[] } {
  if (days.length === 0) return { unit: 'day', periods: [] };
  const now = toDay(today);
  const last = Math.max(now, toDay(days[days.length - 1].day));
  const first = range === 'week' ? Math.min(now - 6, toDay(days[0].day)) : toDay(days[0].day);
  let unit: Unit = 'year';
  for (const smaller of ['day', 'week', 'month'] as const) {
    if (startOf(smaller, first, MAX_BARS) > last) {
      unit = smaller;
      break;
    }
  }
  const starts: number[] = [];
  for (let start = startOf(unit, first); start <= last; start = startOf(unit, start, 1)) starts.push(start);

  const sums = starts.map(() => new Map<number, [number, number, number]>());
  let at = 0;
  for (const { day, tracks } of days) {
    while (at + 1 < starts.length && starts[at + 1] <= toDay(day)) at += 1;
    for (const [track, plays, listenedMs] of tracks) {
      const sum = sums[at].get(track);
      sums[at].set(track, [track, plays + (sum?.[1] ?? 0), listenedMs + (sum?.[2] ?? 0)]);
    }
  }
  return {
    unit,
    periods: starts.map((start, i) => {
      const songs = [...sums[i].values()].sort((a, b) => b[1] - a[1] || a[0] - b[0]);
      return {
        ...namesOf(unit, start, now),
        plays: songs.reduce((sum, song) => sum + song[1], 0),
        listenedMs: songs.reduce((sum, song) => sum + song[2], 0),
        songs,
      };
    }),
  };
}

export function recordsOf(days: StatsResponse['days']): Records {
  const records: Records = { repeat: null, busiest: null };
  for (const { day, tracks } of days) {
    let sum = 0;
    for (const [track, plays] of tracks) {
      sum += plays;
      if (plays > (records.repeat?.plays ?? 0)) records.repeat = { track, plays, day };
    }
    if (sum > (records.busiest?.plays ?? 0)) records.busiest = { plays: sum, day };
  }
  return records;
}

/** "12h 5m" */
export function formatListened(ms: number): string {
  const minutes = Math.floor(ms / 60_000);
  return minutes >= 60 ? `${Math.floor(minutes / 60)}h ${minutes % 60}m` : `${minutes}m`;
}
