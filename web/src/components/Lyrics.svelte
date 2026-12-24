<script lang="ts">
  import { player } from '../lib/player.svelte';

  let el: HTMLDivElement | null = $state(null);

  const lines = $derived(player.lyrics?.synced ?? []);
  /** The line that is sung now, -1 before the first one. */
  const current = $derived.by(() => {
    const next = lines.findIndex((line) => line.t > player.currentTime + 0.15);
    return next < 0 ? lines.length - 1 : next - 1;
  });

  $effect(() => {
    const line = el?.children[current];
    if (!(line instanceof HTMLElement) || !el) return;
    // Not scrollIntoView, which would also move the page around the lyrics.
    const calm = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    el.scrollTo({
      top: line.offsetTop - (el.clientHeight - line.offsetHeight) / 2,
      behavior: calm ? 'auto' : 'smooth',
    });
  });
</script>

<div class="lyrics scroll" bind:this={el}>
  {#if player.lyricsLoading}
    <p>Loading</p>
  {:else if player.lyrics?.instrumental}
    <p>Instrumental</p>
  {:else if lines.length > 0}
    {#each lines as line, i (i)}
      <button class={{ on: i === current }} onclick={() => player.seek(line.t)}>{line.text || '♪'}</button>
    {/each}
  {:else if player.lyrics?.plain}
    <p class="plain">{player.lyrics.plain}</p>
  {:else}
    <p>No lyrics</p>
  {/if}
</div>

<style>
  .lyrics {
    position: absolute;
    inset: 0;
    padding: 24px;
    background: color-mix(in srgb, var(--bg) 88%, transparent);
    color: var(--muted);
    font-size: 19px;
    line-height: 1.3;
  }
  button {
    display: block;
    width: 100%;
    padding-block: 8px;
  }
  button.on {
    color: var(--accent);
    font-weight: 700;
  }
  p {
    margin: 0;
  }
  .plain {
    white-space: pre-wrap;
  }
</style>
