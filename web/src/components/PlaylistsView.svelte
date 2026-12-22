<script lang="ts">
  import { onMount } from 'svelte';
  import {
    api,
    type PlaylistSummary,
    type SmartPlaylistSummary,
    type Track,
  } from '../lib/api';
  import { formatDurationMs } from '../lib/format';
  import { player } from '../lib/player.svelte';

  interface Props {
    onToggleFavorite: (track: Track) => void;
  }

  let { onToggleFavorite }: Props = $props();

  let playlists = $state<PlaylistSummary[]>([]);
  let smartPlaylists = $state<SmartPlaylistSummary[]>([]);
  let activeKind = $state<'custom' | 'smart' | null>(null);
  let activeId = $state<string | null>(null);
  let activeTitle = $state('');
  let activeTracks = $state<Track[]>([]);

  let newName = $state('');
  let renaming = $state(false);
  let renameDraft = $state('');
  let showImport = $state(false);
  let importName = $state('');
  let importContent = $state('');
  let statusMsg = $state<string | null>(null);
  let errorMsg = $state<string | null>(null);

  async function loadLists() {
    errorMsg = null;
    try {
      const [pl, sp] = await Promise.all([api.playlists(), api.smartPlaylists()]);
      playlists = pl.playlists;
      smartPlaylists = sp.smart_playlists;
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Failed loading playlists';
    }
  }

  async function openCustom(pl: PlaylistSummary) {
    activeKind = 'custom';
    activeId = pl.id;
    activeTitle = pl.name;
    renaming = false;
    renameDraft = pl.name;
    const res = await api.getPlaylist(pl.id);
    activeTracks = res.tracks;
  }

  async function openSmart(sp: SmartPlaylistSummary) {
    activeKind = 'smart';
    activeId = sp.kind;
    activeTitle = sp.name;
    renaming = false;
    const res = await api.getSmartPlaylist(sp.kind);
    activeTracks = res.tracks;
  }

  async function handleRename(e: Event) {
    e.preventDefault();
    if (activeKind !== 'custom' || !activeId || !renameDraft.trim()) return;
    errorMsg = null;
    try {
      const nextName = renameDraft.trim();
      await api.renamePlaylist(activeId, nextName);
      activeTitle = nextName;
      renaming = false;
      statusMsg = `Renamed playlist to "${nextName}"`;
      await loadLists();
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Failed renaming playlist';
    }
  }

  async function movePlaylistCard(idx: number, delta: number) {
    const target = idx + delta;
    if (target < 0 || target >= playlists.length) return;
    const next = [...playlists];
    const [item] = next.splice(idx, 1);
    next.splice(target, 0, item);
    playlists = next;
    try {
      await api.reorderPlaylists(next.map((p) => p.id));
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Failed reordering playlists';
      await loadLists();
    }
  }

  async function handleCreate(e: Event) {
    e.preventDefault();
    if (!newName.trim()) return;
    errorMsg = null;
    try {
      await api.createPlaylist(newName.trim());
      newName = '';
      await loadLists();
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Failed creating playlist';
    }
  }

  async function handleImportM3u8(e: Event) {
    e.preventDefault();
    if (!importName.trim() || !importContent.trim()) return;
    errorMsg = null;
    try {
      const res = await api.importM3u8(importName.trim(), importContent);
      statusMsg = `Imported "${res.name}": ${res.matched} matched, ${res.unmatched} unmatched`;
      importName = '';
      importContent = '';
      showImport = false;
      await loadLists();
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'M3U8 import failed';
    }
  }

  async function handleDeletePlaylist(id: string) {
    if (!window.confirm(`Delete playlist "${activeTitle}"?`)) return;
    await api.deletePlaylist(id);
    if (activeId === id) {
      activeKind = null;
      activeId = null;
      renaming = false;
    }
    await loadLists();
  }

  async function handleRemoveTrack(trackId: string) {
    if (activeKind !== 'custom' || !activeId) return;
    await api.removePlaylistTracks(activeId, [trackId]);
    activeTracks = activeTracks.filter((t) => t.id !== trackId);
    await loadLists();
  }

  async function moveTrack(idx: number, delta: number) {
    if (activeKind !== 'custom' || !activeId) return;
    const target = idx + delta;
    if (target < 0 || target >= activeTracks.length) return;
    const next = [...activeTracks];
    const [item] = next.splice(idx, 1);
    next.splice(target, 0, item);
    activeTracks = next;
    await api.replacePlaylistTracks(
      activeId,
      next.map((t) => t.id),
    );
  }

  onMount(() => {
    void loadLists();
  });
</script>

<section class="playlists-view">
  {#if errorMsg}
    <div class="banner err">{errorMsg}</div>
  {/if}
  {#if statusMsg}
    <div class="banner info">{statusMsg}</div>
  {/if}

  {#if activeKind && activeId}
    <div class="head">
      <div>
        <button class="ghost-btn" onclick={() => { activeKind = null; activeId = null; renaming = false; }}>← All Playlists</button>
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

    {#if activeTracks.length === 0}
      <div class="empty">No tracks in this playlist yet.</div>
    {:else}
      <div class="track-list">
        {#each activeTracks as track, i (track.id)}
          <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
            <button class="track-main" onclick={() => player.playList(activeTracks, i)}>
              <div class="thumb">
                {#if track.has_cover}
                  <img src={api.coverUrl(track.id, 128)} alt="" loading="lazy" />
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
              >
                {track.is_favorite ? '♥' : '♡'}
              </button>
              <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next">↳</button>
              <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue">+Q</button>
              {#if activeKind === 'custom'}
                <button class="icon-btn" onclick={() => moveTrack(i, -1)} title="Move up">↑</button>
                <button class="icon-btn" onclick={() => moveTrack(i, 1)} title="Move down">↓</button>
                <button class="icon-btn" onclick={() => handleRemoveTrack(track.id)} title="Remove">✕</button>
              {/if}
            </div>
          </div>
        {/each}
      </div>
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
        <button class="pl-card smart" onclick={() => openSmart(sp)}>
          <div class="pl-name">{sp.name}</div>
          <div class="pl-sub">{sp.description}</div>
          <div class="pl-count">{sp.track_count} tracks</div>
        </button>
      {/each}
    </div>

    <h2>Your Playlists</h2>
    <form class="create-form" onsubmit={handleCreate}>
      <input type="text" placeholder="New playlist name..." bind:value={newName} required />
      <button type="submit" class="primary-btn">Create</button>
    </form>

    {#if showImport}
      <form class="import-box" onsubmit={handleImportM3u8}>
        <input type="text" placeholder="Playlist name" bind:value={importName} required />
        <textarea rows="5" placeholder="Paste .m3u8 contents here..." bind:value={importContent} required></textarea>
        <button type="submit" class="primary-btn">Import Playlist</button>
      </form>
    {/if}

    <div class="card-grid">
      {#each playlists as pl, i (pl.id)}
        <div class="pl-card-wrap">
          <button class="pl-card" onclick={() => openCustom(pl)}>
            <div class="pl-name">{pl.name}</div>
            <div class="pl-count">{pl.track_count} tracks</div>
          </button>
          {#if playlists.length > 1}
            <div class="pl-order">
              <button
                class="icon-btn"
                disabled={i === 0}
                onclick={() => movePlaylistCard(i, -1)}
                title="Move earlier"
              >←</button>
              <button
                class="icon-btn"
                disabled={i === playlists.length - 1}
                onclick={() => movePlaylistCard(i, 1)}
                title="Move later"
              >→</button>
            </div>
          {/if}
        </div>
      {:else}
        <div class="muted">No custom playlists yet. Create one above or import an .m3u8 file.</div>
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
  .pl-sub {
    font-size: 0.8rem;
    color: var(--text-muted);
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
  .track-list {
    display: flex;
    flex-direction: column;
    gap: 4px;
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
</style>
