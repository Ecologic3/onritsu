<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import AddMusicView from './components/AddMusicView.svelte';
  import ApiKeysView from './components/ApiKeysView.svelte';
  import AuthView from './components/AuthView.svelte';
  import GroupList from './components/GroupList.svelte';
  import InvitesView from './components/InvitesView.svelte';
  import LibrariesView from './components/LibrariesView.svelte';
  import LoadError from './components/LoadError.svelte';
  import MissingList from './components/MissingList.svelte';
  import NowPlaying, { type Tool } from './components/NowPlaying.svelte';
  import PageHeader from './components/PageHeader.svelte';
  import PasswordDialog from './components/PasswordDialog.svelte';
  import PlayerBar from './components/PlayerBar.svelte';
  import PlaylistPicker from './components/PlaylistPicker.svelte';
  import PopupMenu from './components/PopupMenu.svelte';
  import QuestionDialog from './components/QuestionDialog.svelte';
  import ServerStatus from './components/ServerStatus.svelte';
  import SettingsView from './components/SettingsView.svelte';
  import ShortcutsDialog from './components/ShortcutsDialog.svelte';
  import SideMenu from './components/SideMenu.svelte';
  import SongList from './components/SongList.svelte';
  import StatsView from './components/StatsView.svelte';
  import TagEditorModal from './components/TagEditorModal.svelte';
  import UsersView from './components/UsersView.svelte';
  import { ApiError, api, errorLabel, setUnauthorizedHandler, type UserInfo } from './lib/api';
  import { readable, toHex } from './lib/accent';
  import { appearance } from './lib/appearance.svelte';
  import { keep } from './lib/keep.svelte';
  import { dialog } from './lib/dialog';
  import { finder } from './lib/finder.svelte';
  import { finishSignOut, signOut } from './lib/signOut';
  import { library } from './lib/library.svelte';
  import { nav } from './lib/nav.svelte';
  import { page } from './lib/page.svelte';
  import { player } from './lib/player.svelte';
  import { ui } from './lib/ui.svelte';
  import { uploader } from './lib/uploader.svelte';

  let authReady = $state(false);
  let setupRequired = $state(false);
  let defaultMusicDir = $state<string | null>(null);
  let setupLibraryCount = $state(0);
  let startError = $state<unknown>(null);
  let signedOutBy = $state<string | null>(null);

  let shortcutsOpen = $state(false);
  let passwordOpen = $state(false);
  let tool = $state<Tool>(null);
  let lyrics = $state(false);

  let header: PageHeader | null = $state(null);
  let scroller: HTMLElement | null = $state(null);

  const { tab, settings } = $derived(page.route);
  const nowOpen = $derived(nav.overlay === 'now' && player.currentTrack !== null);

  $effect(() => {
    nav.scroller = scroller;
    nav.focusPage();
  });

  // The button that ended it is gone.
  $effect(() => {
    if (!page.inMode) nav.focusPage();
  });

  $effect(() => {
    if (!player.error) return;
    ui.fail(null, player.error);
    player.error = null;
  });

  // A song that is not in the library may be one to add.
  const missing = $derived(
    tab === 'songs' && Boolean(page.route.query) && !page.loading && page.rows.length === 0 && library.writable.length > 0,
  );
  $effect(() => {
    if (missing && !untrack(() => finder.importer)) untrack(() => void finder.load(true));
  });

  // The server finds new files on its own.
  $effect(() => {
    if (!library.user || tab !== 'songs' || page.loading || page.error || page.tracks.length > 0) return;
    const timer = window.setInterval(() => {
      void library.loadLibraries().then(() => {
        if (library.songs) void page.load();
      }).catch(() => {});
    }, 4000);
    return () => window.clearInterval(timer);
  });

  // Nothing is left to show once the queue is empty.
  $effect(() => {
    if (nav.overlay === 'now' && !player.currentTrack) nav.close();
  });

  $effect(() => {
    const track = player.currentTrack;
    document.title = track ? `${track.title} - ${track.artist}` : 'Onritsu';
  });

  function resetClientState() {
    if (!library.user) return;
    keep.stop();
    player.clearSession();
    ui.closeAll();
    ui.clearMessages();
    shortcutsOpen = false;
    passwordOpen = false;
    tool = null;
    lyrics = false;
    library.reset(null);
    finder.reset();
    uploader.reset();
    nav.reset();
  }

  function handleUnauthorized() {
    if (library.user) signedOutBy = errorLabel('unauthorized');
    resetClientState();
  }

  async function bootstrap() {
    authReady = false;
    startError = null;
    try {
      await finishSignOut();
      await keep.open();
      const setup = await api.setupStatus();
      setupRequired = setup.setup_required;
      defaultMusicDir = setup.default_music_dir;
      setupLibraryCount = setup.library_count ?? 0;

      if (!setupRequired) {
        try {
          onAuthenticated((await api.me()).user);
        } catch (err) {
          if (!(err instanceof ApiError && err.status === 401)) throw err;
        }
      }
    } catch (err) {
      startError = err;
    } finally {
      authReady = true;
    }
  }

  function onAuthenticated(user: UserInfo) {
    library.reset(user);
    finder.reset();
    setupRequired = false;
    signedOutBy = null;
    // An invite link was used, or is of no use with an account.
    window.history.replaceState(window.history.state, '', window.location.pathname + window.location.hash);
    player.startSession(user.id);
    page.start(user.id);
    keep.start(user);
    void page.load();
    void library.loadLibraries().catch((err: unknown) => ui.fail(err, 'Libraries not loaded'));
    void library.loadPlaylists().catch((err: unknown) => ui.fail(err, 'Playlists not loaded'));
  }

  async function handleLogout() {
    // What cannot be sent now stays in the outbox.
    await player.finishSession().catch(() => {});
    try {
      await signOut();
    } catch (err) {
      ui.fail(err, 'Sign out failed');
      return;
    }
    if (keep.isOn) void keep.forget();
    resetClientState();
  }

  /** Looks for a new song with the words of the filter. */
  function findNew() {
    finder.clear();
    finder.query = page.route.query ?? '';
    nav.go({ tab: 'add' });
    void finder.search();
  }

  function openEqualizer() {
    tool = 'eq';
    nav.open('now');
  }

  function toggleLyrics() {
    if (!player.currentTrack) return;
    lyrics = !(nowOpen && lyrics);
    if (lyrics) nav.open('now');
  }

  function handleKeydown(e: KeyboardEvent) {
    if (!library.user || e.repeat || e.defaultPrevented) return;
    if (e.ctrlKey || e.altKey || e.metaKey) return;
    if (nav.covered) {
      if (shortcutsOpen && e.key === '?') shortcutsOpen = false;
      return;
    }
    const target = e.target instanceof HTMLElement ? e.target : null;
    if (e.key === 'Escape') {
      if (page.inMode) {
        page.endModes();
      } else {
        target?.blur();
        nav.focusPage();
      }
      return;
    }
    // A focused control keeps its own keys.
    if (target?.isContentEditable || target?.closest('input, textarea, button, a, [role="slider"]')) return;
    if (e.code === 'Space') {
      e.preventDefault();
      player.togglePlay();
    } else if (e.code === 'ArrowRight') {
      e.preventDefault();
      player.seekRelative(5);
    } else if (e.code === 'ArrowLeft') {
      e.preventDefault();
      player.seekRelative(-5);
    } else if (e.key === '/') {
      e.preventDefault();
      if (!nowOpen) header?.focusFilter();
    } else if (e.key === '?') {
      e.preventDefault();
      shortcutsOpen = true;
    } else if (e.key === 'm' || e.key === 'M') {
      player.toggleMute();
    } else if (e.key === 'n' || e.key === 'N') {
      player.next();
    } else if (e.key === 'p' || e.key === 'P') {
      player.prev();
    } else if (e.key === 'l' || e.key === 'L') {
      toggleLyrics();
    }
  }

  // A mouse click leaves focus on the control, where it would swallow the next shortcut.
  function handleClick(e: MouseEvent) {
    if (e.detail === 0 || !(e.target instanceof Element)) return;
    const control = e.target.closest<HTMLElement>('button, input[type="range"], [role="slider"]');
    if (!control || control !== document.activeElement) return;
    control.blur();
    nav.focusPage();
  }

  /** Swiping right opens the menu on narrow screens, swiping left closes it. */
  function swipe(node: HTMLElement) {
    let start: Touch | null = null;
    function handleStart(e: TouchEvent) {
      const usable = e.touches.length === 1 && !(e.target as Element).closest('input, canvas, .grip');
      start = usable ? e.touches[0] : null;
    }
    function handleEnd(e: TouchEvent) {
      if (!start) return;
      const dx = e.changedTouches[0].clientX - start.clientX;
      const dy = e.changedTouches[0].clientY - start.clientY;
      start = null;
      if (Math.abs(dx) < 60 || Math.abs(dx) < 2 * Math.abs(dy) || nowOpen || nav.covered) return;
      if (dx < 0 && nav.overlay === 'menu') nav.close();
      else if (dx > 0 && nav.narrow) nav.open('menu');
    }
    node.addEventListener('touchstart', handleStart, { passive: true });
    node.addEventListener('touchend', handleEnd, { passive: true });
    return () => {
      node.removeEventListener('touchstart', handleStart);
      node.removeEventListener('touchend', handleEnd);
    };
  }

  function handleVisibility() {
    if (document.visibilityState !== 'visible' || !library.user) return;
    library.refresh();
    page.refresh();
    void keep.sync();
  }

  // Songs were added or removed.
  $effect(() => {
    if (library.songs !== null) void untrack(() => keep.sync(0));
  });

  onMount(() => {
    setUnauthorizedHandler(handleUnauthorized);
    appearance.start();
    nav.start();
    void bootstrap();
    window.addEventListener('keydown', handleKeydown);
    window.addEventListener('click', handleClick);
    document.addEventListener('visibilitychange', handleVisibility);
    return () => {
      setUnauthorizedHandler(null);
      appearance.stop();
      nav.stop();
      window.removeEventListener('keydown', handleKeydown);
      window.removeEventListener('click', handleClick);
      document.removeEventListener('visibilitychange', handleVisibility);
    };
  });

  /** The first color of a page is there at once, only a change between two covers moves. */
  let ownAccent = $state(false);
  $effect(() => {
    if (!page.accent) {
      ownAccent = false;
      return;
    }
    const timer = setTimeout(() => { ownAccent = true; }, 50);
    return () => clearTimeout(timer);
  });
</script>

{#if library.user}
  <div class={['shell', { playing: player.currentTrack }]} inert={nowOpen} {@attach swipe}>
    {#if nav.overlay === 'menu'}
      <div class="scrim" role="presentation" onclick={() => nav.close()}></div>
      <aside class="drawer" aria-label="Menu" {@attach dialog(() => nav.close())}><SideMenu /></aside>
    {/if}
    <aside class="side"><SideMenu /></aside>

    <main class={{ moves: ownAccent }} style:--accent={page.accent && toHex(readable(page.accent, appearance.theme))}>
      <PageHeader bind:this={header} />
      <div class="page scroll" bind:this={scroller} tabindex="-1">
        {#key `${nav.visits} ${page.id}`}
          {#if page.error}
            <LoadError error={page.error} onRetry={() => void page.load()} />
          {:else if tab === 'stats'}
            <StatsView />
          {:else if page.route.missing}
            {#if page.shownMissing.length > 0}<MissingList />
            {:else if !page.loading}<div class="empty">{page.route.query ? 'No matches' : 'No songs'}</div>{/if}
          {:else if tab === 'add'}
            <AddMusicView />
          {:else if settings === 'libraries'}
            <LibrariesView />
          {:else if settings === 'status'}
            <ServerStatus />
          {:else if settings === 'users' && library.isAdmin}
            <UsersView />
          {:else if settings === 'invites' && library.isAdmin}
            <InvitesView />
          {:else if settings === 'keys'}
            <ApiKeysView />
          {:else if tab === 'settings'}
            <SettingsView
              onPassword={() => { passwordOpen = true; }}
              onShortcuts={() => { shortcutsOpen = true; }}
              onSignOut={() => void handleLogout()}
            />
          {:else}
            {#if page.groups.length > 0}<GroupList />{/if}
            {#if page.rows.length > 0}<SongList />{/if}
            {#if page.shownMissing.length > 0}
              <h2 class="heading">Missing</h2>
              <MissingList />
            {:else if page.groups.length === 0 && page.rows.length === 0 && !page.loading}
              <div class="empty">
                {page.route.query ? 'No matches' : 'No songs'}
                {#if tab === 'songs' && page.route.query && finder.ready}
                  <button class="text-btn" onclick={findNew}>Add music</button>
                {:else if tab === 'songs' && !page.route.query}
                  {#if library.writable.length > 0}
                    <button class="text-btn" onclick={() => nav.go({ tab: 'add' })}>Add music</button>
                  {:else if library.isAdmin}
                    <button class="text-btn" onclick={() => nav.go({ tab: 'settings', settings: 'libraries' })}>
                      Add library
                    </button>
                  {/if}
                {/if}
              </div>
            {/if}
          {/if}
        {/key}
      </div>
    </main>

    {#if player.currentTrack}<PlayerBar onEqualizer={openEqualizer} />{/if}
  </div>

  {#if nowOpen}<NowPlaying bind:tool bind:lyrics />{/if}
  {#if shortcutsOpen}<ShortcutsDialog onClose={() => { shortcutsOpen = false; }} />{/if}
  {#if passwordOpen}<PasswordDialog onClose={() => { passwordOpen = false; }} />{/if}
  {#if ui.picking}<PlaylistPicker tracks={ui.picking} onClose={() => { ui.picking = null; }} />{/if}
  {#if ui.editing}
    <TagEditorModal
      track={ui.editing}
      onSaved={(updated) => {
        page.updateTrack(updated);
        player.updateTrack(updated);
        if (ui.editing?.id === updated.id) ui.editing = null;
        ui.say('Saved');
      }}
      onDeleted={(trackId) => {
        page.changeTracks((t) => (t.id === trackId ? null : t));
        player.removeTrackById(trackId);
        if (ui.editing?.id === trackId) ui.editing = null;
        ui.say('Deleted');
        library.refresh();
      }}
      onClose={() => { ui.editing = null; }}
    />
  {/if}
{:else if startError}
  <main class="start"><LoadError error={startError} onRetry={() => void bootstrap()} /></main>
{:else if authReady}
  <AuthView {setupRequired} {defaultMusicDir} libraryCount={setupLibraryCount} failure={signedOutBy} {onAuthenticated} />
{/if}

{#if ui.question}{#key ui.question}<QuestionDialog />{/key}{/if}
<PopupMenu />
{#if ui.message}
  <button
    class={['message', { fail: ui.message.error, playing: player.currentTrack && !nowOpen }]}
    role={ui.message.error ? 'alert' : 'status'}
    onclick={() => ui.closeMessage()}
  >{ui.message.text}</button>
{/if}

<style>
  .shell {
    display: grid;
    grid-template: minmax(0, 1fr) auto / 264px minmax(0, 1fr);
    height: 100%;
  }
  .shell.playing {
    --bar: 92px;
  }
  .shell > :global(footer) {
    grid-column: 1 / -1;
  }
  .side,
  .drawer {
    display: flex;
    flex-direction: column;
    background: var(--up);
    border-inline-end: 1px solid var(--line);
    outline: none;
  }
  .drawer {
    position: fixed;
    inset: 0 auto 0 0;
    z-index: 30;
    width: 300px;
    max-width: 86vw;
    padding-top: env(safe-area-inset-top);
    animation: slide 200ms;
  }
  .scrim {
    position: fixed;
    inset: 0;
    z-index: 29;
    background: rgba(0, 0, 0, 0.5);
    animation: fade 200ms;
  }
  @keyframes slide {
    from {
      translate: -100%;
    }
  }
  @keyframes fade {
    from {
      opacity: 0;
    }
  }
  main {
    position: relative;
    isolation: isolate;
    display: flex;
    flex-direction: column;
    overflow: clip;
    background: radial-gradient(circle at top right, var(--soft), transparent 60%), var(--bg);
  }
  .start {
    height: 100%;
    justify-content: center;
  }
  .page {
    flex: 1;
    outline: none;
  }
  .message {
    position: fixed;
    bottom: 16px;
    left: 50%;
    z-index: 55;
    max-width: calc(100vw - 28px);
    padding: 9px 16px;
    background: var(--hover);
    border: 1px solid var(--line);
    translate: -50%;
  }
  .message.playing {
    bottom: 108px;
  }

  @media (min-width: 861px) {
    .drawer,
    .scrim {
      display: none;
    }
  }
  @media (max-width: 860px) {
    .shell {
      grid-template-columns: minmax(0, 1fr);
    }
    .shell.playing {
      --bar: calc(62px + env(safe-area-inset-bottom));
    }
    .side {
      display: none;
    }
    main {
      padding-top: env(safe-area-inset-top);
    }
    .message.playing {
      bottom: calc(76px + env(safe-area-inset-bottom));
    }
  }
</style>
