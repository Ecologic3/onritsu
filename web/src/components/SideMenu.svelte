<script lang="ts">
  import { library, SMART_PLAYLISTS } from '../lib/library.svelte';
  import { newPlaylist } from '../lib/menus';
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import { player } from '../lib/player.svelte';
  import { pageOf, type Route } from '../lib/route';
  import type { IconName } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';

  function isOpen(route: Route): boolean {
    return page.id === pageOf(route) || page.id.startsWith(`${pageOf(route)}/`);
  }

  const playlist = (id: string): Route => ({ tab: 'playlists', playlist: id });
</script>

{#snippet link(route: Route, icon: IconName, label: string, count: string | number = '')}
  <button
    class={['link', { open: isOpen(route), playing: player.source?.page === pageOf(route) }]}
    aria-current={isOpen(route) ? 'page' : undefined}
    onclick={() => nav.go(route)}
  >
    <Icon name={icon} />
    <span class="cut">{label}</span>
    <i class="num">{count}</i>
  </button>
{/snippet}

<div class="brand"><Icon name="logo" />Onritsu</div>
<nav aria-label="Menu">
  <div class="scroll">
    <button class="link" disabled={!player.currentTrack} onclick={() => nav.open('now')}>
      <Icon name="now" /><span>Now playing</span>
    </button>
    {@render link(
      { tab: 'queue' },
      'queue',
      'Queue',
      player.currentTrack ? `${player.index + 1} of ${player.entries.length}` : '',
    )}
    {@render link({ tab: 'add' }, 'add', 'Add music')}
    {@render link({ tab: 'stats' }, 'stats', 'Stats')}

    <h2 class="heading">
      <span>Playlists</span>
      <button class="icon-btn" aria-label="New playlist" onclick={() => void newPlaylist()}>
        <Icon name="plus" />
      </button>
    </h2>
    {@render link({ tab: 'songs' }, 'all', 'All songs', library.songs ?? '')}
    {@render link(playlist('favorites'), 'heart', SMART_PLAYLISTS.favorites, library.favorites ?? '')}
    {#each library.playlists as own (own.id)}
      {@render link(playlist(own.id), 'list', own.name, own.track_count)}
    {/each}
    {@render link(playlist('recently-added'), 'recent', SMART_PLAYLISTS['recently-added'])}
    {@render link(playlist('most-played'), 'top', SMART_PLAYLISTS['most-played'])}
    {@render link(playlist('never-played'), 'never', SMART_PLAYLISTS['never-played'])}

    <h2 class="heading"><span>Browse</span></h2>
    {@render link({ tab: 'artists' }, 'artist', 'Artists')}
    {@render link({ tab: 'albums' }, 'album', 'Albums')}
    {@render link({ tab: 'folders' }, 'folder', 'Folders')}
  </div>
  <div class="settings">{@render link({ tab: 'settings' }, 'gear', 'Settings')}</div>
</nav>

<style>
  .brand {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 14px 18px 10px;
    font-size: 18px;
    font-weight: 700;
  }
  .brand :global(svg) {
    color: var(--accent);
  }
  nav {
    flex: 1;
    display: flex;
    flex-direction: column;
    min-height: 0;
  }
  .scroll {
    flex: 1;
    padding-bottom: 12px;
  }
  .settings {
    padding-block: 6px;
    border-top: 1px solid var(--line);
  }
  .link {
    --icon: 19px;
    position: relative;
    display: flex;
    align-items: center;
    gap: 13px;
    width: 100%;
    height: 38px;
    padding-inline: 18px;
  }
  .link :global(svg) {
    color: var(--muted);
  }
  .link span {
    flex: 1;
  }
  .link i {
    color: var(--muted);
    font-size: 13px;
    font-style: normal;
  }
  .link:hover:enabled {
    background: var(--hover);
  }
  .link.open {
    background: var(--soft);
  }
  .link.open::before {
    content: '';
    position: absolute;
    inset: 0 auto 0 0;
    width: 3px;
    background: var(--accent);
  }
  .link.open span,
  .link.open :global(svg),
  .link.playing span,
  .link.playing :global(svg) {
    color: var(--accent);
  }
  .heading {
    height: 44px;
    padding: 12px 6px 0 18px;
  }
  .heading .icon-btn {
    height: 38px;
  }

  @media (max-width: 860px) {
    .heading .icon-btn {
      height: 44px;
    }
    .link {
      --icon: 21px;
      height: 46px;
    }
    .settings {
      padding-bottom: calc(6px + env(safe-area-inset-bottom));
    }
  }
</style>
