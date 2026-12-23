export type Rgb = [number, number, number];
export type Theme = 'dark' | 'light';

/** Without a cover. */
const FALLBACK: Record<Theme, Rgb> = { dark: [76, 201, 240], light: [2, 132, 199] };
/** The brightest surface an accent text can lie on. */
const SURFACE: Record<Theme, Rgb> = { dark: [28, 34, 48], light: [237, 241, 247] };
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
  if (!best) return null;
  const boost = Math.max(1, 140 / Math.max(...best, 1));
  return best.map((c) => Math.min(255, Math.round(c * boost))) as Rgb;
}

/** Mixes the color with white, or with dark on the light theme, until text in it is readable. */
export function readable(color: Rgb | null, theme: Theme): Rgb {
  const from = color ?? FALLBACK[theme];
  for (let step = 0; step < 20; step++) {
    const mixed = mix(from, TOWARDS[theme], (step * 5) / 100);
    if (contrast(mixed, SURFACE[theme]) >= MIN_CONTRAST) return mixed;
  }
  return TOWARDS[theme];
}
