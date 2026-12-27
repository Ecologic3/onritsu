<script lang="ts">
  import { untrack } from 'svelte';
  import type { WantedSong } from '../lib/api';
  import { finder } from '../lib/finder.svelte';
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import { countOf } from '../lib/songs';
  import { ui } from '../lib/ui.svelte';
  import Row from './Row.svelte';
  import VirtualList from './VirtualList.svelte';

  $effect(() => untrack(() => {
    if (!finder.ready) void finder.load(true);
  }));

  function find(song: WantedSong) {
    finder.searchFor(song);
    nav.go({ tab: 'add' });
  }

  function openMenu(at: Element | DOMRect, song: WantedSong) {
    ui.openMenu(at, `${song.artist} - ${song.title}`, () => [
      finder.ready && { icon: 'find', label: 'Search', run: () => find(song) },
      {
        icon: 'remove',
        label: page.playlist ? `Remove from "${page.playlist.name}"` : 'Remove',
        run: () => void page.removeMissing(song),
      },
    ]);
  }
</script>

<div role="list" aria-label="Missing">
  <VirtualList items={page.shownMissing} key={(song) => song.id} rowHeight={56}>
    {#snippet children(song)}
      <Row
        title={song.title}
        sub={song.album ? `${song.artist} - ${song.album}` : song.artist}
        favorite={song.is_favorite}
        cover={{ id: null }}
        end={song.plays > 0 ? countOf(song.plays, 'play') : ''}
        onOpen={(e) => (finder.ready ? find(song) : openMenu(e.currentTarget as Element, song))}
        onMenu={(at) => openMenu(at, song)}
      />
    {/snippet}
  </VirtualList>
</div>
