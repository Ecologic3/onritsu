<script lang="ts">
  import { onMount } from 'svelte';
  import {
    ApiError,
    api,
    errorLabel,
    uploadFailures,
    type ImporterSummary,
    type LibraryRecord,
    type UploadFailure,
  } from '../lib/api';
  import { formatDurationMs } from '../lib/format';

  const POLL_MS = 2500;
  const POLL_MAX_MS = 30_000;

  interface Props {
    libraries: LibraryRecord[];
    isAdmin: boolean;
    onLibraryUpdated: () => void;
  }

  let { libraries, isAdmin, onLibraryUpdated }: Props = $props();

  let targetLibraryId = $state('');
  let subfolder = $state('');
  let selectedFiles = $state<FileList | null>(null);
  let fileInput: HTMLInputElement | null = $state(null);
  let uploading = $state(false);
  let uploadPercent = $state(0);
  let uploadIssues = $state<Array<{ name: string; reason: string; failed: boolean }>>([]);
  let statusMsg = $state<string | null>(null);
  let errorMsg = $state<string | null>(null);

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

  const writableLibraries = $derived(libraries.filter((lib) => lib.can_write !== false));

  $effect(() => {
    const usable = writableLibraries.filter((lib) => lib.available !== false);
    if (!usable.some((lib) => lib.id === targetLibraryId)) {
      targetLibraryId = usable[0]?.id ?? '';
    }
  });

  function errorText(err: unknown, fallback: string): string {
    return err instanceof Error ? err.message : fallback;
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
      errorMsg = errorText(err, 'Failed loading importers');
    }
  }

  function selectImporter(silent: boolean) {
    stopPolling();
    impResults = [];
    impJobs = [];
    if (activeImporterId) void refreshJobs(silent);
  }

  function failedIssue(f: UploadFailure) {
    return { name: f.name, reason: errorLabel(f.error), failed: true };
  }

  async function handleUpload(e: Event) {
    e.preventDefault();
    if (uploading || !targetLibraryId || !selectedFiles || selectedFiles.length === 0) return;
    uploading = true;
    uploadPercent = 0;
    uploadIssues = [];
    errorMsg = null;
    statusMsg = null;
    try {
      const res = await api.uploadToLibrary(targetLibraryId, selectedFiles, subfolder, (done) => {
        uploadPercent = Math.floor(done * 100);
      });
      const duplicates = res.duplicates ?? [];
      const failures = uploadFailures(res);
      uploadIssues = [
        ...duplicates.map((name) => ({ name, reason: 'Duplicate', failed: false })),
        ...failures.map(failedIssue),
      ];
      statusMsg = [
        `${res.uploaded.length} uploaded`,
        duplicates.length > 0 ? `${duplicates.length} duplicate` : '',
        failures.length > 0 ? `${failures.length} failed` : '',
      ]
        .filter(Boolean)
        .join(' · ');
      selectedFiles = null;
      if (fileInput) fileInput.value = '';
      subfolder = '';
      if (res.uploaded.length > 0) onLibraryUpdated();
    } catch (err) {
      errorMsg = errorText(err, 'Upload failed');
      if (err instanceof ApiError) {
        uploadIssues = err.failedDetails.map(failedIssue);
      }
    } finally {
      uploading = false;
    }
  }

  async function handleAddImporter(e: Event) {
    e.preventDefault();
    if (addingImporter || !newImpName.trim() || !newImpUrl.trim()) return;
    addingImporter = true;
    errorMsg = null;
    statusMsg = null;
    try {
      await api.createImporter(newImpName.trim(), newImpUrl.trim(), newImpSecret.trim() || undefined);
      newImpName = '';
      newImpUrl = '';
      newImpSecret = '';
      statusMsg = 'Importer added';
      await loadImporters();
    } catch (err) {
      errorMsg = errorText(err, 'Failed adding importer');
    } finally {
      addingImporter = false;
    }
  }

  async function handleDeleteImporter(id: string) {
    errorMsg = null;
    statusMsg = null;
    try {
      await api.deleteImporter(id);
      await loadImporters();
    } catch (err) {
      errorMsg = errorText(err, 'Failed removing importer');
    }
  }

  async function handleImporterSearch(e: Event) {
    e.preventDefault();
    if (!activeImporterId || !impQuery.trim() || searchingImp) return;
    const importerId = activeImporterId;
    searchingImp = true;
    errorMsg = null;
    try {
      const res = await api.importerSearch(importerId, impQuery.trim());
      if (importerId === activeImporterId) impResults = res.items ?? [];
    } catch (err) {
      errorMsg = errorText(err, 'Importer search failed');
    } finally {
      searchingImp = false;
    }
  }

  async function refreshJobs(silent = false) {
    if (!activeImporterId) return;
    stopPolling();
    const seq = jobsSeq;
    if (!silent) {
      refreshingJobs = true;
      errorMsg = null;
    }
    try {
      const prevDone = impJobs.filter((j) => j.status === 'done').length;
      const res = await api.importerJobs(activeImporterId);
      if (seq !== jobsSeq) return;
      impJobs = res.jobs ?? [];
      const nowDone = impJobs.filter((j) => j.status === 'done').length;
      if (nowDone > prevDone) {
        onLibraryUpdated();
      }
      if (impJobs.some((j) => j.status === 'queued' || j.status === 'running')) {
        schedulePoll(POLL_MS);
      }
    } catch (err) {
      if (seq !== jobsSeq) return;
      if (!silent) {
        errorMsg = errorText(err, 'Failed loading importer jobs');
      }
      const gone = err instanceof ApiError && [401, 403, 404].includes(err.status);
      if (!gone) schedulePoll(Math.min(pollDelay * 2, POLL_MAX_MS));
    } finally {
      if (!silent) refreshingJobs = false;
    }
  }

  async function handleTriggerImport(opts: { id?: string; url?: string }): Promise<boolean> {
    if (!activeImporterId || !targetLibraryId) return false;
    errorMsg = null;
    statusMsg = null;
    try {
      await api.importerTrigger(activeImporterId, { ...opts, library_id: targetLibraryId });
      statusMsg = 'Import started';
      await refreshJobs(true);
      return true;
    } catch (err) {
      errorMsg = errorText(err, 'Failed starting import job');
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
    void loadImporters();
    return () => {
      closed = true;
      stopPolling();
    };
  });
</script>

<section class="import-view">
  <h1>Import</h1>

  {#if errorMsg}
    <div class="banner err" role="alert">{errorMsg}</div>
  {/if}
  {#if statusMsg}
    <div class="banner info" role="status">{statusMsg}</div>
  {/if}

  <div class="card">
    <h2>Upload</h2>
    <form class="form" onsubmit={handleUpload}>
      <div class="two">
        <label>
          <span>Library</span>
          <select bind:value={targetLibraryId} required>
            {#each writableLibraries as lib (lib.id)}
              <option value={lib.id} disabled={lib.available === false}>
                {lib.name} ({lib.available === false ? 'Unavailable' : lib.is_shared ? 'Shared' : 'Private'})
              </option>
            {:else}
              <option value="" disabled>No writable libraries</option>
            {/each}
          </select>
        </label>
        <label>
          <span>Subfolder</span>
          <input type="text" placeholder="Optional" bind:value={subfolder} />
        </label>
      </div>
      <input
        bind:this={fileInput}
        type="file"
        multiple
        accept=".opus,.flac,.mp3,.m4a,.ogg,.wav,.webm,audio/*"
        onchange={(e) => { selectedFiles = (e.currentTarget as HTMLInputElement).files; }}
        disabled={uploading}
        required
      />
      <div>
        <button type="submit" class="primary-btn" disabled={uploading || !targetLibraryId}>
          {#if !uploading}
            Upload
          {:else if uploadPercent < 100}
            Uploading {uploadPercent}%
          {:else}
            Processing...
          {/if}
        </button>
      </div>
    </form>

    {#if uploadIssues.length > 0}
      <div class="list">
        {#each uploadIssues as issue, i (i)}
          <div class="row">
            <span class="name">{issue.name}</span>
            <span class={['pill', { warn: issue.failed }]}>{issue.reason}</span>
          </div>
        {/each}
      </div>
    {/if}
  </div>

  <div class="card">
    <h2>Importers</h2>

    {#if importers.length > 0}
      <div class="imp-controls">
        <div class="inline">
          <select bind:value={activeImporterId} onchange={() => selectImporter(false)}>
            {#each importers as imp (imp.id)}
              <option value={imp.id}>{imp.name}</option>
            {/each}
          </select>
          <button
            type="button"
            class="ghost-btn"
            disabled={refreshingJobs}
            onclick={() => void refreshJobs()}
          >
            {refreshingJobs ? 'Refreshing...' : 'Refresh'}
          </button>
        </div>

        <form class="inline" onsubmit={handleImporterSearch}>
          <input type="text" placeholder="Search..." bind:value={impQuery} />
          <button type="submit" class="primary-btn" disabled={searchingImp}>
            {searchingImp ? 'Searching...' : 'Search'}
          </button>
        </form>

        <form class="inline" onsubmit={handleUrlImport}>
          <input type="url" placeholder="Import URL..." bind:value={impUrl} />
          <button type="submit" class="ghost-btn" disabled={!targetLibraryId}>Import URL</button>
        </form>
      </div>

      {#if impResults.length > 0}
        <div class="list">
          {#each impResults as item (item.id)}
            <div class="row">
              <div>
                <strong>{item.title}</strong>
                {#if item.artist || item.duration_ms}
                  <div class="muted">
                    {item.artist ?? ''}{item.artist && item.duration_ms ? ' · ' : ''}{item.duration_ms ? formatDurationMs(item.duration_ms) : ''}
                  </div>
                {/if}
              </div>
              <button
                class="primary-btn"
                disabled={!targetLibraryId}
                onclick={() => handleTriggerImport({ id: item.id })}
              >
                Import
              </button>
            </div>
          {/each}
        </div>
      {/if}

      {#if impJobs.length > 0}
        <h3>Jobs</h3>
        <div class="list">
          {#each impJobs as job (job.id)}
            <div class="row">
              <div>
                <span>{job.title ?? job.id}</span>
                {#if job.error}<div class="muted">{job.error}</div>{/if}
              </div>
              <span class="pill">{job.status}</span>
            </div>
          {/each}
        </div>
      {/if}
    {:else}
      <div class="muted">No importers configured.</div>
    {/if}

    {#if isAdmin}
      <h3>Add Importer</h3>
      <form class="admin-form" onsubmit={handleAddImporter}>
        <input type="text" placeholder="Name" bind:value={newImpName} required />
        <input type="url" placeholder="URL" bind:value={newImpUrl} required />
        <input type="password" placeholder="Secret (optional)" bind:value={newImpSecret} />
        <button type="submit" class="primary-btn" disabled={addingImporter}>Add</button>
      </form>

      {#if importers.length > 0}
        <div class="list">
          {#each importers as imp (imp.id)}
            <div class="row">
              <div>
                <strong>{imp.name}</strong>
                <div class="muted mono">{imp.base_url}</div>
              </div>
              <button class="ghost-btn danger" onclick={() => handleDeleteImporter(imp.id)}>Remove</button>
            </div>
          {/each}
        </div>
      {/if}
    {/if}
  </div>
</section>

<style>
  .import-view {
    display: flex;
    flex-direction: column;
    gap: 18px;
    max-width: 820px;
  }
  h1 {
    margin: 0;
    font-size: 1.65rem;
  }
  h2 {
    margin: 0 0 6px;
    font-size: 1.05rem;
  }
  h3 {
    margin: 18px 0 8px;
    font-size: 0.9rem;
    color: var(--text-muted);
  }
  .muted {
    color: var(--text-muted);
    font-size: 0.85rem;
    margin: 0 0 12px;
  }
  .mono {
    font-family: var(--font-mono);
    font-size: 0.76rem;
  }
  .card {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 18px;
  }
  .form,
  .imp-controls {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .two {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 10px;
  }
  .inline {
    display: grid;
    grid-template-columns: 1fr auto;
    gap: 8px;
  }
  .admin-form {
    display: grid;
    grid-template-columns: 1fr 1.4fr 1fr auto;
    gap: 8px;
  }
  label {
    display: flex;
    flex-direction: column;
    gap: 5px;
    font-size: 0.8rem;
    color: var(--text-muted);
  }
  input,
  select {
    background: var(--bg);
    border: 1px solid var(--border);
    color: var(--text);
    padding: 9px 11px;
    border-radius: 9px;
    font-size: 0.88rem;
  }
  .list {
    margin-top: 12px;
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .row {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 10px;
    padding: 10px 12px;
    border-radius: 9px;
    background: var(--bg);
    border: 1px solid var(--border);
  }
  .row .name {
    min-width: 0;
    overflow-wrap: anywhere;
  }
  .pill {
    flex-shrink: 0;
    font-family: var(--font-mono);
    font-size: 0.74rem;
    padding: 3px 9px;
    border-radius: 999px;
    background: var(--accent-soft);
    color: var(--accent);
  }
  .pill.warn {
    background: var(--danger-bg);
    color: var(--danger);
  }
  .primary-btn {
    border: none;
    cursor: pointer;
    background: var(--accent);
    color: #091018;
    font-weight: 700;
    padding: 9px 15px;
    border-radius: 9px;
  }
  .primary-btn:disabled,
  .ghost-btn:disabled {
    opacity: 0.6;
    cursor: default;
  }
  .ghost-btn {
    border: 1px solid var(--border);
    background: transparent;
    color: var(--text);
    cursor: pointer;
    padding: 8px 12px;
    border-radius: 8px;
  }
  .ghost-btn.danger {
    color: var(--danger);
    border-color: var(--danger-border);
  }
  .banner {
    padding: 10px 14px;
    border-radius: 9px;
    font-size: 0.86rem;
  }
  .banner.err {
    background: var(--danger-bg);
    color: var(--danger);
  }
  .banner.info {
    background: var(--accent-soft);
  }
  @media (max-width: 720px) {
    .two,
    .admin-form {
      grid-template-columns: 1fr;
    }
  }
</style>
