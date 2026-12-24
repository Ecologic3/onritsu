import { BASE, mix, pickAccent, readable, shrink, toHex, type Rgb, type Theme } from './accent';

const THEME_KEY = 'onritsu.theme';

function readStoredTheme(): Theme {
  try {
    return localStorage.getItem(THEME_KEY) === 'light' ? 'light' : 'dark';
  } catch {
    return 'dark';
  }
}

class Appearance {
  theme = $state<Theme>(readStoredTheme());
  private cover: Rgb | null = null;
  private requestSeq = 0;

  setTheme(next: Theme) {
    this.theme = next;
    try {
      localStorage.setItem(THEME_KEY, next);
    } catch {
      // ignore
    }
    this.apply();
  }

  apply() {
    const root = document.documentElement;
    const accent = readable(this.cover, this.theme);
    root.dataset.theme = this.theme;
    root.style.setProperty('--accent', toHex(accent));
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute('content', toHex(mix(BASE[this.theme], accent, 0.04)));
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
