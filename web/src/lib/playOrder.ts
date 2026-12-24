export interface QueueEntry<T> {
  key: number;
  track: T;
}

/**
 * The queue in the order it plays. While shuffled, everything before `index` is what
 * was actually played and everything after it is still to come.
 */
export interface PlayOrder<T> {
  entries: QueueEntry<T>[];
  index: number;
  /** Keys in the unshuffled order; null while not shuffled. */
  natural: number[] | null;
  /** Keys played before the current one in this round. */
  played: number[];
  /** Play order of the previous shuffled round, so Previous works across a reshuffle. */
  lastRound: number[] | null;
}

type Random = () => number;

let nextKey = 1;

function makeEntry<T>(track: T): QueueEntry<T> {
  return { key: nextKey++, track };
}

function shuffled<T>(items: T[], random: Random): T[] {
  const out = [...items];
  for (let i = out.length - 1; i > 0; i--) {
    const j = Math.floor(random() * (i + 1));
    [out[i], out[j]] = [out[j], out[i]];
  }
  return out;
}

function entriesByKeys<T>(order: PlayOrder<T>, keys: number[]): QueueEntry<T>[] {
  const byKey = new Map(order.entries.map((e) => [e.key, e]));
  return keys.flatMap((key) => byKey.get(key) ?? []);
}

function markPlayed<T>(order: PlayOrder<T>): number[] {
  const current = order.entries[order.index];
  return current ? [...order.played.filter((key) => key !== current.key), current.key] : order.played;
}

export function emptyOrder<T>(shuffle = false): PlayOrder<T> {
  return { entries: [], index: -1, natural: shuffle ? [] : null, played: [], lastRound: null };
}

export function createOrder<T>(
  tracks: T[],
  startIndex: number,
  shuffle: boolean,
  random: Random = Math.random,
): PlayOrder<T> {
  if (tracks.length === 0) return emptyOrder(shuffle);
  const index = Math.max(0, Math.min(startIndex, tracks.length - 1));
  const order = { ...emptyOrder<T>(), entries: tracks.map(makeEntry), index };
  return shuffle ? shuffleOrder(order, random) : order;
}

/** Keeps what was already played, then the current song, then the rest in random order. */
export function shuffleOrder<T>(order: PlayOrder<T>, random: Random = Math.random): PlayOrder<T> {
  if (order.natural) return order;
  const natural = order.entries.map((e) => e.key);
  const current = order.entries[order.index];
  if (!current) return { ...order, natural };
  const past = entriesByKeys(order, order.played).filter((e) => e.key !== current.key);
  const done = new Set([current.key, ...past.map((e) => e.key)]);
  const rest = order.entries.filter((e) => !done.has(e.key));
  return {
    ...order,
    entries: [...past, current, ...shuffled(rest, random)],
    index: past.length,
    natural,
  };
}

export function unshuffleOrder<T>(order: PlayOrder<T>): PlayOrder<T> {
  if (!order.natural) return order;
  const current = order.entries[order.index];
  const entries = entriesByKeys(order, order.natural);
  return {
    ...order,
    entries,
    index: current ? entries.indexOf(current) : -1,
    natural: null,
    lastRound: null,
  };
}

/** The order after the current song has finished, or null when everything has played. */
export function nextOrder<T>(
  order: PlayOrder<T>,
  repeatAll: boolean,
  random: Random = Math.random,
): PlayOrder<T> | null {
  const { entries, index } = order;
  if (index + 1 < entries.length) {
    return { ...order, index: index + 1, played: markPlayed(order) };
  }
  if (!repeatAll || entries.length === 0) return null;
  if (!order.natural) return { ...order, index: 0, played: [] };

  const round = shuffled(entries, random);
  if (round.length > 1 && round[0] === entries[index]) round.push(round.shift()!);
  return {
    ...order,
    entries: round,
    index: 0,
    played: [],
    lastRound: entries.map((e) => e.key),
  };
}

export function previousOrder<T>(order: PlayOrder<T>, repeatAll: boolean): PlayOrder<T> | null {
  const { entries, index, lastRound } = order;
  if (index > 0) {
    const target = entries[index - 1];
    return { ...order, index: index - 1, played: order.played.filter((key) => key !== target.key) };
  }
  if (order.natural && lastRound) {
    const past = entriesByKeys(order, lastRound);
    if (past.length > 0) {
      const known = new Set(lastRound);
      return {
        ...order,
        entries: [...past, ...entries.filter((e) => !known.has(e.key))],
        index: past.length - 1,
        played: past.slice(0, -1).map((e) => e.key),
        lastRound: null,
      };
    }
  }
  return repeatAll && entries.length > 1 && !order.natural
    ? { ...order, index: entries.length - 1 }
    : null;
}

/** Plays the entry at `target` now. While shuffled the entries in between stay to come. */
export function jumpTo<T>(order: PlayOrder<T>, target: number): PlayOrder<T> {
  if (target < 0 || target >= order.entries.length || target === order.index) return order;
  const picked = order.entries[target];
  const played = markPlayed(order).filter((key) => key !== picked.key);
  if (!order.natural || order.index < 0) return { ...order, index: target, played };
  const entries = order.entries.filter((_, i) => i !== target);
  const index = target < order.index ? order.index : order.index + 1;
  entries.splice(index, 0, picked);
  return { ...order, entries, index, played };
}

export function insertNext<T>(order: PlayOrder<T>, tracks: T[]): PlayOrder<T> {
  const added = tracks.map(makeEntry);
  const { entries, index } = order;
  let natural = order.natural;
  if (natural) {
    const at = natural.indexOf(entries[index]?.key) + 1;
    natural = [...natural.slice(0, at), ...added.map((e) => e.key), ...natural.slice(at)];
  }
  return {
    ...order,
    entries: [...entries.slice(0, index + 1), ...added, ...entries.slice(index + 1)],
    natural,
  };
}

export function appendTracks<T>(order: PlayOrder<T>, tracks: T[]): PlayOrder<T> {
  const added = tracks.map(makeEntry);
  return {
    ...order,
    entries: [...order.entries, ...added],
    natural: order.natural && [...order.natural, ...added.map((e) => e.key)],
  };
}

/** Removing the current entry leaves `index` on the one that follows it, which may not exist. */
export function removeAt<T>(order: PlayOrder<T>, idx: number): PlayOrder<T> {
  const gone = order.entries[idx];
  if (!gone) return order;
  if (order.entries.length === 1) return emptyOrder(order.natural !== null);
  const keep = (key: number) => key !== gone.key;
  return {
    entries: order.entries.filter((_, i) => i !== idx),
    index: idx < order.index ? order.index - 1 : order.index,
    natural: order.natural && order.natural.filter(keep),
    played: order.played.filter(keep),
    lastRound: order.lastRound && order.lastRound.filter(keep),
  };
}

export function moveEntry<T>(order: PlayOrder<T>, from: number, to: number): PlayOrder<T> {
  const { entries } = order;
  if (from === to || !entries[from] || !entries[to]) return order;
  const current = entries[order.index];
  const next = [...entries];
  const [item] = next.splice(from, 1);
  next.splice(to, 0, item);
  return { ...order, entries: next, index: next.indexOf(current) };
}

export function mapTracks<T>(order: PlayOrder<T>, change: (track: T) => T): PlayOrder<T> {
  let changed = false;
  const entries = order.entries.map((e) => {
    const track = change(e.track);
    if (track === e.track) return e;
    changed = true;
    return { ...e, track };
  });
  return changed ? { ...order, entries } : order;
}

/** An order without the songs themselves. The numbers are positions in `ids`. */
export interface PackedOrder {
  ids: string[];
  index: number;
  natural: number[] | null;
  played: number[];
}

export function packOrder<T extends { id: string }>(order: PlayOrder<T>): PackedOrder {
  const slots = new Map(order.entries.map((e, i) => [e.key, i]));
  const toSlots = (keys: number[]) => keys.flatMap((key) => slots.get(key) ?? []);
  return {
    ids: order.entries.map((e) => e.track.id),
    index: order.index,
    natural: order.natural && toSlots(order.natural),
    played: toSlots(order.played),
  };
}

/** Leaves out songs that are gone. Null when the current one is among them. */
export function unpackOrder<T extends { id: string }>(packed: PackedOrder, tracks: T[]): PlayOrder<T> | null {
  const byId = new Map(tracks.map((track) => [track.id, track]));
  const entries = packed.ids.map((id) => {
    const track = byId.get(id);
    return track && makeEntry(track);
  });
  const current = entries[packed.index];
  if (!current) return null;
  const toKeys = (slots: number[]) => slots.flatMap((slot) => entries[slot]?.key ?? []);
  const known = entries.filter((e) => e !== undefined);
  return {
    entries: known,
    index: known.indexOf(current),
    natural: packed.natural && toKeys(packed.natural),
    played: toKeys(packed.played),
    lastRound: null,
  };
}
