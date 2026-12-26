import { api, ApiError, errorLabel, uploadFailures, type UploadResponse } from './api';
import { library } from './library.svelte';
import { countOf } from './songs';
import { ui } from './ui.svelte';

/** The server takes no bigger request, and a request is a little more than its file. */
const MAX_BYTES = 256 * 1024 * 1024 - 4096;
const PARALLEL = 2;

export interface UploadRow {
  name: string;
  state: string;
  failed?: boolean;
}

function outcome(res: UploadResponse): Omit<UploadRow, 'name'> {
  if (res.uploaded.length > 0) return { state: 'Added' };
  if (res.duplicates?.length) return { state: 'Already in library' };
  return { state: errorLabel(uploadFailures(res)[0]?.error ?? 'failed'), failed: true };
}

function refusal(err: unknown): Omit<UploadRow, 'name'> {
  const reason = err instanceof ApiError && err.failedDetails[0]?.error;
  if (reason) return { state: errorLabel(reason), failed: true };
  return { state: err instanceof Error ? err.message : 'Failed', failed: true };
}

/** Sends songs from this device to the server, also while another page is open. */
class Uploader {
  /** The files of the running or last upload. */
  rows = $state.raw<UploadRow[]>([]);
  /** How much was sent, or null while nothing is. */
  percent = $state<number | null>(null);

  /** Forgets everything of the last user. */
  reset() {
    this.rows = [];
    this.percent = null;
  }

  private set(at: number, change: Partial<UploadRow>) {
    this.rows = this.rows.map((row, i) => (i === at ? { ...row, ...change } : row));
  }

  /** Every file is a request of its own, so that one cannot stop the others. */
  async send(libraryId: string, files: File[], subfolder: string) {
    if (this.percent !== null || files.length === 0) return;
    const { user } = library;
    const isOver = () => user !== library.user;
    this.percent = 0;
    this.rows = files.map(({ name, size }) =>
      size > MAX_BYTES ? { name, state: errorLabel('too_large'), failed: true } : { name, state: 'Waiting' },
    );
    const waiting = [...files.entries()].filter(([i]) => !this.rows[i].failed);
    const total = waiting.reduce((sum, [, file]) => sum + file.size, 0);
    const sent = files.map(() => 0);
    const work = async () => {
      for (let next = waiting.shift(); next && !isOver(); next = waiting.shift()) {
        const [i, file] = next;
        const progress = (fraction: number) => {
          if (isOver()) return;
          sent[i] = fraction * file.size;
          this.percent = Math.floor((sent.reduce((sum, n) => sum + n, 0) / (total || 1)) * 100);
          if (fraction === 1) this.set(i, { state: 'Processing' });
        };
        this.set(i, { state: 'Uploading' });
        const result = await api.upload(libraryId, file, subfolder, progress).then(outcome, refusal);
        if (isOver()) return;
        progress(1);
        this.set(i, result);
      }
    };
    await Promise.all(Array.from({ length: PARALLEL }, work));
    if (isOver()) return;
    this.percent = null;
    this.report();
  }

  private report() {
    const count = (state: string) => this.rows.filter((row) => row.state === state).length;
    const added = count('Added');
    const duplicates = count('Already in library');
    const failed = this.rows.filter((row) => row.failed).length;
    const parts = [`${countOf(added, 'song')} added`];
    if (duplicates > 0) parts.push(`${duplicates} already in library`);
    if (failed > 0) parts.push(`${failed} failed`);
    if (failed > 0) ui.fail(null, parts.join(', '));
    else ui.say(parts.join(', '));
    if (added > 0) library.loadLibraries().catch(() => {});
  }
}

export const uploader = new Uploader();
