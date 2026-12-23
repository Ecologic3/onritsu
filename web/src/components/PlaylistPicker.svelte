<script lang="ts">
  import { addToPlaylist } from '../lib/addToPlaylist';
  import type { PlaylistSummary, Track } from '../lib/api';
  import { library } from '../lib/library.svelte';
  import { page } from '../lib/page.svelte';
  import { countOf } from '../lib/songs';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';
  import Icon from './Icon.svelte';

  interface Props {
    tracks: Track[];
    onClose: () => void;
  }

  let { tracks, onClose }: Props = $props();

  let busy = $state(false);

  function done(name: string, added: number) {
    const songs = countOf(tracks.length, 'song');
    if (added === 0) ui.say(`Already in "${name}"`);
    else if (added < tracks.length) ui.say(`Added ${added} of ${songs} to "${name}"`);
    else ui.say(`Added ${songs} to "${name}"`);
    onClose();
  }

  async function pick(playlist: PlaylistSummary) {
    if (busy) return;
    busy = true;
    try {
      const added = await library.inOrder(() => addToPlaylist(playlist.id, tracks));
      done(playlist.name, added);
      if (page.route.playlist === playlist.id) void page.load();
      await library.loadPlaylists();
    } catch (err) {
      ui.fail(err, 'Failed adding to the playlist');
    } finally {
      busy = false;
    }
  }

  async function create() {
    const name = await ui.prompt('New playlist', 'Create');
    if (!name || busy) return;
    busy = true;
    try {
      const playlist = await library.createPlaylist(name, tracks);
      done(playlist.name, tracks.length);
    } catch (err) {
      ui.fail(err, 'Failed creating the playlist');
    } finally {
      busy = false;
    }
  }
</script>

<Dialog title="Add to playlist" {onClose}>
  <div class="list">
    {#each library.playlists as playlist (playlist.id)}
      <button type="button" class="entry" disabled={busy} onclick={() => void pick(playlist)}>
        <Icon name="list" />
        <span class="grow cut">{playlist.name}</span>
        <span class="value num">{playlist.track_count}</span>
      </button>
    {/each}
    <button type="button" class="entry" disabled={busy} onclick={() => void create()}>
      <Icon name="plus" />
      <span class="grow">New playlist</span>
    </button>
  </div>
  {#snippet actions()}
    <button type="button" class="text-btn quiet" onclick={onClose}>Cancel</button>
  {/snippet}
</Dialog>

<style>
  .list {
    --icon: 19px;
    margin-inline: -20px;
  }
  .list :global(svg) {
    color: var(--muted);
  }
</style>
