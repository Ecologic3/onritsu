<script lang="ts">
  import icons from '../lib/icons.json';
  import type { IconName } from '../lib/ui.svelte';

  let { name }: { name: IconName } = $props();

  const icon = $derived<{ stroke?: string; fill?: string }>(icons[name]);
</script>

<svg viewBox="0 0 24 24" aria-hidden="true">
  {#if icon.stroke}<path class="stroke" d={icon.stroke} />{/if}
  {#if icon.fill}<path d={icon.fill} />{/if}
</svg>

<style>
  svg {
    display: block;
    flex: none;
    width: var(--icon, 22px);
    height: var(--icon, 22px);
    fill: currentColor;
  }
  .stroke {
    fill: none;
    stroke: currentColor;
    stroke-width: 1.8;
    stroke-linecap: round;
    stroke-linejoin: round;
  }
</style>
