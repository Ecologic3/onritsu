import { tick } from 'svelte';
import { closeTopModal, openModals, setModalHandler } from './dialog';
import { library } from './library.svelte';
import { page } from './page.svelte';
import { player } from './player.svelte';
import { formatRoute, parseRoute, type Route } from './route';
import { ui } from './ui.svelte';

/** What lies over the page. It has a history entry of its own, so Back closes it. */
type Overlay = 'menu' | 'now';

interface EntryState {
  id?: number;
  overlay?: Overlay;
  /** Extra entry, so that Back closes a menu or dialog instead of leaving the page. */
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
    if (this.guarded || !this.covered) return;
    this.push({ guard: true, overlay: this.overlay ?? undefined }, window.location.hash);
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
    ui.closeAll();
    this.visits += 1;
    void page.open(route, true);
    library.refresh();
    if (this.scroller) this.scroller.scrollTop = 0;
    this.focusPage();
  }

  /** Back to where the user came from. A page opened by its address has only its parent. */
  back(parent: Route) {
    if (this.entry > 0) window.history.back();
    else this.go(parent, true);
  }

  filter(query: string) {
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
    if (this.overlay || this.guarded) {
      if (!this.overlay) this.saveScroll(this.entry - 1);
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
      // Another dialog is open below and needs the guard again.
      if (others) window.history.forward();
      return;
    }
    // The guard is back below the dialog that is still open.
    if (!back && state.guard && this.covered) return;
    // Skips a guard that is not needed any more and an overlay that was left for another page.
    if (back && (wasGuarded || state.guard || (state.overlay && !this.overlay))) {
      this.guarded = false;
      window.history.back();
      return;
    }
    this.overlay = state.overlay === 'now' && !player.currentTrack ? null : (state.overlay ?? null);
    ui.closeAll();
    await page.open(parseRoute(window.location.hash));
    await tick();
    if (target === this.entry && this.scroller) {
      this.scroller.scrollTop = this.scrollPositions.get(target) ?? 0;
      this.focusPage();
    }
  };
}

export const nav = new Nav();
