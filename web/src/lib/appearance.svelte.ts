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

class Appearance {
  choice = $state<ThemeChoice>(readStoredChoice());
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

  private get theme(): Theme {
    if (this.choice !== 'system') return this.choice;
    return window.matchMedia(LIGHT).matches ? 'light' : 'dark';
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
    const theme = this.theme;
    const accent = readable(this.cover, theme);
    root.dataset.theme = theme;
    root.style.setProperty('--accent', toHex(accent));
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute('content', toHex(mix(BASE[theme], accent, 0.04)));
  }

  /** Takes the accent from a cover, or goes back to the default without one. */
  followCover(url: string | null) {
    const seq = ++this.requestSeq;
    const use = (color: Rgb | null) => {
      if (seq !== this.requestSeq) return;
      this.cover = color;
      this.apply();
    };
    if (!url) {
      use(null);
      return;
    }
    const img = new Image();
    img.crossOrigin = 'anonymous';
    img.onload = () => {
      try {
        const canvas = document.createElement('canvas');
        const { naturalWidth: width, naturalHeight: height } = img;
        canvas.width = width;
        canvas.height = height;
        const ctx = canvas.getContext('2d');
        if (!ctx) return;
        ctx.drawImage(img, 0, 0);
        use(pickAccent(shrink(ctx.getImageData(0, 0, width, height).data, width, height)));
      } catch {
        use(null);
      }
    };
    img.onerror = () => use(null);
    img.src = url;
  }
}

export const appearance = new Appearance();
