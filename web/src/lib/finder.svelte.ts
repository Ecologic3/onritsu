import {
  ApiError,
  api,
  errorLabel,
  type ImporterItem,
  type ImporterJob,
  type ImporterSummary,
  type WantedSong,
} from './api';
import { library } from './library.svelte';
import { page } from './page.svelte';
import { player } from './player.svelte';
import { countOf } from './songs';
import { ui } from './ui.svelte';

interface Import {
  state: 'adding' | 'added' | 'failed';
  title: string;
  error?: string;
  jobId?: string;
  /** The song in the library, once it is added. */
  trackId?: string;
  /** The missing song it was added for. */
  wantedId?: string;
}

interface Item {
  key: string;
  title: string;
  artist?: string;
  album?: string;
  durationMs?: number;
  /** Address of the cover. */
  cover?: string;
  /** What the importer gets: one of its own results, or a link. */
  source: { id: string } | { url: string };
}

export type FoundSong = Item & (Import | { state: 'new' });

const POLL_MS = 2500;
const POLL_MAX_MS = 30_000;

export function isLink(text: string): boolean {
  return /^https?:\/\/\S+$/i.test(text.trim());
}

/** Finds new songs with an importer. Lives on while other pages are open. */
class Finder {
  importers = $state.raw<ImporterSummary[]>([]);
  /** Those that can read the export of their service. */
  readers = $state.raw<ImporterSummary[]>([]);
  importerId = $state('');
  libraryId = $state('');
  query = $state('');
  /** The missing song that the next added one is for. */
  wanted = $state.raw<WantedSong | null>(null);
  searching = $state(false);
  error = $state.raw<unknown>(null);
  /** What else the importer works on, or could not do. */
  others = $state.raw<ImporterJob[]>([]);
  /** null until something was searched. */
  private items = $state.raw<Item[] | null>(null);
  /** The songs that were added here, by the key of their item. */
  private imports = $state.raw<Record<string, Import>>({});

  songs = $derived(
    this.items?.map<FoundSong>((item) => ({ ...item, ...(this.imports[item.key] ?? { state: 'new' }) })) ?? null,
  );
  choices = $derived(this.importers.filter((imp) => imp.enabled));
  importer = $derived(this.choices.find((imp) => imp.id === this.importerId));
  usable = $derived(library.writable.filter((lib) => lib.available));
  target = $derived(this.usable.find((lib) => lib.id === this.libraryId) ?? this.usable[0]);
  ready = $derived(this.importer !== undefined && library.writable.length > 0);
  asked = $derived(this.searching || this.error !== null || this.items !== null);

  private seq = 0;
  private timer: number | null = null;
  private delay = POLL_MS;

  /** Forgets everything of the last user. */
  reset() {
    this.importers = [];
    this.readers = [];
    this.libraryId = '';
    this.choose('');
  }

  /** With `quiet` nobody asked for it, so nobody hears that it failed. */
  async load(quiet = false) {
    const { user } = library;
    try {
      const { importers } = await api.importers();
      if (user !== library.user) return;
      this.importers = importers;
    } catch (err) {
      if (user === library.user && !quiet) ui.fail(err, 'Importers not loaded');
      return;
    }
    if (!this.importer) this.choose(this.choices[0]?.id ?? '');
    else void this.poll();
    void this.findReaders();
  }

  private async findReaders() {
    const { choices } = this;
    const { user } = library;
    const able = await Promise.all(
      // One that does not answer reads nothing.
      choices.map((imp) => api.importerCapabilities(imp.id).then((can) => can?.supports_library === true, () => false)),
    );
    if (user === library.user) this.readers = choices.filter((_, i) => able[i]);
  }

  choose(importerId: string) {
    this.importerId = importerId;
    this.clear();
    this.others = [];
    this.imports = {};
    void this.poll();
  }

  clear() {
    this.show(null);
    this.query = '';
    this.wanted = null;
  }

  searchFor(song: WantedSong) {
    this.clear();
    this.wanted = song;
    this.query = `${song.artist} ${song.title}`;
    void this.search();
  }

  private show(items: Item[] | null) {
    this.seq += 1;
    this.searching = false;
    this.error = null;
    this.items = items;
  }

  async search() {
    const { importerId } = this;
    const text = this.query.trim();
    if (!text || !importerId) return;
    if (isLink(text)) {
      const item: Item = { key: text, title: text, source: { url: text } };
      this.show([item]);
      await this.add(item);
      return;
    }
    this.show(null);
    this.searching = true;
    const { seq } = this;
    try {
      const { items } = await api.importerSearch(importerId, text);
      if (seq !== this.seq) return;
      const byId = new Map((items ?? []).map((item) => [item.id, found(importerId, item)]));
      this.show([...byId.values()]);
    } catch (err) {
      if (seq !== this.seq) return;
      this.show(null);
      this.error = err;
    }
  }

  /** What a tap on a song does. */
  open(song: FoundSong) {
    if (song.state === 'new' || song.state === 'failed') void this.add(song);
    else if (song.trackId) void this.play(song.trackId);
    // The server forgets which song it was when it restarts.
    else if (song.state === 'added') ui.fail(null, 'Song not loaded');
  }

  async add({ key, title, source }: Item) {
    const { importerId, target } = this;
    if (!importerId || !target || this.imports[key]?.state === 'adding') return;
    const wantedId = this.wanted?.id ?? this.imports[key]?.wantedId;
    this.wanted = null;
    this.change(key, { state: 'adding', title, wantedId });
    try {
      const { job_id } = await api.importerTrigger(importerId, { ...source, library_id: target.id });
      if (importerId !== this.importerId) return;
      if (!job_id) throw new Error(errorLabel('bad_response'));
      this.change(key, { state: 'adding', title, jobId: job_id, wantedId });
      this.delay = POLL_MS;
      this.schedule();
    } catch (err) {
      if (importerId !== this.importerId) return;
      this.change(key, { state: 'failed', title, error: err instanceof Error ? err.message : 'Failed', wantedId });
    }
  }

  private async play(trackId: string) {
    try {
      player.playList([await api.track(trackId)]);
    } catch (err) {
      ui.fail(err, 'Song not loaded');
    }
  }

  private change(key: string, next: Import) {
    this.imports = { ...this.imports, [key]: next };
  }

  private stopPolling() {
    if (this.timer !== null) window.clearTimeout(this.timer);
    this.timer = null;
  }

  private schedule() {
    this.stopPolling();
    this.timer = window.setTimeout(() => void this.poll(), this.delay);
  }

  /** Asks for the jobs until none is left to wait for. */
  private async poll() {
    this.stopPolling();
    const { importerId } = this;
    const { user } = library;
    if (!importerId) return;
    // A job that starts while the answer is on its way is not in it.
    const started = new Set(Object.values(this.imports).map((imp) => imp.jobId));
    try {
      const { jobs } = await api.importerJobs(importerId);
      if (importerId !== this.importerId || user !== library.user) return;
      this.delay = POLL_MS;
      this.take(jobs ?? [], started);
    } catch (err) {
      if (importerId !== this.importerId || user !== library.user) return;
      if (err instanceof ApiError && err.status === 401) return;
      // Without the importer nothing is left to wait for.
      if (err instanceof ApiError && err.status === 404) this.take([], started);
      this.delay = Math.min(this.delay * 2, POLL_MAX_MS);
    }
    const waiting = Object.values(this.imports).some((imp) => imp.state === 'adding' && imp.jobId);
    if (waiting || this.others.some(isPending)) this.schedule();
  }

  private take(jobs: ImporterJob[], started: Set<string | undefined>) {
    const byId = new Map(jobs.map((job) => [job.id, job]));
    const added: string[] = [];
    const taken: Array<Promise<void>> = [];
    for (const [key, { state, title: known, jobId, wantedId }] of Object.entries(this.imports)) {
      if (state !== 'adding' || !jobId || !started.has(jobId)) continue;
      const job = byId.get(jobId);
      if (job && isPending(job)) continue;
      const title = (isLink(known) && job?.title) || known;
      if (job?.status === 'done') {
        added.push(title);
        this.change(key, { state: 'added', title, jobId, trackId: job.track_id });
        if (wantedId && job.track_id) taken.push(takeForWanted(wantedId, job.track_id, title));
      } else {
        const error = errorLabel(job?.error || 'import_stopped');
        this.change(key, { state: 'failed', title, jobId, error, wantedId });
        if (page.route.tab !== 'add') ui.fail(new Error(error), `${title} not added`);
      }
    }
    const own = new Set(Object.values(this.imports).map((imp) => imp.jobId));
    const othersDone = this.others.some((job) => isPending(job) && byId.get(job.id)?.status === 'done');
    this.others = jobs.filter((job) => job.status !== 'done' && !own.has(job.id));
    if (added.length > 0) ui.say(`${added.length === 1 ? added[0] : countOf(added.length, 'song')} added`);
    if (added.length > 0 || othersDone) {
      void Promise.all(taken).then(() => {
        library.refresh();
        page.refresh(0);
      });
    }
  }
}

/** Puts an added song in the place of a missing one, also when their names differ. */
async function takeForWanted(wantedId: string, trackId: string, title: string) {
  try {
    await api.takeForWanted(wantedId, trackId);
  } catch (err) {
    // The server found it itself.
    if (!(err instanceof ApiError && err.status === 404)) ui.fail(err, `${title} still missing`);
  }
}

function isPending(job: ImporterJob): boolean {
  return job.status === 'queued' || job.status === 'running';
}

function found(importerId: string, item: ImporterItem): Item {
  return {
    key: item.id,
    title: item.title,
    artist: item.artist ?? undefined,
    album: item.album ?? undefined,
    durationMs: item.duration_ms ?? undefined,
    cover: item.has_cover ? api.importerCoverUrl(importerId, item.id) : undefined,
    source: { id: item.id },
  };
}

export const finder = new Finder();
