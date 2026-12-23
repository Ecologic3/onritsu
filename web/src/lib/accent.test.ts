import { describe, expect, it } from 'vitest';
import { pickAccent, readable, toHex, type Rgb } from './accent';
import vectors from './accent.vectors.json';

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
    expect(toHex(readable(null, 'light'))).toBe('#056ea7');
  });

  it('takes the most colorful pixel', () => {
    expect(toHex(pickAccent(pixels('#808080', '#ff7a59', '#d8d0c8'))!)).toBe('#ff7a59');
  });

  it('brightens dark covers and ignores black and white', () => {
    expect(Math.max(...pickAccent(pixels('#000000', '#ffffff', '#3c3c5a'))!)).toBe(140);
    expect(pickAccent(pixels('#000000', '#ffffff'))).toBeNull();
  });
});
