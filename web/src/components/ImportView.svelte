<script lang="ts">
  import { onMount } from 'svelte';
  import { api, type ImporterSummary, type LibraryRecord } from '../lib/api';
  import { formatDurationMs } from '../lib/format';

  interface Props {
    libraries: LibraryRecord[];
    isAdmin: boolean;
    onLibraryUpdated: () => void;
  }

  let { libraries, isAdmin, onLibraryUpdated }: Props = $props();

  let targetLibraryId = $state('');
  let subfolder = $state('');
  let selectedFiles = $state<FileList | null>(null);
  let uploading = $state(false);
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

  function schedulePollIfActive() {
    if (pollTimer !== null) {
      window.clearTimeout(pollTimer);
      pollTimer = null;
    }
    const active = impJobs.some((j) => j.status === 'queued' || j.status === 'running');
    if (!active || !activeImporterId) return;
    pollTimer = window.setTimeout(() => {
      void refreshJobs(true);
    }, 2500);
  }

  // Admin add importer form
  let newImpName = $state('');
  let newImpUrl = $state('');
  let newImpSecret = $state('');

  $effect(() => {
    if (!targetLibraryId && libraries.length > 0) {
      targetLibraryId = libraries[0].id;
    }
  });

  async function loadImporters() {
    try {
      const res = await api.importers();
      importers = res.importers;
      if (!activeImporterId && importers.length > 0) {
        activeImporterId = importers[0].id;
      }
    } catch {
      // ignore
    }
  }

  async function handleUpload(e: Event) {
    e.preventDefault();
    if (!targetLibraryId || !selectedFiles || selectedFiles.length === 0) return;
    uploading = true;
    errorMsg = null;
    statusMsg = null;
    try {
      const res = await api.uploadToLibrary(targetLibraryId, selectedFiles, subfolder);
      if (res.uploaded.length === 0) {
        errorMsg = 'Upload failed: no files were written to the library folder.';
        return;
      }
      statusMsg = `Uploaded ${res.uploaded.length} audio file(s) and indexed into library.` +
        (res.failed && res.failed.length > 0 ? ` ${res.failed.length} file(s) failed.` : '');
      selectedFiles = null;
      subfolder = '';
      onLibraryUpdated();
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Upload failed';
    } finally {
      uploading = false;
    }
  }

  async function handleAddImporter(e: Event) {
    e.preventDefault();
    if (!newImpName.trim() || !newImpUrl.trim()) return;
    errorMsg = null;
    try {
      await api.createImporter(newImpName.trim(), newImpUrl.trim(), newImpSecret.trim() || undefined);
      newImpName = '';
      newImpUrl = '';
      newImpSecret = '';
      await loadImporters();
      statusMsg = 'External HTTP sidecar importer registered.';
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Failed adding importer';
    }
  }

  async function handleDeleteImporter(id: string) {
    await api.deleteImporter(id);
    if (activeImporterId === id) activeImporterId = '';
    await loadImporters();
  }

  async function handleImporterSearch(e: Event) {
    e.preventDefault();
    if (!activeImporterId || !impQuery.trim() || searchingImp) return;
    searchingImp = true;
    errorMsg = null;
    try {
      const res = await api.importerSearch(activeImporterId, impQuery.trim());
      impResults = res.items ?? [];
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Importer search failed';
    } finally {
      searchingImp = false;
    }
  }

  async function refreshJobs(silent = false) {
    if (!activeImporterId) return;
    if (!silent) refreshingJobs = true;
    errorMsg = null;
    try {
      const prevDone = impJobs.filter((j) => j.status === 'done').length;
      const j = await api.importerJobs(activeImporterId);
      impJobs = j.jobs ?? [];
      const nowDone = impJobs.filter((x) => x.status === 'done').length;
      if (nowDone > prevDone) {
        onLibraryUpdated();
      }
      schedulePollIfActive();
    } catch (err) {
      if (!silent) {
        errorMsg = err instanceof Error ? err.message : 'Failed loading importer jobs';
      }
    } finally {
      if (!silent) refreshingJobs = false;
    }
  }

  async function handleTriggerImport(opts: { id?: string; url?: string }) {
    if (!activeImporterId || !targetLibraryId) return;
    errorMsg = null;
    try {
      await api.importerTrigger(activeImporterId, { ...opts, library_id: targetLibraryId });
      statusMsg = 'Import job submitted to sidecar importer.';
      await refreshJobs();
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Failed starting import job';
    }
  }

  onMount(() => {
    void loadImporters().then(() => {
      if (activeImporterId) void refreshJobs(true);
    });
    return () => {
      if (pollTimer !== null) window.clearTimeout(pollTimer);
    };
  });
</script>

<section class="import-view">
  <h1>Upload & Importers</h1>

  {#if errorMsg}
    <div class="banner err">{errorMsg}</div>
  {/if}
  {#if statusMsg}
    <div class="banner info">{statusMsg}</div>
  {/if}

  <div class="card">
    <h2>Direct Audio Upload</h2>
    <p class="muted">Upload Opus, FLAC, MP3, M4A, Ogg, or WAV files directly into a library.</p>
    <form class="form" onsubmit={handleUpload}>
      <div class="two">
        <label>
          <span>Target Library</span>
          <select bind:value={targetLibraryId} required>
            {#each libraries as lib (lib.id)}
              <option value={lib.id}>{lib.name} ({lib.is_shared ? 'Shared' : 'Private'})</option>
            {/each}
          </select>
        </label>
        <label>
          <span>Subfolder (optional, e.g. Artist/Album)</span>
          <input type="text" placeholder="Artist/Album" bind:value={subfolder} />
        </label>
      </div>
      <input
        type="file"
        multiple
        accept=".opus,.flac,.mp3,.m4a,.ogg,.wav,.webm,audio/*"
        onchange={(e) => { selectedFiles = (e.currentTarget as HTMLInputElement).files; }}
        required
      />
      <div>
        <button type="submit" class="primary-btn" disabled={uploading || libraries.length === 0}>
          {uploading ? 'Uploading...' : 'Upload Audio Files'}
        </button>
      </div>
    </form>
  </div>

  <div class="card">
    <h2>External HTTP Sidecar Importers</h2>
    <p class="muted">
      Onritsu core stays clean and never bundles downloaders. Admins can optionally connect external services implementing Onritsu's open HTTP Sidecar Importer protocol.
    </p>

    {#if importers.length > 0}
      <div class="imp-controls">
        <div class="inline">
          <select
            bind:value={activeImporterId}
            onchange={() => {
              impResults = [];
              impJobs = [];
              void refreshJobs();
            }}
          >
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
            {refreshingJobs ? 'Refreshing...' : 'Refresh Jobs'}
          </button>
        </div>

        <form class="inline" onsubmit={handleImporterSearch}>
          <input type="text" placeholder="Search via configured importer..." bind:value={impQuery} />
          <button type="submit" class="primary-btn" disabled={searchingImp}>
            {searchingImp ? 'Searching...' : 'Search'}
          </button>
        </form>

        <form
          class="inline"
          onsubmit={(e) => {
            e.preventDefault();
            if (impUrl.trim()) {
              const target = impUrl.trim();
              impUrl = '';
              void handleTriggerImport({ url: target });
            }
          }}
        >
          <input type="url" placeholder="Or import by URL via importer..." bind:value={impUrl} />
          <button type="submit" class="ghost-btn">Import URL</button>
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
              <button class="primary-btn" onclick={() => handleTriggerImport({ id: item.id })}>
                Import
              </button>
            </div>
          {/each}
        </div>
      {/if}

      {#if impJobs.length > 0}
        <h3>Recent Sidecar Jobs</h3>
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
      <div class="muted">No external importers configured.</div>
    {/if}

    {#if isAdmin}
      <h3>Register Sidecar Service (Admin)</h3>
      <form class="admin-form" onsubmit={handleAddImporter}>
        <input type="text" placeholder="Display name" bind:value={newImpName} required />
        <input type="url" placeholder="http://importer:9000" bind:value={newImpUrl} required />
        <input type="password" placeholder="Shared secret (optional)" bind:value={newImpSecret} />
        <button type="submit" class="primary-btn">Add</button>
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
    padding: 10px 12px;
    border-radius: 9px;
    background: var(--bg);
    border: 1px solid var(--border);
  }
  .pill {
    font-family: var(--font-mono);
    font-size: 0.74rem;
    padding: 3px 9px;
    border-radius: 999px;
    background: var(--accent-soft);
    color: var(--accent);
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
