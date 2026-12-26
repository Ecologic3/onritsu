export type Rgb = [number, number, number];
export type Theme = 'dark' | 'light';

/** Without a cover. */
const FALLBACK: Record<Theme, Rgb> = { dark: [76, 201, 240], light: [2, 132, 199] };
/** The menu and the player bar before they are tinted. */
const UP: Record<Theme, Rgb> = { dark: [20, 24, 33], light: [255, 255, 255] };
const WHITE: Rgb = [255, 255, 255];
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

const amount = (color: Rgb) => Math.max(...color) - Math.min(...color);

/** The place of a color on the color wheel, in degrees. */
function hue(color: Rgb): number {
  const [r, g, b] = color;
  const max = Math.max(...color);
  const range = amount(color);
  if (range === 0) return 0;
  if (max === r) return 60 * (((g - b) / range + 6) % 6);
  return 60 * (max === g ? (b - r) / range + 2 : (r - g) / range + 4);
}

function isNear(color: Rgb, place: number, degrees: number): boolean {
  const distance = Math.abs(hue(color) - place);
  return amount(color) >= MIN_COLOR && Math.min(distance, 360 - distance) <= degrees;
}

/** The place on the color wheel with the most color of a cover, or null when it is black and white. */
function mainHue(colors: Rgb[]): number | null {
  const wheel = Array<number>(36).fill(0);
  for (const color of colors) {
    const share = amount(color) / 255;
    // A strong color counts more than a pale one on a larger area.
    if (amount(color) >= MIN_COLOR) wheel[Math.floor(hue(color) / 10) % 36] += share * Math.sqrt(Math.sqrt(share));
  }
  const around = wheel.map((_, i) => [1, 2, 3, 2, 1].reduce((sum, weight, k) => sum + weight * wheel[(i + k + 34) % 36], 0));
  const most = Math.max(...around);
  return most === 0 ? null : around.indexOf(most) * 10 + 5;
}

/** High for strong colors that are neither very dark nor very bright, which have -1. */
function strength(color: Rgb): number {
  const [r, g, b] = color;
  const max = Math.max(...color);
  const saturation = max === 0 ? 0 : amount(color) / max;
  const luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255;
  return luma > 0.18 && luma < 0.92 ? saturation * 2 + 1 - Math.abs(luma - 0.58) : -1;
}

/** The first of the colors with the highest value. */
function highest(colors: Rgb[], value: (color: Rgb) => number): Rgb {
  return colors.reduce((best, color) => (value(color) > value(best) ? color : best));
}

function brighten(color: Rgb, atLeast: number): Rgb {
  const boost = Math.max(1, atLeast / Math.max(...color, 1));
  return color.map((c) => Math.min(255, Math.round(c * boost))) as Rgb;
}

/** The strongest shade of the main color of RGBA data. Null when all of it is black or white. */
export function pickAccent(pixels: ArrayLike<number>): Rgb | null {
  const colors: Rgb[] = [];
  for (let i = 0; i < pixels.length; i += 4) colors.push([pixels[i], pixels[i + 1], pixels[i + 2]]);
  const main = mainHue(colors);
  if (main === null) {
    const gray = highest(colors, strength);
    return strength(gray) < 0 ? null : brighten(gray, 140);
  }
  let shades = colors.filter((color) => isNear(color, main, 12));
  if (shades.length === 0) shades = colors.filter((color) => isNear(color, main, 25));
  const best = highest(shades, strength);
  // Thin lines on black: their average with the black around them is always dark.
  return strength(best) < 0 ? brighten(highest(shades, amount), 255) : brighten(best, 140);
}

/** The background of the open menu entry, which has the accent in it twice. */
function surface(accent: Rgb, theme: Theme): Rgb {
  return mix(mix(UP[theme], accent, 0.08), accent, 0.2);
}

/**
 * Makes the color brighter (light theme: darker) until text in it is readable. It keeps its strength,
 * and gets white only when it cannot be brighter without.
 */
export function readable(color: Rgb | null, theme: Theme): Rgb {
  const from = color ?? FALLBACK[theme];
  const full = 255 / Math.max(...from, 1);
  for (let step = 0; step < 40; step++) {
    const scale = theme === 'light' ? 1 - step / 40 : 1 + (full - 1) * (Math.min(step, 20) / 20);
    const scaled = from.map((c) => Math.min(255, Math.floor(c * scale + 0.5))) as Rgb;
    const shade = theme === 'light' ? scaled : mix(scaled, WHITE, Math.max(0, step - 20) / 20);
    if (contrast(shade, surface(shade, theme)) >= MIN_CONTRAST) return shade;
  }
  return theme === 'light' ? [0, 0, 0] : WHITE;
}
