<script lang="ts">
  import { onMount } from 'svelte';
  import {
    ApiError,
    api,
    errorLabel,
    uploadFailures,
    type ImporterSummary,
    type UploadFailure,
  } from '../lib/api';
  import { formatDurationMs } from '../lib/format';
  import { library } from '../lib/library.svelte';
  import { nav } from '../lib/nav.svelte';
  import { countOf } from '../lib/songs';
  import { decodeText } from '../lib/text';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';

  interface UploadRow {
    name: string;
    state: string;
    failed?: boolean;
  }

  const POLL_MS = 2500;
  const POLL_MAX_MS = 30_000;

  let targetLibraryId = $state('');
  let subfolder = $state('');
  let fileInput: HTMLInputElement | null = $state(null);
  let playlistInput: HTMLInputElement | null = $state(null);
  let unmatched = $state.raw<string[]>([]);
  let uploading = $state(false);
  let uploadPercent = $state(0);
  let uploads = $state.raw<UploadRow[]>([]);

  // External HTTP Sidecar Importers
  let importers = $state<ImporterSummary[]>([]);
  let activeImporterId = $state('');
  let impQuery = $state('');
  let impUrl = $state('');
  let impResults = $state<Array<{ id: string; title: string; artist?: string; duration_ms?: number }>>([]);
  let impJobs = $state<Array<{ id: string; status: string; title?: string; error?: string }>>([]);
  let searchingImp = $state(false);
  let refreshingJobs = $state(false);
  let pollTimer: number | null = null;
  let pollDelay = POLL_MS;
  let jobsSeq = 0;
  let closed = false;

  function stopPolling() {
    jobsSeq += 1;
    if (pollTimer !== null) {
      window.clearTimeout(pollTimer);
      pollTimer = null;
    }
  }

  function schedulePoll(delay: number) {
    if (closed) return;
    pollDelay = delay;
    pollTimer = window.setTimeout(() => {
      pollTimer = null;
      void refreshJobs(true);
    }, delay);
  }

  // Admin add importer form
  let newImpName = $state('');
  let newImpUrl = $state('');
  let newImpSecret = $state('');
  let addingImporter = $state(false);
  let addingOpen = $state(false);
  let addError = $state<string | null>(null);

  const usable = $derived(library.writable.filter((lib) => lib.available));
  const target = $derived(usable.find((lib) => lib.id === targetLibraryId));
  const importer = $derived(importers.find((imp) => imp.id === activeImporterId));

  $effect(() => {
    if (!target) targetLibraryId = usable[0]?.id ?? '';
  });

  function openLibraries(at: Element) {
    ui.openMenu(at, 'Library', () =>
      usable.map((lib) => ({
        label: lib.name,
        active: lib.id === targetLibraryId,
        run: () => { targetLibraryId = lib.id; },
      })),
    );
  }

  function openImporters(at: Element) {
    ui.openMenu(at, 'Importer', () =>
      importers.map((imp) => ({
        label: imp.name,
        active: imp.id === activeImporterId,
        run: () => {
          activeImporterId = imp.id;
          selectImporter(false);
        },
      })),
    );
  }

  function refreshLibraries() {
    library.loadLibraries().catch(() => {});
  }

  async function loadImporters() {
    try {
      const res = await api.importers();
      importers = res.importers;
      if (!importers.some((imp) => imp.id === activeImporterId)) {
        activeImporterId = importers[0]?.id ?? '';
        selectImporter(true);
      }
    } catch (err) {
      ui.fail(err, 'Importers not loaded');
    }
  }

  function selectImporter(silent: boolean) {
    stopPolling();
    impResults = [];
    impJobs = [];
    if (activeImporterId) void refreshJobs(silent);
  }

  /** The files of the running upload. They are sent one after another in one request. */
  function sending(files: File[], done: number): UploadRow[] {
    const sent = done * files.reduce((sum, file) => sum + file.size, 0);
    let end = 0;
    return files.map(({ name, size }) => {
      const start = end;
      end += size;
      if (sent >= end) return { name, state: 'Processing' };
      return { name, state: sent > start ? 'Uploading' : 'Waiting' };
    });
  }

  function finished(files: File[], failures: UploadFailure[], duplicates: string[]): UploadRow[] {
    const failed = new Map(failures.map((f) => [f.name, errorLabel(f.error)]));
    const known = new Set(duplicates.map((path) => path.split('/').at(-1)));
    const rows = files.map<UploadRow>(({ name }) => {
      const reason = failed.get(name);
      if (reason) return { name, state: reason, failed: true };
      return { name, state: known.has(name) ? 'Already in library' : 'Added' };
    });
    // An answer about something that is not one of the files, such as a broken request.
    const names = new Set(files.map((file) => file.name));
    const others = [...failed].filter(([name]) => !names.has(name));
    return [...rows, ...others.map(([name, state]) => ({ name, state, failed: true }))];
  }

  async function handleUpload(files: File[]) {
    if (uploading || !targetLibraryId || files.length === 0) return;
    uploading = true;
    uploadPercent = 0;
    uploads = sending(files, 0);
    try {
      const res = await api.uploadToLibrary(targetLibraryId, files, subfolder, (done) => {
        uploadPercent = Math.floor(done * 100);
        uploads = sending(files, done);
      });
      const duplicates = res.duplicates ?? [];
      const failures = uploadFailures(res);
      uploads = finished(files, failures, duplicates);
      const parts = [`${countOf(res.uploaded.length, 'song')} added`];
      if (duplicates.length > 0) parts.push(`${duplicates.length} already in library`);
      if (failures.length > 0) parts.push(`${failures.length} failed`);
      ui.say(parts.join(', '));
      if (res.uploaded.length > 0) refreshLibraries();
    } catch (err) {
      ui.fail(err, 'Upload failed');
      const failures = err instanceof ApiError ? err.failedDetails : [];
      uploads = files.map(({ name }) => {
        const reason = failures.find((f) => f.name === name)?.error;
        return { name, state: reason ? errorLabel(reason) : 'Failed', failed: true };
      });
    } finally {
      uploading = false;
    }
  }

  /** The files of a file field, which then can take the same files again. */
  function takeFiles(input: HTMLInputElement): File[] {
    const files = Array.from(input.files ?? []);
    input.value = '';
    return files;
  }

  async function handlePlaylistFile(file: File | undefined) {
    if (!file) return;
    unmatched = [];
    try {
      const content = decodeText(new Uint8Array(await file.arrayBuffer()));
      const name = await ui.prompt('Import playlist', 'Import', file.name.replace(/\.m3u8?$/i, ''));
      if (!name) return;
      const res = await api.importM3u8(name, content);
      await library.loadPlaylists().catch(() => {});
      unmatched = res.unmatched_entries ?? [];
      ui.say(`Imported ${res.matched} of ${countOf(res.matched + res.unmatched, 'song')}`);
      if (res.unmatched === 0) nav.go({ tab: 'playlists', playlist: res.playlist_id });
    } catch (err) {
      ui.fail(err, 'Import failed');
    }
  }

  async function handleAddImporter() {
    if (addingImporter || !newImpName.trim() || !newImpUrl.trim()) return;
    addingImporter = true;
    addError = null;
    try {
      await api.createImporter(newImpName.trim(), newImpUrl.trim(), newImpSecret.trim() || undefined);
      newImpName = '';
      newImpUrl = '';
      newImpSecret = '';
      addingOpen = false;
      await loadImporters();
    } catch (err) {
      addError = err instanceof Error ? err.message : 'Failed adding the importer';
    } finally {
      addingImporter = false;
    }
  }

  async function handleDeleteImporter({ id, name }: ImporterSummary) {
    if (!(await ui.confirm(`Remove "${name}"?`, 'Remove'))) return;
    try {
      await api.deleteImporter(id);
      await loadImporters();
    } catch (err) {
      ui.fail(err, 'Importer not removed');
    }
  }

  async function handleImporterSearch(e: Event) {
    e.preventDefault();
    if (!activeImporterId || !impQuery.trim() || searchingImp) return;
    const importerId = activeImporterId;
    searchingImp = true;
    try {
      const res = await api.importerSearch(importerId, impQuery.trim());
      if (importerId === activeImporterId) impResults = res.items ?? [];
    } catch (err) {
      ui.fail(err, 'Search failed');
    } finally {
      searchingImp = false;
    }
  }

  async function refreshJobs(silent = false) {
    if (!activeImporterId) return;
    stopPolling();
    const seq = jobsSeq;
    if (!silent) refreshingJobs = true;
    try {
      const prevDone = impJobs.filter((j) => j.status === 'done').length;
      const res = await api.importerJobs(activeImporterId);
      if (seq !== jobsSeq) return;
      impJobs = res.jobs ?? [];
      const nowDone = impJobs.filter((j) => j.status === 'done').length;
      if (nowDone > prevDone) {
        refreshLibraries();
      }
      if (impJobs.some((j) => j.status === 'queued' || j.status === 'running')) {
        schedulePoll(POLL_MS);
      }
    } catch (err) {
      if (seq !== jobsSeq) return;
      if (!silent) ui.fail(err, 'Jobs not loaded');
      const gone = err instanceof ApiError && [401, 403, 404].includes(err.status);
      if (!gone) schedulePoll(Math.min(pollDelay * 2, POLL_MAX_MS));
    } finally {
      if (!silent) refreshingJobs = false;
    }
  }

  async function handleTriggerImport(opts: { id?: string; url?: string }): Promise<boolean> {
    if (!activeImporterId || !targetLibraryId) return false;
    try {
      await api.importerTrigger(activeImporterId, { ...opts, library_id: targetLibraryId });
      ui.say('Import started');
      await refreshJobs(true);
      return true;
    } catch (err) {
      ui.fail(err, 'Import failed');
      return false;
    }
  }

  async function handleUrlImport(e: Event) {
    e.preventDefault();
    const url = impUrl.trim();
    if (!url) return;
    if (await handleTriggerImport({ url })) impUrl = '';
  }

  onMount(() => {
    if (library.isAdmin || library.writable.length > 0) void loadImporters();
    return () => {
      closed = true;
      stopPolling();
    };
  });
</script>

{#if library.writable.length > 0}
  <h2 class="heading">Upload</h2>
  <button class="entry" aria-haspopup="menu" disabled={usable.length === 0} onclick={(e) => openLibraries(e.currentTarget)}>
    <span class="grow">Library</span><span class="value cut">{target?.name ?? 'Unavailable'}</span>
  </button>
  <label class="entry">
    <span class="grow">Subfolder</span>
    <input class="line" type="text" autocomplete="off" bind:value={subfolder} />
  </label>
  <button class="entry" disabled={uploading || !target} onclick={() => fileInput?.click()}>
    <span class="action">Choose files</span>
    {#if uploading}
      <span class="grow"></span>
      <span class="value num" role="status">{uploadPercent < 100 ? `${uploadPercent}%` : 'Processing'}</span>
    {/if}
  </button>
  {#if uploading}<div class="meter"><div style:width={`${uploadPercent}%`}></div></div>{/if}
  <input
    bind:this={fileInput}
    hidden
    type="file"
    multiple
    accept=".opus,.flac,.mp3,.m4a,.ogg,.wav,.webm,audio/*"
    onchange={(e) => void handleUpload(takeFiles(e.currentTarget))}
  />
  {#each uploads as row, i (i)}
    <div class="entry">
      <span class="grow cut">{row.name}</span>
      <span class={['value', { fail: row.failed }]}>{row.state}</span>
    </div>
  {/each}
{/if}

<h2 class="heading">Playlist file</h2>
<button class="entry" onclick={() => playlistInput?.click()}><span class="action">Import .m3u8</span></button>
<input
  bind:this={playlistInput}
  hidden
  type="file"
  accept=".m3u8,.m3u,audio/x-mpegurl,application/vnd.apple.mpegurl"
  onchange={(e) => void handlePlaylistFile(takeFiles(e.currentTarget)[0])}
/>
{#if unmatched.length > 0}
  <h2 class="heading">Not found</h2>
  {#each unmatched as entry, i (i)}
    <div class="entry"><span class="value cut whole">{entry}</span></div>
  {/each}
{/if}

{#if importer || library.isAdmin}
  <h2 class="heading">Importers</h2>
{/if}
{#if importer}
  <button class="entry" aria-haspopup="menu" onclick={(e) => openImporters(e.currentTarget)}>
    <span class="grow">Importer</span><span class="value cut">{importer.name}</span>
  </button>
  <form class="entry" onsubmit={handleImporterSearch}>
    <input class="line grow" type="search" placeholder="Search" aria-label="Search" bind:value={impQuery} />
    <button class="text-btn" disabled={searchingImp || !impQuery.trim()}>{searchingImp ? 'Searching' : 'Search'}</button>
  </form>
  <form class="entry" onsubmit={handleUrlImport}>
    <input class="line grow" type="url" placeholder="Import from link" aria-label="Import from link" bind:value={impUrl} />
    <button class="text-btn" disabled={!target || !impUrl.trim()}>Import</button>
  </form>
  {#each impResults as item (item.id)}
    <div class="entry">
      <span class="grow">
        <span class="cut">{item.title}</span>
        <span class="sub cut num">
          {[item.artist, item.duration_ms ? formatDurationMs(item.duration_ms) : ''].filter(Boolean).join(' / ')}
        </span>
      </span>
      <button class="text-btn" disabled={!target} onclick={() => void handleTriggerImport({ id: item.id })}>Import</button>
    </div>
  {/each}

  {#if impJobs.length > 0}
    <h2 class="heading">
      <span>Jobs</span>
      <button class="text-btn" disabled={refreshingJobs} onclick={() => void refreshJobs()}>Refresh</button>
    </h2>
    {#each impJobs as job (job.id)}
      <div class="entry">
        <span class="grow">
          <span class="cut">{job.title ?? job.id}</span>
          {#if job.error}<span class="sub fail">{job.error}</span>{/if}
        </span>
        <span class="value">{errorLabel(job.status)}</span>
      </div>
    {/each}
  {/if}
{/if}
{#if library.isAdmin}
  {#each importers as imp (imp.id)}
    <div class="entry">
      <span class="grow"><span class="cut">{imp.name}</span><span class="sub cut">{imp.base_url}</span></span>
      <button class="text-btn danger" onclick={() => void handleDeleteImporter(imp)}>Remove</button>
    </div>
  {/each}
  <button class="entry" onclick={() => { addError = null; addingOpen = true; }}>
    <span class="action">Add importer</span>
  </button>
{/if}

{#if addingOpen}
  <Dialog title="Add importer" onClose={() => { addingOpen = false; }} onSubmit={() => void handleAddImporter()}>
    {#if addError}<div class="fail" role="alert">{addError}</div>{/if}
    <label class="field">Name<input type="text" autocomplete="off" bind:value={newImpName} required /></label>
    <label class="field">Address<input type="url" autocomplete="off" bind:value={newImpUrl} required /></label>
    <label class="field">
      Secret (optional)
      <input type="password" autocomplete="new-password" bind:value={newImpSecret} />
    </label>
    {#snippet actions()}
      <button type="button" class="text-btn quiet" onclick={() => { addingOpen = false; }}>Cancel</button>
      <button type="submit" class="text-btn" disabled={addingImporter || !newImpName.trim() || !newImpUrl.trim()}>Add</button>
    {/snippet}
  </Dialog>
{/if}

<style>
  .action {
    color: var(--accent);
    font-weight: 500;
  }
  .line {
    height: 40px;
    border-bottom: 1px solid var(--line);
    font-size: 16px;
  }
  .line:not(.grow) {
    width: 50%;
    max-width: 260px;
  }
  .line:focus,
  .line:focus-visible {
    border-color: var(--accent);
    outline: none;
  }
  .grow > .cut {
    display: block;
  }
  .entry .text-btn {
    padding-inline-end: 0;
  }
  .entry .fail {
    color: var(--danger);
  }
  .entry .whole {
    max-width: none;
  }
  .meter {
    height: 2px;
    margin-inline: var(--inset);
    background: var(--idle);
  }
  .meter div {
    height: 100%;
    background: var(--accent);
  }
</style>
