<script lang="ts">
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import Row from './Row.svelte';
  import VirtualList from './VirtualList.svelte';

  const icon = page.route.tab === 'folders' ? 'folder' : 'all';
</script>

<div role="list" aria-label={page.title}>
  <VirtualList items={page.groups} key={(group) => group.key} rowHeight={56}>
    {#snippet children(group)}
      <Row
        title={group.title}
        sub={group.sub}
        cover={{ id: group.coverId, hash: group.coverHash, icon }}
        end={String(group.songs)}
        onOpen={() => nav.go(group.route)}
      />
    {/snippet}
  </VirtualList>
</div>
