<script lang="ts">
  import { untrack } from 'svelte';
  import { api, type ImportReport, type ImporterSummary } from '../lib/api';
  import { finder } from '../lib/finder.svelte';
  import { library } from '../lib/library.svelte';
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import { countOf, importMessage } from '../lib/songs';
  import { readSpotify } from '../lib/spotify';
  import { decodeText } from '../lib/text';
  import { ui } from '../lib/ui.svelte';
  import { uploader } from '../lib/uploader.svelte';
  import Dialog from './Dialog.svelte';
  import SongFinder from './SongFinder.svelte';

  let subfolder = $state('');
  let fileInput: HTMLInputElement | null = $state(null);
  let playlistInput: HTMLInputElement | null = $state(null);
  let spotifyInput: HTMLInputElement | null = $state(null);
  let exportInput: HTMLInputElement | null = $state(null);
  /** What the chosen export is for. */
  let reader: ImporterSummary | null = null;
  let unmatched = $state.raw<string[]>([]);
  /** The service whose data is read right now. */
  let importing = $state<string | null>(null);

  // Admin add importer form
  let newImpName = $state('');
  let newImpUrl = $state('');
  let newImpSecret = $state('');
  let addingImporter = $state(false);
  let addingOpen = $state(false);
  let addError = $state<string | null>(null);

  const target = $derived(finder.target);
  const { percent } = $derived(uploader);

  function openLibraries(at: Element) {
    ui.openMenu(at, 'Library', () =>
      finder.usable.map((lib) => ({
        label: lib.name,
        active: lib.id === target?.id,
        run: () => { finder.libraryId = lib.id; },
      })),
    );
  }

  async function editSubfolder() {
    subfolder = (await ui.prompt('Subfolder', 'Save', subfolder, true)) ?? subfolder;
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

  async function importData(service: string, read: () => Promise<ImportReport>) {
    if (importing !== null) return;
    importing = service;
    try {
      ui.say(importMessage(await read()));
      library.refresh();
      page.refresh(0);
    } catch (err) {
      ui.fail(err, 'Import failed');
    } finally {
      importing = null;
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
      await finder.load();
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
      await finder.load();
    } catch (err) {
      ui.fail(err, 'Importer not removed');
    }
  }

  const canImport = $derived(library.isAdmin || library.writable.length > 0);
  $effect(() => {
    if (canImport) untrack(() => void finder.load());
  });
</script>

{#if finder.ready}<SongFinder />{/if}

{#if !(finder.ready && finder.asked)}
  {#if library.writable.length > 0}
    <h2 class="heading">Upload</h2>
    <button class="entry" aria-haspopup="menu" disabled={!target} onclick={(e) => openLibraries(e.currentTarget)}>
      <span class="grow">Library</span><span class="value cut">{target?.name ?? 'Unavailable'}</span>
    </button>
    <button class="entry" aria-haspopup="dialog" disabled={!target} onclick={editSubfolder}>
      <span class="grow">Subfolder</span><span class="value cut">{subfolder || 'None'}</span>
    </button>
    <button class="entry" disabled={percent !== null || !target} onclick={() => fileInput?.click()}>
      <span class="action">Choose files</span>
      {#if percent !== null}
        <span class="grow"></span>
        <span class="value num" role="status">{percent < 100 ? `${percent}%` : 'Processing'}</span>
      {/if}
    </button>
    {#if percent !== null}<div class="meter"><div style:width={`${percent}%`}></div></div>{/if}
    <input
      bind:this={fileInput}
      hidden
      type="file"
      multiple
      accept=".opus,.flac,.mp3,.m4a,.ogg,.wav,.webm,audio/*"
      onchange={(e) => {
        const files = takeFiles(e.currentTarget);
        if (target) void uploader.send(target.id, files, subfolder);
      }}
    />
    {#each uploader.rows as row, i (i)}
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

  <h2 class="heading">Spotify</h2>
  <button class="entry" disabled={importing !== null} onclick={() => spotifyInput?.click()}>
    <span class="action grow">Import data</span>
    {#if importing === ''}<span class="value" role="status">Importing</span>{/if}
  </button>
  <input
    bind:this={spotifyInput}
    hidden
    type="file"
    multiple
    accept=".zip,.json,application/zip,application/json"
    onchange={(e) => {
      const files = takeFiles(e.currentTarget);
      if (files.length > 0) void importData('', async () => api.importLibrary(await readSpotify(files)));
    }}
  />
  {#each finder.readers as imp (imp.id)}
    <h2 class="heading">{imp.name}</h2>
    <button class="entry" disabled={importing !== null} onclick={() => { reader = imp; exportInput?.click(); }}>
      <span class="action grow">Import data</span>
      {#if importing === imp.id}<span class="value" role="status">Importing</span>{/if}
    </button>
  {/each}
  <input
    bind:this={exportInput}
    hidden
    type="file"
    accept=".zip,application/zip"
    onchange={(e) => {
      const [file] = takeFiles(e.currentTarget);
      const id = reader?.id;
      if (file && id) void importData(id, () => api.importExport(id, file));
    }}
  />
  {#if page.missing.length > 0}
    <button class="entry" onclick={() => nav.go({ tab: 'add', missing: true })}>
      <span class="grow">Missing</span><span class="value num">{countOf(page.missing.length, 'song')}</span>
    </button>
  {/if}

  {#if library.isAdmin}
    <h2 class="heading">Importers</h2>
    {#each finder.importers as imp (imp.id)}
      <div class="entry">
        <span class="grow"><span class="cut">{imp.name}</span><span class="sub cut">{imp.base_url}</span></span>
        <button class="text-btn danger" onclick={() => void handleDeleteImporter(imp)}>Remove</button>
      </div>
    {/each}
    <button class="entry" onclick={() => { addError = null; addingOpen = true; }}>
      <span class="action">Add importer</span>
    </button>
  {/if}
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
