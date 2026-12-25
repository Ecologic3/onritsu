<script lang="ts">
  import { openSongMenu } from '../lib/menus';
  import { page } from '../lib/page.svelte';
  import { player } from '../lib/player.svelte';
  import { formatDurationMs } from '../lib/format';
  import { Reorder } from '../lib/reorder.svelte';
  import { artistAlbum, type SongRow } from '../lib/songs';
  import Row from './Row.svelte';
  import VirtualList from './VirtualList.svelte';

  const inQueue = page.route.tab === 'queue';

  const reorder = new Reorder({
    count: () => page.rows.length,
    key: (i) => page.rows[i]?.key,
    move: (from, to) => page.moveSong(from, to),
  });

  // The row that Shift selects from.
  let anchor = 0;

  function isPlaying(row: SongRow): boolean {
    return inQueue
      ? player.entries[player.index]?.key === row.key
      : player.currentTrack?.id === row.track.id;
  }

  function select(index: number, range: boolean) {
    const next = new Set(page.selected);
    const { key } = page.rows[index];
    if (range) {
      const [from, to] = [Math.min(anchor, index), Math.max(anchor, index)];
      for (const row of page.rows.slice(from, to + 1)) next.add(row.key);
    } else if (!next.delete(key)) {
      next.add(key);
    }
    anchor = index;
    page.selected = next;
  }
</script>

{#snippet song(row: SongRow, i: number, lifted: boolean)}
  {@const { track } = row}
  <Row
    title={track.title}
    sub={artistAlbum(track)}
    favorite={track.is_favorite}
    cover={{ id: track.has_cover ? track.id : null, hash: track.cover_hash }}
    end={formatDurationMs(track.duration_ms)}
    playing={isPlaying(row)}
    selected={page.selected?.has(row.key)}
    onOpen={(e) => (page.selected ? select(i, e.shiftKey) : void page.play(row))}
    onMenu={(at) => openSongMenu(at, track, row)}
    reorder={page.reordering ? reorder : undefined}
    index={i}
    {lifted}
  />
{/snippet}

<div
  class={['movable', { dragging: reorder.from !== null && !reorder.landing }]}
  role="list"
  aria-label={page.title}
  {@attach reorder.attach}
>
  <VirtualList items={page.rows} key={(row) => row.key} rowHeight={56} initial={inQueue ? player.index : 0}>
    {#snippet children(row, i)}{@render song(row, i, false)}{/snippet}
  </VirtualList>
  {#if reorder.from !== null && page.rows[reorder.from]}
    <div
      class={['lifted', { landing: reorder.landing }]}
      style:translate={`0 ${reorder.top}px`}
      inert
    >{@render song(page.rows[reorder.from], reorder.from, true)}</div>
  {/if}
</div>
