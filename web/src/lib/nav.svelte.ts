import { tick } from 'svelte';
import { closeTopModal, openModals, setModalHandler } from './dialog';
import { library } from './library.svelte';
import { page } from './page.svelte';
import { player } from './player.svelte';
import { formatRoute, pageOf, parseRoute, type Route } from './route';
import type { SongRow } from './songs';
import { ui } from './ui.svelte';

/** What lies over the page. It has a history entry of its own, so Back closes it. */
type Overlay = 'menu' | 'now';

interface EntryState {
  id?: number;
  overlay?: Overlay;
  /** Extra entry, so that Back closes a menu or dialog or ends the selection instead of leaving the page. */
  guard?: boolean;
}

const NARROW = '(max-width: 860px)';

class Nav {
  overlay = $state<Overlay | null>(null);
  /** Counts the visits, so that opening the same page again starts it anew. */
  visits = $state(0);
  /** The scrolling part of the page. */
  scroller: HTMLElement | null = null;

  // Scroll positions by history entry. Content loads late, so the browser cannot restore them.
  private entry = 0;
  private guarded = false;
  /** Going back from a guard that is not needed any more, to filter the page below it. */
  private dropping = false;
  private scrollPositions = new Map<number, number>();
  /** Deleted pages, which Back and Forward skip. */
  private gone = new Set<string>();

  /** A menu or dialog lies on top and takes the keys. */
  get covered(): boolean {
    return openModals() > (this.overlay ? 1 : 0);
  }

  private get inMode(): boolean {
    return page.inMode && !this.overlay;
  }

  start() {
    window.history.scrollRestoration = 'manual';
    this.entry = (window.history.state as EntryState | null)?.id ?? 0;
    const route = parseRoute(window.location.hash);
    this.replace(route);
    page.route = route;
    window.addEventListener('popstate', this.handlePopState);
    window.matchMedia(NARROW).addEventListener('change', this.handleResize);
    setModalHandler({ opened: () => this.guard(), closed: () => this.focusPage() });
  }

  stop() {
    window.removeEventListener('popstate', this.handlePopState);
    window.matchMedia(NARROW).removeEventListener('change', this.handleResize);
    setModalHandler(null);
  }

  /** Back to the start after signing out. */
  reset() {
    this.overlay = null;
    page.close();
    this.replace(page.route);
  }

  private replace(route: Route) {
    this.guarded = false;
    window.history.replaceState({ id: this.entry }, '', formatRoute(route));
  }

  private saveScroll(entry: number) {
    if (this.scroller) this.scrollPositions.set(entry, this.scroller.scrollTop);
  }

  private push(state: EntryState, url: string) {
    this.saveScroll(this.entry);
    this.entry += 1;
    this.guarded = state.guard ?? false;
    window.history.pushState({ ...state, id: this.entry }, '', url);
  }

  private guard() {
    if (this.guarded || !(this.covered || this.inMode)) return;
    this.push({ guard: true, overlay: this.overlay ?? undefined }, window.location.hash);
  }

  /** Starts to select songs. */
  select() {
    page.reordering = false;
    page.selected = new Set();
    this.guard();
  }

  /** Starts to move songs, in the order the list has of its own. A given row stays in view. */
  reorder(key?: SongRow['key']) {
    const wasOther = page.sort !== null || Boolean(page.route.query);
    page.selected = null;
    page.setSort(null);
    if (page.route.query) this.filter('');
    page.reordering = true;
    this.guard();
    if (key !== undefined && wasOther) void this.showRow(key);
  }

  private async showRow(key: SongRow['key']) {
    await tick();
    const height = this.scroller?.querySelector('[role="listitem"]')?.getBoundingClientRect().height;
    if (!this.scroller || !height) return;
    const index = page.rows.findIndex((row) => row.key === key);
    this.scroller.scrollTop = (index + 0.5) * height - this.scroller.clientHeight / 2;
  }

  get narrow(): boolean {
    return window.matchMedia(NARROW).matches;
  }

  /** Wide screens have no drawer. */
  private handleResize = () => {
    if (!this.narrow && this.overlay === 'menu') this.close();
  };

  /** Without another focus the keys scroll the page. */
  focusPage() {
    void tick().then(() => {
      if (document.activeElement === document.body) this.scroller?.focus({ preventScroll: true });
    });
  }

  go(route: Route, replace = false) {
    const url = formatRoute(route);
    if (this.guarded && !this.overlay) this.saveScroll(this.entry - 1);
    if (this.overlay || this.guarded || replace) this.replace(route);
    else if (url !== formatRoute(page.route)) this.push({}, url);
    this.overlay = null;
    page.endModes();
    ui.closeAll();
    this.visits += 1;
    void page.open(route, true);
    library.refresh();
    if (this.scroller) this.scroller.scrollTop = 0;
    this.focusPage();
  }

  /** Back to where the user came from. A page opened by its address has only its parent. */
  back(parent: Route) {
    page.endModes();
    if (this.entry > (this.guarded ? 1 : 0)) window.history.back();
    else this.go(parent, true);
  }

  /** Leaves a page that was deleted. */
  forget(route: Route) {
    const id = pageOf(route);
    this.gone.add(id);
    if (page.id === id) this.back({ tab: 'songs' });
  }

  filter(query: string) {
    page.reordering = false;
    const route = { ...page.route, query: query || undefined };
    page.route = route;
    if (this.guarded && !this.dropping) {
      this.dropping = true;
      window.history.back();
    } else if (!this.dropping) {
      this.replace(route);
    }
    if (this.scroller) this.scroller.scrollTop = 0;
  }

  open(overlay: Overlay) {
    if (this.overlay === overlay) return;
    if (this.guarded && !this.overlay) this.saveScroll(this.entry - 1);
    // The guard of a selection stays below for later.
    if (this.overlay || (this.guarded && !page.inMode)) {
      this.guarded = false;
      window.history.replaceState({ id: this.entry, overlay }, '');
    } else {
      this.push({ overlay }, window.location.hash);
    }
    this.overlay = overlay;
  }

  close() {
    if (!this.overlay) return;
    this.overlay = null;
    window.history.back();
  }

  /** The address was changed by hand, which adds an entry without a state. */
  private openTyped() {
    this.saveScroll(this.entry);
    this.entry += 1;
    this.overlay = null;
    ui.closeAll();
    const route = parseRoute(window.location.hash);
    this.replace(route);
    void page.open(route);
    if (this.scroller) this.scroller.scrollTop = 0;
  }

  private handlePopState = async (e: PopStateEvent) => {
    if (!e.state) {
      this.openTyped();
      return;
    }
    const state = e.state as EntryState;
    const target = state.id ?? 0;
    if (this.dropping) {
      this.dropping = false;
      this.entry = target;
      this.replace(page.route);
      this.guard();
      return;
    }
    const back = target < this.entry;
    const wasGuarded = this.guarded;
    if (!wasGuarded) this.saveScroll(this.entry);
    this.entry = target;
    this.guarded = state.guard ?? false;

    if (back && wasGuarded && this.covered) {
      const others = openModals() - 1 > (this.overlay ? 1 : 0);
      closeTopModal();
      // Another dialog or the selection is open below and needs the guard again.
      if (others || this.inMode) window.history.forward();
      return;
    }
    if (back && wasGuarded && this.inMode && !state.overlay) {
      page.endModes();
      return;
    }
    // The guard is back below what is still open.
    if (!back && state.guard && (this.covered || this.inMode)) return;
    // Skips a guard that is not needed any more and an overlay that was left for another page.
    const unused = state.guard && !page.inMode;
    if (back && (wasGuarded || unused || (state.overlay && !this.overlay))) {
      this.guarded = false;
      window.history.back();
      return;
    }
    const route = parseRoute(window.location.hash);
    if (this.gone.has(pageOf(route))) {
      this.back({ tab: 'songs' });
      return;
    }
    this.overlay = state.overlay === 'now' && !player.currentTrack ? null : (state.overlay ?? null);
    ui.closeAll();
    await page.open(route);
    await tick();
    if (target === this.entry && this.scroller) {
      this.scroller.scrollTop = this.scrollPositions.get(target) ?? 0;
      this.focusPage();
    }
  };
}

export const nav = new Nav();
