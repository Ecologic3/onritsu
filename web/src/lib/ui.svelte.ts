import { ApiError, type Track } from './api';
import type icons from './icons.json';

export type IconName = keyof typeof icons;

export interface MenuItem {
  label: string;
  icon?: IconName;
  active?: boolean;
  disabled?: boolean;
  danger?: boolean;
  /** Stays open after a tap, for things that are tapped several times. */
  stays?: boolean;
  run: () => void;
}

/** null draws a line. */
export type MenuEntry = MenuItem | null | false;

interface OpenMenu {
  at: DOMRect;
  title: string;
  entries: () => MenuEntry[];
}

interface Question {
  title: string;
  confirm: string;
  danger: boolean;
  /** Text to edit, or null for a plain yes or no. */
  value: string | null;
  answer: (value: string | null) => void;
}

const MESSAGE_MS = 4000;
const ERROR_MS = 8000;
/** An error stays at least this long when another message follows. */
const ERROR_MIN_MS = 2500;

interface Message {
  text: string;
  error: boolean;
}

class Ui {
  menu = $state.raw<OpenMenu | null>(null);
  question = $state.raw<Question | null>(null);
  /** Songs to add to a playlist. */
  picking = $state.raw<Track[] | null>(null);
  editing = $state.raw<Track | null>(null);
  message = $state.raw<Message | null>(null);
  private messageTimer: number | null = null;
  /** Messages that wait for an error that was just shown. */
  private waiting: Message[] = [];
  private held = false;

  openMenu(at: Element | DOMRect, title: string, entries: () => MenuEntry[]) {
    this.menu = { at: at instanceof Element ? at.getBoundingClientRect() : at, title, entries };
  }

  closeMenu() {
    this.menu = null;
  }

  confirm(title: string, confirm: string): Promise<boolean> {
    return this.ask({ title, confirm, danger: true, value: null }).then((v) => v !== null);
  }

  /** The trimmed text, or null when cancelled. */
  prompt(title: string, confirm: string, value = ''): Promise<string | null> {
    return this.ask({ title, confirm, danger: false, value });
  }

  private ask(question: Omit<Question, 'answer'>): Promise<string | null> {
    this.question?.answer(null);
    return new Promise((resolve) => {
      this.question = {
        ...question,
        answer: (value) => {
          this.question = null;
          resolve(value);
        },
      };
    });
  }

  say(text: string) {
    this.show(text, false);
  }

  /** Says what failed, and why if there is a reason: "Playlist not renamed: Server unreachable" */
  fail(err: unknown, what: string) {
    // Signing out has its own screen.
    if (err instanceof ApiError && err.code === 'unauthorized') return;
    this.show(err instanceof Error ? `${what}: ${err.message}` : what, true);
  }

  private show(text: string, error: boolean) {
    this.waiting.push({ text, error });
    if (!this.held) this.showNext();
  }

  /** A message takes the place of the last one, but not of an error that was just shown. */
  private showNext() {
    this.stopTimer();
    const next = this.waiting.shift() ?? null;
    this.message = next;
    if (!next) return;
    this.held = next.error;
    if (this.held) this.messageTimer = window.setTimeout(() => this.release(), ERROR_MIN_MS);
    else if (this.waiting.length > 0) this.showNext();
    else this.messageTimer = window.setTimeout(() => this.closeMessage(), MESSAGE_MS);
  }

  private release() {
    this.held = false;
    if (this.waiting.length > 0) this.showNext();
    else this.messageTimer = window.setTimeout(() => this.closeMessage(), ERROR_MS - ERROR_MIN_MS);
  }

  private stopTimer() {
    if (this.messageTimer !== null) window.clearTimeout(this.messageTimer);
    this.messageTimer = null;
  }

  closeMessage() {
    this.held = false;
    this.showNext();
  }

  clearMessages() {
    this.waiting = [];
    this.closeMessage();
  }

  closeAll() {
    this.closeMenu();
    this.question?.answer(null);
    this.picking = null;
    this.editing = null;
  }
}

export const ui = new Ui();
