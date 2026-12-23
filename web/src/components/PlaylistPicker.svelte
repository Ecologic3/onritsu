<script lang="ts">
  import { onMount } from 'svelte';
  import { addToPlaylist } from '../lib/addToPlaylist';
  import { api, type PlaylistSummary, type Track } from '../lib/api';
  import { dialog } from '../lib/dialog';

  interface Props {
    tracks: Track[];
    onAdded: (msg: string) => void;
    onClose: () => void;
  }

  let { tracks, onAdded, onClose }: Props = $props();

  let playlists = $state<PlaylistSummary[]>([]);
  let loading = $state(true);
  let newName = $state('');
  let busy = $state(false);
  let error = $state<string | null>(null);

  const label = $derived(tracks.length === 1 ? `"${tracks[0].title}"` : `${tracks.length} tracks`);

  async function add(playlist: PlaylistSummary) {
    const added = await addToPlaylist(playlist.id, tracks);
    if (added === 0) onAdded(`${label} already in "${playlist.name}"`);
    else if (added < tracks.length) {
      onAdded(`Added ${added} of ${tracks.length} tracks to "${playlist.name}"`);
    } else onAdded(`Added ${label} to "${playlist.name}"`);
  }

  async function pick(playlist: PlaylistSummary) {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await add(playlist);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed adding to playlist';
    } finally {
      busy = false;
    }
  }

  async function handleCreate(e: Event) {
    e.preventDefault();
    if (busy || !newName.trim()) return;
    busy = true;
    error = null;
    try {
      const { playlist } = await api.createPlaylist(newName.trim());
      playlists = [...playlists, playlist];
      newName = '';
      await add(playlist);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed creating playlist';
    } finally {
      busy = false;
    }
  }

  onMount(async () => {
    try {
      playlists = (await api.playlists()).playlists;
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed loading playlists';
    } finally {
      loading = false;
    }
  });
</script>

<div class="modal-backdrop">
  <div
    class="modal"
    role="dialog"
    aria-modal="true"
    aria-labelledby="picker-title"
    {@attach dialog(() => onClose())}
  >
    <h3 id="picker-title">Add {label} to playlist</h3>
    {#if error}
      <div class="err" role="alert">{error}</div>
    {/if}
    <div class="modal-list">
      {#each playlists as pl (pl.id)}
        <button class="ghost-btn" disabled={busy} onclick={() => void pick(pl)}>
          {pl.name} ({pl.track_count})
        </button>
      {:else}
        {#if !loading && !error}<div class="muted">No playlists yet.</div>{/if}
      {/each}
    </div>
    <form class="create-form" onsubmit={handleCreate}>
      <input type="text" placeholder="New playlist name..." bind:value={newName} required />
      <button type="submit" class="primary-btn" disabled={busy}>Create</button>
    </form>
    <button class="ghost-btn" onclick={onClose}>Cancel</button>
  </div>
</div>

<style>
  .modal-backdrop {
    position: fixed;
    inset: 0;
    background: rgba(0, 0, 0, 0.65);
    display: grid;
    place-items: center;
    z-index: 60;
    padding: 20px;
  }
  .modal {
    width: 100%;
    max-width: 360px;
    max-height: 100%;
    display: flex;
    flex-direction: column;
    gap: 12px;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 16px 18px;
    outline: none;
  }
  h3 {
    margin: 0;
    font-size: 1rem;
    overflow-wrap: anywhere;
  }
  .modal-list {
    display: flex;
    flex-direction: column;
    gap: 6px;
    min-height: 0;
    overflow-y: auto;
  }
  .modal-list .ghost-btn {
    flex-shrink: 0;
  }
  .create-form {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 8px;
  }
  input {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    color: var(--text);
    padding: 9px 12px;
    border-radius: 9px;
    font-family: inherit;
    font-size: 0.88rem;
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
  .ghost-btn:hover {
    background: var(--bg-hover);
  }
  .err {
    padding: 8px 12px;
    border-radius: 9px;
    font-size: 0.86rem;
    background: var(--danger-bg);
    color: var(--danger);
  }
  .muted {
    font-size: 0.8rem;
    color: var(--text-muted);
  }
</style>
