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

class Ui {
  menu = $state.raw<OpenMenu | null>(null);
  question = $state.raw<Question | null>(null);
  /** Songs to add to a playlist. */
  picking = $state.raw<Track[] | null>(null);
  editing = $state.raw<Track | null>(null);
  message = $state.raw<{ text: string; error: boolean } | null>(null);
  private messageTimer: number | null = null;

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

  fail(err: unknown, fallback: string) {
    // Signing out has its own screen.
    if (err instanceof ApiError && err.code === 'unauthorized') return;
    this.show(err instanceof Error ? err.message : fallback, true);
  }

  private show(text: string, error: boolean) {
    if (this.messageTimer !== null) window.clearTimeout(this.messageTimer);
    this.message = { text, error };
    this.messageTimer = window.setTimeout(() => this.closeMessage(), error ? ERROR_MS : MESSAGE_MS);
  }

  closeMessage() {
    if (this.messageTimer !== null) window.clearTimeout(this.messageTimer);
    this.messageTimer = null;
    this.message = null;
  }

  closeAll() {
    this.closeMenu();
    this.question?.answer(null);
    this.picking = null;
    this.editing = null;
  }
}

export const ui = new Ui();
