<script lang="ts">
  import { api } from '../lib/api';
  import type { IconName } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';

  interface Props {
    /** Song the cover belongs to, null without a cover. */
    id: string | null;
    hash?: string | null;
    size: number;
    icon?: IconName;
  }

  let { id, hash = null, size, icon = 'all' }: Props = $props();
</script>

<span class="cover">
  {#if id}
    <img src={api.coverUrl(id, size, hash)} alt="" loading="lazy" decoding="async" />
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
