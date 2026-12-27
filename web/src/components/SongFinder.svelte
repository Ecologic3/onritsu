<script lang="ts">
  import { errorLabel } from '../lib/api';
  import { finder, isLink, type FoundSong } from '../lib/finder.svelte';
  import { formatDurationMs } from '../lib/format';
  import { player } from '../lib/player.svelte';
  import { ui } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';
  import LoadError from './LoadError.svelte';
  import Row from './Row.svelte';

  let field: HTMLInputElement | null = $state(null);

  function openImporters(at: Element) {
    ui.openMenu(at, 'Importer', () =>
      finder.choices.map((imp) => ({
        label: imp.name,
        active: imp.id === finder.importerId,
        run: () => finder.choose(imp.id),
      })),
    );
  }

  function openLibraries(at: Element) {
    ui.openMenu(at, 'Library', () =>
      finder.usable.map((lib) => ({
        label: lib.name,
        active: lib.id === finder.target?.id,
        run: () => { finder.libraryId = lib.id; },
      })),
    );
  }

  function clear() {
    finder.clear();
    field?.focus();
  }

  function isPlaying(song: FoundSong): boolean {
    return song.state === 'added' && song.trackId !== undefined && song.trackId === player.currentTrack?.id;
  }
</script>

<form role="search" onsubmit={(e) => { e.preventDefault(); void finder.search(); }}>
  <div class="line">
    <input
      bind:this={field}
      type="search"
      enterkeyhint="search"
      placeholder="Song or link"
      aria-label="Song or link"
      autocomplete="off"
      bind:value={finder.query}
    />
    {#if finder.query || finder.asked}
      <button type="button" class="icon-btn" aria-label="Clear" title="Clear" onclick={clear}><Icon name="close" /></button>
    {/if}
  </div>
  <button class="text-btn" disabled={!finder.query.trim() || !finder.target || finder.searching}>
    {isLink(finder.query) ? 'Add' : 'Search'}
  </button>
</form>

{#if finder.wanted}
  <div class="entry">
    <span class="grow">Missing song</span>
    <span class="value cut">{finder.wanted.artist} - {finder.wanted.title}</span>
  </div>
{/if}
{#if finder.choices.length > 1}
  <button class="entry" aria-haspopup="menu" onclick={(e) => openImporters(e.currentTarget)}>
    <span class="grow">Importer</span><span class="value cut">{finder.importer?.name}</span>
  </button>
{/if}
{#if finder.usable.length > 1}
  <button class="entry" aria-haspopup="menu" onclick={(e) => openLibraries(e.currentTarget)}>
    <span class="grow">Library</span><span class="value cut">{finder.target?.name}</span>
  </button>
{/if}

{#if finder.error}
  <LoadError error={finder.error} onRetry={() => void finder.search()} />
{:else if finder.searching}
  <div class="searching" role="status" aria-label="Searching"><span class="ring"></span></div>
{:else if finder.songs?.length === 0}
  <div class="empty">No matches</div>
{:else if finder.songs}
  <div role="list" aria-label="Results">
    {#each finder.songs as song (song.key)}
      <Row
        title={song.title}
        sub={[song.artist, song.album].filter(Boolean).join(' - ')}
        failed={song.state === 'failed' ? `Not added: ${song.error}` : undefined}
        cover={{ id: null, url: song.cover }}
        end={song.durationMs ? formatDurationMs(song.durationMs) : ''}
        playing={isPlaying(song)}
        onOpen={() => finder.open(song)}
      >
        {#snippet action()}
          {#if song.state === 'added'}
            <span class="icon-btn" role="img" aria-label="Added"><Icon name="check" /></span>
          {:else if song.state === 'adding'}
            <span class="icon-btn" role="img" aria-label="Adding"><span class="ring"></span></span>
          {:else if song.state === 'failed'}
            <button class="text-btn" aria-label={`Retry ${song.title}`} onclick={() => void finder.add(song)}>Retry</button>
          {:else}
            <button class="icon-btn on" aria-label={`Add ${song.title}`} onclick={() => void finder.add(song)}>
              <Icon name="add" />
            </button>
          {/if}
        {/snippet}
      </Row>
    {/each}
  </div>
{:else if finder.others.length > 0}
  {#each finder.others as job (job.id)}
    <div class="entry">
      <span class="grow">
        <span class="cut">{job.title || job.id}</span>
        {#if job.error}<span class="sub fail cut">{errorLabel(job.error)}</span>{/if}
      </span>
      <span class="value">{job.status === 'error' ? 'Not added' : 'Adding'}</span>
    </div>
  {/each}
{/if}

<style>
  form {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 4px calc(var(--inset) - 8px) 8px var(--inset);
  }
  .line {
    flex: 1;
    display: flex;
    align-items: center;
    height: 44px;
    border-bottom: 1px solid var(--line);
  }
  .line:focus-within {
    border-color: var(--accent);
  }
  .line input {
    flex: 1;
    height: 100%;
    font-size: 16px;
  }
  .line input:focus-visible {
    outline: none;
  }
  .searching {
    display: flex;
    align-items: center;
    height: 56px;
    padding-inline: var(--inset);
  }
  .ring {
    width: 20px;
    height: 20px;
    border: 3px solid var(--idle);
    border-top-color: var(--accent);
    border-radius: 50%;
    animation: turn 800ms linear infinite;
  }
  @keyframes turn {
    to {
      transform: rotate(1turn);
    }
  }
  .entry .cut {
    display: block;
  }
  .entry .fail {
    color: var(--danger);
  }
</style>
