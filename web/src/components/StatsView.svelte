<script lang="ts">
  import { onMount } from 'svelte';
  import { api, type StatsResponse } from '../lib/api';
  import { player } from '../lib/player.svelte';

  interface Props {
    onOpenArtist?: (artist: string) => void;
  }

  let { onOpenArtist }: Props = $props();

  type Range = 'week' | 'month' | 'year' | 'all';

  let range = $state<Range>('month');
  let stats = $state<StatsResponse | null>(null);
  let error = $state<string | null>(null);
  let loadSeq = 0;

  async function playTopTrack(trackId: string) {
    error = null;
    try {
      const tr = await api.track(trackId);
      player.playList([tr], 0);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Unable to play track';
    }
  }

  const maxDailyPlays = $derived(
    stats && stats.daily.length > 0 ? Math.max(1, ...stats.daily.map((d) => d.plays)) : 1,
  );

  async function load(r: Range) {
    const seq = ++loadSeq;
    range = r;
    error = null;
    try {
      const res = await api.stats(r);
      if (seq === loadSeq) stats = res;
    } catch (err) {
      if (seq !== loadSeq) return;
      stats = null;
      error = err instanceof Error ? err.message : 'Failed loading stats';
    }
  }

  function formatHoursMinutes(ms: number): string {
    const mins = Math.floor(ms / 60_000);
    const hrs = Math.floor(mins / 60);
    const rem = mins % 60;
    return hrs > 0 ? `${hrs}h ${rem}m` : `${rem}m`;
  }

  onMount(() => {
    void load('month');
  });
</script>

<section class="stats">
  <div class="head">
    <h1>Listening Stats</h1>
    <div class="range-tabs">
      {#each ['week', 'month', 'year', 'all'] as r (r)}
        <button
          class={['tab-btn', { active: range === r }]}
          onclick={() => load(r as Range)}
        >
          {r}
        </button>
      {/each}
    </div>
  </div>

  {#if error}
    <div class="err" role="alert">{error}</div>
  {/if}
  {#if stats}
    <div class="summary-grid">
      <div class="card">
        <span class="label">Total Plays</span>
        <strong class="val accent">{stats.total_plays}</strong>
      </div>
      <div class="card">
        <span class="label">Listening Time</span>
        <strong class="val">{formatHoursMinutes(stats.total_listened_ms)}</strong>
      </div>
      <div class="card">
        <span class="label">Completed</span>
        <strong class="val">{stats.completed_plays}</strong>
      </div>
      <div class="card">
        <span class="label">Skipped</span>
        <strong class="val">{stats.skipped_plays ?? 0}</strong>
      </div>
    </div>

    {#if stats.daily.length > 0}
      <div class="card">
        <h2>Daily Activity</h2>
        <div class="bars">
          {#each stats.daily as d (d.day)}
            <div class="bar-col" title={`${d.day}: ${d.plays} plays`}>
              <div class="bar-fill" style={`height: ${Math.max(8, (d.plays / maxDailyPlays) * 100)}%`}></div>
              <span class="bar-label">{d.day.slice(5)}</span>
            </div>
          {/each}
        </div>
      </div>
    {/if}

    <div class="two-col">
      <div class="card">
        <h2>Top Tracks</h2>
        {#each stats.top_tracks as t, idx (t.track_id)}
          <button type="button" class="rank-row interactive" onclick={() => void playTopTrack(t.track_id)}>
            <span class="rank">{idx + 1}</span>
            <div class="meta">
              <div class="title">{t.title}</div>
              <div class="sub">{t.artist}</div>
            </div>
            <span class="count">{t.plays} plays</span>
          </button>
        {:else}
          <div class="muted">No plays.</div>
        {/each}
      </div>

      <div class="card">
        <h2>Top Artists</h2>
        {#each stats.top_artists as a, idx (a.artist)}
          <button
            type="button"
            class={['rank-row', { interactive: Boolean(onOpenArtist) }]}
            onclick={() => onOpenArtist?.(a.artist)}
          >
            <span class="rank">{idx + 1}</span>
            <div class="meta">
              <div class="title">{a.artist}</div>
              <div class="sub">{formatHoursMinutes(a.listened_ms)}</div>
            </div>
            <span class="count">{a.plays} plays</span>
          </button>
        {:else}
          <div class="muted">No plays.</div>
        {/each}
      </div>
    </div>
  {:else if !error}
    <div class="muted">Loading...</div>
  {/if}
</section>

<style>
  .stats {
    display: flex;
    flex-direction: column;
    gap: 16px;
  }
  .head {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 12px;
  }
  h1 {
    margin: 0;
    font-size: 1.65rem;
  }
  h2 {
    margin: 0 0 12px;
    font-size: 1rem;
  }
  .range-tabs {
    display: flex;
    gap: 6px;
  }
  .tab-btn {
    border: 1px solid var(--border);
    background: var(--bg-elevated);
    color: var(--text-muted);
    padding: 6px 12px;
    border-radius: 8px;
    cursor: pointer;
    text-transform: capitalize;
    font-size: 0.84rem;
  }
  .tab-btn.active {
    background: var(--accent-soft);
    color: var(--accent);
    border-color: var(--accent);
  }
  .summary-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
    gap: 12px;
  }
  .two-col {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
    gap: 14px;
  }
  .card {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 16px;
  }
  .label {
    display: block;
    font-size: 0.74rem;
    text-transform: uppercase;
    letter-spacing: 0.06em;
    color: var(--text-muted);
    margin-bottom: 6px;
  }
  .val {
    font-family: var(--font-mono);
    font-size: 1.35rem;
  }
  .val.accent {
    color: var(--accent);
  }
  .bars {
    display: flex;
    align-items: flex-end;
    gap: 6px;
    height: 120px;
    overflow-x: auto;
    padding-top: 8px;
  }
  .bar-col {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: flex-end;
    height: 100%;
    min-width: 28px;
    gap: 6px;
  }
  .bar-fill {
    width: 18px;
    border-radius: 5px 5px 0 0;
    background: var(--accent);
  }
  .bar-label {
    font-family: var(--font-mono);
    font-size: 0.68rem;
    color: var(--text-muted);
  }
  .rank-row {
    width: 100%;
    background: transparent;
    border: none;
    border-bottom: 1px solid var(--border);
    color: inherit;
    text-align: left;
    font: inherit;
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 7px 6px;
    border-radius: 6px;
  }
  .rank-row.interactive {
    cursor: pointer;
  }
  .rank-row.interactive:hover {
    background: var(--bg-hover);
  }
  .rank-row:last-child {
    border-bottom: none;
  }
  .rank {
    width: 22px;
    text-align: center;
    font-family: var(--font-mono);
    color: var(--text-muted);
    font-size: 0.82rem;
  }
  .meta {
    flex: 1;
    min-width: 0;
  }
  .title {
    font-size: 0.9rem;
    font-weight: 500;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .sub {
    font-size: 0.78rem;
    color: var(--text-muted);
  }
  .count {
    font-family: var(--font-mono);
    font-size: 0.78rem;
    color: var(--accent);
  }
  .muted {
    color: var(--text-muted);
    font-size: 0.86rem;
  }
  .err {
    color: var(--danger);
  }
</style>
