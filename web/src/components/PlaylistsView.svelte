<script lang="ts">
  import { tick, untrack } from 'svelte';
  import {
    api,
    type PlaylistSummary,
    type SmartPlaylistSummary,
    type Track,
  } from '../lib/api';
  import { formatDurationMs } from '../lib/format';
  import { player } from '../lib/player.svelte';
  import VirtualList from './VirtualList.svelte';

  interface Props {
    /** Id of the open playlist or kind of the open smart playlist. */
    open: string | null;
    onOpen: (id: string | null, replace?: boolean) => void;
    onToggleFavorite: (track: Track) => void;
  }

  let { open, onOpen, onToggleFavorite }: Props = $props();

  let playlists = $state<PlaylistSummary[]>([]);
  let smartPlaylists = $state<SmartPlaylistSummary[]>([]);
  let activeKind = $state<'custom' | 'smart' | null>(null);
  let activeId = $state<string | null>(null);
  let activeTitle = $state('');
  let activeTracks = $state<Track[]>([]);
  let loadingTracks = $state(false);

  let newName = $state('');
  let renaming = $state(false);
  let renameDraft = $state('');
  let showImport = $state(false);
  let importName = $state('');
  let importContent = $state('');
  let busy = $state(false);
  let unmatchedCount = $state(0);
  let unmatchedEntries = $state<string[]>([]);
  let statusMsg = $state<string | null>(null);
  let errorMsg = $state<string | null>(null);

  let listSeq = 0;
  let openSeq = 0;
  let writes: Promise<unknown> = Promise.resolve();
  let savedTracks: Track[] = [];

  function clearMessages() {
    statusMsg = null;
    errorMsg = null;
    unmatchedCount = 0;
    unmatchedEntries = [];
  }

  function showError(err: unknown, fallback: string) {
    errorMsg = err instanceof Error ? err.message : fallback;
  }

  /** Runs playlist changes one after another, so the server ends with the last one. */
  function inOrder<T>(run: () => Promise<T>): Promise<T> {
    const result = writes.then(run);
    writes = result.catch(() => {});
    return result;
  }

  async function loadLists() {
    const seq = ++listSeq;
    try {
      const [pl, sp] = await Promise.all([api.playlists(), api.smartPlaylists()]);
      if (seq !== listSeq) return;
      playlists = pl.playlists;
      smartPlaylists = sp.smart_playlists;
    } catch (err) {
      if (seq === listSeq) showError(err, 'Failed loading playlists');
    }
  }

  /** Follows the address, so Back, Forward and reload work. */
  async function showOpen(id: string | null) {
    if (id === activeId) return;
    if (!id) {
      closeActive();
      return;
    }
    await listsReady;
    if (open !== id) return;
    const smart = smartPlaylists.find((s) => s.kind === id);
    const custom = playlists.find((p) => p.id === id);
    if (smart) await openSmart(smart);
    else if (custom) await openCustom(custom);
    else onOpen(null, true);
  }

  function leaveActive() {
    closeActive();
    onOpen(null, true);
  }

  function closeActive() {
    openSeq += 1;
    activeKind = null;
    activeId = null;
    activeTracks = [];
    loadingTracks = false;
    renaming = false;
  }

  async function loadActive(load: () => Promise<{ tracks: Track[] }>, onFailed: () => void) {
    const seq = ++openSeq;
    try {
      const res = await load();
      if (seq !== openSeq) return;
      activeTracks = res.tracks;
      savedTracks = activeTracks;
      loadingTracks = false;
    } catch (err) {
      if (seq !== openSeq) return;
      onFailed();
      showError(err, 'Failed loading playlist');
    }
  }

  async function openCustom(pl: PlaylistSummary) {
    clearMessages();
    activeKind = 'custom';
    activeId = pl.id;
    activeTitle = pl.name;
    activeTracks = [];
    loadingTracks = true;
    renaming = false;
    renameDraft = pl.name;
    await loadActive(() => inOrder(() => api.getPlaylist(pl.id)), leaveActive);
  }

  async function openSmart(sp: SmartPlaylistSummary) {
    clearMessages();
    activeKind = 'smart';
    activeId = sp.kind;
    activeTitle = sp.name;
    activeTracks = [];
    loadingTracks = true;
    renaming = false;
    await loadActive(() => api.getSmartPlaylist(sp.kind), leaveActive);
  }

  async function handleRename(e: Event) {
    e.preventDefault();
    const nextName = renameDraft.trim();
    if (activeKind !== 'custom' || !activeId || !nextName) return;
    const id = activeId;
    clearMessages();
    try {
      await api.renamePlaylist(id, nextName);
      if (activeId === id) {
        activeTitle = nextName;
        renaming = false;
      }
      statusMsg = `Renamed playlist to "${nextName}"`;
      await loadLists();
    } catch (err) {
      showError(err, 'Failed renaming playlist');
    }
  }

  /** Moving a row in the DOM drops focus, so keyboard users get it back. */
  async function keepFocus(button: HTMLButtonElement, delta: number) {
    await tick();
    const opposite = delta < 0 ? button.nextElementSibling : button.previousElementSibling;
    const target = button.disabled ? opposite : button;
    if (target instanceof HTMLButtonElement) target.focus();
  }

  function moved<T>(list: T[], idx: number, delta: number): T[] | null {
    const target = idx + delta;
    if (target < 0 || target >= list.length) return null;
    const next = [...list];
    const [item] = next.splice(idx, 1);
    next.splice(target, 0, item);
    return next;
  }

  async function movePlaylistCard(idx: number, delta: number, button: HTMLButtonElement) {
    const next = moved(playlists, idx, delta);
    if (!next) return;
    clearMessages();
    const seq = ++listSeq;
    playlists = next;
    void keepFocus(button, delta);
    const ids = next.map((p) => p.id);
    try {
      await inOrder(() => api.reorderPlaylists(ids));
    } catch (err) {
      showError(err, 'Failed reordering playlists');
    }
    if (seq === listSeq) await loadLists();
  }

  async function handleCreate(e: Event) {
    e.preventDefault();
    if (busy || !newName.trim()) return;
    busy = true;
    clearMessages();
    try {
      await api.createPlaylist(newName.trim());
      newName = '';
      await loadLists();
    } catch (err) {
      showError(err, 'Failed creating playlist');
    } finally {
      busy = false;
    }
  }

  async function handleImportM3u8(e: Event) {
    e.preventDefault();
    if (busy || !importName.trim() || !importContent.trim()) return;
    busy = true;
    clearMessages();
    try {
      const res = await api.importM3u8(importName.trim(), importContent);
      statusMsg = `Imported "${res.name}": ${res.matched} matched, ${res.unmatched} unmatched`;
      unmatchedCount = res.unmatched;
      unmatchedEntries = res.unmatched_entries ?? [];
      importName = '';
      importContent = '';
      showImport = false;
      await loadLists();
    } catch (err) {
      showError(err, 'M3U8 import failed');
    } finally {
      busy = false;
    }
  }

  async function handleDeletePlaylist(id: string) {
    if (!window.confirm(`Delete playlist "${activeTitle}"?`)) return;
    clearMessages();
    try {
      await inOrder(() => api.deletePlaylist(id));
      if (activeId === id) leaveActive();
      await loadLists();
    } catch (err) {
      showError(err, 'Failed deleting playlist');
    }
  }

  /** Shows a change at once and saves it. If saving fails, the saved state comes back. */
  async function saveActive(
    next: Track[],
    save: (id: string) => Promise<{ skipped?: string[] } | void>,
    fallback: string,
  ) {
    const id = activeId;
    if (activeKind !== 'custom' || !id) return;
    clearMessages();
    activeTracks = next;
    let failed: unknown = null;
    try {
      const res = await inOrder(() => save(id));
      if (activeId !== id) return;
      savedTracks = next;
      if (!res?.skipped?.length) return;
    } catch (err) {
      if (activeId !== id) {
        showError(err, fallback);
        return;
      }
      failed = err;
    }
    await loadActive(
      () => inOrder(() => api.getPlaylist(id)),
      () => { activeTracks = savedTracks; },
    );
    if (failed) showError(failed, fallback);
  }

  async function handleRemoveTrack(trackId: string) {
    await saveActive(
      activeTracks.filter((t) => t.id !== trackId),
      (id) => api.removePlaylistTracks(id, [trackId]),
      'Failed removing track',
    );
    await loadLists();
  }

  async function moveTrack(idx: number, delta: number, button: HTMLButtonElement) {
    const next = moved(activeTracks, idx, delta);
    if (!next) return;
    const ids = next.map((t) => t.id);
    const saving = saveActive(
      next,
      (id) => api.replacePlaylistTracks(id, ids),
      'Failed reordering tracks',
    );
    void keepFocus(button, delta);
    await saving;
  }

  const listsReady = loadLists();

  $effect(() => {
    const id = open;
    untrack(() => void showOpen(id));
  });
</script>

<section class="playlists-view">
  {#if errorMsg}
    <div class="banner err" role="alert">{errorMsg}</div>
  {/if}
  {#if statusMsg}
    <div class="banner info" role="status">{statusMsg}</div>
  {/if}

  {#if activeKind && activeId}
    <div class="head">
      <div>
        <button class="ghost-btn" onclick={() => onOpen(null)}>← All Playlists</button>
        {#if renaming && activeKind === 'custom'}
          <form class="rename-form" onsubmit={handleRename}>
            <input type="text" bind:value={renameDraft} required />
            <button type="submit" class="primary-btn">Save</button>
            <button type="button" class="ghost-btn" onclick={() => { renaming = false; }}>Cancel</button>
          </form>
        {:else}
          <h1>{activeTitle}</h1>
        {/if}
      </div>
      <div class="actions">
        {#if activeTracks.length > 0}
          <button class="ghost-btn" onclick={() => player.playShuffled(activeTracks)}>Shuffle</button>
          <button class="primary-btn" onclick={() => player.playList(activeTracks, 0)}>Play All</button>
        {/if}
        {#if activeKind === 'custom' && !renaming}
          <button
            class="ghost-btn"
            onclick={() => {
              renameDraft = activeTitle;
              renaming = true;
            }}
          >Rename</button>
          <button class="ghost-btn danger" onclick={() => handleDeletePlaylist(activeId!)}>Delete</button>
        {/if}
      </div>
    </div>

    {#if loadingTracks}
      <div class="empty">Loading...</div>
    {:else if activeTracks.length === 0}
      <div class="empty">Empty playlist.</div>
    {:else}
      <VirtualList items={activeTracks} key={(t) => t.id} rowHeight={50} gap={4}>
        {#snippet children(track, i)}
          <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
            <button class="track-main" onclick={() => player.playList(activeTracks, i)}>
              <div class="thumb">
                {#if track.has_cover}
                  <img src={api.coverUrl(track.id, 128, track.cover_hash)} alt="" loading="lazy" />
                {:else}
                  <span>♪</span>
                {/if}
              </div>
              <div class="meta">
                <div class="title">{track.title}</div>
                <div class="sub">{track.artist}{track.album ? ` · ${track.album}` : ''}</div>
              </div>
              <span class="dur">{formatDurationMs(track.duration_ms)}</span>
            </button>
            <div class="row-actions">
              <button
                class={['icon-btn', { fav: track.is_favorite }]}
                onclick={() => onToggleFavorite(track)}
                title="Favorite"
                aria-label="Favorite"
                aria-pressed={track.is_favorite}
              >
                {track.is_favorite ? '♥' : '♡'}
              </button>
              <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next" aria-label="Play next">↳</button>
              <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue" aria-label="Add to queue">+Q</button>
              {#if activeKind === 'custom'}
                <button
                  class="icon-btn"
                  disabled={i === 0}
                  onclick={(e) => moveTrack(i, -1, e.currentTarget)}
                  title="Move up"
                  aria-label="Move up"
                >↑</button>
                <button
                  class="icon-btn"
                  disabled={i === activeTracks.length - 1}
                  onclick={(e) => moveTrack(i, 1, e.currentTarget)}
                  title="Move down"
                  aria-label="Move down"
                >↓</button>
                <button class="icon-btn" onclick={() => handleRemoveTrack(track.id)} title="Remove" aria-label="Remove">✕</button>
              {/if}
            </div>
          </div>
        {/snippet}
      </VirtualList>
    {/if}
  {:else}
    <div class="head">
      <h1>Playlists</h1>
      <button class="ghost-btn" onclick={() => { showImport = !showImport; }}>
        {showImport ? 'Close Import' : 'Import .m3u8'}
      </button>
    </div>

    <h2>Smart Playlists</h2>
    <div class="card-grid">
      {#each smartPlaylists as sp (sp.kind)}
        <button class="pl-card smart" onclick={() => onOpen(sp.kind)}>
          <div class="pl-name">{sp.name}</div>
          <div class="pl-count">{sp.track_count} tracks</div>
        </button>
      {/each}
    </div>

    <h2>Your Playlists</h2>
    <form class="create-form" onsubmit={handleCreate}>
      <input type="text" placeholder="New playlist name..." bind:value={newName} required />
      <button type="submit" class="primary-btn" disabled={busy}>Create</button>
    </form>

    {#if showImport}
      <form class="import-box" onsubmit={handleImportM3u8}>
        <input type="text" placeholder="Playlist name" bind:value={importName} required />
        <textarea rows="5" placeholder=".m3u8 contents" bind:value={importContent} required></textarea>
        <button type="submit" class="primary-btn" disabled={busy}>Import</button>
      </form>
    {/if}

    {#if unmatchedEntries.length > 0}
      <div class="import-box">
        <div class="pl-name">Unmatched ({unmatchedCount})</div>
        <ul class="unmatched">
          {#each unmatchedEntries as entry, i (i)}
            <li>{entry}</li>
          {/each}
        </ul>
      </div>
    {/if}

    <div class="card-grid">
      {#each playlists as pl, i (pl.id)}
        <div class="pl-card-wrap">
          <button class="pl-card" onclick={() => onOpen(pl.id)}>
            <div class="pl-name">{pl.name}</div>
            <div class="pl-count">{pl.track_count} tracks</div>
          </button>
          {#if playlists.length > 1}
            <div class="pl-order">
              <button
                class="icon-btn"
                disabled={i === 0}
                onclick={(e) => movePlaylistCard(i, -1, e.currentTarget)}
                title="Move earlier"
                aria-label="Move earlier"
              >←</button>
              <button
                class="icon-btn"
                disabled={i === playlists.length - 1}
                onclick={(e) => movePlaylistCard(i, 1, e.currentTarget)}
                title="Move later"
                aria-label="Move later"
              >→</button>
            </div>
          {/if}
        </div>
      {:else}
        <div class="muted">No playlists yet.</div>
      {/each}
    </div>
  {/if}
</section>

<style>
  .playlists-view {
    display: flex;
    flex-direction: column;
    gap: 14px;
  }
  .head {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 12px;
  }
  h1 {
    margin: 4px 0 0;
    font-size: 1.65rem;
  }
  h2 {
    margin: 12px 0 4px;
    font-size: 0.95rem;
    text-transform: uppercase;
    letter-spacing: 0.06em;
    color: var(--text-muted);
  }
  .actions {
    display: flex;
    gap: 8px;
  }
  .card-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(210px, 1fr));
    gap: 12px;
  }
  .pl-card-wrap {
    position: relative;
    display: flex;
    flex-direction: column;
  }
  .pl-card-wrap .pl-card {
    flex: 1;
  }
  .pl-order {
    position: absolute;
    top: 8px;
    right: 8px;
    display: flex;
    gap: 2px;
  }
  .rename-form {
    display: flex;
    gap: 8px;
    align-items: center;
    margin-top: 6px;
  }
  .pl-card {
    all: unset;
    cursor: pointer;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 16px;
    display: flex;
    flex-direction: column;
    gap: 6px;
    transition: background 120ms ease, border-color 120ms ease;
  }
  .pl-card:hover {
    background: var(--bg-hover);
    border-color: var(--accent-soft);
  }
  .pl-card.smart {
    background: linear-gradient(145deg, var(--accent-soft), var(--bg-elevated) 60%);
  }
  .pl-name {
    font-weight: 700;
    font-size: 0.98rem;
  }
  .pl-count {
    font-family: var(--font-mono);
    font-size: 0.78rem;
    color: var(--accent);
    margin-top: 4px;
  }
  .create-form {
    display: grid;
    grid-template-columns: 1fr auto;
    gap: 10px;
    max-width: 460px;
  }
  .import-box {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 14px;
    display: flex;
    flex-direction: column;
    gap: 10px;
    max-width: 560px;
  }
  .unmatched {
    margin: 0;
    padding: 0;
    list-style: none;
    max-height: 240px;
    overflow-y: auto;
    font-family: var(--font-mono);
    font-size: 0.78rem;
    color: var(--text-muted);
    overflow-wrap: anywhere;
  }
  .unmatched li {
    padding: 3px 0;
  }
  input,
  textarea {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    color: var(--text);
    padding: 9px 12px;
    border-radius: 9px;
    font-family: inherit;
    font-size: 0.88rem;
  }
  .track-row {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 6px 10px;
    border-radius: 10px;
  }
  .track-row:hover {
    background: var(--bg-hover);
  }
  .track-row.playing {
    background: var(--accent-soft);
  }
  .track-main {
    all: unset;
    cursor: pointer;
    flex: 1;
    display: flex;
    align-items: center;
    gap: 12px;
    min-width: 0;
  }
  .thumb {
    width: 38px;
    height: 38px;
    border-radius: 7px;
    background: var(--bg-hover);
    display: grid;
    place-items: center;
    overflow: hidden;
    flex-shrink: 0;
  }
  .thumb img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .meta {
    min-width: 0;
    flex: 1;
  }
  .title {
    font-weight: 500;
    font-size: 0.92rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .sub {
    font-size: 0.78rem;
    color: var(--text-muted);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .dur {
    font-family: var(--font-mono);
    font-size: 0.8rem;
    color: var(--text-muted);
  }
  .row-actions {
    display: flex;
    gap: 4px;
  }
  .icon-btn {
    all: unset;
    cursor: pointer;
    padding: 4px 6px;
    border-radius: 6px;
    color: var(--text-muted);
  }
  .icon-btn:hover {
    color: var(--text);
    background: var(--bg-elevated);
  }
  .icon-btn:disabled {
    opacity: 0.35;
    cursor: default;
  }
  .icon-btn:focus-visible,
  .track-main:focus-visible,
  .pl-card:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }
  .icon-btn.fav {
    color: #fb7185;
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
    padding: 7px 12px;
    border-radius: 8px;
    font-size: 0.84rem;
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
  .empty,
  .muted {
    color: var(--text-muted);
    font-size: 0.88rem;
  }
  @media (max-width: 640px) {
    .head,
    .actions,
    .rename-form {
      flex-wrap: wrap;
    }
  }
</style>
