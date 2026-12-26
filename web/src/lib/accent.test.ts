import { describe, expect, it } from 'vitest';
import { pickAccent, readable, shrink, toHex, type Rgb } from './accent';
import vectors from './accent.vectors.json';
import covers from './cover.vectors.json';

const rgb = (hex: string) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16)) as Rgb;
const pixels = (...colors: string[]) => colors.flatMap((c) => [...rgb(c), 255]);

describe('accent', () => {
  it('is readable on both themes, as on Android', () => {
    for (const { accent, dark, light } of vectors) {
      expect(toHex(readable(rgb(accent), 'dark'))).toBe(dark);
      expect(toHex(readable(rgb(accent), 'light'))).toBe(light);
    }
  });

  it('has a color of its own without a cover', () => {
    expect(toHex(readable(null, 'dark'))).toBe('#4cc9f0');
    expect(toHex(readable(null, 'light'))).toBe('#015c8b');
  });

  it('takes the main color of a cover, as on Android', () => {
    for (const { colors, accent } of covers) {
      const picked = pickAccent(pixels(...colors));
      expect(picked && toHex(picked)).toBe(accent);
    }
  });

  it('takes the most colorful pixel', () => {
    expect(toHex(pickAccent(pixels('#808080', '#ff7a59', '#d8d0c8'))!)).toBe('#ff7a59');
  });

  it('averages a cover over 16x16 cells, as on Android', () => {
    const [width, height] = [50, 40];
    const cover = Array.from({ length: width * height }, (_, i) => {
      const [x, y] = [i % width, Math.floor(i / width)];
      return [(x * 5) % 256, (y * 6) % 256, (x * y) % 256, 255];
    }).flat();
    const cells = shrink(cover, width, height);
    expect(cells).toHaveLength(16 * 16 * 4);
    expect([0, 100, 255].map((i) => toHex(cells.slice(i * 4, i * 4 + 3) as Rgb))).toEqual(['#050301', '#415dca', '#eee478']);
    expect(toHex(pickAccent(cells)!)).toBe('#ee128f');
  });

  it('brightens dark covers and ignores black and white', () => {
    expect(Math.max(...pickAccent(pixels('#000000', '#ffffff', '#3c3c5a'))!)).toBe(140);
    expect(pickAccent(pixels('#000000', '#ffffff', '#0c0409'))).toBeNull();
  });
});
