<script lang="ts">
  import Dialog from './Dialog.svelte';

  let { onClose }: { onClose: () => void } = $props();

  const SHORTCUTS = [
    ['Space', 'Play / Pause'],
    ['← / →', 'Seek 5 seconds'],
    ['N / P', 'Next / Previous'],
    ['M', 'Mute'],
    ['L', 'Lyrics'],
    ['/', 'Filter'],
    ['?', 'Keyboard shortcuts'],
  ];
</script>

<Dialog title="Keyboard shortcuts" {onClose}>
  <dl>
    {#each SHORTCUTS as [key, label] (key)}
      <dt>{key}</dt>
      <dd>{label}</dd>
    {/each}
  </dl>
  {#snippet actions()}
    <button type="button" class="text-btn" onclick={onClose}>Close</button>
  {/snippet}
</Dialog>

<style>
  dl {
    display: grid;
    grid-template-columns: 90px 1fr;
    gap: 10px 0;
    margin: 0;
  }
  dt {
    color: var(--muted);
  }
  dd {
    margin: 0;
  }
</style>
