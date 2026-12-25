import { ApiError, api } from './api';

export type PlayEvent = Parameters<typeof api.recordPlays>[0][number] & { id: string };

const MAX_STORED = 1000;
const BATCH = 200;

// crypto.randomUUID is missing on plain HTTP, which is common on a home network.
export function newEventId(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

/** Play events of one user, kept in localStorage until the server has them. */
export class PlayOutbox {
  private readonly key: string;
  /** What did not fit into localStorage. */
  private memory: PlayEvent[] | null = null;
  private sending = false;
  private closed = false;

  constructor(userId: string) {
    this.key = `onritsu.plays.${userId}`;
  }

  pending(): PlayEvent[] {
    if (this.memory) return this.memory;
    try {
      const parsed = JSON.parse(localStorage.getItem(this.key) ?? '[]') as unknown;
      if (Array.isArray(parsed)) return parsed as PlayEvent[];
    } catch {
      // ignore storage errors
    }
    return [];
  }

  add(event: PlayEvent) {
    this.store([...this.pending(), event].slice(-MAX_STORED));
  }

  close() {
    this.closed = true;
  }

  /** Sends what is stored. The server ignores ids it already has, so a repeat is harmless. */
  async send(): Promise<void> {
    if (this.sending) return;
    this.sending = true;
    try {
      for (;;) {
        const batch = this.pending().slice(0, BATCH);
        if (batch.length === 0 || this.closed) return;
        try {
          await api.recordPlays(batch);
        } catch (err) {
          const rejected = err instanceof ApiError && (err.status === 400 || err.status === 422);
          if (!rejected) return;
        }
        const done = new Set(batch.map((e) => e.id));
        this.store(this.pending().filter((e) => !done.has(e.id)));
      }
    } finally {
      this.sending = false;
    }
  }

  private store(events: PlayEvent[]) {
    this.memory = null;
    try {
      if (events.length === 0) localStorage.removeItem(this.key);
      else localStorage.setItem(this.key, JSON.stringify(events));
    } catch {
      this.memory = events;
    }
  }
}
