import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Track } from './api';
import { player } from './player.svelte';

class FakeAudio extends EventTarget {
  static all: FakeAudio[] = [];
  private source = '';
  paused = true;
  ended = false;
  error: unknown = null;
  duration = NaN;
  currentTime = 0;
  playbackRate = 1;
  defaultPlaybackRate = 1;
  /** False for a transcode that is still being written: a seek ends at 0:00. */
  static canSeek = true;
  get seekable() {
    const end = FakeAudio.canSeek ? this.duration : 0;
    return { length: Number.isNaN(this.duration) ? 0 : 1, start: () => 0, end: () => end };
  }
  constructor() {
    super();
    FakeAudio.all.push(this);
  }
  get src() {
    return this.source;
  }
  // A new source stops the element without a pause event.
  set src(value: string) {
    this.source = value;
    this.paused = true;
    this.ended = false;
    this.currentTime = 0;
    this.duration = NaN;
  }
  load() {}
  removeAttribute() {
    this.src = '';
  }
  async play() {
    this.ended = false;
    if (!this.paused) return;
    this.paused = false;
    this.fire('play');
  }
  pause() {
    if (this.paused) return;
    this.paused = true;
    // Browsers fire this later, which is what kept the request loop alive.
    setTimeout(() => this.fire('pause'), 0);
  }
  fire(type: string) {
    this.dispatchEvent(new Event(type));
  }
  /** Runs the clock to `sec` in steps of one second. */
  playTo(sec: number) {
    while (this.currentTime < sec && !this.paused) {
      this.currentTime = Math.min(sec, this.currentTime + 1);
      vi.advanceTimersByTime(1000);
      this.fire('timeupdate');
    }
  }
  finish() {
    this.playTo(this.duration);
    this.paused = true;
    this.ended = true;
    this.fire('pause');
    this.fire('ended');
  }
}

class FakeParam {
  value = 1;
  cancelScheduledValues() {}
  setValueAtTime(v: number) {
    this.value = v;
  }
  linearRampToValueAtTime(v: number) {
    this.value = v;
  }
  setTargetAtTime(v: number) {
    this.value = v;
  }
}

class FakeAudioContext {
  state = 'running';
  destination = {};
  get currentTime() {
    return performance.now() / 1000;
  }
  node = () => ({
    gain: new FakeParam(),
    frequency: new FakeParam(),
    Q: new FakeParam(),
    connect() {},
  });
  createGain = this.node;
  createBiquadFilter = this.node;
  createMediaElementSource = this.node;
}

const store = new Map<string, string>();
const requests: Array<{ method: string; url: string; body: Record<string, unknown> | null }> = [];
let respond: (url: string) => Response;

const sent = (part: string) => requests.filter((r) => r.url.includes(part));
const decks = () => FakeAudio.all;
const active = () => decks().find((d) => d.src.includes(`/${player.currentTrack!.id}/`))!;
const flush = () => vi.advanceTimersByTimeAsync(20);

function track(id: string, seconds = 6, gain: number | null = -3): Track {
  return {
    id,
    title: id,
    artist: 'x',
    duration_ms: seconds * 1000,
    has_cover: false,
    replay_gain_db: gain,
  } as Track;
}

const list = (n: number, seconds = 6) => Array.from({ length: n }, (_, i) => track(`t${i}`, seconds));

async function finishTrack() {
  const deck = active();
  deck.duration = player.currentTrack!.duration_ms / 1000;
  deck.fire('loadedmetadata');
  deck.finish();
  await flush();
}

beforeEach(() => {
  vi.useFakeTimers();
  vi.stubGlobal('Audio', FakeAudio);
  vi.stubGlobal('AudioContext', FakeAudioContext);
  vi.stubGlobal('window', globalThis);
  vi.stubGlobal('addEventListener', () => {});
  vi.stubGlobal('removeEventListener', () => {});
  vi.stubGlobal('navigator', {});
  vi.stubGlobal('document', {
    documentElement: { style: { setProperty() {} }, dataset: {} },
    querySelector: () => null,
  });
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => store.set(k, v),
    removeItem: (k: string) => store.delete(k),
  });
  respond = () => new Response('{}');
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    const body = init?.body ? (JSON.parse(String(init.body)) as Record<string, unknown>) : null;
    requests.push({ method: init?.method ?? 'GET', url, body });
    return respond(url);
  });
  store.clear();
  player.startSession('u1');
});

afterEach(async () => {
  player.clearSession();
  if (player.shuffle) player.toggleShuffle();
  player.repeat = 'off';
  player.setCrossfade(0);
  await flush();
  requests.length = 0;
  vi.useRealTimers();
});

describe('session', () => {
  it('ends without a request, also from late pause events', async () => {
    player.playList(list(3), 0);
    await flush();
    player.seek(2);
    requests.length = 0;
    player.clearSession();
    await vi.advanceTimersByTimeAsync(10_000);
    expect(requests).toEqual([]);
    expect(player.queue).toEqual([]);
    expect(player.playing).toBe(false);
  });

  it('reports nothing while signed out', async () => {
    player.clearSession();
    player.setSpeed(1.5);
    player.setSpeed(1);
    player.clearQueue();
    await vi.advanceTimersByTimeAsync(10_000);
    expect(requests).toEqual([]);
  });

  it('tells the server playback stopped before signing out', async () => {
    player.playList(list(1), 0);
    await flush();
    requests.length = 0;
    await player.finishSession();
    expect(sent('/now-playing').at(-1)?.body).toMatchObject({ playing: false });
  });
});

describe('now playing', () => {
  it('sends one report for a burst of seeks', async () => {
    player.playList(list(1, 60), 0);
    await flush();
    requests.length = 0;
    for (let i = 0; i < 200; i++) player.seek(i / 4);
    expect(requests).toEqual([]);
    await vi.advanceTimersByTimeAsync(1000);
    expect(sent('/now-playing')).toHaveLength(1);
    expect(sent('/now-playing')[0].body).toMatchObject({ position_ms: 49750, playing: true });
  });
});

describe('queue', () => {
  it('goes on after upcoming songs were removed while shuffled', async () => {
    player.playShuffled(list(4));
    await flush();
    const deck = active();
    deck.duration = 6;
    deck.fire('loadedmetadata');
    deck.playTo(3); // the next song is preloaded now
    player.removeFromQueue(3);
    player.removeFromQueue(2);
    player.removeFromQueue(1);
    player.enqueue([track('late')]);
    deck.finish();
    await flush();
    expect(player.currentTrack?.id).toBe('late');
    expect(player.playing).toBe(true);
    await finishTrack();
    expect(player.playing).toBe(false);
  });

  it('plays the song set as next, not the preloaded one', async () => {
    player.playShuffled(list(5));
    await flush();
    const deck = active();
    deck.duration = 6;
    deck.fire('loadedmetadata');
    deck.playTo(4);
    player.playNext([track('wish')]);
    deck.finish();
    await flush();
    expect(player.currentTrack?.id).toBe('wish');
    expect(active().src).toContain('/wish/');
    expect(active().paused).toBe(false);
  });

  it('follows a moved song', async () => {
    player.playList(list(4), 0);
    await flush();
    const deck = active();
    deck.duration = 6;
    deck.fire('loadedmetadata');
    deck.playTo(2);
    player.moveQueueItem(3, 1);
    deck.finish();
    await flush();
    expect(player.currentTrack?.id).toBe('t3');
  });

  it('plays every shuffled song once, then stops', async () => {
    player.playShuffled(list(6));
    await flush();
    const heard = [player.currentTrack!.id];
    for (let i = 0; i < 10 && player.playing; i++) {
      await finishTrack();
      if (player.playing) heard.push(player.currentTrack!.id);
    }
    expect(heard).toHaveLength(6);
    expect(new Set(heard).size).toBe(6);
  });

  it('removes every copy of a deleted song', async () => {
    player.playList([track('a'), track('b'), track('a'), track('c')], 0);
    await flush();
    player.removeTrackById('a');
    await flush();
    expect(player.queue.map((t) => t.id)).toEqual(['b', 'c']);
    expect(player.currentTrack?.id).toBe('b');
    expect(player.playing).toBe(true);
  });
});

describe('handover', () => {
  it('pausing in a crossfade stops both decks and play goes on with both', async () => {
    player.setCrossfade(4);
    player.playList(list(2, 20), 0);
    await flush();
    const deck = active();
    deck.duration = 20;
    deck.fire('loadedmetadata');
    deck.playTo(17);
    await flush();
    expect(player.currentTrack?.id).toBe('t1');
    expect(decks().map((d) => d.paused)).toEqual([false, false]);
    player.togglePlay();
    expect(decks().map((d) => d.paused)).toEqual([true, true]);
    await vi.advanceTimersByTimeAsync(10_000);
    expect(decks().map((d) => d.paused)).toEqual([true, true]);
    player.togglePlay();
    expect(decks().map((d) => d.paused)).toEqual([false, false]);
    await vi.advanceTimersByTimeAsync(5000);
    expect(deck.paused).toBe(true);
    expect(active().paused).toBe(false);
  });

  it('asks again for a missing loudness value of the next song', async () => {
    respond = (url) =>
      new Response(JSON.stringify(url.endsWith('/tracks/t1') ? track('t1', 6, -7) : {}));
    player.playList([track('t0'), track('t1', 6, null)], 0);
    await flush();
    await finishTrack();
    expect(sent('/tracks/t1').some((r) => r.url.endsWith('/tracks/t1'))).toBe(true);
    expect(player.currentTrack?.replay_gain_db).toBe(-7);
  });
});

describe('play events', () => {
  it('are kept while the server is away and sent later, per user', async () => {
    respond = () => new Response('{}', { status: 503 });
    player.playList(list(2, 30), 0);
    await flush();
    await finishTrack();
    const first = sent('/plays')[0].body!.plays as Array<{ id: string; track_id: string }>;
    expect(first).toMatchObject([{ track_id: 't0', completed: true }]);
    player.clearSession();
    requests.length = 0;

    respond = () => new Response('{}');
    player.startSession('u2');
    await flush();
    expect(sent('/plays')).toEqual([]);

    player.startSession('u1');
    await flush();
    expect(sent('/plays')).toHaveLength(1);
    expect(sent('/plays')[0].body!.plays).toEqual(first);
    player.startSession('u1');
    await flush();
    expect(sent('/plays')).toHaveLength(1);
  });

  it('are capped', async () => {
    respond = () => new Response('{}', { status: 500 });
    const old = Array.from({ length: 1000 }, (_, i) => ({ id: `old${i}`, track_id: 'x' }));
    store.set('onritsu.plays.u1', JSON.stringify(old));
    player.playList(list(1, 30), 0);
    await flush();
    await finishTrack();
    const kept = JSON.parse(store.get('onritsu.plays.u1')!) as Array<{ id: string }>;
    expect(kept).toHaveLength(1000);
    expect(kept[0].id).toBe('old1');
  });
});

describe('a transcode that is still being written', () => {
  let ready: () => void;

  async function playGrowing(seconds = 200) {
    player.playList(list(2, seconds), 0);
    await flush();
    active().duration = seconds;
    active().fire('loadedmetadata');
    active().playTo(5);
    FakeAudio.canSeek = false;
    const stubbed = globalThis.fetch;
    vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
      if (!url.includes('/stream')) return stubbed(url, init);
      await new Promise<void>((done) => (ready = done));
      FakeAudio.canSeek = true;
      return new Response('x', { status: 206 });
    });
  }

  afterEach(() => {
    FakeAudio.canSeek = true;
  });

  it('plays on until the file is complete, then jumps to the last wanted position', async () => {
    await playGrowing();
    player.seek(60);
    const first = ready;
    player.seek(90);
    expect(active().currentTime).toBe(5);
    first();
    ready();
    await flush();
    active().duration = 200;
    active().fire('loadedmetadata');
    expect(active().currentTime).toBe(90);
    expect(active().paused).toBe(false);
  });

  it('forgets the seek when another song starts', async () => {
    await playGrowing();
    player.seek(60);
    player.next();
    ready();
    await flush();
    active().duration = 200;
    active().fire('loadedmetadata');
    expect(player.currentTrack!.id).toBe('t1');
    expect(active().currentTime).toBe(0);
  });
});
