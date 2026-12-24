<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError, api, type StatsRange, type StatsResponse } from '../lib/api';
  import { formatDate } from '../lib/format';
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import { player } from '../lib/player.svelte';
  import { ui } from '../lib/ui.svelte';
  import LoadError from './LoadError.svelte';

  const RANGES: Array<[StatsRange, string]> = [
    ['week', 'Week'],
    ['month', 'Month'],
    ['year', 'Year'],
    ['all', 'All time'],
  ];

  let stats = $state<StatsResponse | null>(null);
  let error = $state<unknown>(null);
  let loadSeq = 0;

  async function playTopTrack(trackId: string, title: string) {
    try {
      player.playList([await api.track(trackId)], 0, page.source);
    } catch (err) {
      const gone = err instanceof ApiError && err.status === 404;
      if (gone) ui.fail(null, `Song not in library: ${title}`);
      else ui.fail(err, 'This song cannot be played');
    }
  }

  const most = (rows: Array<{ plays: number }>) => Math.max(1, ...rows.map((r) => r.plays));

  async function load(range: StatsRange) {
    const seq = ++loadSeq;
    page.statsRange = range;
    error = null;
    try {
      const res = await api.stats(range);
      if (seq === loadSeq) stats = res;
    } catch (err) {
      if (seq !== loadSeq) return;
      stats = null;
      error = err;
    }
  }

  function formatHoursMinutes(ms: number): string {
    const mins = Math.floor(ms / 60_000);
    const hrs = Math.floor(mins / 60);
    const rem = mins % 60;
    return hrs > 0 ? `${hrs}h ${rem}m` : `${rem}m`;
  }

  onMount(() => {
    void load(page.statsRange);
  });
</script>

{#snippet total(label: string, value: string | number)}
  <div class="entry"><span class="grow">{label}</span><span class="value num">{value}</span></div>
{/snippet}

{#snippet rank(name: string, plays: number, max: number, open: () => void)}
  <button class="entry" onclick={open}>
    <span class="grow cut">{name}</span>
    <span class="meter"><span style:width={`${(plays / max) * 100}%`}></span></span>
    <span class="plays num">{plays}</span>
  </button>
{/snippet}

<div class="ranges">
  {#each RANGES as [value, label] (value)}
    <button
      class={['text-btn', { quiet: page.statsRange !== value }]}
      aria-pressed={page.statsRange === value}
      onclick={() => void load(value)}
    >{label}</button>
  {/each}
</div>

{#if error}
  <LoadError {error} onRetry={() => void load(page.statsRange)} />
{:else if stats}
  {@render total('Plays', stats.total_plays)}
  {@render total('Listening time', formatHoursMinutes(stats.total_listened_ms))}
  {@render total('Completed', stats.completed_plays)}
  {@render total('Skipped', stats.skipped_plays ?? 0)}

  {#if stats.daily.length > 0}
    <h2 class="heading">Daily activity</h2>
    <div class="days">
      {#each stats.daily as { day, plays } (day)}
        <div title={`${formatDate(`${day}T00:00`)}: ${plays}`} style:height={`${Math.max(3, (plays / most(stats!.daily)) * 100)}%`}></div>
      {/each}
    </div>
    <div class="span num" style:max-width={`${Math.max(180, stats.daily.length * 42 - 2)}px`}>
      <span>{formatDate(`${stats.daily[0].day}T00:00`)}</span>
      {#if stats.daily.length > 1}<span>{formatDate(`${stats.daily.at(-1)!.day}T00:00`)}</span>{/if}
    </div>
  {/if}

  {#if stats.top_tracks.length > 0}
    <h2 class="heading">Top songs</h2>
    {#each stats.top_tracks as t (t.track_id)}
      {@render rank(`${t.artist} - ${t.title}`, t.plays, most(stats.top_tracks), () => void playTopTrack(t.track_id, t.title))}
    {/each}
  {/if}
  {#if stats.top_artists.length > 0}
    <h2 class="heading">Top artists</h2>
    {#each stats.top_artists as a (a.artist)}
      {@render rank(a.artist, a.plays, most(stats.top_artists), () => nav.go({ tab: 'artists', artist: a.artist }))}
    {/each}
  {/if}
{/if}

<style>
  .ranges {
    display: flex;
    padding-inline: calc(var(--inset) - 8px);
  }
  .meter {
    flex: none;
    width: 38%;
    height: 6px;
    background: var(--idle);
  }
  .meter span {
    display: block;
    height: 100%;
    background: var(--accent);
  }
  .plays {
    flex: none;
    min-width: 28px;
    color: var(--muted);
    text-align: end;
  }
  .days {
    display: flex;
    align-items: flex-end;
    gap: 2px;
    height: 96px;
    margin: 8px var(--inset) 0;
  }
  .days div {
    flex: 1;
    max-width: 40px;
    background: var(--accent);
  }
  .span {
    display: flex;
    justify-content: space-between;
    margin: 6px var(--inset) 0;
    color: var(--muted);
    font-size: 12.5px;
  }
</style>
