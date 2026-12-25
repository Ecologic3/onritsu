import { tick } from 'svelte';
import { scrollParent } from './scroll';

/** Matches the transition of a lifted row in app.css. */
const LAND_MS = 150;
/** Near an edge the list scrolls, faster the closer the pointer is. */
const EDGE = 56;
const SPEED = 900;

interface List {
  count: () => number;
  key: (index: number) => string | number | undefined;
  move: (from: number, to: number) => void;
}

/** Moves the rows of a list by their handles. All rows have the same height. */
export class Reorder {
  /** Place of the lifted row. */
  from = $state<number | null>(null);
  /** Place it would get. */
  to = $state(0);
  /** Distance of the lifted row from the top of the list. */
  top = $state(0);
  /** The row was dropped and moves to its place. */
  landing = $state(false);

  private el: HTMLElement | null = null;
  private scroller: HTMLElement | null = null;
  private step = 0;
  private key: string | number | undefined;
  private pointer: { id: number; y: number; offset: number } | null = null;
  private frame = 0;
  private lastFrame = 0;
  private timer = 0;

  constructor(private readonly list: List) {}

  /** For the element around the rows. */
  attach = (el: HTMLElement) => {
    this.el = el;
    this.scroller = scrollParent(el);
    const handleMove = (e: PointerEvent) => {
      if (this.pointer?.id === e.pointerId) this.pointer.y = e.clientY;
    };
    const handleUp = (e: PointerEvent) => {
      if (this.pointer?.id !== e.pointerId) return;
      this.pointer.y = e.clientY;
      this.drop();
    };
    const handleLost = (e: PointerEvent) => {
      if (this.pointer?.id === e.pointerId) this.cancel();
    };
    // Before the page gets the key, where it would end the mode.
    const handleKeydown = (e: KeyboardEvent) => {
      if (!this.pointer || e.key !== 'Escape') return;
      e.preventDefault();
      e.stopPropagation();
      this.cancel();
    };
    el.addEventListener('pointermove', handleMove);
    el.addEventListener('pointerup', handleUp);
    el.addEventListener('pointercancel', handleLost);
    el.addEventListener('lostpointercapture', handleLost);
    window.addEventListener('keydown', handleKeydown, true);
    return () => {
      el.removeEventListener('pointermove', handleMove);
      el.removeEventListener('pointerup', handleUp);
      el.removeEventListener('pointercancel', handleLost);
      el.removeEventListener('lostpointercapture', handleLost);
      window.removeEventListener('keydown', handleKeydown, true);
      this.pointer = null;
      this.rest();
      this.el = null;
    };
  };

  /** How far the row makes room for the lifted one. */
  shift(index: number): number {
    const { from, to } = this;
    if (from === null || this.landing) return 0;
    if (index > from && index <= to) return -this.step;
    if (index < from && index >= to) return this.step;
    return 0;
  }

  grab(e: PointerEvent, index: number) {
    if (e.button !== 0 || this.pointer || !this.el) return;
    e.preventDefault();
    this.rest();
    const row = (e.currentTarget as Element).closest('[role="listitem"]')!.getBoundingClientRect();
    this.step = row.height;
    this.key = this.list.key(index);
    this.pointer = { id: e.pointerId, y: e.clientY, offset: e.clientY - row.top };
    this.from = index;
    // The rows may leave the page while the list scrolls, their list does not.
    this.el.setPointerCapture(e.pointerId);
    this.place();
    this.lastFrame = performance.now();
    this.frame = requestAnimationFrame(this.follow);
  }

  /** The arrow keys move the row of a focused handle. */
  async handleKey(e: KeyboardEvent, index: number) {
    const delta = { ArrowUp: -1, ArrowDown: 1 }[e.key];
    if (!delta || this.pointer) return;
    e.preventDefault();
    const to = index + delta;
    if (to < 0 || to >= this.list.count()) return;
    const handle = e.currentTarget as HTMLElement;
    this.rest();
    this.list.move(index, to);
    await tick();
    handle.focus();
    handle.closest('[role="listitem"]')?.scrollIntoView({ block: 'nearest' });
  }

  private place() {
    if (!this.pointer || !this.el) return;
    const top = this.pointer.y - this.pointer.offset - this.el.getBoundingClientRect().top;
    this.top = Math.max(0, Math.min(top, (this.list.count() - 1) * this.step));
    this.to = Math.round(this.top / this.step);
  }

  private follow = (now: number) => {
    if (!this.pointer || !this.el) return;
    // The list has changed under the row.
    if (this.list.key(this.from!) !== this.key) {
      this.cancel();
      return;
    }
    const seconds = Math.min(now - this.lastFrame, 50) / 1000;
    this.lastFrame = now;
    if (this.scroller) {
      const view = this.scroller.getBoundingClientRect();
      const rows = this.el.getBoundingClientRect();
      const above = view.top + EDGE - this.pointer.y;
      const below = this.pointer.y - (view.bottom - EDGE);
      if (above > 0 && rows.top < view.top) {
        this.scroller.scrollTop -= Math.min(above / EDGE, 2) * SPEED * seconds;
      } else if (below > 0 && rows.bottom > view.bottom) {
        this.scroller.scrollTop += Math.min(below / EDGE, 2) * SPEED * seconds;
      }
    }
    this.place();
    this.frame = requestAnimationFrame(this.follow);
  };

  private drop() {
    this.place();
    const { from, to } = this;
    if (from === null || this.list.key(from) !== this.key) {
      this.cancel();
      return;
    }
    this.land(to);
    if (from !== to) this.list.move(from, to);
  }

  /** Puts the row back. */
  cancel() {
    if (this.from !== null) this.land(this.from);
  }

  private land(index: number) {
    this.pointer = null;
    cancelAnimationFrame(this.frame);
    this.from = index;
    this.to = index;
    this.top = index * this.step;
    this.landing = true;
    this.timer = window.setTimeout(() => this.rest(), LAND_MS);
  }

  private rest() {
    cancelAnimationFrame(this.frame);
    window.clearTimeout(this.timer);
    this.from = null;
    this.landing = false;
  }
}
