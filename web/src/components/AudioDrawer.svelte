<script lang="ts">
  import { addToPlaylist } from '../lib/addToPlaylist';
  import { api, type StreamQuality } from '../lib/api';
  import { EQ_FREQS, EQ_PRESETS, player } from '../lib/player.svelte';
  import { formatSeconds } from '../lib/format';
  import VirtualList from './VirtualList.svelte';

  interface Props {
    open: boolean;
    onClose: () => void;
    onStatus?: (msg: string) => void;
  }

  let { open, onClose, onStatus }: Props = $props();
  let mode = $state<'queue' | 'lyrics' | 'audio'>('queue');
  let lyricsContainer: HTMLDivElement | null = $state(null);
  let error = $state<string | null>(null);

  function formatFreq(hz: number): string {
    return hz >= 1000 ? `${hz / 1000}k` : `${hz}`;
  }

  const activeLyricIndex = $derived.by(() => {
    const lines = player.lyrics?.synced;
    if (!lines || lines.length === 0) return -1;
    let idx = -1;
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].t <= player.currentTime + 0.15) idx = i;
      else break;
    }
    return idx;
  });

  $effect(() => {
    const idx = activeLyricIndex;
    if (!open || mode !== 'lyrics' || idx < 0 || !lyricsContainer) return;
    const activeEl = lyricsContainer.querySelector<HTMLElement>(`[data-lyric-idx="${idx}"]`);
    activeEl?.scrollIntoView({ behavior: 'smooth', block: 'center' });
  });

  async function saveQueueAsPlaylist() {
    const queue = player.queue;
    if (queue.length === 0) return;
    const name = window.prompt('Save current queue as playlist:', 'Queued Mix');
    if (!name || !name.trim()) return;
    error = null;
    try {
      const { playlist } = await api.createPlaylist(name.trim());
      const saved = await addToPlaylist(playlist.id, queue);
      onStatus?.(`Saved ${saved} queued tracks to "${playlist.name}"`);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed saving queue';
    }
  }
</script>

{#if open}
  <aside class="drawer" aria-label="Queue, Lyrics & Audio">
    <div class="drawer-head">
      <div class="tabs">
        <button class={['tab', { active: mode === 'queue' }]} onclick={() => { mode = 'queue'; }}>
          Queue ({player.queue.length})
        </button>
        <button class={['tab', { active: mode === 'lyrics' }]} onclick={() => { mode = 'lyrics'; }}>
          Lyrics
        </button>
        <button class={['tab', { active: mode === 'audio' }]} onclick={() => { mode = 'audio'; }}>
          Audio & EQ
        </button>
      </div>
      <button class="close-btn" onclick={onClose} title="Close" aria-label="Close">✕</button>
    </div>

    {#if mode === 'queue'}
      <div class="drawer-body">
        {#if player.queue.length > 0}
          <div class="q-toolbar">
            <button class="chip" onclick={() => void saveQueueAsPlaylist()}>Save as Playlist</button>
            <button class="chip" onclick={() => player.clearQueue()}>Clear Queue</button>
          </div>
        {/if}
        {#if error}
          <div class="err" role="alert">{error}</div>
        {/if}
        {#if player.entries.length > 0}
          <VirtualList items={player.entries} key={(e) => e.key} rowHeight={48} gap={8}>
            {#snippet children({ track }, i)}
              <div class={['q-row', { current: i === player.index }]}>
                <button class="q-main" onclick={() => player.playIndex(i)}>
                  <div class="q-title">{track.title}</div>
                  <div class="q-sub">{track.artist}</div>
                </button>
                <div class="q-actions">
                  <button class="mini" onclick={() => player.moveQueueItem(i, i - 1)} title="Move up" aria-label="Move up">↑</button>
                  <button class="mini" onclick={() => player.moveQueueItem(i, i + 1)} title="Move down" aria-label="Move down">↓</button>
                  <button class="mini" onclick={() => player.removeFromQueue(i)} title="Remove" aria-label="Remove">✕</button>
                </div>
              </div>
            {/snippet}
          </VirtualList>
        {:else}
          <div class="muted">Queue is empty.</div>
        {/if}
      </div>
    {:else if mode === 'lyrics'}
      <div class="drawer-body lyrics-pane">
        <label class="toggle-row">
          <strong>Online lyrics (LRCLIB)</strong>
          <input
            type="checkbox"
            checked={player.allowLrclib}
            onchange={(e) => player.setAllowLrclib((e.currentTarget as HTMLInputElement).checked)}
          />
        </label>

        {#if !player.currentTrack}
          <div class="muted">No track playing.</div>
        {:else if player.lyricsLoading}
          <div class="muted">Loading...</div>
        {:else if player.lyrics?.instrumental}
          <div class="muted">Instrumental.</div>
        {:else if player.lyrics && player.lyrics.synced.length > 0}
          <div class="lyrics-list" bind:this={lyricsContainer}>
            {#each player.lyrics.synced as line, i (`${line.t}-${i}`)}
              <button
                data-lyric-idx={i}
                class={['lyric-line', { active: i === activeLyricIndex }]}
                onclick={() => player.seek(line.t)}
              >
                {line.text || '♪'}
              </button>
            {/each}
          </div>
        {:else if player.lyrics?.plain}
          <pre class="plain-lyrics">{player.lyrics.plain}</pre>
        {:else}
          <div class="muted">No lyrics.</div>
        {/if}
      </div>
    {:else}
      <div class="drawer-body audio-controls">
        <div class="control-block">
          <div class="ctrl-head">
            <span>Stream Quality</span>
            <span class="mono">{player.streamQuality}</span>
          </div>
          <div class="chip-row">
            {#each [['original', 'Original'], ['high', '192k Opus'], ['medium', '128k Opus'], ['low', '64k Opus']] as [val, label] (val)}
              <button
                class={['chip', { active: player.streamQuality === val }]}
                onclick={() => player.setStreamQuality(val as StreamQuality)}
              >
                {label}
              </button>
            {/each}
          </div>
        </div>

        <label class="toggle-row">
          <div>
            <strong>Even Volume (EBU R128)</strong>
            {#if player.currentTrack?.replay_gain_db != null}
              <div class="sub">
                Track gain: {player.currentTrack.replay_gain_db > 0 ? '+' : ''}{player.currentTrack.replay_gain_db.toFixed(2)} dB
              </div>
            {/if}
          </div>
          <input
            type="checkbox"
            checked={player.evenVolume}
            onchange={(e) => player.setEvenVolume((e.currentTarget as HTMLInputElement).checked)}
          />
        </label>

        <div class="control-block">
          <div class="ctrl-head">
            <span>Playback Speed</span>
            <span class="mono">{player.speed.toFixed(2)}x</span>
          </div>
          <input
            type="range"
            min="0.5"
            max="2.0"
            step="0.05"
            aria-label="Playback Speed"
            value={player.speed}
            oninput={(e) => player.setSpeed(Number((e.currentTarget as HTMLInputElement).value))}
          />
        </div>

        <div class="control-block">
          <div class="ctrl-head">
            <span>Crossfade</span>
            <span class="mono">{player.crossfadeSecs === 0 ? 'Gapless (0s)' : `${player.crossfadeSecs}s`}</span>
          </div>
          <input
            type="range"
            min="0"
            max="12"
            step="1"
            aria-label="Crossfade"
            value={player.crossfadeSecs}
            oninput={(e) => player.setCrossfade(Number((e.currentTarget as HTMLInputElement).value))}
          />
        </div>

        <div class="control-block">
          <div class="ctrl-head">
            <span>Sleep Timer</span>
            <span class="mono">
              {#if player.sleepEndOfTrack}
                End of track
              {:else if player.sleepRemainingSec > 0}
                {formatSeconds(player.sleepRemainingSec)}
              {:else}
                Off
              {/if}
            </span>
          </div>
          <div class="chip-row">
            <button
              class={['chip', { active: !player.sleepEndOfTrack && player.sleepRemainingSec === 0 }]}
              onclick={() => player.setSleepTimer(null)}
            >Off</button>
            <button
              class={['chip', { active: player.sleepPresetMins === 15 && player.sleepRemainingSec > 0 }]}
              onclick={() => player.setSleepTimer(15)}
            >15m</button>
            <button
              class={['chip', { active: player.sleepPresetMins === 30 && player.sleepRemainingSec > 0 }]}
              onclick={() => player.setSleepTimer(30)}
            >30m</button>
            <button
              class={['chip', { active: player.sleepPresetMins === 60 && player.sleepRemainingSec > 0 }]}
              onclick={() => player.setSleepTimer(60)}
            >60m</button>
            <button
              class={['chip', { active: player.sleepEndOfTrack }]}
              onclick={() => player.setSleepTimer('end')}
            >Track end</button>
          </div>
        </div>

        <div class="control-block">
          <label class="toggle-row">
            <strong>10-Band Equalizer</strong>
            <input
              type="checkbox"
              checked={player.eqEnabled}
              onchange={(e) => player.setEqEnabled((e.currentTarget as HTMLInputElement).checked)}
            />
          </label>
          <div class="chip-row">
            {#each Object.keys(EQ_PRESETS) as preset (preset)}
              <button
                class={['chip', { active: player.activeEqPreset === preset }]}
                onclick={() => player.applyEqPreset(preset)}
              >{preset}</button>
            {/each}
          </div>
          <div class="eq-grid">
            {#each EQ_FREQS as hz, i (hz)}
              <div class="eq-col">
                <span class="eq-db">{player.eqBands[i] > 0 ? `+${player.eqBands[i]}` : player.eqBands[i]}</span>
                <input
                  class="eq-slider"
                  type="range"
                  min="-12"
                  max="12"
                  step="0.5"
                  aria-label={`${formatFreq(hz)} Hz`}
                  value={player.eqBands[i]}
                  oninput={(e) => player.setEqBand(i, Number((e.currentTarget as HTMLInputElement).value))}
                />
                <span class="eq-hz">{formatFreq(hz)}</span>
              </div>
            {/each}
          </div>
        </div>
      </div>
    {/if}
  </aside>
{/if}

<style>
  .drawer {
    position: fixed;
    top: 0;
    right: 0;
    bottom: 92px;
    width: min(390px, 100vw);
    background: var(--bg-elevated);
    border-left: 1px solid var(--border);
    display: flex;
    flex-direction: column;
    z-index: 50;
  }
  .drawer-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 14px 16px;
    border-bottom: 1px solid var(--border);
  }
  .tabs {
    display: flex;
    gap: 6px;
  }
  .tab {
    border: 1px solid var(--border);
    background: transparent;
    color: var(--text-muted);
    padding: 6px 10px;
    border-radius: 8px;
    cursor: pointer;
    font-size: 0.82rem;
  }
  .tab.active {
    background: var(--accent-soft);
    color: var(--accent);
    border-color: var(--accent);
  }
  .close-btn {
    all: unset;
    cursor: pointer;
    color: var(--text-muted);
    padding: 4px 8px;
  }
  .drawer-body {
    flex: 1;
    overflow-y: auto;
    padding: 14px;
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .q-toolbar {
    display: flex;
    justify-content: flex-end;
    gap: 6px;
    padding-bottom: 6px;
    border-bottom: 1px solid var(--border);
  }
  .q-row {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 7px 9px;
    border-radius: 8px;
  }
  .q-row.current {
    background: var(--accent-soft);
  }
  .q-main {
    all: unset;
    cursor: pointer;
    flex: 1;
    min-width: 0;
  }
  .q-title {
    font-size: 0.88rem;
    font-weight: 500;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .q-sub,
  .sub,
  .muted {
    font-size: 0.76rem;
    color: var(--text-muted);
  }
  .err {
    font-size: 0.82rem;
    color: var(--danger);
  }
  .q-actions {
    display: flex;
    gap: 2px;
  }
  .mini {
    all: unset;
    cursor: pointer;
    padding: 3px 5px;
    color: var(--text-muted);
    font-size: 0.8rem;
  }
  .lyrics-pane {
    gap: 14px;
  }
  .lyrics-list {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }
  .lyric-line {
    all: unset;
    cursor: pointer;
    padding: 4px 6px;
    border-radius: 6px;
    font-size: 0.94rem;
    line-height: 1.45;
    color: var(--text-muted);
    transition: color 120ms ease, background 120ms ease;
  }
  .lyric-line:hover {
    color: var(--text);
  }
  .lyric-line.active {
    color: var(--accent);
    font-weight: 700;
    background: var(--accent-soft);
  }
  .plain-lyrics {
    white-space: pre-wrap;
    font-family: inherit;
    font-size: 0.9rem;
    line-height: 1.55;
    color: var(--text);
    margin: 0;
  }
  .audio-controls {
    gap: 18px;
  }
  .toggle-row {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 10px;
    font-size: 0.88rem;
  }
  .control-block {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .ctrl-head {
    display: flex;
    justify-content: space-between;
    font-size: 0.85rem;
  }
  .mono {
    font-family: var(--font-mono);
    color: var(--accent);
  }
  input[type='range'] {
    accent-color: var(--accent);
  }
  .chip-row {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }
  .chip {
    border: 1px solid var(--border);
    background: var(--bg);
    color: var(--text);
    padding: 4px 9px;
    border-radius: 7px;
    cursor: pointer;
    font-size: 0.76rem;
  }
  .chip:hover,
  .chip.active {
    border-color: var(--accent);
    color: var(--accent);
  }
  .eq-grid {
    display: grid;
    grid-template-columns: repeat(10, 1fr);
    gap: 4px;
    padding-top: 8px;
  }
  .eq-col {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
  }
  .eq-slider {
    writing-mode: vertical-lr;
    direction: rtl;
    height: 92px;
    width: 18px;
  }
  .eq-hz,
  .eq-db {
    font-family: var(--font-mono);
    font-size: 0.65rem;
    color: var(--text-muted);
  }

  @media (max-width: 780px) {
    .drawer {
      bottom: calc(145px + env(safe-area-inset-bottom));
    }
  }
</style>
