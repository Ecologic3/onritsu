<script lang="ts">
  import type { Reorder } from '../lib/reorder.svelte';
  import Icon from './Icon.svelte';

  interface Props {
    reorder: Reorder;
    index: number;
    label: string;
  }

  let { reorder, index, label }: Props = $props();
</script>

<button
  class="icon-btn grip"
  aria-label={`Move ${label}, place ${index + 1}`}
  onpointerdown={(e) => reorder.grab(e, index)}
  onkeydown={(e) => void reorder.handleKey(e, index)}
><Icon name="drag" /></button>

<style>
  .grip {
    cursor: grab;
    touch-action: none;
  }
</style>
