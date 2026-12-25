<script lang="ts">
  import { api } from '../lib/api';
  import type { IconName } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';

  interface Props {
    /** Song the cover belongs to, null without a cover. */
    id: string | null;
    hash?: string | null;
    /** Address of a cover that belongs to no song of the library. */
    url?: string;
    size: number;
    icon?: IconName;
  }

  let { id, hash = null, url, size, icon = 'all' }: Props = $props();

  const src = $derived(url ?? (id && api.coverUrl(id, size, hash)));
  let failed = $state<string | null>(null);
</script>

<span class="cover">
  {#if src && src !== failed}
    <img {src} alt="" loading="lazy" decoding="async" onerror={() => { failed = src; }} />
  {:else}
    <Icon name={icon} />
  {/if}
</span>

<style>
  .cover {
    display: grid;
    place-items: center;
    flex: none;
    width: var(--cover, 42px);
    aspect-ratio: 1;
    overflow: hidden;
    background: var(--hover);
    border-radius: var(--cover-radius, 3px);
    color: var(--muted);
  }
  img {
    display: block;
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
</style>
