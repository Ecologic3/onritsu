<script lang="ts">
  import { onMount } from 'svelte';
  import { api, errorLabel, type ClearableTrackField, type Track } from '../lib/api';

  // The server takes 12 MiB per request. Base64 adds a third, the tags need a little too.
  const MAX_COVER_BYTES = ((12 * 1024 - 64) * 1024 * 3) / 4;
  const SHRUNK_COVER_PX = 2048;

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
  let trackNumber = $state<number | null>(null);
  let discNumber = $state<number | null>(null);
  let year = $state<number | null>(null);
  let genre = $state('');
  let coverBase64 = $state<string | undefined>(undefined);
  let coverMime = $state<string | undefined>(undefined);
  let coverBusy = $state(false);
  let coverInput: HTMLInputElement | null = $state(null);
  let clearCover = $state(false);
  let dialogEl: HTMLElement | null = $state(null);
  let coverSeq = 0;
  let saving = $state(false);
  let deleting = $state(false);
  let error = $state<string | null>(null);

  $effect(() => {
    title = track.title;
    artist = track.artist;
    albumArtist = track.album_artist ?? '';
    album = track.album ?? '';
    trackNumber = track.track_number;
    discNumber = track.disc_number;
    year = track.year;
    genre = track.genre ?? '';
    clearCover = false;
    dropCover();
  });

  function dropCover() {
    coverSeq += 1;
    coverBase64 = undefined;
    coverMime = undefined;
    coverBusy = false;
    if (coverInput) coverInput.value = '';
  }

  async function shrinkCover(file: File): Promise<Blob | null> {
    const bitmap = await createImageBitmap(file);
    const scale = Math.min(1, SHRUNK_COVER_PX / Math.max(bitmap.width, bitmap.height));
    const canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(bitmap.width * scale));
    canvas.height = Math.max(1, Math.round(bitmap.height * scale));
    canvas.getContext('2d')?.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
    bitmap.close();
    return new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.9));
  }

  function readDataUrl(blob: Blob): Promise<string> {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result));
      reader.onerror = () => reject(reader.error);
      reader.readAsDataURL(blob);
    });
  }

  async function handleCoverFile(e: Event) {
    const file = (e.currentTarget as HTMLInputElement).files?.[0];
    if (!file) {
      dropCover();
      return;
    }
    const seq = ++coverSeq;
    coverBase64 = undefined;
    clearCover = false;
    coverBusy = true;
    error = null;
    try {
      const cover = file.size > MAX_COVER_BYTES ? await shrinkCover(file) : file;
      const data = cover && cover.size <= MAX_COVER_BYTES ? await readDataUrl(cover) : null;
      if (seq !== coverSeq) return;
      if (cover && data) {
        coverBase64 = data;
        coverMime = cover.type || 'image/jpeg';
        coverBusy = false;
      } else {
        dropCover();
        error = 'Cover is too large';
      }
    } catch {
      if (seq !== coverSeq) return;
      dropCover();
      error = errorLabel('invalid_cover_image');
    }
  }

  async function handleSave(e: Event) {
    e.preventDefault();
    if (saving || deleting || coverBusy) return;
    saving = true;
    error = null;
    const clearable = {
      album: album.trim() || undefined,
      album_artist: albumArtist.trim() || undefined,
      genre: genre.trim() || undefined,
      year: year ?? undefined,
      track_number: trackNumber ?? undefined,
      disc_number: discNumber ?? undefined,
    };
    const fields = Object.keys(clearable) as ClearableTrackField[];
    try {
      const updated = await api.patchTrack(track.id, {
        title: title.trim() || undefined,
        artist: artist.trim() || undefined,
        ...clearable,
        clear_fields: fields.filter((f) => clearable[f] === undefined && track[f] !== null),
        cover_base64: coverBase64,
        cover_mime: coverMime,
        clear_cover: clearCover,
      });
      onSaved(updated);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed saving tags';
      dialogEl?.focus();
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
      dialogEl?.focus();
    } finally {
      deleting = false;
    }
  }

  function handleKeydown(e: KeyboardEvent) {
    // Keeps the player shortcuts of the page behind the dialog quiet.
    e.stopPropagation();
    if (e.isComposing) return;
    if (e.key === 'Escape') {
      onClose();
      return;
    }
    if (e.key !== 'Tab' || !dialogEl) return;
    const items = dialogEl.querySelectorAll<HTMLElement>('button:enabled, input:enabled');
    const first = items[0];
    const last = items[items.length - 1];
    const active = document.activeElement;
    if (e.shiftKey && (active === first || active === dialogEl)) {
      e.preventDefault();
      last?.focus();
    } else if (!e.shiftKey && active === last) {
      e.preventDefault();
      first?.focus();
    }
  }

  onMount(() => {
    const opener = document.activeElement;
    dialogEl?.focus();
    return () => {
      if (opener instanceof HTMLElement && opener.isConnected) opener.focus();
    };
  });
</script>

<div
  class="backdrop"
  bind:this={dialogEl}
  role="dialog"
  aria-modal="true"
  aria-labelledby="tag-editor-title"
  tabindex="-1"
  onkeydown={handleKeydown}
>
  <div class="modal">
    <div class="head">
      <h2 id="tag-editor-title">Edit Tags</h2>
      <button type="button" class="close" onclick={onClose} aria-label="Close">✕</button>
    </div>

    {#if error}
      <div class="err" role="alert">{error}</div>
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
          <span>Cover Art</span>
          <input
            bind:this={coverInput}
            type="file"
            accept="image/jpeg,image/png,image/webp"
            onchange={handleCoverFile}
          />
        </label>
        <label class="check-row">
          <input
            type="checkbox"
            bind:checked={clearCover}
            onchange={() => { if (clearCover) dropCover(); }}
          />
          <span>Remove cover</span>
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
          <button type="submit" class="primary" disabled={saving || deleting || coverBusy}>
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
    outline: none;
  }
  .modal {
    width: 100%;
    max-width: 500px;
    max-height: 100%;
    overflow-y: auto;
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
  .close:focus-visible {
    outline: 2px solid var(--accent);
    border-radius: 6px;
  }
  .err {
    padding: 9px 12px;
    border-radius: 8px;
    background: var(--danger-bg);
    color: var(--danger);
    font-size: 0.84rem;
  }
  .form {
    display: flex;
    flex-direction: column;
    gap: 11px;
  }
  .two {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
  }
  .three {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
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
    width: 100%;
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
    border: 1px solid var(--danger-border);
    background: transparent;
    color: var(--danger);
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
