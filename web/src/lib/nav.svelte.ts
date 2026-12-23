import { tick } from 'svelte';
import { closeTopModal, openModals, setModalHandler } from './dialog';
import { page } from './page.svelte';
import { player } from './player.svelte';
import { formatRoute, parseRoute, type Route } from './route';
import { ui } from './ui.svelte';

/** What lies over the page. It has a history entry of its own, so Back closes it. */
type Overlay = 'menu' | 'now';

interface EntryState {
  id?: number;
  overlay?: Overlay;
  /** Extra entry on phones, so that Back closes a menu or dialog instead of leaving the page. */
  guard?: boolean;
}

const NARROW = '(max-width: 860px)';

class Nav {
  overlay = $state<Overlay | null>(null);
  /** The scrolling part of the page. */
  scroller: HTMLElement | null = null;

  // Scroll positions by history entry. Content loads late, so the browser cannot restore them.
  private entry = 0;
  private guarded = false;
  private scrollPositions = new Map<number, number>();

  /** A menu or dialog lies on top and takes the keys. */
  get covered(): boolean {
    return openModals() > (this.overlay ? 1 : 0);
  }

  start() {
    window.history.scrollRestoration = 'manual';
    this.entry = (window.history.state as EntryState | null)?.id ?? 0;
    const route = parseRoute(window.location.hash);
    this.replace(route);
    page.route = route;
    window.addEventListener('popstate', this.handlePopState);
    setModalHandler(() => this.guard());
  }

  stop() {
    window.removeEventListener('popstate', this.handlePopState);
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
    if (this.guarded || !this.covered || !this.narrow) return;
    this.push({ guard: true, overlay: this.overlay ?? undefined }, window.location.hash);
  }

  get narrow(): boolean {
    return window.matchMedia(NARROW).matches;
  }

  go(route: Route, replace = false) {
    const url = formatRoute(route);
    if (this.guarded && !this.overlay) this.saveScroll(this.entry - 1);
    if (this.overlay || this.guarded || replace) this.replace(route);
    else if (url !== formatRoute(page.route)) this.push({}, url);
    this.overlay = null;
    ui.closeAll();
    void page.open(route);
    if (this.scroller) this.scroller.scrollTop = 0;
  }

  /** Back to where the user came from. A page opened by its address has only its parent. */
  back(parent: Route) {
    if (this.entry > 0) window.history.back();
    else this.go(parent, true);
  }

  filter(query: string) {
    const route = { ...page.route, query: query || undefined };
    this.replace(route);
    page.route = route;
    if (this.scroller) this.scroller.scrollTop = 0;
  }

  open(overlay: Overlay) {
    if (this.overlay === overlay) return;
    if (this.overlay || this.guarded) {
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

  private handlePopState = async (e: PopStateEvent) => {
    const state = (e.state as EntryState | null) ?? {};
    const target = state.id ?? 0;
    const back = target < this.entry;
    const wasGuarded = this.guarded;
    if (!wasGuarded) this.saveScroll(this.entry);
    this.entry = target;
    this.guarded = state.guard ?? false;

    if (back && wasGuarded && this.covered) {
      const others = openModals() - 1 > (this.overlay ? 1 : 0);
      closeTopModal();
      // Another dialog is open below and needs the guard again.
      if (others) window.history.forward();
      return;
    }
    // Skips a guard that is not needed any more and an overlay that was left for another page.
    if (back && (wasGuarded || (state.overlay && !this.overlay))) {
      window.history.back();
      return;
    }
    this.overlay = state.overlay === 'now' && !player.currentTrack ? null : (state.overlay ?? null);
    ui.closeAll();
    await page.open(parseRoute(window.location.hash));
    await tick();
    if (target === this.entry && this.scroller) {
      this.scroller.scrollTop = this.scrollPositions.get(target) ?? 0;
    }
  };
}

export const nav = new Nav();
