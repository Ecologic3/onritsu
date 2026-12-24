<script lang="ts">
  import { formatSeconds } from '../lib/format';
  import { nav } from '../lib/nav.svelte';
  import { player } from '../lib/player.svelte';
  import Cover from './Cover.svelte';
  import Icon from './Icon.svelte';
  import RangeBar from './RangeBar.svelte';
  import WaveformScrubber from './WaveformScrubber.svelte';

  interface Props {
    onEqualizer: () => void;
  }

  let { onEqualizer }: Props = $props();

  const track = $derived(player.currentTrack!);
  const silent = $derived(player.muted || player.volume === 0);
  let scrubTime = $state<number | null>(null);
</script>

<footer>
  <div class="progress"><div style:width={`${(player.currentTime / (player.duration || 1)) * 100}%`}></div></div>
  <button class="song" title="Now playing" onclick={() => nav.open('now')}>
    <Cover id={track.has_cover ? track.id : null} hash={track.cover_hash} size={256} />
    <span class="text">
      <b class="cut">{track.title}</b>
      <span class="cut">{track.artist}</span>
    </span>
  </button>
  <div class="keys">
    <button class="icon-btn wide" aria-label="Previous" title="Previous" onclick={() => player.prev()}>
      <Icon name="prev" />
    </button>
    <button
      class={['icon-btn play', { waiting: player.waiting }]}
      aria-label={player.playing ? 'Pause' : 'Play'}
      title={player.playing ? 'Pause' : 'Play'}
      onclick={() => player.togglePlay()}
    ><Icon name={player.playing ? 'pause' : 'play'} /></button>
    <button class="icon-btn" aria-label="Next" title="Next" onclick={() => player.next()}>
      <Icon name="next" />
    </button>
  </div>
  <div class="wave num wide">
    <span>{formatSeconds(scrubTime ?? player.currentTime)}</span>
    <WaveformScrubber
      peaks={player.waveformPeaks}
      currentTime={player.currentTime}
      duration={player.duration}
      onSeek={(s) => player.seek(s)}
      onScrub={(s) => { scrubTime = s; }}
    />
    <span>{formatSeconds(player.duration)}</span>
  </div>
  <div class="tools wide">
    <button
      class={['icon-btn', { on: player.shuffle }]}
      aria-label="Shuffle"
      title="Shuffle"
      aria-pressed={player.shuffle}
      onclick={() => player.toggleShuffle()}
    ><Icon name="shuffle" /></button>
    <button
      class={['icon-btn', { on: player.repeat !== 'off' }]}
      aria-label={`Repeat: ${player.repeat}`}
      title={`Repeat: ${player.repeat}`}
      onclick={() => player.cycleRepeat()}
    ><Icon name={player.repeat === 'one' ? 'one' : 'repeat'} /></button>
    <button
      class={['icon-btn', { on: player.eqEnabled }]}
      aria-label="Equalizer"
      title="Equalizer"
      onclick={onEqualizer}
    ><Icon name="eq" /></button>
    <button
      class="icon-btn"
      aria-label={player.muted ? 'Unmute' : 'Mute'}
      title={player.muted ? 'Unmute' : 'Mute'}
      onclick={() => player.toggleMute()}
    ><Icon name={silent ? 'mute' : 'vol'} /></button>
    <div class="volume">
      <RangeBar
        label="Volume"
        min={0}
        max={1}
        step={0.01}
        value={player.muted ? 0 : player.volume}
        onInput={(v) => player.setVolume(v)}
      />
    </div>
  </div>
  <button class="icon-btn" aria-label="Close player" title="Close player" onclick={() => player.clearQueue()}>
    <Icon name="close" />
  </button>
</footer>

<style>
  footer {
    position: relative;
    display: grid;
    grid-template-columns: minmax(180px, 330px) auto minmax(160px, 1fr) auto 48px;
    align-items: center;
    height: var(--bar);
    background: var(--up);
    border-top: 1px solid var(--line);
  }
  .progress {
    display: none;
  }
  .song {
    --cover: 91px;
    --cover-radius: 0;
    display: flex;
    align-items: center;
    gap: 12px;
    padding-inline-end: 14px;
  }
  .text {
    flex: 1;
  }
  .text > * {
    display: block;
  }
  .text b {
    font-weight: 500;
  }
  .text span {
    color: var(--muted);
    font-size: 13px;
  }
  .keys,
  .tools {
    display: flex;
    align-items: center;
    padding-inline: 10px;
  }
  .keys .icon-btn {
    color: var(--text);
  }
  .play {
    --icon: 32px;
  }
  .wave {
    display: flex;
    align-items: center;
    gap: 12px;
    color: var(--muted);
    font-size: 13px;
  }
  .wave span {
    flex: none;
  }
  .volume {
    display: flex;
    width: 92px;
  }

  @media (max-width: 1100px) {
    .volume {
      display: none;
    }
  }
  @media (max-width: 860px) {
    footer {
      grid-template-columns: minmax(0, 1fr) auto 48px;
      padding-bottom: env(safe-area-inset-bottom);
    }
    .wide {
      display: none;
    }
    .progress {
      position: absolute;
      inset: -1px 0 auto;
      display: block;
      height: 2px;
      background: var(--idle);
    }
    .progress div {
      height: 100%;
      background: var(--accent);
    }
    .song {
      --cover: 44px;
      --cover-radius: 3px;
      height: 100%;
      padding-inline: 10px;
    }
    .keys {
      padding-inline: 0;
    }
  }
</style>
