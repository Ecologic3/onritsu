import { describe, expect, it } from 'vitest';
import {
  appendTracks,
  createOrder,
  emptyOrder,
  insertNext,
  jumpTo,
  mapTracks,
  moveEntry,
  nextOrder,
  previousOrder,
  removeAt,
  shuffleOrder,
  unshuffleOrder,
  type PlayOrder,
} from './playOrder';

function seeded(seed: number) {
  return () => {
    seed = (seed * 1103515245 + 12345) % 2147483648;
    return seed / 2147483648;
  };
}

const songs = (n: number) => Array.from({ length: n }, (_, i) => `s${i}`);
const names = (order: PlayOrder<string>) => order.entries.map((e) => e.track);
const current = (order: PlayOrder<string>) => order.entries[order.index]?.track;

function playToEnd(order: PlayOrder<string>, random: () => number): string[] {
  const heard = [current(order)];
  for (let next = nextOrder(order, false, random); next; next = nextOrder(next, false, random)) {
    heard.push(current(next));
    if (heard.length > 1000) throw new Error('never ends');
  }
  return heard;
}

describe('in order', () => {
  it('plays from the start song to the end', () => {
    expect(playToEnd(createOrder(songs(5), 2, false), seeded(1))).toEqual(['s2', 's3', 's4']);
  });

  it('starts again with repeat', () => {
    const order = createOrder(songs(3), 2, false);
    expect(current(nextOrder(order, true)!)).toBe('s0');
    expect(nextOrder(emptyOrder(), true)).toBeNull();
  });

  it('goes back one, and around only with repeat', () => {
    const order = createOrder(songs(3), 1, false);
    const first = previousOrder(order, false)!;
    expect(current(first)).toBe('s0');
    expect(previousOrder(first, false)).toBeNull();
    expect(current(previousOrder(first, true)!)).toBe('s2');
  });
});

describe('shuffle', () => {
  it('plays every song once and then ends', () => {
    for (let seed = 1; seed <= 50; seed++) {
      const random = seeded(seed);
      const heard = playToEnd(createOrder(songs(20), seed % 20, true, random), random);
      expect(heard[0]).toBe(`s${seed % 20}`);
      expect([...heard].sort()).toEqual(songs(20).sort());
    }
  });

  it('plays every song once per round with repeat, without the same song twice in a row', () => {
    for (let seed = 1; seed <= 50; seed++) {
      const random = seeded(seed);
      let order = createOrder(songs(4), 0, true, random);
      const heard = [current(order)];
      for (let i = 1; i < 12; i++) {
        order = nextOrder(order, true, random)!;
        heard.push(current(order));
      }
      for (let round = 0; round < 3; round++) {
        expect(new Set(heard.slice(round * 4, round * 4 + 4)).size).toBe(4);
      }
      heard.slice(1).forEach((song, i) => expect(song).not.toBe(heard[i]));
    }
  });

  it('goes back through what was played, also across a reshuffle', () => {
    const random = seeded(7);
    let order = createOrder(songs(5), 0, true, random);
    const heard = [current(order)];
    for (let i = 1; i < 8; i++) {
      order = nextOrder(order, true, random)!;
      heard.push(current(order));
    }
    for (let i = heard.length - 2; i >= 0; i--) {
      order = previousOrder(order, true)!;
      expect(current(order)).toBe(heard[i]);
    }
    expect(previousOrder(order, true)).toBeNull();
  });

  it('turned on in the middle keeps what was played and shuffles the rest', () => {
    const random = seeded(3);
    let order = nextOrder(nextOrder(createOrder(songs(10), 4, false), false)!, false)!;
    order = shuffleOrder(order, random);
    expect(names(order).slice(0, 3)).toEqual(['s4', 's5', 's6']);
    expect(current(order)).toBe('s6');
    expect(current(previousOrder(order, false)!)).toBe('s5');
    const heard = playToEnd(order, random);
    expect(heard.slice(1).sort()).toEqual(['s0', 's1', 's2', 's3', 's7', 's8', 's9']);
  });

  it('turned off returns to the list order at the current song', () => {
    const order = nextOrder(createOrder(songs(10), 4, true, seeded(5)), false)!;
    const off = unshuffleOrder(order);
    expect(names(off)).toEqual(songs(10));
    expect(current(off)).toBe(current(order));
  });

  it('jumping leaves the songs in between to be played', () => {
    const random = seeded(9);
    const order = jumpTo(createOrder(songs(8), 0, true, random), 5);
    expect(current(previousOrder(order, false)!)).toBe('s0');
    expect(playToEnd(order, random).sort()).toEqual(songs(8).slice(1).sort());
  });

  it('keeps the mode for an empty queue', () => {
    expect(createOrder([], 0, true).natural).toEqual([]);
    expect(removeAt(createOrder(['a'], 0, true), 0)).toEqual(emptyOrder(true));
  });
});

describe('queue edits', () => {
  it('play next really plays next, shuffled or not', () => {
    for (const shuffle of [false, true]) {
      const order = insertNext(createOrder(songs(6), 2, shuffle, seeded(4)), ['x']);
      const next = nextOrder(order, false)!;
      expect(current(next)).toBe('x');
      expect(names(unshuffleOrder(order))).toEqual(['s0', 's1', 's2', 'x', 's3', 's4', 's5']);
    }
  });

  it('added songs come last and are played once', () => {
    const random = seeded(8);
    const order = appendTracks(createOrder(songs(4), 0, true, random), ['x', 'y']);
    const heard = playToEnd(order, random);
    expect(heard.slice(-2)).toEqual(['x', 'y']);
    expect(heard).toHaveLength(6);
  });

  it('removing keeps the current song and never leaves a hole', () => {
    for (const shuffle of [false, true]) {
      let order = createOrder(songs(6), 3, shuffle, seeded(2));
      const playing = current(order);
      order = removeAt(order, order.entries.length - 1);
      if (order.index > 0) order = removeAt(order, 0);
      expect(current(order)).toBe(playing);
      for (let next = nextOrder(order, false); next; next = nextOrder(next, false)) {
        expect(current(next)).toBeDefined();
      }
      expect(unshuffleOrder(order).entries).toHaveLength(order.entries.length);
    }
  });

  it('removing the current song moves on to the following one', () => {
    const order = removeAt(createOrder(songs(3), 1, false), 1);
    expect(current(order)).toBe('s2');
    const last = removeAt(createOrder(songs(3), 2, false), 2);
    expect(current(last)).toBeUndefined();
    expect(nextOrder(last, false)).toBeNull();
    expect(current(nextOrder(last, true)!)).toBe('s0');
  });

  it('moving songs keeps the current one and changes what is next', () => {
    const order = createOrder(songs(5), 1, false);
    const up = moveEntry(order, 4, 2);
    expect(current(up)).toBe('s1');
    expect(current(nextOrder(up, false)!)).toBe('s4');
    const over = moveEntry(order, 0, 3);
    expect(names(over)).toEqual(['s1', 's2', 's3', 's0', 's4']);
    expect(current(over)).toBe('s1');
    expect(moveEntry(order, 0, -1)).toBe(order);
  });

  it('keeps two copies of a song apart', () => {
    let order = createOrder(['a', 'b', 'a'], 0, true, seeded(6));
    expect(playToEnd(order, seeded(6)).sort()).toEqual(['a', 'a', 'b']);
    order = removeAt(order, 0);
    expect(names(order).sort()).toEqual(['a', 'b']);
  });

  it('changes tracks in place', () => {
    const order = createOrder(songs(3), 0, false);
    expect(names(mapTracks(order, (t) => (t === 's1' ? 'new' : t)))).toEqual(['s0', 'new', 's2']);
    expect(mapTracks(order, (t) => t)).toBe(order);
  });
});
