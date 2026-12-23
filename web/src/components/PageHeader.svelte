<script lang="ts">
  import { addToQueue, openListMenu, openSortMenu, playNext } from '../lib/menus';
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import type { Route } from '../lib/route';
  import { ui } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';

  let filterEl: HTMLInputElement | null = $state(null);
  // Narrow screens hide the field until it is needed.
  let filterOpen = $state(false);

  const { tab } = $derived(page.route);
  const listed = $derived(page.hasSongs || ['artists', 'albums', 'folders'].includes(tab));

  /** The page above an opened artist, album, folder or settings page. */
  const parent = $derived.by<Route | null>(() => {
    const { artist, album, folder, settings } = page.route;
    if (folder) return { tab, folder: folder.split('/').slice(0, -1).join('/') || undefined };
    return artist !== undefined || album || settings ? { tab } : null;
  });

  const none = $derived(page.selected?.size === 0);
  const filtering = $derived(filterOpen || Boolean(page.route.query));

  $effect(() => {
    void page.id;
    filterOpen = false;
  });

  export function focusFilter() {
    if (!listed) return;
    filterOpen = true;
    // The field shows with the next frame on narrow screens.
    requestAnimationFrame(() => filterEl?.focus());
  }

  function toggleFilter() {
    if (!filtering) {
      focusFilter();
      return;
    }
    filterOpen = false;
    nav.filter('');
  }

  function withSelected(run: (tracks: typeof page.selectedTracks) => void) {
    const tracks = page.selectedTracks;
    page.selected = null;
    if (tracks.length > 0) run(tracks);
  }

</script>

<header class={{ filtering }}>
  {#if parent}
    <button class="icon-btn" aria-label="Back" onclick={() => nav.back(parent)}>
      <Icon name="back" />
    </button>
  {:else}
    <button class="icon-btn narrow" aria-label="Menu" onclick={() => nav.open('menu')}>
      <Icon name="menu" />
    </button>
  {/if}
  <div class="title">
    <h1 class="cut">{page.title}</h1>
    {#if page.summary}<p class="num cut">{page.summary}</p>{/if}
  </div>
  {#if listed}
    <input
      bind:this={filterEl}
      type="search"
      placeholder="Filter"
      aria-label="Filter"
      autocomplete="off"
      value={page.route.query ?? ''}
      oninput={(e) => nav.filter(e.currentTarget.value)}
    />
    <button
      class={['icon-btn narrow', { on: filtering }]}
      aria-label="Filter"
      aria-expanded={filtering}
      onclick={toggleFilter}
    ><Icon name="find" /></button>
  {/if}
  {#if page.hasSongs}
    <button
      class={['icon-btn', { on: page.selected }]}
      aria-label="Select"
      aria-pressed={page.selected !== null}
      onclick={() => { page.selected = page.selected ? null : new Set(); }}
    ><Icon name="select" /></button>
    {#if tab !== 'queue'}
      <button
        class={['icon-btn', { on: page.sort }]}
        aria-label="Sort"
        aria-haspopup="menu"
        onclick={(e) => openSortMenu(e.currentTarget)}
      ><Icon name="sort" /></button>
    {/if}
    {#if page.rows.length > 0 || page.playlist}
      <button
        class="icon-btn"
        aria-label="More"
        aria-haspopup="menu"
        onclick={(e) => openListMenu(e.currentTarget)}
      ><Icon name="more" /></button>
    {/if}
  {/if}
</header>

{#if page.selected}
  <div class="selection">
    <span class="num">{page.selected.size} selected</span>
    <button
      class="icon-btn"
      aria-label="All"
      title="All"
      onclick={() => { page.selected = new Set(page.rows.map((row) => row.key)); }}
    ><Icon name="check" /></button>
    <button class="icon-btn" aria-label="Play next" title="Play next" disabled={none} onclick={() => withSelected(playNext)}>
      <Icon name="next1" />
    </button>
    <button class="icon-btn" aria-label="Add to queue" title="Add to queue" disabled={none} onclick={() => withSelected(addToQueue)}>
      <Icon name="queue" />
    </button>
    <button
      class="icon-btn"
      aria-label="Add to playlist"
      title="Add to playlist"
      disabled={none}
      onclick={() => withSelected((tracks) => { ui.picking = tracks; })}
    ><Icon name="plus" /></button>
    <button class="icon-btn" aria-label="Close" title="Close" onclick={() => { page.selected = null; }}>
      <Icon name="close" />
    </button>
  </div>
{/if}

<style>
  header {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    padding: 12px 4px 10px 20px;
  }
  header > .icon-btn:first-child {
    margin-inline-start: -14px;
  }
  .title {
    flex: 1;
  }
  h1 {
    margin: 0;
    font-size: 20px;
    font-weight: 700;
    line-height: 1.25;
  }
  p {
    margin: 0;
    color: var(--muted);
    font-size: 13px;
  }
  input {
    width: 230px;
    height: 36px;
    margin-inline-end: 8px;
    padding-inline: 4px;
    border-bottom: 1px solid var(--line);
    font-size: 16px;
  }
  /* Without buttons to its right the field ends where the rows end. */
  input:not(:has(~ .icon-btn:not(.narrow))) {
    margin-inline-end: 16px;
  }
  input:focus,
  input:focus-visible {
    border-color: var(--accent);
    outline: none;
  }
  .narrow {
    display: none;
  }
  .selection {
    display: flex;
    align-items: center;
    padding-inline: var(--inset) 4px;
    background: var(--soft);
  }
  .selection span {
    flex: 1;
  }

  @media (max-width: 860px) {
    header {
      min-height: 60px;
      padding: 6px 4px;
    }
    header > .icon-btn:first-child {
      margin: 0;
    }
    .title {
      padding-inline-start: 4px;
    }
    h1 {
      font-size: 19px;
    }
    .narrow {
      display: grid;
    }
    header input {
      order: 1;
      width: calc(100% - 20px);
      height: 42px;
      margin: 4px 10px 6px !important;
    }
    header:not(.filtering) input {
      display: none;
    }
  }
</style>
