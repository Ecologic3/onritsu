import { afterEach, beforeEach, expect, it, vi } from 'vitest';

let light = false;
let onSystemChange: (() => void) | null = null;
let stored: Record<string, string>;
let root: { dataset: Record<string, string>; style: { setProperty(): void } };

function system(isLight: boolean) {
  light = isLight;
  onSystemChange?.();
}

async function open() {
  vi.resetModules();
  const { appearance } = await import('./appearance.svelte');
  appearance.start();
  return appearance;
}

beforeEach(() => {
  light = false;
  stored = {};
  root = { dataset: {}, style: { setProperty() {} } };
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => stored[key] ?? null,
    setItem: (key: string, value: string) => { stored[key] = value; },
  });
  vi.stubGlobal('document', { documentElement: root, querySelector: () => null });
  vi.stubGlobal('window', {
    matchMedia: () => ({
      matches: light,
      addEventListener: (_: string, run: () => void) => { onSystemChange = run; },
      removeEventListener: () => { onSystemChange = null; },
    }),
  });
});

afterEach(() => {
  vi.unstubAllGlobals();
});

it('follows the system until a theme is chosen', async () => {
  const appearance = await open();
  expect([appearance.choice, root.dataset.theme]).toEqual(['system', 'dark']);
  system(true);
  expect(root.dataset.theme).toBe('light');

  appearance.choose('dark');
  expect(root.dataset.theme).toBe('dark');
  system(false);
  system(true);
  expect(root.dataset.theme).toBe('dark');

  appearance.choose('system');
  expect(root.dataset.theme).toBe('light');
  appearance.stop();
  expect(onSystemChange).toBeNull();
});

it('keeps a chosen theme', async () => {
  (await open()).choose('light');
  root.dataset = {};
  expect((await open()).choice).toBe('light');
  expect(root.dataset.theme).toBe('light');
});
