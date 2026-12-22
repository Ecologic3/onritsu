import { api, type LyricsResponse, type StreamQuality, type Track } from './api';

export type RepeatMode = 'off' | 'all' | 'one';

export const EQ_FREQS = [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000] as const;

export const EQ_PRESETS: Record<string, number[]> = {
  Flat: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
  'Bass Boost': [5, 4.5, 3, 1.5, 0, 0, 0, 0.5, 1, 1],
  Vocal: [-2, -1, 0, 2, 3.5, 4, 3, 1, -1, -2],
  Treble: [-1, -1, 0, 0, 0.5, 1.5, 3, 4, 4.5, 4],
  Acoustic: [2, 1.5, 1, 0.5, 1.5, 1.5, 2, 2.5, 2, 1],
};

const DEFAULT_ACCENT = '#4cc9f0';
const DEFAULT_ACCENT_SOFT = 'rgba(76, 201, 240, 0.14)';
let accentRequestSeq = 0;

function applyAccentColor(hex: string, rgb: [number, number, number]) {
  const root = document.documentElement;
  root.style.setProperty('--accent', hex);
  root.style.setProperty('--accent-soft', `rgba(${rgb[0]}, ${rgb[1]}, ${rgb[2]}, 0.16)`);
}

function resetAccentColor() {
  accentRequestSeq += 1;
  document.documentElement.style.setProperty('--accent', DEFAULT_ACCENT);
  document.documentElement.style.setProperty('--accent-soft', DEFAULT_ACCENT_SOFT);
}

function extractAccentFromCover(url: string) {
  const reqId = ++accentRequestSeq;
  const img = new Image();
  img.crossOrigin = 'anonymous';
  img.onload = () => {
    if (reqId !== accentRequestSeq) return;
    try {
      const canvas = document.createElement('canvas');
      canvas.width = 16;
      canvas.height = 16;
      const ctx = canvas.getContext('2d');
      if (!ctx) return;
      ctx.drawImage(img, 0, 0, 16, 16);
      const { data } = ctx.getImageData(0, 0, 16, 16);

      let bestR = 76;
      let bestG = 201;
      let bestB = 240;
      let bestScore = -1;

      for (let i = 0; i < data.length; i += 4) {
        const r = data[i];
        const g = data[i + 1];
        const b = data[i + 2];
        const max = Math.max(r, g, b);
        const min = Math.min(r, g, b);
        const sat = max === 0 ? 0 : (max - min) / max;
        const luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255;
        const score = sat * 2.0 + (1 - Math.abs(luma - 0.58));
        if (luma > 0.18 && luma < 0.92 && score > bestScore) {
          bestScore = score;
          bestR = r;
          bestG = g;
          bestB = b;
        }
      }

      const boost = Math.max(1, 140 / Math.max(bestR, bestG, bestB, 1));
      const r = Math.min(255, Math.round(bestR * boost));
      const g = Math.min(255, Math.round(bestG * boost));
      const b = Math.min(255, Math.round(bestB * boost));
      const hex = `#${[r, g, b].map((c) => c.toString(16).padStart(2, '0')).join('')}`;
      applyAccentColor(hex, [r, g, b]);
    } catch {
      if (reqId === accentRequestSeq) {
        applyAccentColor(DEFAULT_ACCENT, [76, 201, 240]);
      }
    }
  };
  img.onerror = () => {
    if (reqId === accentRequestSeq) {
      applyAccentColor(DEFAULT_ACCENT, [76, 201, 240]);
    }
  };
  img.src = url;
}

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

class PlayerStore {
  queue = $state<Track[]>([]);
  index = $state<number>(-1);
  playing = $state<boolean>(false);
  currentTime = $state<number>(0);
  duration = $state<number>(0);
  volume = $state<number>(readStoredNumber('onritsu.volume', 0.85, 0, 1));
  muted = $state<boolean>(false);
  shuffle = $state<boolean>(false);
  repeat = $state<RepeatMode>('off');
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
  private crossfading = false;
  private preloadedNextId: string | null = null;
  private preloadedNextIndex: number | null = null;

  // Play tracking
  private playSessionStartedAt = 0;
  private listenedMs = 0;
  private lastTickMs = 0;
  private sleepInterval: number | null = null;

  get currentTrack(): Track | null {
    return this.index >= 0 && this.index < this.queue.length ? this.queue[this.index] : null;
  }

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
        if (deckIdx !== this.activeDeck) return;
        this.playing = true;
        this.error = null;
        this.lastTickMs = performance.now();
        this.reportNowPlaying(true);
        this.updateMediaSessionState();
      });

      el.addEventListener('pause', () => {
        if (deckIdx !== this.activeDeck) return;
        this.playing = false;
        this.lastTickMs = 0;
        this.reportNowPlaying(false);
        this.updateMediaSessionState();
      });

      el.addEventListener('ended', () => {
        if (deckIdx !== this.activeDeck) return;
        this.onTrackEnded();
      });

      el.addEventListener('error', () => {
        if (deckIdx !== this.activeDeck) return;
        this.playing = false;
        this.error = 'Playback failed for this track';
        this.reportNowPlaying(false);
        this.updateMediaSessionState();
      });

      return el;
    };

    const a = makeDeck(0);
    const b = makeDeck(1);
    this.decks = [a, b];
    this.initAudioGraph(a, b);
    this.setupMediaSession();
    window.addEventListener('pagehide', this.handlePageHide);
    return this.decks;
  }

  private handlePageHide = () => {
    const track = this.currentTrack;
    if (!track || this.listenedMs < 8000) return;
    const body = JSON.stringify({
      plays: [
        {
          track_id: track.id,
          started_at: this.playSessionStartedAt || Math.floor(Date.now() / 1000),
          listened_ms: Math.round(this.listenedMs),
          duration_ms: track.duration_ms || Math.round(this.duration * 1000),
          completed: false,
          skipped: false,
          source: 'web',
        },
      ],
    });
    this.listenedMs = 0;
    try {
      void fetch('/api/v1/plays', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body,
        keepalive: true,
      });
    } catch {
      // ignore unload errors
    }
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
      // Fallback gracefully to plain HTMLAudioElement volume if Web Audio unavailable.
      a.volume = this.volume;
      b.volume = this.volume;
    }
  }

  private applyEvenVolumeForTrack(track: Track | null, deckIdx = this.activeDeck) {
    const node = this.evenGainNodes?.[deckIdx];
    if (!node) return;
    const db = this.evenVolume && track?.replay_gain_db != null ? track.replay_gain_db : 0;
    const linear = Math.pow(10, db / 20);
    node.gain.setTargetAtTime(linear, this.audioCtx?.currentTime ?? 0, 0.04);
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
      if (!this.currentTrack) return;
      if (this.activeAudio.paused) void this.activeAudio.play().catch(() => {});
    });
    navigator.mediaSession.setActionHandler('pause', () => {
      if (!this.currentTrack) return;
      this.activeAudio.pause();
    });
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
    if (track.has_cover) {
      extractAccentFromCover(api.coverUrl(track.id, 128));
    } else {
      resetAccentColor();
    }

    if (!('mediaSession' in navigator)) return;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist,
      album: track.album ?? '',
      artwork: track.has_cover
        ? [{ src: api.coverUrl(track.id, 512), sizes: '512x512', type: 'image/jpeg' }]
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
        this.queue = this.queue.map((t) =>
          t.id === tid ? { ...t, replay_gain_db: fresh.replay_gain_db } : t,
        );
        if (this.currentTrack?.id === tid) {
          this.applyEvenVolumeForTrack(fresh, this.activeDeck);
        }
      })
      .catch(() => {});
  }

  private flushPlayEvent(completed: boolean, skipped: boolean) {
    const track = this.currentTrack;
    if (!track || this.listenedMs < 8000) return;
    const payload = {
      track_id: track.id,
      started_at: this.playSessionStartedAt || Math.floor(Date.now() / 1000),
      listened_ms: Math.round(this.listenedMs),
      duration_ms: track.duration_ms || Math.round(this.duration * 1000),
      completed,
      skipped,
      source: 'web',
    };
    this.listenedMs = 0;
    void api.recordPlays([payload]).catch(() => {});
  }

  private reportNowPlaying(playing: boolean) {
    const track = this.currentTrack;
    void api
      .postNowPlaying({
        track_id: track?.id ?? null,
        position_ms: Math.round(this.currentTime * 1000),
        speed: this.speed,
        playing,
        source: 'web',
      })
      .catch(() => {});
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
    this.preloadedNextId = null;
    if (this.decks) {
      this.standbyAudio.pause();
      this.standbyAudio.removeAttribute('src');
    }
    const track = this.currentTrack;
    if (track && this.decks) {
      const el = this.activeAudio;
      const resumeAt = el.currentTime || this.currentTime;
      const wasPlaying = this.playing || !el.paused;
      el.src = api.streamUrl(track.id, q);
      el.defaultPlaybackRate = this.speed;
      el.playbackRate = this.speed;
      const onReady = () => {
        el.removeEventListener('loadedmetadata', onReady);
        el.playbackRate = this.speed;
        if (resumeAt > 0 && Number.isFinite(el.duration)) {
          el.currentTime = Math.min(resumeAt, Math.max(0, el.duration - 0.5));
        }
        if (wasPlaying) {
          void el.play().catch(() => {});
        }
      };
      el.addEventListener('loadedmetadata', onReady);
      el.load();
    }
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

  private computeNextIndex(): number | null {
    if (this.queue.length === 0) return null;
    if (this.shuffle && this.queue.length > 1) {
      let idx = this.index;
      while (idx === this.index) {
        idx = Math.floor(Math.random() * this.queue.length);
      }
      return idx;
    }
    if (this.index + 1 < this.queue.length) return this.index + 1;
    if (this.repeat === 'all') return 0;
    return null;
  }

  private maybePreloadOrCrossfade() {
    if (this.repeat === 'one' || this.sleepEndOfTrack || this.crossfading) return;
    const remaining = (this.duration - this.currentTime) / Math.max(0.5, this.speed);
    if (!Number.isFinite(remaining) || remaining <= 0) return;

    const nextIdx =
      this.shuffle && this.preloadedNextIndex !== null && this.preloadedNextIndex !== this.index
        ? this.preloadedNextIndex
        : this.computeNextIndex();
    if (nextIdx === null) return;
    if (this.shuffle) this.preloadedNextIndex = nextIdx;
    const nextTrack = this.queue[nextIdx];

    // Preload standby deck ~12s before end for gapless handoff.
    if (remaining <= 12 && this.preloadedNextId !== nextTrack.id) {
      const sb = this.standbyAudio;
      sb.src = api.streamUrl(nextTrack.id, this.streamQuality);
      sb.load();
      this.preloadedNextId = nextTrack.id;
    }

    // Trigger smooth crossfade if configured and within fade window.
    if (this.crossfadeSecs > 0 && remaining <= this.crossfadeSecs && this.deckGains && this.audioCtx) {
      this.crossfading = true;
      this.flushPlayEvent(true, false);

      const oldDeck = this.activeDeck;
      const newDeck = 1 - oldDeck;
      const sb = this.ensureAudio()[newDeck];
      const now = this.audioCtx.currentTime;
      const fade = Math.min(this.crossfadeSecs, Math.max(0.3, remaining));

      if (this.preloadedNextId !== nextTrack.id) {
        sb.src = api.streamUrl(nextTrack.id, this.streamQuality);
      }
      sb.currentTime = 0;
      sb.defaultPlaybackRate = this.speed;
      sb.playbackRate = this.speed;
      this.deckGains[oldDeck].gain.cancelScheduledValues(now);
      this.deckGains[oldDeck].gain.setValueAtTime(1, now);
      this.deckGains[oldDeck].gain.linearRampToValueAtTime(0, now + fade);

      this.deckGains[newDeck].gain.cancelScheduledValues(now);
      this.deckGains[newDeck].gain.setValueAtTime(0, now);
      this.deckGains[newDeck].gain.linearRampToValueAtTime(1, now + fade);

      this.applyEvenVolumeForTrack(nextTrack, newDeck);
      this.activeDeck = newDeck;
      this.index = nextIdx;
      this.currentTime = 0;
      this.duration = nextTrack.duration_ms / 1000;
      this.playSessionStartedAt = Math.floor(Date.now() / 1000);
      this.listenedMs = 0;
      this.preloadedNextId = null;
      this.preloadedNextIndex = null;
      this.updateMediaMetadata(nextTrack);
      this.loadWaveform(nextTrack.id);
      this.loadLyrics(nextTrack.id);

      void sb.play().catch(() => {});
      const oldAudio = this.ensureAudio()[oldDeck];
      window.setTimeout(() => {
        oldAudio.pause();
        this.crossfading = false;
      }, fade * 1000 + 120);
    }
  }

  playList(tracks: Track[], startIndex = 0) {
    if (tracks.length === 0) return;
    this.flushPlayEvent(false, true);
    this.queue = [...tracks];
    this.loadIndex(Math.max(0, Math.min(startIndex, tracks.length - 1)), true);
  }

  playShuffled(tracks: Track[]) {
    if (tracks.length === 0) return;
    const shuffled = [...tracks];
    for (let i = shuffled.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1));
      [shuffled[i], shuffled[j]] = [shuffled[j], shuffled[i]];
    }
    this.shuffle = true;
    this.playList(shuffled, 0);
  }

  clearQueue() {
    this.clearSession();
  }

  enqueue(track: Track) {
    this.queue = [...this.queue, track];
    if (this.index === -1) {
      this.loadIndex(0, true);
    }
  }

  playNext(track: Track) {
    if (this.queue.length === 0 || this.index === -1) {
      this.playList([track], 0);
      return;
    }
    const next = [...this.queue];
    next.splice(this.index + 1, 0, track);
    this.queue = next;
  }

  removeFromQueue(idx: number) {
    if (idx < 0 || idx >= this.queue.length) return;
    const next = this.queue.filter((_, i) => i !== idx);
    this.queue = next;
    if (idx < this.index) {
      this.index -= 1;
    } else if (idx === this.index) {
      this.flushPlayEvent(false, true);
      if (next.length === 0) {
        this.activeAudio.pause();
        this.index = -1;
      } else {
        this.loadIndex(Math.min(idx, next.length - 1), this.playing);
      }
    }
  }

  moveQueueItem(from: number, to: number) {
    if (from === to || from < 0 || to < 0 || from >= this.queue.length || to >= this.queue.length) {
      return;
    }
    const next = [...this.queue];
    const [item] = next.splice(from, 1);
    next.splice(to, 0, item);
    if (this.index === from) {
      this.index = to;
    } else if (from < this.index && to >= this.index) {
      this.index -= 1;
    } else if (from > this.index && to <= this.index) {
      this.index += 1;
    }
    this.queue = next;
  }

  loadIndex(idx: number, autoplay: boolean) {
    if (idx < 0 || idx >= this.queue.length) return;
    this.ensureAudio();
    if (this.audioCtx?.state === 'suspended') {
      void this.audioCtx.resume();
    }
    this.standbyAudio.pause();
    if (this.deckGains && this.audioCtx) {
      const now = this.audioCtx.currentTime;
      this.deckGains[this.activeDeck].gain.cancelScheduledValues(now);
      this.deckGains[this.activeDeck].gain.setValueAtTime(1, now);
      this.deckGains[1 - this.activeDeck].gain.cancelScheduledValues(now);
      this.deckGains[1 - this.activeDeck].gain.setValueAtTime(0, now);
    }

    this.index = idx;
    const track = this.queue[idx];
    const el = this.activeAudio;
    this.currentTime = 0;
    this.duration = track.duration_ms / 1000;
    this.error = null;
    this.playSessionStartedAt = Math.floor(Date.now() / 1000);
    this.listenedMs = 0;
    this.preloadedNextId = null;
    this.preloadedNextIndex = null;

    el.src = api.streamUrl(track.id, this.streamQuality);
    el.defaultPlaybackRate = this.speed;
    el.playbackRate = this.speed;
    this.applyEvenVolumeForTrack(track);
    this.refreshReplayGainIfMissing(track);
    this.updateMediaMetadata(track);
    this.updateMediaSessionState();
    this.loadWaveform(track.id);
    this.loadLyrics(track.id);

    if (autoplay) {
      void el.play().catch((err) => {
        this.error = err instanceof Error ? err.message : 'Autoplay blocked';
        this.reportNowPlaying(false);
        this.updateMediaSessionState();
      });
    }
  }

  togglePlay() {
    const el = this.activeAudio;
    if (!this.currentTrack) return;
    if (this.audioCtx?.state === 'suspended') {
      void this.audioCtx.resume();
    }
    if (el.paused) {
      void el.play().catch(() => {});
    } else {
      el.pause();
    }
  }

  seek(seconds: number) {
    const el = this.activeAudio;
    const target = Math.max(0, Math.min(seconds, this.duration || seconds));
    el.currentTime = target;
    this.currentTime = target;
    this.reportNowPlaying(this.playing);
    this.updateMediaSessionState();
  }

  seekRelative(deltaSec: number) {
    if (!this.currentTrack) return;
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
    this.reportNowPlaying(this.playing);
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
          if (this.playing) this.activeAudio.pause();
        }
      }, 1000);
    }
  }

  toggleShuffle() {
    this.shuffle = !this.shuffle;
  }

  cycleRepeat() {
    this.repeat = this.repeat === 'off' ? 'all' : this.repeat === 'all' ? 'one' : 'off';
  }

  next() {
    const nextIdx = this.computeNextIndex();
    if (nextIdx === null) return;
    this.flushPlayEvent(false, true);
    this.preloadedNextIndex = null;
    this.loadIndex(nextIdx, true);
  }

  prev() {
    if (this.queue.length === 0) return;
    if (this.currentTime > 3) {
      this.seek(0);
      return;
    }
    this.flushPlayEvent(false, true);
    this.preloadedNextIndex = null;
    if (this.index > 0) {
      this.loadIndex(this.index - 1, true);
    } else if (this.repeat === 'all') {
      this.loadIndex(this.queue.length - 1, true);
    }
  }

  private onTrackEnded() {
    this.flushPlayEvent(true, false);
    if (this.sleepEndOfTrack) {
      this.sleepEndOfTrack = false;
      this.playing = false;
      this.reportNowPlaying(false);
      this.updateMediaSessionState();
      return;
    }
    if (this.repeat === 'one') {
      this.playSessionStartedAt = Math.floor(Date.now() / 1000);
      this.listenedMs = 0;
      this.seek(0);
      void this.activeAudio.play().catch(() => {});
      return;
    }
    const nextIdx =
      this.shuffle && this.preloadedNextIndex !== null
        ? this.preloadedNextIndex
        : this.computeNextIndex();
    if (nextIdx === null) {
      this.playing = false;
      this.reportNowPlaying(false);
      this.updateMediaSessionState();
      return;
    }

    // Gapless instant swap if standby deck already preloaded next track.
    const nextTrack = this.queue[nextIdx];
    if (this.preloadedNextId === nextTrack.id && this.deckGains && this.audioCtx) {
      const oldDeck = this.activeDeck;
      const newDeck = 1 - oldDeck;
      const now = this.audioCtx.currentTime;
      this.deckGains[oldDeck].gain.setValueAtTime(0, now);
      this.deckGains[newDeck].gain.setValueAtTime(1, now);
      this.applyEvenVolumeForTrack(nextTrack, newDeck);
      this.activeDeck = newDeck;
      this.index = nextIdx;
      this.currentTime = 0;
      this.duration = nextTrack.duration_ms / 1000;
      this.playSessionStartedAt = Math.floor(Date.now() / 1000);
      this.listenedMs = 0;
      this.preloadedNextId = null;
      this.preloadedNextIndex = null;
      const el = this.activeAudio;
      el.defaultPlaybackRate = this.speed;
      el.playbackRate = this.speed;
      this.updateMediaMetadata(nextTrack);
      this.updateMediaSessionState();
      this.loadWaveform(nextTrack.id);
      this.loadLyrics(nextTrack.id);
      void el.play().catch(() => {});
    } else {
      this.loadIndex(nextIdx, true);
    }
  }

  updateTrack(updated: Track) {
    this.queue = this.queue.map((t) => (t.id === updated.id ? updated : t));
    if (this.currentTrack?.id === updated.id) {
      this.updateMediaMetadata(updated);
      this.applyEvenVolumeForTrack(updated, this.activeDeck);
    }
  }

  clearSession() {
    this.flushPlayEvent(false, true);
    this.reportNowPlaying(false);
    this.setSleepTimer(null);
    if (this.decks) {
      for (const el of this.decks) {
        el.pause();
        el.removeAttribute('src');
        el.load();
      }
    }
    this.queue = [];
    this.index = -1;
    this.playing = false;
    this.currentTime = 0;
    this.duration = 0;
    this.crossfading = false;
    this.preloadedNextId = null;
    this.preloadedNextIndex = null;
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
    resetAccentColor();
  }

  removeTrackById(trackId: string) {
    const idx = this.queue.findIndex((t) => t.id === trackId);
    if (idx !== -1) {
      this.removeFromQueue(idx);
    }
  }
}

export const player = new PlayerStore();
