<script lang="ts">
  import { api, type Track } from '../lib/api';
  import { formatDurationMs } from '../lib/format';
  import { player } from '../lib/player.svelte';
  import VirtualList from './VirtualList.svelte';

  interface Props {
    tracks: Track[];
    subtitle: (track: Track) => string;
    /** Track numbers instead of covers. */
    numbered?: boolean;
    showFormat?: boolean;
    /** Ids of the selected tracks, or null while not selecting. */
    selected?: Set<string> | null;
    canEdit: (track: Track) => boolean;
    onPlay: (track: Track) => void;
    onSelect?: (index: number, range: boolean) => void;
    onToggleFavorite: (track: Track) => void;
    onAddToPlaylist: (track: Track) => void;
    onEdit: (track: Track) => void;
  }

  let {
    tracks,
    subtitle,
    numbered = false,
    showFormat = false,
    selected = null,
    canEdit,
    onPlay,
    onSelect,
    onToggleFavorite,
    onAddToPlaylist,
    onEdit,
  }: Props = $props();
</script>

<VirtualList items={tracks} key={(t) => t.id} rowHeight={numbered ? 46 : 52} gap={4}>
  {#snippet children(track, i)}
    <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
      <button
        class="track-main"
        aria-pressed={selected ? selected.has(track.id) : undefined}
        onclick={(e) => (selected ? onSelect?.(i, e.shiftKey) : onPlay(track))}
      >
        {#if selected}
          <span class={['check', { on: selected.has(track.id) }]}>✓</span>
        {/if}
        {#if numbered}
          <span class="track-num">{track.track_number ?? i + 1}</span>
        {:else}
          <div class="thumb">
            {#if track.has_cover}
              <img src={api.coverUrl(track.id, 128, track.cover_hash)} alt="" loading="lazy" />
            {:else}
              <span>♪</span>
            {/if}
          </div>
        {/if}
        <div class="track-meta">
          <div class="track-title">{track.title}</div>
          <div class="track-sub">{subtitle(track)}</div>
        </div>
        {#if showFormat}<span class="badge">{track.format}</span>{/if}
        <span class="dur">{formatDurationMs(track.duration_ms)}</span>
      </button>
      {#if !selected}
        <div class="row-actions">
          <button
            class={['icon-btn', { fav: track.is_favorite }]}
            onclick={() => onToggleFavorite(track)}
            title="Favorite"
            aria-label="Favorite"
            aria-pressed={track.is_favorite}
          >{track.is_favorite ? '♥' : '♡'}</button>
          <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next" aria-label="Play next">↳</button>
          <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue" aria-label="Add to queue">+Q</button>
          <button class="icon-btn" onclick={() => onAddToPlaylist(track)} title="Add to playlist" aria-label="Add to playlist">+</button>
          {#if canEdit(track)}
            <button class="icon-btn" onclick={() => onEdit(track)} title="Edit tags" aria-label="Edit tags">✎</button>
          {/if}
        </div>
      {/if}
    </div>
  {/snippet}
</VirtualList>

<style>
  .track-row {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 6px 10px;
    border-radius: 10px;
    transition: background 100ms ease;
  }
  .track-row:hover {
    background: var(--bg-hover);
  }
  .track-row.playing {
    background: var(--accent-soft);
  }
  .track-row.playing .track-title {
    color: var(--accent);
  }
  .track-main {
    all: unset;
    cursor: pointer;
    flex: 1;
    display: flex;
    align-items: center;
    gap: 12px;
    min-width: 0;
  }
  .row-actions {
    display: flex;
    align-items: center;
    gap: 2px;
    flex-shrink: 0;
  }
  .check {
    width: 18px;
    height: 18px;
    border: 1px solid var(--border);
    border-radius: 5px;
    display: grid;
    place-items: center;
    flex-shrink: 0;
    font-size: 0.75rem;
    font-weight: 700;
    color: transparent;
  }
  .check.on {
    background: var(--accent);
    border-color: var(--accent);
    color: #091018;
  }
  .thumb {
    width: 40px;
    height: 40px;
    border-radius: 7px;
    background: var(--bg-hover);
    display: grid;
    place-items: center;
    overflow: hidden;
    flex-shrink: 0;
    color: var(--text-muted);
  }
  .thumb img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .track-num {
    width: 28px;
    text-align: center;
    color: var(--text-muted);
    font-family: var(--font-mono);
    font-size: 0.85rem;
  }
  .track-meta {
    min-width: 0;
    flex: 1;
  }
  .track-title {
    font-size: 0.94rem;
    font-weight: 500;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .track-sub {
    font-size: 0.8rem;
    color: var(--text-muted);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .badge {
    font-family: var(--font-mono);
    font-size: 0.7rem;
    text-transform: uppercase;
    padding: 2px 7px;
    border-radius: 6px;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    color: var(--text-muted);
  }
  .dur {
    font-family: var(--font-mono);
    font-size: 0.82rem;
    color: var(--text-muted);
    flex-shrink: 0;
  }
  .icon-btn {
    all: unset;
    cursor: pointer;
    color: var(--text-muted);
    font-size: 0.95rem;
    padding: 4px 7px;
    border-radius: 6px;
  }
  .icon-btn:hover {
    color: var(--accent);
  }
  .icon-btn.fav {
    color: #fb7185;
  }

  @media (max-width: 480px) {
    .badge,
    .dur {
      display: none;
    }
  }
</style>
