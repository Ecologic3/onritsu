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
  const listed = $derived(page.hasSongs || page.route.missing || ['artists', 'albums', 'folders'].includes(tab));

  /** The page above an opened artist, album, folder or settings page. */
  const parent = $derived.by<Route | null>(() => {
    const { artist, album, folder, settings, missing } = page.route;
    if (folder) return { tab, folder: folder.split('/').slice(0, -1).join('/') || undefined };
    return artist !== undefined || album || settings || missing ? { tab } : null;
  });

  const chosen = $derived(page.selectedTracks);
  const none = $derived(chosen.length === 0);
  const filtering = $derived(filterOpen || Boolean(page.route.query));

  $effect(() => {
    void page.id;
    void page.reordering;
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

  function clearFilter() {
    nav.filter('');
    filterOpen = true;
    filterEl?.focus();
  }

  function withSelected(run: (tracks: typeof chosen) => void) {
    run(chosen);
    page.selected = null;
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
    {#if listed}<p class="num cut">{page.summary || '\u00a0'}</p>{/if}
  </div>
  {#if listed}
    <div class="filter">
      <input
        bind:this={filterEl}
        type="search"
        placeholder="Filter"
        aria-label="Filter"
        autocomplete="off"
        value={page.route.query ?? ''}
        oninput={(e) => nav.filter(e.currentTarget.value)}
      />
      {#if page.route.query}
        <button class="icon-btn" aria-label="Clear" title="Clear" onclick={clearFilter}><Icon name="close" /></button>
      {/if}
    </div>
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
      onclick={() => {
        if (page.selected) page.selected = null;
        else nav.select();
      }}
    ><Icon name="select" /></button>
    {#if tab !== 'queue'}
      <button
        class={['icon-btn', { on: page.sort !== page.defaultSort }]}
        aria-label="Sort"
        aria-haspopup="menu"
        onclick={(e) => openSortMenu(e.currentTarget)}
      ><Icon name="sort" /></button>
    {/if}
    {#if page.rows.length > 0 || page.playlist || page.route.query}
      <button
        class="icon-btn"
        aria-label="More"
        disabled={page.rows.length === 0 && !page.playlist}
        aria-haspopup="menu"
        onclick={(e) => openListMenu(e.currentTarget)}
      ><Icon name="more" /></button>
    {/if}
  {/if}
</header>

{#if page.selected}
  <div class="selection">
    <span class="num">{chosen.length} selected</span>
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
      onclick={() => { ui.picking = chosen; }}
    ><Icon name="plus" /></button>
    <button class="icon-btn" aria-label="Close" title="Close" onclick={() => { page.selected = null; }}>
      <Icon name="close" />
    </button>
  </div>
{:else if page.reordering}
  <div class="selection">
    <span>Reorder</span>
    <button class="text-btn" onclick={() => { page.reordering = false; }}>Done</button>
  </div>
{/if}

<style>
  header {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    min-height: 66px;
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
  .filter {
    --icon: 18px;
    display: flex;
    align-items: center;
    width: 230px;
    height: 36px;
    margin-inline-end: 8px;
    border-bottom: 1px solid var(--line);
  }
  /* Without buttons to its right the field ends where the rows end. */
  .filter:not(:has(~ .icon-btn:not(.narrow))) {
    margin-inline-end: 16px;
  }
  .filter:has(input:focus) {
    border-color: var(--accent);
  }
  .filter .icon-btn {
    width: 32px;
    height: 100%;
  }
  input {
    flex: 1;
    min-width: 0;
    height: 100%;
    padding-inline: 4px;
    font-size: 16px;
  }
  input:focus,
  input:focus-visible {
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
    .filter .icon-btn {
      width: 44px;
    }
    header .filter {
      order: 1;
      width: calc(100% - 20px);
      height: 42px;
      margin: 4px 10px 6px !important;
    }
    header:not(.filtering) .filter {
      display: none;
    }
  }
</style>
