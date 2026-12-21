import { api, type Track } from './api';

export type RepeatMode = 'off' | 'all' | 'one';

const DEFAULT_ACCENT = '#4cc9f0';
const DEFAULT_ACCENT_SOFT = 'rgba(76, 201, 240, 0.14)';

function applyAccentColor(hex: string, rgb: [number, number, number]) {
  const root = document.documentElement;
  root.style.setProperty('--accent', hex);
  root.style.setProperty('--accent-soft', `rgba(${rgb[0]}, ${rgb[1]}, ${rgb[2]}, 0.16)`);
}

function extractAccentFromCover(url: string) {
  const img = new Image();
  img.crossOrigin = 'anonymous';
  img.onload = () => {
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
        // Prefer saturated, mid-to-bright tones that stay legible on a dark background.
        const score = sat * 2.0 + (1 - Math.abs(luma - 0.58));
        if (luma > 0.18 && luma < 0.92 && score > bestScore) {
          bestScore = score;
          bestR = r;
          bestG = g;
          bestB = b;
        }
      }

      // Gently lift dim colors so accent text/buttons remain crisp on #0c0e13.
      const boost = Math.max(1, 140 / Math.max(bestR, bestG, bestB, 1));
      const r = Math.min(255, Math.round(bestR * boost));
      const g = Math.min(255, Math.round(bestG * boost));
      const b = Math.min(255, Math.round(bestB * boost));
      const hex = `#${[r, g, b].map((c) => c.toString(16).padStart(2, '0')).join('')}`;
      applyAccentColor(hex, [r, g, b]);
    } catch {
      applyAccentColor(DEFAULT_ACCENT, [76, 201, 240]);
    }
  };
  img.onerror = () => applyAccentColor(DEFAULT_ACCENT, [76, 201, 240]);
  img.src = url;
}

class PlayerStore {
  queue = $state<Track[]>([]);
  index = $state<number>(-1);
  playing = $state<boolean>(false);
  currentTime = $state<number>(0);
  duration = $state<number>(0);
  volume = $state<number>(0.85);
  muted = $state<boolean>(false);
  shuffle = $state<boolean>(false);
  repeat = $state<RepeatMode>('off');
  error = $state<string | null>(null);

  private audio: HTMLAudioElement | null = null;

  get currentTrack(): Track | null {
    return this.index >= 0 && this.index < this.queue.length ? this.queue[this.index] : null;
  }

  private ensureAudio(): HTMLAudioElement {
    if (this.audio) return this.audio;
    const el = new Audio();
    el.preload = 'metadata';
    el.volume = this.volume;

    el.addEventListener('timeupdate', () => {
      this.currentTime = el.currentTime || 0;
    });
    el.addEventListener('loadedmetadata', () => {
      this.duration = Number.isFinite(el.duration) ? el.duration : 0;
    });
    el.addEventListener('play', () => {
      this.playing = true;
      this.error = null;
    });
    el.addEventListener('pause', () => {
      this.playing = false;
    });
    el.addEventListener('ended', () => {
      this.onTrackEnded();
    });
    el.addEventListener('error', () => {
      this.playing = false;
      this.error = 'Playback failed for this track';
    });

    this.audio = el;
    this.setupMediaSession();
    return el;
  }

  private setupMediaSession() {
    if (!('mediaSession' in navigator)) return;
    navigator.mediaSession.setActionHandler('play', () => this.togglePlay());
    navigator.mediaSession.setActionHandler('pause', () => this.togglePlay());
    navigator.mediaSession.setActionHandler('previoustrack', () => this.prev());
    navigator.mediaSession.setActionHandler('nexttrack', () => this.next());
    navigator.mediaSession.setActionHandler('seekto', (details) => {
      if (typeof details.seekTime === 'number') this.seek(details.seekTime);
    });
  }

  private updateMediaMetadata(track: Track) {
    if (track.has_cover) {
      extractAccentFromCover(api.coverUrl(track.id, 128));
    } else {
      document.documentElement.style.setProperty('--accent', DEFAULT_ACCENT);
      document.documentElement.style.setProperty('--accent-soft', DEFAULT_ACCENT_SOFT);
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

  playList(tracks: Track[], startIndex = 0) {
    if (tracks.length === 0) return;
    this.queue = [...tracks];
    this.loadIndex(Math.max(0, Math.min(startIndex, tracks.length - 1)), true);
  }

  loadIndex(idx: number, autoplay: boolean) {
    if (idx < 0 || idx >= this.queue.length) return;
    this.index = idx;
    const track = this.queue[idx];
    const el = this.ensureAudio();
    this.currentTime = 0;
    this.duration = track.duration_ms / 1000;
    this.error = null;
    el.src = api.streamUrl(track.id);
    this.updateMediaMetadata(track);
    if (autoplay) {
      void el.play().catch((err) => {
        this.error = err instanceof Error ? err.message : 'Autoplay blocked';
      });
    }
  }

  togglePlay() {
    const el = this.ensureAudio();
    if (!this.currentTrack) return;
    if (el.paused) {
      void el.play().catch(() => {});
    } else {
      el.pause();
    }
  }

  seek(seconds: number) {
    const el = this.ensureAudio();
    const target = Math.max(0, Math.min(seconds, this.duration || seconds));
    el.currentTime = target;
    this.currentTime = target;
  }

  seekRelative(deltaSec: number) {
    if (!this.currentTrack) return;
    this.seek(this.currentTime + deltaSec);
  }

  setVolume(v: number) {
    const clamped = Math.max(0, Math.min(1, v));
    this.volume = clamped;
    this.muted = clamped === 0;
    const el = this.ensureAudio();
    el.volume = clamped;
    el.muted = this.muted;
  }

  toggleMute() {
    this.muted = !this.muted;
    const el = this.ensureAudio();
    el.muted = this.muted;
  }

  toggleShuffle() {
    this.shuffle = !this.shuffle;
  }

  cycleRepeat() {
    this.repeat = this.repeat === 'off' ? 'all' : this.repeat === 'all' ? 'one' : 'off';
  }

  next() {
    if (this.queue.length === 0) return;
    if (this.shuffle && this.queue.length > 1) {
      let nextIdx = this.index;
      while (nextIdx === this.index) {
        nextIdx = Math.floor(Math.random() * this.queue.length);
      }
      this.loadIndex(nextIdx, true);
      return;
    }
    if (this.index + 1 < this.queue.length) {
      this.loadIndex(this.index + 1, true);
    } else if (this.repeat === 'all') {
      this.loadIndex(0, true);
    }
  }

  prev() {
    if (this.queue.length === 0) return;
    if (this.currentTime > 3) {
      this.seek(0);
      return;
    }
    if (this.index > 0) {
      this.loadIndex(this.index - 1, true);
    } else if (this.repeat === 'all') {
      this.loadIndex(this.queue.length - 1, true);
    }
  }

  private onTrackEnded() {
    if (this.repeat === 'one') {
      this.seek(0);
      void this.ensureAudio().play().catch(() => {});
      return;
    }
    this.next();
  }
}

export const player = new PlayerStore();
