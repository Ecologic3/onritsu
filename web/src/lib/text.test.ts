import { describe, expect, it } from 'vitest';
import { decodeText } from './text';

const bytes = (...parts: Array<string | number>) =>
  Uint8Array.from(parts.flatMap((p) => (typeof p === 'number' ? [p] : [...p].map((c) => c.charCodeAt(0)))));

describe('decodeText', () => {
  it('reads UTF-8 and UTF-16', () => {
    expect(decodeText(new TextEncoder().encode('Dvořák'))).toBe('Dvořák');
    expect(decodeText(Uint8Array.of(0xff, 0xfe, 0x59, 0x01))).toBe('ř');
  });

  it('tells the Windows code pages apart', () => {
    // Dvořák - Měsíčku, windows-1250
    expect(decodeText(bytes('Dvo', 0xf8, 0xe1, 'k - ', 0x8e, 'lut', 0xfd))).toBe('Dvořák - Žlutý');
    // Où est l'été, très près, windows-1252
    expect(decodeText(bytes('O', 0xf9, ' est l', "'", 0xe9, 't', 0xe9, ', tr', 0xe8, 's pr', 0xe8, 's'))).toBe(
      "Où est l'été, très près",
    );
  });
});
