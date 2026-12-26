import { BASE, mix, pickAccent, readable, shrink, toHex, type Rgb, type Theme } from './accent';

export type ThemeChoice = 'system' | Theme;

const THEME_KEY = 'onritsu.theme';
const LIGHT = '(prefers-color-scheme: light)';

function readStoredChoice(): ThemeChoice {
  try {
    const stored = localStorage.getItem(THEME_KEY);
    return stored === 'dark' || stored === 'light' ? stored : 'system';
  } catch {
    return 'system';
  }
}

/** The main color of a picture, null without one. */
export function colorOf(url: string): Promise<Rgb | null> {
  return new Promise((resolve) => {
    const img = new Image();
    img.crossOrigin = 'anonymous';
    img.onload = () => {
      try {
        const canvas = document.createElement('canvas');
        const { naturalWidth: width, naturalHeight: height } = img;
        canvas.width = width;
        canvas.height = height;
        const ctx = canvas.getContext('2d');
        ctx?.drawImage(img, 0, 0);
        resolve(ctx && pickAccent(shrink(ctx.getImageData(0, 0, width, height).data, width, height)));
      } catch {
        resolve(null);
      }
    };
    img.onerror = () => resolve(null);
    img.src = url;
  });
}

class Appearance {
  choice = $state<ThemeChoice>(readStoredChoice());
  /** The theme that shows. */
  theme = $state<Theme>('dark');
  private cover: Rgb | null = null;
  private requestSeq = 0;

  private readonly handleSystemChange = () => this.apply();

  start() {
    window.matchMedia(LIGHT).addEventListener('change', this.handleSystemChange);
    this.apply();
  }

  stop() {
    window.matchMedia(LIGHT).removeEventListener('change', this.handleSystemChange);
  }

  choose(next: ThemeChoice) {
    this.choice = next;
    try {
      localStorage.setItem(THEME_KEY, next);
    } catch {
      // ignore
    }
    this.apply();
  }

  apply() {
    const root = document.documentElement;
    const system = window.matchMedia(LIGHT).matches ? 'light' : 'dark';
    const theme = this.choice === 'system' ? system : this.choice;
    this.theme = theme;
    const accent = readable(this.cover, theme);
    root.dataset.theme = theme;
    root.style.setProperty('--accent', toHex(accent));
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute('content', toHex(mix(BASE[theme], accent, 0.04)));
  }

  /** Takes the accent from a cover, or goes back to the default without one. */
  async followCover(url: string | null) {
    const seq = ++this.requestSeq;
    const color = url ? await colorOf(url) : null;
    if (seq !== this.requestSeq) return;
    this.cover = color;
    this.apply();
  }
}

export const appearance = new Appearance();
