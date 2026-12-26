export type Rgb = [number, number, number];
export type Theme = 'dark' | 'light';

/** Without a cover. */
const FALLBACK: Record<Theme, Rgb> = { dark: [76, 201, 240], light: [2, 132, 199] };
/** The menu and the player bar before they are tinted. */
const UP: Record<Theme, Rgb> = { dark: [20, 24, 33], light: [255, 255, 255] };
const TOWARDS: Record<Theme, Rgb> = { dark: [255, 255, 255], light: [16, 24, 40] };
export const BASE: Record<Theme, Rgb> = { dark: [12, 14, 19], light: [246, 248, 251] };
const MIN_CONTRAST = 4.5;

export function mix(from: Rgb, to: Rgb, share: number): Rgb {
  return from.map((c, i) => Math.floor(c + (to[i] - c) * share + 0.5)) as Rgb;
}

export function toHex(color: Rgb): string {
  return `#${color.map((c) => c.toString(16).padStart(2, '0')).join('')}`;
}

function luminance(color: Rgb): number {
  const [r, g, b] = color.map((c) => {
    const v = c / 255;
    return v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

export function contrast(a: Rgb, b: Rgb): number {
  const [x, y] = [luminance(a), luminance(b)];
  return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
}

export const GRID = 16;

/** The average color of every cell when RGBA data is divided into 16x16 cells. */
export function shrink(pixels: ArrayLike<number>, width: number, height: number): number[] {
  const edge = (i: number, size: number) => Math.floor((i * size) / GRID);
  const cells: number[] = [];
  for (let row = 0; row < GRID; row++) {
    const top = edge(row, height);
    const bottom = Math.max(top + 1, edge(row + 1, height));
    for (let col = 0; col < GRID; col++) {
      const left = edge(col, width);
      const right = Math.max(left + 1, edge(col + 1, width));
      const sum = [0, 0, 0];
      for (let y = top; y < bottom; y++) {
        for (let x = left; x < right; x++) {
          for (let c = 0; c < 3; c++) sum[c] += pixels[(y * width + x) * 4 + c];
        }
      }
      const count = (bottom - top) * (right - left);
      cells.push(...sum.map((s) => Math.floor(s / count + 0.5)), 255);
    }
  }
  return cells;
}

/** Below this it is gray, or noise of the compression. */
const MIN_COLOR = 16;

/** The color of thin lines on black, whose average with the black around them is always dark. */
function fromTheDark(pixels: ArrayLike<number>): Rgb | null {
  let best: Rgb | null = null;
  let most = MIN_COLOR - 1;
  for (let i = 0; i < pixels.length; i += 4) {
    const color: Rgb = [pixels[i], pixels[i + 1], pixels[i + 2]];
    const amount = Math.max(...color) - Math.min(...color);
    if (amount > most) {
      most = amount;
      best = color;
    }
  }
  return best && brighten(best, 255);
}

function brighten(color: Rgb, atLeast: number): Rgb {
  const boost = Math.max(1, atLeast / Math.max(...color, 1));
  return color.map((c) => Math.min(255, Math.round(c * boost))) as Rgb;
}

/** The most colorful pixel of RGBA data that is neither very dark nor very bright. */
export function pickAccent(pixels: ArrayLike<number>): Rgb | null {
  let best: Rgb | null = null;
  let bestScore = -1;
  for (let i = 0; i < pixels.length; i += 4) {
    const [r, g, b] = [pixels[i], pixels[i + 1], pixels[i + 2]];
    const max = Math.max(r, g, b);
    const saturation = max === 0 ? 0 : (max - Math.min(r, g, b)) / max;
    const luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255;
    const score = saturation * 2 + 1 - Math.abs(luma - 0.58);
    if (luma > 0.18 && luma < 0.92 && score > bestScore) {
      bestScore = score;
      best = [r, g, b];
    }
  }
  return best ? brighten(best, 140) : fromTheDark(pixels);
}

/** The background of the open menu entry, which has the accent in it twice. */
function surface(accent: Rgb, theme: Theme): Rgb {
  return mix(mix(UP[theme], accent, 0.08), accent, 0.2);
}

/** Mixes the color with white, or with dark on the light theme, until text in it is readable. */
export function readable(color: Rgb | null, theme: Theme): Rgb {
  const from = color ?? FALLBACK[theme];
  for (let step = 0; step < 20; step++) {
    const mixed = mix(from, TOWARDS[theme], (step * 5) / 100);
    if (contrast(mixed, surface(mixed, theme)) >= MIN_CONTRAST) return mixed;
  }
  return TOWARDS[theme];
}
