import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ApiError } from './api';
import { ui } from './ui.svelte';

beforeEach(() => {
  vi.useFakeTimers();
  vi.stubGlobal('window', globalThis);
});

afterEach(() => {
  ui.clearMessages();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

it('says what failed and why', () => {
  ui.fail(new ApiError(0, 'network_error'), 'Playlist not renamed');
  expect(ui.message).toEqual({ text: 'Playlist not renamed: Server unreachable', error: true });
  ui.clearMessages();
  ui.fail(null, 'Copying failed');
  expect(ui.message?.text).toBe('Copying failed');
  ui.clearMessages();
  ui.fail(new ApiError(401, 'unauthorized'), 'Playlist not renamed');
  expect(ui.message).toBeNull();
});

it('replaces a message at once, but an error only after 2.5 seconds', () => {
  ui.say('one');
  ui.say('two');
  expect(ui.message?.text).toBe('two');
  ui.fail(null, 'first error');
  ui.fail(null, 'second error');
  ui.say('three');
  ui.say('four');
  expect(ui.message?.text).toBe('first error');
  vi.advanceTimersByTime(2499);
  expect(ui.message?.text).toBe('first error');
  vi.advanceTimersByTime(1);
  expect(ui.message?.text).toBe('second error');
  vi.advanceTimersByTime(2500);
  expect(ui.message?.text).toBe('four');
  vi.advanceTimersByTime(4000);
  expect(ui.message).toBeNull();
});

it('shows an error for 8 seconds, or until it is closed', () => {
  ui.fail(null, 'error');
  vi.advanceTimersByTime(7999);
  expect(ui.message?.text).toBe('error');
  ui.say('later');
  expect(ui.message?.text).toBe('later');
  ui.fail(null, 'error');
  vi.advanceTimersByTime(8000);
  expect(ui.message).toBeNull();

  ui.fail(null, 'error');
  ui.say('next');
  ui.closeMessage();
  expect(ui.message?.text).toBe('next');
});
