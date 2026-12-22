<script lang="ts">
  import { api, type Track } from '../lib/api';

  interface Props {
    track: Track;
    onSaved: (updated: Track) => void;
    onDeleted?: (trackId: string) => void;
    onClose: () => void;
  }

  let { track, onSaved, onDeleted, onClose }: Props = $props();

  let title = $state('');
  let artist = $state('');
  let albumArtist = $state('');
  let album = $state('');
  let trackNumber = $state('');
  let discNumber = $state('');
  let year = $state('');
  let genre = $state('');
  let coverBase64 = $state<string | undefined>(undefined);
  let coverMime = $state<string | undefined>(undefined);
  let clearCover = $state(false);
  let saving = $state(false);
  let deleting = $state(false);
  let error = $state<string | null>(null);

  $effect(() => {
    title = track.title;
    artist = track.artist;
    albumArtist = track.album_artist ?? '';
    album = track.album ?? '';
    trackNumber = track.track_number != null ? String(track.track_number) : '';
    discNumber = track.disc_number != null ? String(track.disc_number) : '';
    year = track.year != null ? String(track.year) : '';
    genre = track.genre ?? '';
    coverBase64 = undefined;
    coverMime = undefined;
    clearCover = false;
  });

  function handleCoverFile(e: Event) {
    const input = e.currentTarget as HTMLInputElement;
    const file = input.files?.[0];
    if (!file) return;
    coverMime = file.type || 'image/jpeg';
    clearCover = false;
    const reader = new FileReader();
    reader.onload = () => {
      if (typeof reader.result === 'string') {
        coverBase64 = reader.result;
      }
    };
    reader.readAsDataURL(file);
  }

  async function handleSave(e: Event) {
    e.preventDefault();
    saving = true;
    error = null;
    try {
      const updated = await api.patchTrack(track.id, {
        title: title.trim() || undefined,
        artist: artist.trim() || undefined,
        album_artist: albumArtist.trim(),
        album: album.trim(),
        track_number: trackNumber ? Number(trackNumber) : undefined,
        disc_number: discNumber ? Number(discNumber) : undefined,
        year: year ? Number(year) : undefined,
        genre: genre.trim(),
        cover_base64: coverBase64,
        cover_mime: coverMime,
        clear_cover: clearCover,
      });
      onSaved(updated);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed saving tags';
    } finally {
      saving = false;
    }
  }

  async function handleDelete() {
    if (!onDeleted) return;
    if (!window.confirm(`Permanently delete "${track.title}" from disk and library?`)) {
      return;
    }
    deleting = true;
    error = null;
    try {
      await api.deleteTrack(track.id);
      onDeleted(track.id);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed deleting track';
    } finally {
      deleting = false;
    }
  }
</script>

<div class="backdrop">
  <div class="modal">
    <div class="head">
      <h2>Edit Track Tags</h2>
      <button class="close" onclick={onClose}>✕</button>
    </div>
    <p class="sub">Changes are written straight back into the audio file on disk.</p>

    {#if error}
      <div class="err">{error}</div>
    {/if}

    <form onsubmit={handleSave} class="form">
      <label>
        <span>Title</span>
        <input type="text" bind:value={title} required />
      </label>
      <div class="two">
        <label>
          <span>Artist</span>
          <input type="text" bind:value={artist} required />
        </label>
        <label>
          <span>Album Artist</span>
          <input type="text" bind:value={albumArtist} />
        </label>
      </div>
      <div class="two">
        <label>
          <span>Album</span>
          <input type="text" bind:value={album} />
        </label>
        <label>
          <span>Genre</span>
          <input type="text" bind:value={genre} />
        </label>
      </div>
      <div class="three">
        <label>
          <span>Track #</span>
          <input type="number" min="0" bind:value={trackNumber} />
        </label>
        <label>
          <span>Disc #</span>
          <input type="number" min="0" bind:value={discNumber} />
        </label>
        <label>
          <span>Year</span>
          <input type="number" min="0" max="2999" bind:value={year} />
        </label>
      </div>

      <div class="cover-row">
        <label class="file-label">
          <span>Replace Cover Art (JPG/PNG/WebP)</span>
          <input type="file" accept="image/jpeg,image/png,image/webp" onchange={handleCoverFile} />
        </label>
        <label class="check-row">
          <input type="checkbox" bind:checked={clearCover} />
          <span>Remove embedded cover</span>
        </label>
      </div>

      <div class="actions">
        {#if onDeleted}
          <button
            type="button"
            class="danger-btn"
            disabled={saving || deleting}
            onclick={handleDelete}
          >
            {deleting ? 'Deleting...' : 'Delete File'}
          </button>
        {/if}
        <div class="actions-right">
          <button type="button" class="ghost" onclick={onClose}>Cancel</button>
          <button type="submit" class="primary" disabled={saving || deleting}>
            {saving ? 'Writing file...' : 'Save Tags'}
          </button>
        </div>
      </div>
    </form>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    background: rgba(0, 0, 0, 0.7);
    display: grid;
    place-items: center;
    padding: 20px;
    z-index: 70;
  }
  .modal {
    width: 100%;
    max-width: 500px;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: 14px;
    padding: 22px;
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .head {
    display: flex;
    justify-content: space-between;
    align-items: center;
  }
  h2 {
    margin: 0;
    font-size: 1.15rem;
  }
  .close {
    all: unset;
    cursor: pointer;
    color: var(--text-muted);
    padding: 4px 8px;
  }
  .sub {
    margin: 0;
    font-size: 0.82rem;
    color: var(--text-muted);
  }
  .err {
    padding: 9px 12px;
    border-radius: 8px;
    background: rgba(248, 113, 113, 0.14);
    color: #fca5a5;
    font-size: 0.84rem;
  }
  .form {
    display: flex;
    flex-direction: column;
    gap: 11px;
  }
  .two {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 10px;
  }
  .three {
    display: grid;
    grid-template-columns: 1fr 1fr 1fr;
    gap: 10px;
  }
  label {
    display: flex;
    flex-direction: column;
    gap: 5px;
    font-size: 0.78rem;
    color: var(--text-muted);
  }
  input[type='text'],
  input[type='number'] {
    background: var(--bg);
    border: 1px solid var(--border);
    color: var(--text);
    padding: 8px 10px;
    border-radius: 8px;
    font-size: 0.88rem;
  }
  .cover-row {
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding-top: 4px;
  }
  .check-row {
    flex-direction: row;
    align-items: center;
    gap: 8px;
  }
  .actions {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 10px;
    margin-top: 8px;
  }
  .actions-right {
    display: flex;
    gap: 10px;
    margin-left: auto;
  }
  .danger-btn {
    border: 1px solid rgba(248, 113, 113, 0.4);
    background: transparent;
    color: #fca5a5;
    cursor: pointer;
    padding: 9px 13px;
    border-radius: 9px;
  }
  .primary {
    border: none;
    cursor: pointer;
    background: var(--accent);
    color: #091018;
    font-weight: 700;
    padding: 9px 16px;
    border-radius: 9px;
  }
  .ghost {
    border: 1px solid var(--border);
    background: transparent;
    color: var(--text);
    cursor: pointer;
    padding: 9px 14px;
    border-radius: 9px;
  }
</style>
