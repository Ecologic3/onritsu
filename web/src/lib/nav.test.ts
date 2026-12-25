import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Track } from './api';
import { dialog } from './dialog';
import { nav } from './nav.svelte';
import { page } from './page.svelte';
import { player } from './player.svelte';

class FakeElement {
  tabIndex = 0;
  contains = () => false;
  querySelector = () => null;
  focus() {}
}

/** Goes back and forward late, like a browser. */
const history = {
  entries: [] as Array<{ state: unknown; url: string }>,
  at: 0,
  get state() {
    return this.entries[this.at].state;
  },
  pushState(state: unknown, _: string, url: string) {
    this.entries.splice(this.at + 1, Infinity, { state, url });
    this.at += 1;
  },
  replaceState(state: unknown, _: string, url?: string) {
    this.entries[this.at] = { state, url: url ?? this.entries[this.at].url };
  },
  go(delta: number) {
    setTimeout(() => {
      if (!this.entries[this.at + delta]) return;
      this.at += delta;
      onPopState({ state: this.state });
    }, 0);
  },
  back() {
    this.go(-1);
  },
  forward() {
    this.go(1);
  },
};

let onPopState: (e: { state: unknown }) => void;
const settle = () => new Promise((resolve) => setTimeout(resolve, 20));
const open = async (hash: string) => {
  nav.go({ tab: 'playlists', playlist: hash });
  await settle();
};
const back = async () => {
  history.back();
  await settle();
};

/** Opens a dialog. Returns what closes it without Back. */
function openDialog(): () => void {
  let close = () => {};
  close = dialog(() => close())(new FakeElement() as unknown as HTMLElement);
  return close;
}

beforeEach(async () => {
  history.entries = [{ state: null, url: '' }];
  history.at = 0;
  vi.stubGlobal('HTMLElement', FakeElement);
  vi.stubGlobal('document', { activeElement: null, addEventListener() {}, removeEventListener() {} });
  vi.stubGlobal('fetch', async () => new Response(JSON.stringify({ tracks: [], playlists: [] })));
  vi.stubGlobal('window', {
    history,
    location: {
      get hash() {
        return history.entries[history.at].url;
      },
    },
    matchMedia: () => ({ matches: true, addEventListener() {}, removeEventListener() {} }),
    addEventListener: (_: string, run: typeof onPopState) => { onPopState = run; },
    removeEventListener() {},
  });
  nav.start();
});

afterEach(async () => {
  nav.stop();
  nav.reset();
  await settle();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('Back ends the selection first', async () => {
  await open('a');
  await open('b');
  nav.select();
  await back();
  expect([page.selected, page.route.playlist]).toEqual([null, 'b']);
  await back();
  expect(page.route.playlist).toBe('a');
});

it('Back leaves the page at once when the selection has ended already', async () => {
  await open('a');
  await open('b');
  nav.select();
  page.selected = null;
  await back();
  expect(page.route.playlist).toBe('a');
});

it('Back closes a dialog over the selection, then ends the selection', async () => {
  await open('a');
  await open('b');
  nav.select();
  openDialog();
  await back();
  expect([nav.covered, page.selected, page.route.playlist]).toEqual([false, new Set(), 'b']);
  await back();
  expect([page.selected, page.route.playlist]).toEqual([null, 'b']);
  await back();
  expect(page.route.playlist).toBe('a');
});

it('the selection survives a filter and Now playing', async () => {
  vi.spyOn(player, 'currentTrack', 'get').mockReturnValue({ id: 't' } as Track);
  await open('a');
  await open('b');
  nav.select();
  nav.filter('x');
  nav.filter('xy');
  await settle();
  expect([page.selected, page.route.query, history.entries[history.at].url]).toEqual([new Set(), 'xy', '#/playlists/b?q=xy']);

  nav.open('now');
  const closeNow = openDialog();
  openDialog()();
  nav.close();
  closeNow();
  await settle();
  expect([nav.overlay, page.selected]).toEqual([null, new Set()]);
  nav.open('now');
  await back();
  expect([nav.overlay, page.selected]).toEqual([null, new Set()]);
  await back();
  expect([page.selected, page.route.playlist, page.route.query]).toEqual([null, 'b', 'xy']);
  await back();
  expect(page.route.playlist).toBe('a');
});

it('moving songs shows the own order without a filter, and Back ends it first', async () => {
  await open('a');
  await open('b');
  page.setSort('title');
  nav.filter('x');
  nav.reorder();
  await settle();
  expect([page.reordering, page.sort, page.route.query]).toEqual([true, null, undefined]);
  await back();
  expect([page.reordering, page.route.playlist]).toEqual([false, 'b']);
  await back();
  expect(page.route.playlist).toBe('a');
});

it('moving songs ends with a filter, another order or the selection', async () => {
  await open('b');
  const ways = [() => nav.filter('x'), () => page.setSort('album'), () => nav.select()];
  for (const end of ways) {
    nav.reorder();
    await settle();
    end();
    await settle();
    expect(page.reordering).toBe(false);
  }
  expect(page.selected).toEqual(new Set());
});

it('opening a page ends the selection and Back returns to the one before', async () => {
  await open('a');
  nav.select();
  await open('a');
  expect(page.selected).toBeNull();
  nav.select();
  await open('b');
  expect(page.selected).toBeNull();
  await back();
  expect([page.selected, page.route.playlist]).toEqual([null, 'a']);
});

it('the arrow of a page opened by its address leads to its parent', async () => {
  nav.select();
  nav.back({ tab: 'artists' });
  await settle();
  expect([page.selected, page.route.tab]).toEqual([null, 'artists']);
});

it('a deleted playlist leads to where the user came from, and is skipped later', async () => {
  await open('a');
  await open('gone1');
  await open('b');
  await open('gone1');
  // The menu that deletes it leaves its entry behind.
  openDialog()();
  nav.forget({ tab: 'playlists', playlist: 'gone1' });
  await settle();
  expect(page.route.playlist).toBe('b');
  await back();
  expect(page.route.playlist).toBe('a');
});

it('a deleted playlist without a page before leads to All songs', async () => {
  await open('gone2');
  history.entries = history.entries.slice(1);
  history.at = 0;
  history.replaceState({ id: 0 }, '');
  nav.stop();
  nav.start();
  nav.forget({ tab: 'playlists', playlist: 'gone2' });
  await settle();
  expect(page.route).toEqual({ tab: 'songs' });
  expect(history.entries.map((e) => e.url)).toEqual(['#/songs']);
});
