<script lang="ts">
  import { tick } from 'svelte';
  import { api } from '../lib/api';
  import { dialog } from '../lib/dialog';
  import { formatSeconds } from '../lib/format';
  import { library } from '../lib/library.svelte';
  import { openSongMenu } from '../lib/menus';
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import { EQ_FREQS, EQ_PRESETS, player } from '../lib/player.svelte';
  import { pageOf } from '../lib/route';
  import { ui, type IconName } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';
  import Lyrics from './Lyrics.svelte';
  import RangeBar from './RangeBar.svelte';
  import SwitchRow from './SwitchRow.svelte';
  import WaveformScrubber from './WaveformScrubber.svelte';

  export type Tool = 'speed' | 'eq' | null;

  interface Props {
    /** Controls that are open below the buttons. */
    tool: Tool;
    lyrics: boolean;
  }

  let { tool = $bindable(), lyrics = $bindable() }: Props = $props();

  const track = $derived(player.currentTrack!);
  /** A playlist may have another name by now. */
  const playlist = $derived(
    library.playlists.find((p) => pageOf({ tab: 'playlists', playlist: p.id }) === player.source?.page),
  );
  const cover = $derived(track.has_cover ? api.coverUrl(track.id, 1024, track.cover_hash) : null);
  let failedCover = $state<string | null>(null);
  let scrubTime = $state<number | null>(null);
  let panelEl: HTMLElement | null = $state(null);

  const speedText = $derived(`${player.speed.toFixed(2).replace(/0$/, '')}x`);
  const sleepText = $derived.by(() => {
    if (player.sleepEndOfTrack) return 'End of song';
    return player.sleepRemainingSec > 0 ? formatSeconds(player.sleepRemainingSec) : 'Sleep';
  });
  const preset = $derived(
    Object.keys(EQ_PRESETS).find((name) => EQ_PRESETS[name].every((db, i) => db === player.eqBands[i])),
  );

  $effect(() => {
    if (tool) void tick().then(() => panelEl?.scrollIntoView({ block: 'nearest' }));
  });

  function toggleTool(next: Exclude<Tool, null>) {
    tool = tool === next ? null : next;
  }

  function openSleepMenu(at: Element) {
    ui.openMenu(at, 'Sleep timer', () => {
      const minutes = player.sleepRemainingSec > 0 ? player.sleepPresetMins : null;
      return [
        {
          label: 'Off',
          active: minutes === null && !player.sleepEndOfTrack,
          run: () => player.setSleepTimer(null),
        },
        ...[15, 30, 60].map((min) => ({
          label: `${min} min`,
          active: minutes === min,
          run: () => player.setSleepTimer(min),
        })),
        {
          label: 'End of song',
          active: player.sleepEndOfTrack,
          run: () => player.setSleepTimer('end'),
        },
      ];
    });
  }

  function openPresetMenu(at: Element) {
    ui.openMenu(at, 'Preset', () =>
      Object.keys(EQ_PRESETS).map((name) => ({
        label: name,
        active: preset === name,
        run: () => player.applyEqPreset(name),
      })),
    );
  }

  function formatFreq(hz: number): string {
    return hz >= 1000 ? `${hz / 1000}k` : `${hz}`;
  }
</script>

{#snippet toolButton(icon: IconName, label: string, text: string, on: boolean, run: (at: Element) => void, open?: boolean)}
  <button
    class={{ on }}
    aria-label={text === label ? undefined : `${label}: ${text}`}
    aria-pressed={open}
    onclick={(e) => run(e.currentTarget)}
  >
    <Icon name={icon} /><span class="num">{text}</span>
  </button>
{/snippet}

<div
  class="now"
  role="dialog"
  aria-label="Now playing"
  {@attach dialog(() => nav.close())}
>
  <div class="top">
    <button class="icon-btn" aria-label="Close" onclick={() => nav.close()}><Icon name="down" /></button>
    <div>Playing from<b class="cut">{playlist?.name ?? player.source?.name ?? 'Queue'}</b></div>
    <button
      class="icon-btn"
      aria-label="More"
      aria-haspopup="menu"
      onclick={(e) => openSongMenu(e.currentTarget, track, null)}
    ><Icon name="more" /></button>
  </div>

  <div class="body scroll">
    <div class="cover">
      {#if cover && cover !== failedCover}
        <img src={cover} alt="" onerror={() => { failedCover = cover; }} />
      {:else}
        <Icon name="all" />
      {/if}
      {#if lyrics}<Lyrics />{/if}
    </div>

    <div>
      <div class="about">
        <div>
          <h1 class="cut">{track.title}</h1>
          <p class="cut">{track.artist}</p>
          <small class="cut">{track.album ?? ''}</small>
        </div>
        <button
          class={['icon-btn', { favorite: track.is_favorite }]}
          aria-label="Favorite"
          aria-pressed={track.is_favorite}
          onclick={() => void page.toggleFavorite(track)}
        ><Icon name={track.is_favorite ? 'favorite' : 'heart'} /></button>
      </div>

      <div class="wave">
        <WaveformScrubber
          peaks={player.waveformPeaks}
          currentTime={player.currentTime}
          duration={player.duration}
          onSeek={(s) => player.seek(s)}
          onScrub={(s) => { scrubTime = s; }}
        />
      </div>
      <div class="times num">
        <span>{formatSeconds(scrubTime ?? player.currentTime)}</span>
        <span>{formatSeconds(player.duration)}</span>
      </div>

      <div class="keys">
        <button
          class={['small', { on: player.shuffle }]}
          aria-label="Shuffle"
          aria-pressed={player.shuffle}
          onclick={() => player.toggleShuffle()}
        ><Icon name="shuffle" /></button>
        <button aria-label="Previous" onclick={() => player.prev()}><Icon name="prev" /></button>
        <button
          class={['play', { waiting: player.waiting }]}
          aria-label={player.playing ? 'Pause' : 'Play'}
          onclick={() => player.togglePlay()}
        ><Icon name={player.playing ? 'pause' : 'play'} /></button>
        <button aria-label="Next" onclick={() => player.next()}><Icon name="next" /></button>
        <button
          class={['small', { on: player.repeat !== 'off' }]}
          aria-label={`Repeat: ${player.repeat}`}
          onclick={() => player.cycleRepeat()}
        ><Icon name={player.repeat === 'one' ? 'one' : 'repeat'} /></button>
      </div>

      <div class="tools">
        {@render toolButton('speed', 'Speed', speedText, tool === 'speed' || player.speed !== 1, () => toggleTool('speed'), tool === 'speed')}
        {@render toolButton('sleep', 'Sleep', sleepText, sleepText !== 'Sleep', openSleepMenu)}
        {@render toolButton('lyrics', 'Lyrics', 'Lyrics', lyrics, () => { lyrics = !lyrics; }, lyrics)}
        {@render toolButton('eq', 'Equalizer', 'Equalizer', tool === 'eq' || player.eqEnabled, () => toggleTool('eq'), tool === 'eq')}
        {@render toolButton('queue', 'Queue', `${player.index + 1} of ${player.entries.length}`, false, () => nav.go({ tab: 'queue' }))}
      </div>

      {#if tool === 'speed'}
        <div class="speed" bind:this={panelEl}>
          0.5x
          <RangeBar label="Speed" min={0.5} max={2} step={0.05} value={player.speed} onInput={(v) => player.setSpeed(v)} />
          2x
        </div>
      {:else if tool === 'eq'}
        <div class="eq" bind:this={panelEl}>
          <SwitchRow label="Equalizer" checked={player.eqEnabled} onChange={(on) => player.setEqEnabled(on)} />
          <button class="entry" aria-haspopup="menu" onclick={(e) => openPresetMenu(e.currentTarget)}>
            <span class="grow">Preset</span><span class="value">{preset ?? 'Custom'}</span>
          </button>
          <div class={['bands num', { off: !player.eqEnabled }]}>
            {#each EQ_FREQS as hz, i (hz)}
              <div>
                {player.eqBands[i] > 0 ? '+' : ''}{player.eqBands[i]}
                <RangeBar
                  vertical
                  label={`${formatFreq(hz)} Hz`}
                  min={-12}
                  max={12}
                  step={0.5}
                  value={player.eqBands[i]}
                  onInput={(db) => player.setEqBand(i, db)}
                />
                {formatFreq(hz)}
              </div>
            {/each}
          </div>
        </div>
      {/if}
    </div>
  </div>
</div>

<style>
  .now {
    position: fixed;
    inset: 0;
    z-index: 20;
    display: flex;
    flex-direction: column;
    background: linear-gradient(color-mix(in srgb, var(--accent) 22%, var(--bg)), var(--bg) 85%);
    outline: none;
  }
  .top {
    display: flex;
    align-items: center;
    padding: 6px;
  }
  .top .icon-btn {
    color: var(--text);
  }
  .top div {
    flex: 1;
    color: var(--muted);
    font-size: 13px;
    text-align: center;
  }
  .top b {
    display: block;
    color: var(--text);
    font-size: 15px;
    font-weight: 500;
  }
  .body {
    flex: 1;
    display: grid;
    grid-template-columns: min(46vw, 64vh) minmax(0, 520px);
    grid-auto-rows: max-content;
    gap: 56px;
    min-height: 0;
    place-content: safe center;
    align-items: center;
    padding: 0 32px 40px;
  }
  .cover {
    --icon: 30%;
    position: relative;
    display: grid;
    place-items: center;
    width: 100%;
    aspect-ratio: 1;
    overflow: hidden;
    background: var(--hover);
    border-radius: 4px;
    color: var(--muted);
  }
  .cover img {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .about {
    display: flex;
    align-items: center;
  }
  .about div {
    flex: 1;
  }
  h1 {
    margin: 0;
    font-size: 25px;
    font-weight: 700;
    line-height: 1.2;
  }
  p {
    margin: 3px 0 0;
    color: var(--accent);
    font-size: 17px;
  }
  small {
    display: block;
    min-height: 1.4em;
    color: var(--muted);
    font-size: 14px;
  }
  .icon-btn.favorite {
    color: var(--heart);
  }
  .wave {
    margin-top: 18px;
  }
  .times {
    display: flex;
    justify-content: space-between;
    margin-top: 4px;
    color: var(--muted);
    font-size: 13px;
  }
  .keys {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-block: 10px 14px;
  }
  .keys button {
    --icon: 28px;
    display: grid;
    place-items: center;
    width: 52px;
    height: 52px;
  }
  .keys .small {
    --icon: 23px;
    color: var(--muted);
  }
  .keys .on {
    color: var(--accent);
  }
  .keys .play {
    --icon: 36px;
    width: 68px;
    height: 68px;
    background: var(--accent);
    border-radius: 50%;
    color: var(--on-accent);
  }
  .play:focus-visible {
    outline-offset: 3px;
  }
  .tools {
    display: grid;
    grid-template-columns: repeat(5, 1fr);
    border-top: 1px solid var(--line);
  }
  .tools button {
    display: grid;
    justify-items: center;
    gap: 4px;
    padding: 11px 0 8px;
    color: var(--muted);
    font-size: 12.5px;
  }
  .tools button:hover {
    color: var(--text);
  }
  .tools .on,
  .tools .on:hover {
    color: var(--accent);
  }
  .speed {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 10px 0;
    color: var(--muted);
    font-size: 14px;
  }
  .eq {
    --inset: 0px;
  }
  .bands {
    display: grid;
    grid-template-columns: repeat(10, 1fr);
    padding-block: 6px 10px;
    color: var(--muted);
    font-size: 11.5px;
  }
  .bands.off {
    --accent: var(--muted);
  }
  .bands div {
    display: grid;
    justify-items: center;
    text-align: center;
    gap: 2px;
  }

  @media (max-width: 860px) {
    .top {
      padding-top: calc(6px + env(safe-area-inset-top));
    }
    .body {
      grid-template-columns: minmax(0, 1fr);
      gap: 20px;
      align-content: space-evenly;
      padding: 4px 20px calc(14px + env(safe-area-inset-bottom));
    }
    /* Leaves room for everything below it. */
    .cover {
      max-width: max(120px, min(52vh, 100dvh - 424px));
      margin-inline: auto;
    }
  }
  /* A phone on its side. */
  @media (orientation: landscape) and (max-width: 860px), (orientation: landscape) and (max-height: 480px) {
    .body {
      grid-template-columns: min(38vw, 100dvh - 90px) minmax(0, 520px);
      gap: 24px;
      padding: 4px 20px calc(14px + env(safe-area-inset-bottom));
    }
    .cover {
      max-width: none;
    }
    .wave {
      margin-top: 4px;
    }
    .wave :global(canvas) {
      height: 40px;
    }
    .keys {
      margin-block: 0 4px;
    }
    .keys .play {
      width: 56px;
      height: 56px;
    }
  }
</style>
