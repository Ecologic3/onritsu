import { api, fromServer, type LyricsResponse, type StreamQuality, type Track } from './api';
import { appearance } from './appearance.svelte';
import {
  appendTracks,
  createOrder,
  emptyOrder,
  insertNext,
  jumpTo,
  mapTracks,
  moveEntry,
  nextOrder,
  packOrder,
  previousOrder,
  removeAt,
  shuffleOrder,
  unpackOrder,
  unshuffleOrder,
  type PackedOrder,
  type PlayOrder,
} from './playOrder';
import { PlayOutbox, newEventId, type PlayEvent } from './playOutbox';

export type RepeatMode = 'off' | 'all' | 'one';

/** The list that is playing. */
export interface PlaySource {
  page: string;
  name: string;
}

export const EQ_FREQS = [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000] as const;

export const EQ_PRESETS: Record<string, number[]> = {
  Flat: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
  'Bass Boost': [5, 4.5, 3, 1.5, 0, 0, 0, 0.5, 1, 1],
  Vocal: [-2, -1, 0, 2, 3.5, 4, 3, 1, -1, -2],
  Treble: [-1, -1, 0, 0, 0.5, 1.5, 3, 4, 4.5, 4],
  Acoustic: [2, 1.5, 1, 0.5, 1.5, 1.5, 2, 2.5, 2, 1],
};

const PRELOAD_SECS = 12;
const MIN_LISTENED_MS = 8000;
/** Songs in a row that cannot be played before the player gives up. */
const MAX_BROKEN = 5;

function readStoredBool(key: string, fallback: boolean): boolean {
  try {
    const v = localStorage.getItem(key);
    return v === null ? fallback : v === '1';
  } catch {
    return fallback;
  }
}

function readStoredNumber(key: string, fallback: number, min: number, max: number): number {
  try {
    const v = localStorage.getItem(key);
    const n = v === null ? NaN : Number(v);
    return Number.isFinite(n) ? Math.max(min, Math.min(max, n)) : fallback;
  } catch {
    return fallback;
  }
}

function readStoredQuality(): StreamQuality {
  try {
    const v = localStorage.getItem('onritsu.quality');
    if (v === 'original' || v === 'high' || v === 'medium' || v === 'low') {
      return v;
    }
  } catch {
    // ignore
  }
  return 'original';
}

function readStoredRepeat(): RepeatMode {
  try {
    const v = localStorage.getItem('onritsu.repeat');
    return v === 'all' || v === 'one' ? v : 'off';
  } catch {
    return 'off';
  }
}

function readStoredEq(): number[] {
  try {
    const raw = localStorage.getItem('onritsu.eq.bands');
    if (!raw) return [...EQ_PRESETS.Flat];
    const parsed = JSON.parse(raw) as unknown;
    if (Array.isArray(parsed) && parsed.length === EQ_FREQS.length) {
      return parsed.map((x) => Math.max(-12, Math.min(12, Number(x) || 0)));
    }
  } catch {
    // ignore storage errors
  }
  return [...EQ_PRESETS.Flat];
}

/** What a reload of the page must not lose. */
interface SavedQueue {
  order: PackedOrder;
  source: PlaySource | null;
  time: number;
  counted: boolean;
}

interface Crossfade {
  from: number;
  to: number;
  total: number;
  left: number;
  endsAt: number;
  timer: number | null;
}

class PlayerStore {
  private order = $state.raw<PlayOrder<Track>>(emptyOrder(readStoredBool('onritsu.shuffle', false)));
  entries = $derived(this.order.entries);
  queue = $derived(this.entries.map((e) => e.track));
  index = $derived(this.order.index);
  shuffle = $derived(this.order.natural !== null);
  currentTrack = $derived<Track | null>(this.order.entries[this.order.index]?.track ?? null);
  source = $state.raw<PlaySource | null>(null);
  playing = $state<boolean>(false);
  /** Should play, but the next part has not arrived. */
  waiting = $state<boolean>(false);
  currentTime = $state<number>(0);
  duration = $state<number>(0);
  volume = $state<number>(readStoredNumber('onritsu.volume', 0.85, 0, 1));
  muted = $state<boolean>(false);
  repeat = $state<RepeatMode>(readStoredRepeat());
  speed = $state<number>(readStoredNumber('onritsu.speed', 1.0, 0.5, 2.0));
  evenVolume = $state<boolean>(readStoredBool('onritsu.even', true));
  eqEnabled = $state<boolean>(readStoredBool('onritsu.eq.enabled', false));
  eqBands = $state<number[]>(readStoredEq());
  activeEqPreset = $state<string | null>(null);
  crossfadeSecs = $state<number>(Math.round(readStoredNumber('onritsu.crossfade', 0, 0, 12)));
  sleepEndAt = $state<number | null>(null);
  sleepPresetMins = $state<number | null>(null);
  sleepEndOfTrack = $state<boolean>(false);
  sleepRemainingSec = $state<number>(0);
  waveformPeaks = $state<number[] | null>(null);
  streamQuality = $state<StreamQuality>(readStoredQuality());
  allowLrclib = $state<boolean>(readStoredBool('onritsu.lrclib', false));
  lyrics = $state<LyricsResponse | null>(null);
  lyricsLoading = $state<boolean>(false);
  error = $state<string | null>(null);

  private decks: [HTMLAudioElement, HTMLAudioElement] | null = null;
  private activeDeck = 0;
  private audioCtx: AudioContext | null = null;
  private deckGains: [GainNode, GainNode] | null = null;
  private evenGainNodes: [GainNode, GainNode] | null = null;
  private masterGainNode: GainNode | null = null;
  private eqFilters: BiquadFilterNode[] = [];
  private fade: Crossfade | null = null;
  private preloadedId: string | null = null;
  private reloadSeq = 0;
  private broken = 0;
  // A seek that waits for the source to become seekable.
  private wantedTime: number | null = null;
  // What plays after the current track. Only valid for the order and repeat mode it was made from.
  private planned: {
    from: PlayOrder<Track>;
    repeat: RepeatMode;
    next: PlayOrder<Track> | null;
  } | null = null;

  // Set while signed in. Nothing is sent to the server without it.
  private outbox: PlayOutbox | null = null;
  private queueKey: string | null = null;
  private reportTimer: number | null = null;

  // Play tracking
  private playSessionStartedAt = 0;
  private listenedMs = 0;
  private lastTickMs = 0;
  /** The play was sent when the page closed. Going on after a reload is the same play. */
  private counted = false;
  private sleepInterval: number | null = null;

  private get activeAudio(): HTMLAudioElement {
    return this.ensureAudio()[this.activeDeck];
  }

  private get standbyAudio(): HTMLAudioElement {
    return this.ensureAudio()[1 - this.activeDeck];
  }

  private ensureAudio(): [HTMLAudioElement, HTMLAudioElement] {
    if (this.decks) return this.decks;

    const makeDeck = (deckIdx: number) => {
      const el = new Audio();
      el.preload = 'auto';
      el.crossOrigin = 'use-credentials';

      el.addEventListener('timeupdate', () => {
        if (deckIdx !== this.activeDeck) return;
        const now = performance.now();
        if (!el.paused && this.lastTickMs > 0) {
          this.listenedMs += Math.min(2000, now - this.lastTickMs);
          this.broken = 0;
        }
        this.lastTickMs = now;
        this.currentTime = el.currentTime || 0;
        this.maybePreloadOrCrossfade();
        this.updateMediaSessionState();
      });

      el.addEventListener('loadedmetadata', () => {
        if (deckIdx !== this.activeDeck) return;
        this.duration = Number.isFinite(el.duration) ? el.duration : 0;
        this.updateMediaSessionState();
      });

      el.addEventListener('play', () => {
        if (deckIdx !== this.activeDeck || !this.currentTrack) return;
        this.playing = true;
        this.error = null;
        this.lastTickMs = performance.now();
        if (this.playSessionStartedAt === 0) {
          this.playSessionStartedAt = Math.floor(Date.now() / 1000);
        }
        void this.reportNowPlaying(true);
        this.updateMediaSessionState();
      });

      el.addEventListener('pause', () => {
        // Also fires when a track ends, and late when a newer source is already playing.
        if (deckIdx !== this.activeDeck || !el.paused || el.ended || !this.currentTrack) return;
        this.playing = false;
        this.lastTickMs = 0;
        this.holdFade();
        void this.reportNowPlaying(false);
        this.updateMediaSessionState();
      });

      el.addEventListener('ended', () => {
        if (deckIdx !== this.activeDeck || !el.ended) return;
        this.onTrackEnded();
      });

      el.addEventListener('error', () => {
        if (deckIdx !== this.activeDeck || !this.currentTrack) return;
        this.playing = false;
        this.waiting = false;
        void this.reportNowPlaying(false);
        this.updateMediaSessionState();
        void this.handleBroken(!el.paused);
      });

      for (const [type, waiting] of [['waiting', true], ['playing', false], ['pause', false]] as const) {
        el.addEventListener(type, () => {
          if (deckIdx === this.activeDeck) this.waiting = waiting;
        });
      }

      return el;
    };

    const a = makeDeck(0);
    const b = makeDeck(1);
    this.decks = [a, b];
    this.initAudioGraph(a, b);
    this.setupMediaSession();
    window.addEventListener('pagehide', this.handlePageHide);
    window.addEventListener('visibilitychange', this.saveQueue);
    return this.decks;
  }

  private handlePageHide = () => {
    const event = this.storePlayEvent(false, false);
    if (event) {
      this.counted = true;
      this.sendLast('/api/v1/plays', { plays: [event] });
    }
    if (this.playing && this.outbox) {
      this.sendLast('/api/v1/now-playing', this.nowPlaying(false));
    }
    this.saveQueue();
  };

  /** Sends something while the page closes. */
  private sendLast(url: string, body: unknown) {
    try {
      void fetch(url, {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
        keepalive: true,
      }).catch(() => {});
    } catch {
      // ignore unload errors
    }
  }

  private saveQueue = () => {
    if (!this.queueKey || !this.currentTrack) return;
    const saved: SavedQueue = {
      order: packOrder(this.order),
      source: this.source,
      time: this.currentTime,
      counted: this.counted,
    };
    try {
      localStorage.setItem(this.queueKey, JSON.stringify(saved));
    } catch {
      // ignore
    }
  };

  private forgetQueue() {
    try {
      if (this.queueKey) localStorage.removeItem(this.queueKey);
    } catch {
      // ignore
    }
  }

  /** Brings the queue back as it was when the page closed, paused. */
  private async restoreQueue() {
    const key = this.queueKey;
    let saved: SavedQueue | null = null;
    try {
      saved = JSON.parse((key && localStorage.getItem(key)) || 'null');
    } catch {
      // ignore
    }
    if (!saved?.order?.ids.length) return;
    const tracks = await api.allTracks().catch(() => null);
    if (!tracks || key !== this.queueKey || this.currentTrack) return;
    const order = unpackOrder(saved.order, tracks);
    if (!order) return;
    this.source = saved.source;
    // Nothing plays yet, so load little and leave alone what another device reports.
    this.ensureAudio()[this.activeDeck].preload = 'metadata';
    this.startTrack(order, false, false);
    this.counted = saved.counted;
    const { time } = saved;
    const request = this.reloadSeq;
    this.currentTime = time;
    this.activeAudio.addEventListener(
      'loadedmetadata',
      () => {
        if (request === this.reloadSeq && this.activeAudio.currentTime === 0) this.seek(time);
      },
      { once: true },
    );
  }

  /** Says why, and goes on with the next song unless the connection is the reason. */
  private async handleBroken(skip: boolean) {
    const request = this.reloadSeq;
    const reachable = await fromServer(api.me).then(
      (res) => res !== null,
      () => false,
    );
    if (!this.currentTrack || request !== this.reloadSeq || this.playing) return;
    const next = reachable && skip && this.broken < MAX_BROKEN ? this.planNext() : null;
    if (next) {
      this.broken += 1;
      this.flushPlayEvent(false, true);
      this.startTrack(next, true);
    }
    this.error = reachable ? 'This song cannot be played' : 'Server unreachable';
  }

  private handleOnline = () => {
    void this.outbox?.send();
  };

  private initAudioGraph(a: HTMLAudioElement, b: HTMLAudioElement) {
    try {
      const ctx = new AudioContext();
      const srcA = ctx.createMediaElementSource(a);
      const srcB = ctx.createMediaElementSource(b);
      const gainA = ctx.createGain();
      const gainB = ctx.createGain();
      gainA.gain.value = 1;
      gainB.gain.value = 0;

      // Separate even-volume nodes per deck so crossfades never apply the next
      // track's loudness gain to the outgoing track.
      const evenA = ctx.createGain();
      const evenB = ctx.createGain();
      const masterGain = ctx.createGain();
      masterGain.gain.value = this.muted ? 0 : this.volume;

      const filters = EQ_FREQS.map((freq, idx) => {
        const f = ctx.createBiquadFilter();
        f.type = idx === 0 ? 'lowshelf' : idx === EQ_FREQS.length - 1 ? 'highshelf' : 'peaking';
        f.frequency.value = freq;
        f.Q.value = 1.2;
        f.gain.value = this.eqEnabled ? this.eqBands[idx] : 0;
        return f;
      });

      srcA.connect(gainA);
      srcB.connect(gainB);
      gainA.connect(evenA);
      gainB.connect(evenB);

      const head: AudioNode = filters[0] ?? masterGain;
      evenA.connect(head);
      evenB.connect(head);
      for (let i = 0; i < filters.length; i += 1) {
        const next: AudioNode = filters[i + 1] ?? masterGain;
        filters[i].connect(next);
      }
      masterGain.connect(ctx.destination);

      this.audioCtx = ctx;
      this.deckGains = [gainA, gainB];
      this.evenGainNodes = [evenA, evenB];
      this.masterGainNode = masterGain;
      this.eqFilters = filters;
    } catch {
      // Without Web Audio the volume of the audio element is used.
      a.volume = this.volume;
      b.volume = this.volume;
    }
  }

  private applyEvenVolumeForTrack(track: Track | null, deckIdx = this.activeDeck, atOnce = false) {
    const node = this.evenGainNodes?.[deckIdx];
    if (!node) return;
    let db = this.evenVolume && track?.replay_gain_db != null ? track.replay_gain_db : 0;
    // The gain already leaves the peak below full scale, a raised band on top of it would clip.
    if (db > 0 && this.eqEnabled) db = Math.max(0, db - Math.max(0, ...this.eqBands));
    const linear = Math.pow(10, db / 20);
    const now = this.audioCtx?.currentTime ?? 0;
    if (atOnce) {
      node.gain.cancelScheduledValues(now);
      node.gain.setValueAtTime(linear, now);
    } else {
      node.gain.setTargetAtTime(linear, now, 0.04);
    }
  }

  private updateMediaSessionState() {
    if (!('mediaSession' in navigator)) return;
    navigator.mediaSession.playbackState = this.playing ? 'playing' : this.currentTrack ? 'paused' : 'none';
    try {
      if (this.duration > 0 && Number.isFinite(this.duration)) {
        navigator.mediaSession.setPositionState({
          duration: this.duration,
          playbackRate: this.speed,
          position: Math.max(0, Math.min(this.currentTime, this.duration)),
        });
      }
    } catch {
      // setPositionState may throw on unsupported or invalid values
    }
  }

  private setupMediaSession() {
    if (!('mediaSession' in navigator)) return;
    navigator.mediaSession.setActionHandler('play', () => {
      if (this.currentTrack && this.activeAudio.paused) this.play();
    });
    navigator.mediaSession.setActionHandler('pause', () => {
      if (this.currentTrack) this.pause();
    });
    navigator.mediaSession.setActionHandler('stop', () => this.clearQueue());
    navigator.mediaSession.setActionHandler('previoustrack', () => this.prev());
    navigator.mediaSession.setActionHandler('nexttrack', () => this.next());
    navigator.mediaSession.setActionHandler('seekto', (details) => {
      if (typeof details.seekTime === 'number') this.seek(details.seekTime);
    });
    navigator.mediaSession.setActionHandler('seekbackward', (details) => {
      this.seekRelative(-(details.seekOffset ?? 10));
    });
    navigator.mediaSession.setActionHandler('seekforward', (details) => {
      this.seekRelative(details.seekOffset ?? 10);
    });
  }

  private updateMediaMetadata(track: Track) {
    appearance.followCover(track.has_cover ? api.coverUrl(track.id, 128, track.cover_hash) : null);

    if (!('mediaSession' in navigator)) return;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist,
      album: track.album ?? '',
      artwork: track.has_cover
        ? [
            {
              src: api.coverUrl(track.id, 512, track.cover_hash),
              sizes: '512x512',
            },
          ]
        : [],
    });
  }

  private refreshReplayGainIfMissing(track: Track) {
    if (track.replay_gain_db != null) return;
    const tid = track.id;
    void api
      .track(tid)
      .then((fresh) => {
        if (fresh.replay_gain_db == null) return;
        this.updateTracks((t) =>
          t.id === tid ? { ...t, replay_gain_db: fresh.replay_gain_db } : t,
        );
        if (this.currentTrack?.id === tid) {
          this.applyEvenVolumeForTrack(fresh, this.activeDeck);
        }
      })
      .catch(() => {});
  }

  private storePlayEvent(completed: boolean, skipped: boolean): PlayEvent | null {
    const track = this.currentTrack;
    if (!track || !this.outbox || this.counted || this.listenedMs < MIN_LISTENED_MS) return null;
    const event: PlayEvent = {
      id: newEventId(),
      track_id: track.id,
      started_at: this.playSessionStartedAt || Math.floor(Date.now() / 1000),
      listened_ms: Math.round(this.listenedMs),
      duration_ms: track.duration_ms || Math.round(this.duration * 1000),
      completed,
      skipped,
      source: 'web',
    };
    this.listenedMs = 0;
    this.playSessionStartedAt = 0;
    this.outbox.add(event);
    return event;
  }

  private flushPlayEvent(completed: boolean, skipped: boolean) {
    if (this.storePlayEvent(completed, skipped)) void this.outbox?.send();
  }

  private cancelReport() {
    if (this.reportTimer !== null) {
      window.clearTimeout(this.reportTimer);
      this.reportTimer = null;
    }
  }

  private reportNowPlaying(playing: boolean): Promise<void> {
    this.cancelReport();
    if (!this.outbox) return Promise.resolve();
    return api.postNowPlaying(this.nowPlaying(playing)).catch(() => {});
  }

  private nowPlaying(playing: boolean) {
    return {
      track_id: this.currentTrack?.id ?? null,
      position_ms: Math.round(this.currentTime * 1000),
      speed: this.speed,
      playing,
      source: 'web',
    };
  }

  // Seeking and the speed slider change many times a second.
  private reportNowPlayingSoon() {
    this.cancelReport();
    this.reportTimer = window.setTimeout(() => void this.reportNowPlaying(this.playing), 400);
  }

  private loadWaveform(trackId: string) {
    this.waveformPeaks = null;
    void api
      .waveform(trackId)
      .then((res) => {
        if (this.currentTrack?.id === trackId) {
          this.waveformPeaks = res.peaks;
        }
      })
      .catch(() => {});
  }

  loadLyrics(trackId: string) {
    this.lyrics = null;
    this.lyricsLoading = true;
    void api
      .lyrics(trackId, this.allowLrclib)
      .then((res) => {
        if (this.currentTrack?.id === trackId) {
          this.lyrics = res;
        }
      })
      .catch(() => {})
      .finally(() => {
        if (this.currentTrack?.id === trackId) {
          this.lyricsLoading = false;
        }
      });
  }

  setStreamQuality(q: StreamQuality) {
    if (this.streamQuality === q) return;
    this.streamQuality = q;
    try {
      localStorage.setItem('onritsu.quality', q);
    } catch {
      // ignore
    }
    // Clear preloaded standby stream so next track uses the new quality.
    this.preloadedId = null;
    if (this.decks) {
      this.endFade();
      this.standbyAudio.pause();
      this.standbyAudio.removeAttribute('src');
    }
    void this.reloadSource();
  }

  /**
   * Loads the current track again, at the wanted position or where it plays by then. The old source
   * plays on until the server has the whole file, because a transcode cannot seek while it grows.
   */
  private async reloadSource(autoplay = false) {
    const track = this.currentTrack;
    if (!track || !this.decks) return;
    const request = ++this.reloadSeq;
    const url = api.streamUrl(track.id, this.streamQuality);
    const res = await fetch(url, { headers: { Range: 'bytes=0-0' } }).catch(() => null);
    if (request !== this.reloadSeq) return;
    if (!res?.ok) {
      if (autoplay) this.error = res ? 'This song cannot be played' : 'Server unreachable';
      return;
    }

    const el = this.activeAudio;
    const resumeAt = this.wantedTime ?? (el.currentTime || this.currentTime);
    const wasPlaying = autoplay || this.playing || !el.paused;
    this.wantedTime = null;
    el.src = url;
    el.defaultPlaybackRate = this.speed;
    el.playbackRate = this.speed;
    const onReady = () => {
      el.removeEventListener('loadedmetadata', onReady);
      if (el !== this.activeAudio || request !== this.reloadSeq) return;
      el.playbackRate = this.speed;
      if (resumeAt > 0 && Number.isFinite(el.duration)) {
        el.currentTime = Math.min(resumeAt, Math.max(0, el.duration - 0.5));
      }
      if (wasPlaying) this.play();
    };
    el.addEventListener('loadedmetadata', onReady);
    el.load();
  }

  setAllowLrclib(allow: boolean) {
    this.allowLrclib = allow;
    try {
      localStorage.setItem('onritsu.lrclib', allow ? '1' : '0');
    } catch {
      // ignore
    }
    if (this.currentTrack) {
      this.loadLyrics(this.currentTrack.id);
    }
  }

  /** The order after the current track; stays the same until the queue or repeat mode changes. */
  private planNext(): PlayOrder<Track> | null {
    if (this.planned?.from !== this.order || this.planned.repeat !== this.repeat) {
      this.planned = {
        from: this.order,
        repeat: this.repeat,
        next: nextOrder(this.order, this.repeat === 'all'),
      };
    }
    return this.planned.next;
  }

  private updateTracks(change: (track: Track) => Track) {
    const planned = this.planned?.from === this.order ? this.planned : null;
    this.order = mapTracks(this.order, change);
    if (planned) {
      this.planned = {
        ...planned,
        from: this.order,
        next: planned.next && mapTracks(planned.next, change),
      };
    }
  }

  private maybePreloadOrCrossfade() {
    if (!this.playing || this.repeat === 'one' || this.sleepEndOfTrack || this.fade) return;
    const remaining = (this.duration - this.currentTime) / Math.max(0.5, this.speed);
    if (!Number.isFinite(remaining) || remaining <= 0 || remaining > PRELOAD_SECS) return;

    const next = this.planNext();
    if (!next) return;
    const nextTrack = next.entries[next.index].track;
    const sb = this.standbyAudio;

    // Preload the standby deck for gapless handoff.
    if (this.preloadedId !== nextTrack.id) {
      sb.src = api.streamUrl(nextTrack.id, this.streamQuality);
      sb.load();
      this.preloadedId = nextTrack.id;
      this.applyEvenVolumeForTrack(nextTrack, 1 - this.activeDeck, true);
      this.refreshReplayGainIfMissing(nextTrack);
    }

    // Starts the crossfade.
    if (this.crossfadeSecs > 0 && remaining <= this.crossfadeSecs && this.deckGains && !sb.error) {
      const seconds = Math.min(this.crossfadeSecs, Math.max(0.3, remaining));
      // The rest of the song is still heard while it fades out.
      this.listenedMs += seconds * 1000;
      this.flushPlayEvent(true, false);
      sb.currentTime = 0;
      this.switchDeck(next);
      this.fade = {
        from: 1 - this.activeDeck,
        to: this.activeDeck,
        total: seconds,
        left: seconds,
        endsAt: 0,
        timer: null,
      };
      this.runFade();
      this.play();
    }
  }

  private setDeckGain(deckIdx: number, value: number, rampTo?: number, seconds = 0) {
    const gain = this.deckGains?.[deckIdx].gain;
    if (!gain || !this.audioCtx) return;
    const now = this.audioCtx.currentTime;
    gain.cancelScheduledValues(now);
    gain.setValueAtTime(value, now);
    if (rampTo !== undefined) gain.linearRampToValueAtTime(rampTo, now + seconds);
  }

  private runFade() {
    const fade = this.fade;
    if (!fade || !this.audioCtx || fade.timer !== null) return;
    const done = 1 - fade.left / fade.total;
    this.setDeckGain(fade.from, 1 - done, 0, fade.left);
    this.setDeckGain(fade.to, done, 1, fade.left);
    fade.endsAt = this.audioCtx.currentTime + fade.left;
    fade.timer = window.setTimeout(() => this.endFade(), fade.left * 1000 + 120);
  }

  /** Stops both decks in the middle of a crossfade; runFade() continues it. */
  private holdFade() {
    const fade = this.fade;
    if (!fade || !this.decks || !this.audioCtx || fade.timer === null) return;
    window.clearTimeout(fade.timer);
    fade.timer = null;
    fade.left = Math.max(0, Math.min(fade.total, fade.endsAt - this.audioCtx.currentTime));
    const done = 1 - fade.left / fade.total;
    this.setDeckGain(fade.from, 1 - done);
    this.setDeckGain(fade.to, done);
    this.decks[fade.from].pause();
  }

  private endFade() {
    const fade = this.fade;
    if (!fade || !this.decks) return;
    if (fade.timer !== null) window.clearTimeout(fade.timer);
    this.fade = null;
    this.decks[fade.from].pause();
    this.setDeckGain(fade.from, 0);
    this.setDeckGain(fade.to, 1);
  }

  /** Hands over to the preloaded standby deck. */
  private switchDeck(next: PlayOrder<Track>) {
    this.activeDeck = 1 - this.activeDeck;
    const el = this.activeAudio;
    el.defaultPlaybackRate = this.speed;
    el.playbackRate = this.speed;
    this.beginTrack(next);
  }

  private beginTrack(order: PlayOrder<Track>) {
    this.order = order;
    const track = order.entries[order.index].track;
    this.currentTime = 0;
    this.duration = track.duration_ms / 1000;
    this.error = null;
    this.playSessionStartedAt = Math.floor(Date.now() / 1000);
    this.listenedMs = 0;
    this.counted = false;
    this.preloadedId = null;
    this.reloadSeq += 1;
    this.wantedTime = null;
    this.applyEvenVolumeForTrack(track);
    this.refreshReplayGainIfMissing(track);
    this.updateMediaMetadata(track);
    this.updateMediaSessionState();
    this.loadWaveform(track.id);
    this.loadLyrics(track.id);
  }

  private startTrack(order: PlayOrder<Track>, autoplay: boolean, report = true) {
    this.ensureAudio();
    this.endFade();
    this.standbyAudio.pause();
    this.setDeckGain(this.activeDeck, 1);
    this.setDeckGain(1 - this.activeDeck, 0);

    const el = this.activeAudio;
    el.src = api.streamUrl(order.entries[order.index].track.id, this.streamQuality);
    el.defaultPlaybackRate = this.speed;
    el.playbackRate = this.speed;
    // A new source stops the element without a pause event.
    this.playing = false;
    this.waiting = false;
    this.beginTrack(order);
    if (autoplay) this.play();
    else if (report) void this.reportNowPlaying(false);
  }

  private play() {
    if (this.audioCtx?.state === 'suspended') {
      void this.audioCtx.resume().catch(() => {});
    }
    if (this.fade) {
      this.runFade();
      void this.standbyAudio.play().catch(() => {});
    }
    const el = this.activeAudio;
    el.preload = 'auto';
    void el.play().catch((err: unknown) => {
      // A newer source or pause() interrupts play(); a broken source fires its own error event.
      const name = err instanceof Error ? err.name : '';
      if (el !== this.activeAudio || name === 'AbortError' || name === 'NotSupportedError') return;
      this.error = 'Playback blocked by the browser';
      this.playing = false;
      void this.reportNowPlaying(false);
      this.updateMediaSessionState();
    });
  }

  private pause() {
    this.holdFade();
    this.activeAudio.pause();
  }

  playList(tracks: Track[], startIndex = 0, source: PlaySource | null = null) {
    if (tracks.length === 0) return;
    this.source = source;
    this.flushPlayEvent(false, true);
    this.startTrack(createOrder(tracks, startIndex, this.shuffle), true);
  }

  playShuffled(tracks: Track[], source: PlaySource | null = null) {
    if (tracks.length === 0) return;
    this.source = source;
    this.flushPlayEvent(false, true);
    const start = Math.floor(Math.random() * tracks.length);
    this.startTrack(createOrder(tracks, start, true), true);
  }

  clearQueue() {
    this.flushPlayEvent(false, false);
    this.setSleepTimer(null);
    this.resetPlayback();
    void this.reportNowPlaying(false);
  }

  enqueue(tracks: Track[]) {
    if (this.currentTrack) this.order = appendTracks(this.order, tracks);
    else this.playList(tracks);
  }

  playNext(tracks: Track[]) {
    if (this.currentTrack) this.order = insertNext(this.order, tracks);
    else this.playList(tracks);
  }

  playIndex(idx: number) {
    if (idx < 0 || idx >= this.order.entries.length) return;
    if (idx === this.order.index) {
      this.seek(0);
      if (!this.playing) this.togglePlay();
      return;
    }
    this.flushPlayEvent(false, true);
    this.startTrack(jumpTo(this.order, idx), true);
  }

  removeFromQueue(idx: number) {
    if (idx < 0 || idx >= this.order.entries.length) return;
    if (idx !== this.order.index) {
      this.order = removeAt(this.order, idx);
      return;
    }
    if (this.order.entries.length === 1) {
      this.clearQueue();
      return;
    }
    this.flushPlayEvent(false, true);
    const rest = removeAt(this.order, idx);
    const next =
      rest.index < rest.entries.length ? rest : nextOrder(rest, this.repeat === 'all');
    if (next) this.startTrack(next, this.playing);
    else this.startTrack({ ...rest, index: 0, played: [] }, false);
  }

  moveQueueItem(from: number, to: number) {
    this.order = moveEntry(this.order, from, to);
  }

  togglePlay() {
    if (!this.currentTrack) return;
    // A source that failed never plays again.
    if (this.activeAudio.error) void this.reloadSource(true);
    else if (this.activeAudio.paused) this.play();
    else this.pause();
  }

  seek(seconds: number) {
    if (!this.currentTrack) return;
    const target = Math.max(0, Math.min(seconds, this.duration || seconds));
    const el = this.activeAudio;
    const { seekable } = el;
    const reachable = seekable.length > 0 ? seekable.end(seekable.length - 1) : Infinity;
    if (reachable < Math.min(target, el.duration || target) - 0.5) {
      this.wantedTime = target;
      void this.reloadSource();
      return;
    }
    this.wantedTime = null;
    el.currentTime = target;
    this.currentTime = target;
    this.reportNowPlayingSoon();
    this.updateMediaSessionState();
  }

  seekRelative(deltaSec: number) {
    this.seek(this.currentTime + deltaSec);
  }

  setVolume(v: number) {
    const clamped = Math.max(0, Math.min(1, v));
    this.volume = clamped;
    this.muted = clamped === 0;
    try {
      localStorage.setItem('onritsu.volume', String(clamped));
    } catch {
      // ignore
    }
    if (this.masterGainNode) {
      this.masterGainNode.gain.value = this.muted ? 0 : clamped;
    } else if (this.decks) {
      this.decks[0].volume = clamped;
      this.decks[1].volume = clamped;
    }
  }

  toggleMute() {
    this.muted = !this.muted;
    if (this.masterGainNode) {
      this.masterGainNode.gain.value = this.muted ? 0 : this.volume;
    } else if (this.decks) {
      this.decks[0].muted = this.muted;
      this.decks[1].muted = this.muted;
    }
  }

  setSpeed(raw: number) {
    // Snap to 0.05 increments, sticky around 1.0x
    let snapped = Math.round(raw * 20) / 20;
    if (Math.abs(snapped - 1.0) < 0.04) snapped = 1.0;
    snapped = Math.max(0.5, Math.min(2.0, snapped));
    this.speed = snapped;
    try {
      localStorage.setItem('onritsu.speed', String(snapped));
    } catch {
      // ignore
    }
    if (this.decks) {
      this.decks[0].defaultPlaybackRate = snapped;
      this.decks[1].defaultPlaybackRate = snapped;
      this.decks[0].playbackRate = snapped;
      this.decks[1].playbackRate = snapped;
    }
    if (this.currentTrack) this.reportNowPlayingSoon();
    this.updateMediaSessionState();
  }

  setEvenVolume(enabled: boolean) {
    this.evenVolume = enabled;
    try {
      localStorage.setItem('onritsu.even', enabled ? '1' : '0');
    } catch {
      // ignore
    }
    this.applyEvenVolumeForTrack(this.currentTrack);
  }

  setCrossfade(secs: number) {
    const clamped = Math.max(0, Math.min(12, Math.round(secs)));
    this.crossfadeSecs = clamped;
    try {
      localStorage.setItem('onritsu.crossfade', String(clamped));
    } catch {
      // ignore
    }
  }

  setEqEnabled(enabled: boolean) {
    this.eqEnabled = enabled;
    try {
      localStorage.setItem('onritsu.eq.enabled', enabled ? '1' : '0');
    } catch {
      // ignore
    }
    this.eqFilters.forEach((f, idx) => {
      f.gain.value = enabled ? this.eqBands[idx] : 0;
    });
    this.applyEvenVolumeForTrack(this.currentTrack);
  }

  setEqBand(idx: number, gainDb: number) {
    const clamped = Math.max(-12, Math.min(12, gainDb));
    const next = [...this.eqBands];
    next[idx] = clamped;
    this.eqBands = next;
    this.activeEqPreset = null;
    try {
      localStorage.setItem('onritsu.eq.bands', JSON.stringify(next));
    } catch {
      // ignore
    }
    if (this.eqFilters[idx]) {
      this.eqFilters[idx].gain.value = this.eqEnabled ? clamped : 0;
    }
    this.applyEvenVolumeForTrack(this.currentTrack);
  }

  applyEqPreset(name: string) {
    const preset = EQ_PRESETS[name];
    if (!preset) return;
    this.eqBands = [...preset];
    this.activeEqPreset = name;
    this.setEqEnabled(name !== 'Flat');
    try {
      localStorage.setItem('onritsu.eq.bands', JSON.stringify(this.eqBands));
    } catch {
      // ignore
    }
  }

  setSleepTimer(minutes: number | 'end' | null) {
    if (this.sleepInterval !== null) {
      window.clearInterval(this.sleepInterval);
      this.sleepInterval = null;
    }
    this.sleepEndAt = null;
    this.sleepPresetMins = null;
    this.sleepEndOfTrack = false;
    this.sleepRemainingSec = 0;

    if (minutes === 'end') {
      this.sleepEndOfTrack = true;
      return;
    }
    if (typeof minutes === 'number' && minutes > 0) {
      this.sleepPresetMins = minutes;
      this.sleepEndAt = Date.now() + minutes * 60_000;
      this.sleepRemainingSec = minutes * 60;
      this.sleepInterval = window.setInterval(() => {
        if (!this.sleepEndAt) return;
        const rem = Math.max(0, Math.ceil((this.sleepEndAt - Date.now()) / 1000));
        this.sleepRemainingSec = rem;
        if (rem <= 0) {
          this.setSleepTimer(null);
          if (this.playing) this.pause();
        }
      }, 1000);
    }
  }

  toggleShuffle() {
    this.order = this.shuffle ? unshuffleOrder(this.order) : shuffleOrder(this.order);
    try {
      localStorage.setItem('onritsu.shuffle', this.shuffle ? '1' : '0');
    } catch {
      // ignore
    }
  }

  cycleRepeat() {
    this.repeat = this.repeat === 'off' ? 'all' : this.repeat === 'all' ? 'one' : 'off';
    try {
      localStorage.setItem('onritsu.repeat', this.repeat);
    } catch {
      // ignore
    }
  }

  next() {
    const next = this.planNext();
    if (!next) return;
    this.flushPlayEvent(false, true);
    this.startTrack(next, true);
  }

  prev() {
    if (!this.currentTrack) return;
    const previous =
      this.currentTime > 3 ? null : previousOrder(this.order, this.repeat === 'all');
    if (!previous) {
      this.seek(0);
      if (!this.playing) this.togglePlay();
      return;
    }
    this.flushPlayEvent(false, true);
    this.startTrack(previous, true);
  }

  /** Stops after the current song. Play goes on with the next one, or from the start. */
  private stopAtEnd() {
    const next = this.planNext() ?? { ...this.order, index: 0, played: [] };
    this.startTrack(next, false);
  }

  private onTrackEnded() {
    this.endFade();
    this.flushPlayEvent(true, false);
    if (this.sleepEndOfTrack) {
      this.sleepEndOfTrack = false;
      this.stopAtEnd();
      return;
    }
    if (this.repeat === 'one') {
      this.playSessionStartedAt = Math.floor(Date.now() / 1000);
      this.listenedMs = 0;
      this.counted = false;
      this.seek(0);
      this.play();
      return;
    }
    const next = this.planNext();
    if (!next) {
      this.stopAtEnd();
      return;
    }

    // Gapless instant swap if standby deck already preloaded next track.
    const ready = this.preloadedId === next.entries[next.index].track.id && !this.standbyAudio.error;
    if (ready && this.deckGains) {
      this.setDeckGain(this.activeDeck, 0);
      this.setDeckGain(1 - this.activeDeck, 1);
      this.switchDeck(next);
      this.play();
    } else {
      this.startTrack(next, true);
    }
  }

  setFavorite(trackId: string, value: boolean) {
    this.updateTracks((t) => (t.id === trackId ? { ...t, is_favorite: value } : t));
  }

  updateTrack(updated: Track) {
    this.updateTracks((t) => (t.id === updated.id ? updated : t));
    if (this.currentTrack?.id === updated.id) {
      this.updateMediaMetadata(updated);
      this.applyEvenVolumeForTrack(updated, this.activeDeck);
    }
  }

  startSession(userId: string) {
    this.outbox?.close();
    this.outbox = new PlayOutbox(userId);
    this.queueKey = `onritsu.queue.${userId}`;
    void this.restoreQueue();
    window.addEventListener('online', this.handleOnline);
    void this.outbox.send();
  }

  /** Reports the end of playback while the session is still valid. */
  async finishSession() {
    if (this.currentTrack) this.pause();
    this.storePlayEvent(false, false);
    await Promise.all([this.outbox?.send(), this.reportNowPlaying(false)]);
  }

  /** Resets the player after the session ended. Makes no request. */
  clearSession() {
    this.storePlayEvent(false, false);
    this.outbox?.close();
    this.outbox = null;
    window.removeEventListener('online', this.handleOnline);
    this.setSleepTimer(null);
    this.resetPlayback();
    this.queueKey = null;
  }

  private resetPlayback() {
    this.cancelReport();
    this.forgetQueue();
    this.order = emptyOrder(this.shuffle);
    this.source = null;
    this.planned = null;
    this.preloadedId = null;
    if (this.decks) {
      this.endFade();
      for (const el of this.decks) {
        el.pause();
        el.removeAttribute('src');
        el.load();
      }
    }
    this.playing = false;
    this.waiting = false;
    this.currentTime = 0;
    this.duration = 0;
    this.waveformPeaks = null;
    this.lyrics = null;
    this.lyricsLoading = false;
    this.error = null;
    this.playSessionStartedAt = 0;
    this.listenedMs = 0;
    this.lastTickMs = 0;
    if ('mediaSession' in navigator) {
      navigator.mediaSession.metadata = null;
      try {
        navigator.mediaSession.playbackState = 'none';
      } catch {
        // ignore
      }
    }
    appearance.followCover(null);
  }

  removeTrackById(trackId: string) {
    for (let i = this.order.entries.length - 1; i >= 0; i--) {
      if (i !== this.order.index && this.order.entries[i].track.id === trackId) {
        this.removeFromQueue(i);
      }
    }
    if (this.currentTrack?.id === trackId) this.removeFromQueue(this.order.index);
  }
}

export const player = new PlayerStore();
