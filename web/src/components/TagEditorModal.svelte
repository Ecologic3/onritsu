<script lang="ts">
  import { untrack } from 'svelte';
  import { api, errorLabel, type ClearableTrackField, type Track } from '../lib/api';
  import { tagError, type NumberField } from '../lib/tags';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';
  import SwitchRow from './SwitchRow.svelte';

  // The server takes 12 MiB per request. Base64 adds a third, the tags need a little too.
  const MAX_COVER_BYTES = ((12 * 1024 - 64) * 1024 * 3) / 4;
  const SHRUNK_COVER_PX = 2048;

  interface Props {
    track: Track;
    onSaved: (updated: Track) => void;
    onDeleted: (trackId: string) => void;
    onClose: () => void;
  }

  let { track, onSaved, onDeleted, onClose }: Props = $props();

  let title = $state(untrack(() => track.title));
  let artist = $state(untrack(() => track.artist));
  let albumArtist = $state('');
  let album = $state('');
  let trackNumber = $state<number | null>(null);
  let discNumber = $state<number | null>(null);
  let year = $state<number | null>(null);
  let genre = $state('');
  let coverBase64 = $state<string | undefined>(undefined);
  let coverMime = $state<string | undefined>(undefined);
  let coverName = $state('');
  let coverBusy = $state(false);
  let coverInput: HTMLInputElement | null = $state(null);
  let clearCover = $state(false);
  let coverSeq = 0;
  let saving = $state(false);
  let deleting = $state(false);
  let error = $state<string | null>(null);
  /** Number fields without a valid number. What they hold reads as empty. */
  let broken = $state.raw<Partial<Record<NumberField, boolean>>>({});
  const invalid = $derived(tagError(title, artist, broken));

  $effect(() => {
    title = track.title;
    artist = track.artist;
    albumArtist = track.album_artist ?? '';
    album = track.album ?? '';
    trackNumber = track.track_number;
    discNumber = track.disc_number;
    year = track.year;
    genre = track.genre ?? '';
    broken = {};
    clearCover = false;
    dropCover();
  });

  function check(field: NumberField, input: HTMLInputElement) {
    broken = { ...broken, [field]: !input.validity.valid };
  }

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
        coverName = file.name;
        coverBusy = false;
      } else {
        dropCover();
        error = errorLabel('cover_too_large');
      }
    } catch {
      if (seq !== coverSeq) return;
      dropCover();
      error = errorLabel('invalid_cover_image');
    }
  }

  async function handleSave() {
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
    } finally {
      saving = false;
    }
  }

  async function handleDelete() {
    if (!(await ui.confirm(`Delete the file of "${track.title}"?`, 'Delete'))) return;
    deleting = true;
    error = null;
    try {
      await api.deleteTrack(track.id);
      onDeleted(track.id);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed deleting the file';
    } finally {
      deleting = false;
    }
  }
</script>

<Dialog title="Edit tags" {onClose} onSubmit={() => void handleSave()}>
  {#if invalid ?? error}<div class="fail" role="alert">{invalid ?? error}</div>{/if}
  <label class="field">Title<input type="text" bind:value={title} required /></label>
  <label class="field">Artist<input type="text" bind:value={artist} required /></label>
  <label class="field">Album<input type="text" bind:value={album} /></label>
  <label class="field">Album artist<input type="text" bind:value={albumArtist} /></label>
  <label class="field">Genre<input type="text" bind:value={genre} /></label>
  <div class="three">
    <label class="field">
      Year
      <input type="number" min="1000" max="9999" bind:value={year} oninput={(e) => check('year', e.currentTarget)} />
    </label>
    <label class="field">
      Track
      <input type="number" min="0" bind:value={trackNumber} oninput={(e) => check('track', e.currentTarget)} />
    </label>
    <label class="field">
      Disc
      <input type="number" min="0" bind:value={discNumber} oninput={(e) => check('disc', e.currentTarget)} />
    </label>
  </div>
  <div class="flat">
    <button type="button" class="entry" onclick={() => coverInput?.click()}>
      <span class="grow">Cover</span>
      <span class="value cut">{coverBusy ? 'Reading' : coverBase64 ? coverName : 'Choose file'}</span>
    </button>
    <input
      bind:this={coverInput}
      hidden
      type="file"
      accept="image/jpeg,image/png,image/webp"
      onchange={handleCoverFile}
    />
    {#if track.has_cover}
      <SwitchRow
        label="Remove cover"
        checked={clearCover}
        onChange={(on) => {
          clearCover = on;
          if (on) dropCover();
        }}
      />
    {/if}
  </div>
  {#snippet actions()}
    <button type="button" class="text-btn danger delete" disabled={saving || deleting} onclick={() => void handleDelete()}>
      Delete file
    </button>
    <button type="button" class="text-btn quiet" onclick={onClose}>Cancel</button>
    <button type="submit" class="text-btn" disabled={saving || deleting || coverBusy || invalid !== null}>
      {saving ? 'Saving' : 'Save'}
    </button>
  {/snippet}
</Dialog>

<style>
  .three {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 14px;
  }
  .flat {
    --inset: 0px;
  }
  .delete {
    margin-inline-end: auto;
  }
</style>
