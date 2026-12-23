<script lang="ts">
  import { onMount, tick } from 'svelte';
  import AudioDrawer from './components/AudioDrawer.svelte';
  import AuthView from './components/AuthView.svelte';
  import ImportView from './components/ImportView.svelte';
  import PlaylistPicker from './components/PlaylistPicker.svelte';
  import PlaylistsView from './components/PlaylistsView.svelte';
  import SettingsView from './components/SettingsView.svelte';
  import StatsView from './components/StatsView.svelte';
  import TagEditorModal from './components/TagEditorModal.svelte';
  import TrackList from './components/TrackList.svelte';
  import VirtualList from './components/VirtualList.svelte';
  import WaveformScrubber from './components/WaveformScrubber.svelte';
  import {
    ApiError,
    api,
    setUnauthorizedHandler,
    type AlbumSummary,
    type ArtistSummary,
    type FolderListing,
    type HealthResponse,
    type LibraryMember,
    type LibraryRecord,
    type PlaylistSummary,
    type Track,
    type UserInfo,
  } from './lib/api';
  import { dialog } from './lib/dialog';
  import { formatSeconds } from './lib/format';
  import { player } from './lib/player.svelte';
  import { formatRoute, parseRoute, type Route, type Tab } from './lib/route';

  const NAV: Array<[Tab, string]> = [
    ['home', 'Home'],
    ['songs', 'Songs'],
    ['artists', 'Artists'],
    ['albums', 'Albums'],
    ['folders', 'Folders'],
    ['playlists', 'Playlists'],
    ['stats', 'Stats'],
    ['import', 'Import'],
    ['libraries', 'Libraries'],
    ['settings', 'Settings'],
  ];
  const EMPTY_FOLDER: FolderListing = { path: '', folders: [], tracks: [] };

  let authReady = $state(false);
  let setupRequired = $state(false);
  let defaultMusicDir = $state<string | null>(null);
  let setupLibraryCount = $state(0);
  let currentUser = $state<UserInfo | null>(null);

  let route = $state.raw<Route>(parseRoute(window.location.hash));
  const tab = $derived(route.tab);
  let health = $state<HealthResponse | null>(null);
  let libraries = $state<LibraryRecord[]>([]);
  // Raw: these can hold tens of thousands of tracks.
  let tracks = $state.raw<Track[]>([]);
  let artists = $state.raw<ArtistSummary[]>([]);
  let albums = $state.raw<AlbumSummary[]>([]);
  let folderListing = $state.raw<FolderListing>(EMPTY_FOLDER);
  let userPlaylists = $state<PlaylistSummary[]>([]);

  let searchQuery = $state(parseRoute(window.location.hash).query ?? '');
  let statusBanner = $state<string | null>(null);
  let statusTimer: ReturnType<typeof setTimeout> | null = null;
  let searchDebounce: ReturnType<typeof setTimeout> | null = null;
  let errorMsg = $state<string | null>(null);

  function showStatus(msg: string, autoClearMs = 4200) {
    statusBanner = msg;
    if (statusTimer) clearTimeout(statusTimer);
    statusTimer = null;
    if (autoClearMs > 0) {
      statusTimer = setTimeout(() => {
        statusBanner = null;
        statusTimer = null;
      }, autoClearMs);
    }
  }
  let loading = $state(false);
  let drawerOpen = $state(false);
  let theme = $state<'dark' | 'light'>('dark');
  let shortcutsOpen = $state(false);
  let searchInputEl: HTMLInputElement | null = $state(null);
  let scrubTime = $state<number | null>(null);

  // Add-to-playlist quick modal, tag editor, & library member modal
  let playlistPickerTracks = $state.raw<Track[] | null>(null);
  let editingTrack = $state.raw<Track | null>(null);
  let sharingLibrary = $state<LibraryRecord | null>(null);
  let libraryMembers = $state<LibraryMember[]>([]);
  let shareUsername = $state('');
  let sharePerm = $state<'read' | 'write'>('read');
  let shareError = $state<string | null>(null);

  // Ids of the selected tracks, or null while not selecting
  let selected = $state.raw<Set<string> | null>(null);
  let selectAnchor = 0;

  const shownTracks = $derived(tab === 'folders' ? folderListing.tracks : tracks);
  const selectedTracks = $derived(shownTracks.filter((t) => selected?.has(t.id)));
  const shownCount = $derived.by(() => {
    if (tab === 'home' || tab === 'songs' || route.artist || route.album) return tracks.length;
    if (tab === 'artists') return artists.length;
    if (tab === 'albums') return albums.length;
    if (tab === 'folders') return folderListing.folders.length + folderListing.tracks.length;
    return null;
  });

  function applyTheme(next: 'dark' | 'light') {
    theme = next;
    document.documentElement.dataset.theme = next;
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute(
        'content',
        getComputedStyle(document.documentElement).getPropertyValue('--bg').trim(),
      );
    try {
      localStorage.setItem('onritsu.theme', next);
    } catch {
      // ignore
    }
  }

  try {
    const saved = localStorage.getItem('onritsu.theme');
    if (saved === 'light' || saved === 'dark') applyTheme(saved);
  } catch {
    // ignore
  }

  function errorText(err: unknown, fallback: string): string {
    return err instanceof Error ? err.message : fallback;
  }

  async function openLibrarySharing(lib: LibraryRecord) {
    sharingLibrary = lib;
    shareUsername = '';
    // Everyone can read a shared library, so only write access can be granted there.
    sharePerm = lib.is_shared ? 'write' : 'read';
    shareError = null;
    libraryMembers = [];
    try {
      const res = await api.listLibraryMembers(lib.id);
      if (sharingLibrary?.id === lib.id) libraryMembers = res.members;
    } catch (err) {
      shareError = errorText(err, 'Failed loading library members');
    }
  }

  async function handleAddLibraryMember(e: Event) {
    e.preventDefault();
    const lib = sharingLibrary;
    if (!lib || !shareUsername.trim()) return;
    shareError = null;
    try {
      const { member } = await api.upsertLibraryMember(lib.id, shareUsername.trim(), sharePerm);
      if (sharingLibrary?.id !== lib.id) return;
      shareUsername = '';
      libraryMembers = [...libraryMembers.filter((m) => m.user_id !== member.user_id), member];
    } catch (err) {
      shareError = errorText(err, 'Failed adding library member');
    }
  }

  async function handleRemoveLibraryMember(userId: string) {
    const lib = sharingLibrary;
    if (!lib) return;
    shareError = null;
    try {
      await api.removeLibraryMember(lib.id, userId);
      if (sharingLibrary?.id !== lib.id) return;
      libraryMembers = libraryMembers.filter((m) => m.user_id !== userId);
    } catch (err) {
      shareError = errorText(err, 'Failed removing library member');
    }
  }

  // Add library form state
  let newLibName = $state('');
  let newLibPath = $state('');
  let newLibShared = $state(false);
  let addingLib = $state(false);
  let scanningId = $state<string | null>(null);

  const isAdmin = $derived(currentUser?.role === 'owner' || currentUser?.role === 'admin');
  const writableLibraries = $derived(libraries.filter((lib) => lib.can_write));
  const writableIds = $derived(new Set(writableLibraries.map((lib) => lib.id)));
  const canImport = $derived(isAdmin || writableLibraries.length > 0);

  function canEditTrack(track: Track): boolean {
    return writableIds.has(track.library_id);
  }

  function resetClientState() {
    if (!currentUser) return;
    player.clearSession();
    viewLoad.abort();
    closeOverlays();
    currentUser = null;
    tracks = [];
    libraries = [];
    artists = [];
    albums = [];
    userPlaylists = [];
    folderListing = EMPTY_FOLDER;
    selected = null;
    drawerOpen = false;
    statusBanner = null;
    errorMsg = null;
  }

  function closeOverlays() {
    playlistPickerTracks = null;
    editingTrack = null;
    sharingLibrary = null;
    shortcutsOpen = false;
  }

  function handleError(err: unknown, fallback: string) {
    if (err instanceof ApiError && err.status === 401) {
      // The client has usually signed out by now. A late answer to an old request must not.
      if (currentUser) {
        void api.me().catch((e: unknown) => {
          if (e instanceof ApiError && e.status === 401) resetClientState();
        });
      }
      return;
    }
    errorMsg = errorText(err, fallback);
  }

  async function bootstrap() {
    try {
      const setup = await api.setupStatus();
      setupRequired = setup.setup_required;
      defaultMusicDir = setup.default_music_dir;
      setupLibraryCount = setup.library_count ?? 0;

      if (!setupRequired) {
        try {
          const me = await api.me();
          onAuthenticated(me.user);
        } catch (err) {
          if (!(err instanceof ApiError && err.status === 401)) {
            errorMsg = errorText(err, 'Unable to check session');
          }
        }
      }
    } catch (err) {
      errorMsg = errorText(err, 'Unable to reach Onritsu server');
    } finally {
      authReady = true;
    }
  }

  function onAuthenticated(user: UserInfo) {
    currentUser = user;
    setupRequired = false;
    errorMsg = null;
    newLibShared = user.role === 'owner' || user.role === 'admin';
    player.startSession(user.id);
    void refreshOverview();
  }

  async function handleLogout() {
    errorMsg = null;
    try {
      await player.finishSession();
      await api.logout();
    } catch (err) {
      if (!(err instanceof ApiError && err.status === 401)) {
        handleError(err, 'Sign out failed');
        return;
      }
    }
    resetClientState();
    route = { tab: 'songs' };
    searchQuery = '';
    window.history.replaceState(window.history.state, '', formatRoute(route));
  }

  async function refreshOverview() {
    const user = currentUser;
    void loadView();
    try {
      const [h, libs, pls] = await Promise.all([api.health(), api.libraries(), api.playlists()]);
      if (currentUser !== user) return;
      health = h;
      libraries = libs.libraries;
      userPlaylists = pls.playlists;
    } catch (err) {
      if (currentUser === user) handleError(err, 'Failed loading Onritsu data');
    }
  }

  // Only the latest load may write its answer.
  let viewLoad = new AbortController();
  let tracksLoading: Promise<unknown> = Promise.resolve();
  let morePages = false;

  async function loadTracks(params: Parameters<typeof api.allTracks>[0], signal: AbortSignal) {
    const all = api.allTracks(
      params,
      (loaded) => {
        if (signal.aborted) return;
        morePages = true;
        if (loaded.length > tracks.length) tracks = loaded;
      },
      signal,
    );
    tracksLoading = all;
    const loaded = await all;
    if (!signal.aborted) tracks = loaded;
  }

  async function loadView() {
    viewLoad.abort();
    if (!currentUser) return;
    viewLoad = new AbortController();
    const { signal } = viewLoad;
    const { query, artist, album, folder } = route;
    loading = true;
    morePages = false;
    try {
      if (tab === 'home') {
        await Promise.all([
          loadTracks({}, signal),
          api.playlists().then((res) => {
            if (!signal.aborted) userPlaylists = res.playlists;
          }),
        ]);
      } else if (tab === 'songs') {
        await loadTracks({ q: query }, signal);
      } else if (artist !== undefined) {
        await loadTracks({ artist }, signal);
      } else if (album) {
        await loadTracks(
          { album: album.name ?? undefined, no_album: album.name === null, album_artist: album.artist },
          signal,
        );
      } else if (tab === 'artists') {
        const res = await api.artists();
        if (!signal.aborted) artists = res.artists;
      } else if (tab === 'albums') {
        const res = await api.albums();
        if (!signal.aborted) albums = res.albums;
      } else if (tab === 'folders') {
        const res = await api.folders(folder);
        if (!signal.aborted) folderListing = res;
      } else if (tab === 'libraries') {
        const res = await api.libraries();
        if (!signal.aborted) libraries = res.libraries;
      }
    } catch (err) {
      if (!signal.aborted) handleError(err, 'Request failed');
    } finally {
      if (!signal.aborted) {
        loading = false;
        morePages = false;
      }
    }
  }

  // Scroll positions by history entry. Content loads late, so the browser cannot restore them.
  let entryId: number = window.history.state?.id ?? 0;
  const scrollPositions = new Map<number, number>();

  function showRoute(next: Route): Promise<void> {
    if (searchDebounce) clearTimeout(searchDebounce);
    searchDebounce = null;
    const listed = (r: Route) => r.tab === 'home' || r.tab === 'songs';
    if (formatRoute(next) !== formatRoute(route) && !(listed(next) && listed(route))) tracks = [];
    if (next.tab === 'folders' && route.tab !== 'folders') folderListing = EMPTY_FOLDER;
    route = next;
    if (next.tab === 'songs') searchQuery = next.query ?? '';
    selected = null;
    errorMsg = null;
    closeOverlays();
    return loadView();
  }

  function navigate(next: Route, replace = false) {
    const hash = formatRoute(next);
    if (hash !== formatRoute(route)) {
      if (replace) {
        window.history.replaceState(window.history.state, '', hash);
      } else {
        scrollPositions.set(entryId, window.scrollY);
        entryId += 1;
        window.history.pushState({ id: entryId }, '', hash);
        window.scrollTo(0, 0);
      }
    }
    void showRoute(next);
  }

  async function handlePopState(e: PopStateEvent) {
    scrollPositions.set(entryId, window.scrollY);
    entryId = (e.state as { id?: number } | null)?.id ?? 0;
    const target = entryId;
    await showRoute(parseRoute(window.location.hash));
    await tick();
    if (target === entryId) window.scrollTo(0, scrollPositions.get(target) ?? 0);
  }

  function openTab(next: Tab) {
    navigate(next === 'songs' ? { tab: next, query: searchQuery || undefined } : { tab: next });
  }

  function runSearch() {
    const searching = tab === 'songs' && route.query !== undefined;
    navigate({ tab: 'songs', query: searchQuery || undefined }, searching);
  }

  function onSearchInput() {
    if (searchDebounce) clearTimeout(searchDebounce);
    searchDebounce = setTimeout(runSearch, 200);
  }

  function openAlbum(album: AlbumSummary) {
    navigate({
      tab: 'albums',
      album: { artist: album.artist, name: album.is_singles ? null : album.name },
    });
  }

  /** Plays the shown list. While later pages still load, it waits for the whole list. */
  async function playShown(first: Track | null, shuffle = false) {
    if (morePages) {
      const load = viewLoad;
      await tracksLoading.catch(() => {});
      if (load !== viewLoad) return;
    }
    const list = shownTracks;
    if (shuffle) player.playShuffled(list);
    else player.playList(list, first ? list.findIndex((t) => t.id === first.id) : 0);
  }

  function selectTrack(index: number, range: boolean) {
    if (!selected) return;
    const next = new Set(selected);
    if (range) {
      const [from, to] = [Math.min(selectAnchor, index), Math.max(selectAnchor, index)];
      for (const t of shownTracks.slice(from, to + 1)) next.add(t.id);
    } else {
      const { id } = shownTracks[index];
      if (!next.delete(id)) next.add(id);
    }
    selectAnchor = index;
    selected = next;
  }

  function changeShown(change: (track: Track) => Track | null) {
    const apply = (list: Track[]) => list.flatMap((t) => change(t) ?? []);
    tracks = apply(tracks);
    folderListing = { ...folderListing, tracks: apply(folderListing.tracks) };
  }

  function setFavorite(track: Track, value: boolean) {
    // The playlist view passes tracks of its own.
    track.is_favorite = value;
    changeShown((t) => (t.id === track.id ? { ...t, is_favorite: value } : t));
  }

  const favoriteBusy = new Set<string>();

  async function toggleFavorite(track: Track) {
    if (favoriteBusy.has(track.id)) return;
    favoriteBusy.add(track.id);
    const nextFav = !track.is_favorite;
    setFavorite(track, nextFav);
    try {
      if (nextFav) {
        await api.addFavorite(track.id);
      } else {
        await api.removeFavorite(track.id);
      }
    } catch (err) {
      setFavorite(track, !nextFav);
      handleError(err, 'Failed updating favorite');
    } finally {
      favoriteBusy.delete(track.id);
    }
  }

  async function handleAddLibrary(e: Event) {
    e.preventDefault();
    if (addingLib || !newLibName.trim() || !newLibPath.trim()) return;
    addingLib = true;
    errorMsg = null;
    showStatus('Scanning library...', 0);
    try {
      const shared = isAdmin ? newLibShared : false;
      const res = await api.createLibrary(newLibName.trim(), newLibPath.trim(), shared);
      newLibName = '';
      newLibPath = '';
      showStatus(`Added "${res.library.name}": +${res.scan.added} tracks (${res.scan.errors} errors)`);
      await refreshOverview();
    } catch (err) {
      statusBanner = null;
      handleError(err, 'Failed to add library');
    } finally {
      addingLib = false;
    }
  }

  async function handleRescan(id: string) {
    scanningId = id;
    errorMsg = null;
    try {
      const rep = await api.scanLibrary(id);
      const parts = [`+${rep.added} added`, `${rep.updated} updated`];
      if (rep.moved) parts.push(`${rep.moved} moved`);
      if (rep.restored) parts.push(`${rep.restored} restored`);
      parts.push(`${rep.removed} removed`, `${rep.skipped} unchanged`);
      if (rep.errors) parts.push(`${rep.errors} errors`);
      showStatus(`Scan done: ${parts.join(', ')}`);
    } catch (err) {
      handleError(err, 'Scan failed');
    } finally {
      scanningId = null;
    }
    await refreshOverview();
  }

  async function handleDeleteLibrary(lib: LibraryRecord) {
    if (!window.confirm(`Remove library "${lib.name}"?`)) return;
    errorMsg = null;
    try {
      await api.deleteLibrary(lib.id);
      showStatus(`Removed library "${lib.name}"`);
      await refreshOverview();
    } catch (err) {
      handleError(err, 'Failed to remove library');
    }
  }

  function withAlbum(track: Track): string {
    return `${track.artist}${track.album ? ` · ${track.album}` : ''}`;
  }

  function folderBreadcrumbs(path: string): Array<{ label: string; path: string }> {
    const crumbs = [{ label: 'Root', path: '' }];
    if (!path) return crumbs;
    const parts = path.split('/').filter(Boolean);
    let acc = '';
    for (const part of parts) {
      acc = acc ? `${acc}/${part}` : part;
      crumbs.push({ label: part, path: acc });
    }
    return crumbs;
  }

  function handleKeydown(e: KeyboardEvent) {
    if (!currentUser || e.repeat || e.defaultPrevented) return;
    if (e.ctrlKey || e.altKey || e.metaKey) return;
    if (document.querySelector('[aria-modal="true"]')) {
      if (shortcutsOpen && e.key === '?') shortcutsOpen = false;
      return;
    }
    if (e.key === 'Escape') {
      if (selected) selected = null;
      else drawerOpen = false;
      return;
    }
    // A focused control keeps its own keys.
    const target = e.target instanceof HTMLElement ? e.target : null;
    if (target?.isContentEditable || target?.closest('input, textarea, select, button, a')) return;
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
      searchInputEl?.focus();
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
      drawerOpen = !drawerOpen;
    }
  }

  // A mouse click leaves focus on the control, where it would swallow the next shortcut.
  function handleClick(e: MouseEvent) {
    if (e.detail === 0 || !(e.target instanceof Element)) return;
    const control = e.target.closest<HTMLElement>(
      'button, input[type="range"], input[type="checkbox"]',
    );
    if (control && control === document.activeElement) control.blur();
  }

  onMount(() => {
    setUnauthorizedHandler(resetClientState);
    window.history.scrollRestoration = 'manual';
    void bootstrap();
    window.addEventListener('keydown', handleKeydown);
    window.addEventListener('click', handleClick);
    window.addEventListener('popstate', handlePopState);
    return () => {
      if (statusTimer) clearTimeout(statusTimer);
      if (searchDebounce) clearTimeout(searchDebounce);
      setUnauthorizedHandler(null);
      window.removeEventListener('keydown', handleKeydown);
      window.removeEventListener('click', handleClick);
      window.removeEventListener('popstate', handlePopState);
    };
  });
</script>

{#snippet listActions(playLabel: string, addAll = true)}
  {#if shownTracks.length > 0}
    <div class="head-actions">
      {#if selected}
        <span class="pill">{selected.size} selected</span>
        <button class="ghost-btn" onclick={() => { selected = new Set(shownTracks.map((t) => t.id)); }}>All</button>
        <button
          class="ghost-btn"
          disabled={selected.size === 0}
          onclick={() => {
            player.enqueueAll(selectedTracks);
            selected = null;
          }}
        >Add to Queue</button>
        <button
          class="ghost-btn"
          disabled={selected.size === 0}
          onclick={() => { playlistPickerTracks = selectedTracks; }}
        >Add to Playlist</button>
        <button class="ghost-btn" onclick={() => { selected = null; }}>Cancel</button>
      {:else}
        <button
          class="ghost-btn"
          onclick={() => {
            selected = new Set();
            selectAnchor = 0;
          }}
        >Select</button>
        {#if addAll}
          <button class="ghost-btn" onclick={() => { playlistPickerTracks = shownTracks; }}>Add to Playlist</button>
        {/if}
        <button class="ghost-btn" onclick={() => void playShown(null, true)}>Shuffle</button>
        <button class="primary-btn" onclick={() => void playShown(null)}>{playLabel}</button>
      {/if}
    </div>
  {/if}
{/snippet}

{#snippet trackList(list: Track[], subtitle: (track: Track) => string, numbered = false, showFormat = false)}
  <TrackList
    tracks={list}
    {subtitle}
    {numbered}
    {showFormat}
    {selected}
    canEdit={canEditTrack}
    onPlay={(track) => void playShown(track)}
    onSelect={selectTrack}
    onToggleFavorite={toggleFavorite}
    onAddToPlaylist={(track) => { playlistPickerTracks = [track]; }}
    onEdit={(track) => { editingTrack = track; }}
  />
{/snippet}

{#snippet emptyLibrary()}
  <div class="empty">
    <p>No tracks yet.</p>
    {#if isAdmin}
      <button class="primary-btn" onclick={() => openTab('libraries')}>Add Library</button>
    {/if}
  </div>
{/snippet}

{#if !authReady}
  <div class="boot">Connecting to Onritsu...</div>
{:else if !currentUser}
  {#if errorMsg}
    <div class="boot-error banner error" role="alert">{errorMsg}</div>
  {/if}
  <AuthView {setupRequired} {defaultMusicDir} libraryCount={setupLibraryCount} {onAuthenticated} />
{:else}
  <div class={['shell', { 'has-player': Boolean(player.currentTrack) }]}>
    <aside class="sidebar">
      <div class="brand">
        <img src="/icon.svg" alt="Onritsu" class="logo" />
        <div>
          <div class="brand-name">Onritsu</div>
          <div class="brand-sub">音律 {health ? `v${health.version}` : ''}</div>
        </div>
      </div>

      <nav class="nav">
        {#each NAV as [id, label] (id)}
          {#if id !== 'import' || canImport}
            <button
              class={['nav-item', { active: tab === id }]}
              aria-current={tab === id ? 'page' : undefined}
              onclick={() => openTab(id)}
            >{label}</button>
          {/if}
        {/each}
      </nav>

      <div class="user-foot">
        <span class="user-name">{currentUser.username}</span>
        <span class="role-tag">{currentUser.role}</span>
      </div>
    </aside>

    <main class="main">
      <header class="topbar">
        <form class="search-form" onsubmit={(e) => { e.preventDefault(); runSearch(); }}>
          <input
            bind:this={searchInputEl}
            type="search"
            placeholder="Search..."
            aria-label="Search"
            bind:value={searchQuery}
            oninput={onSearchInput}
          />
          {#if searchQuery}
            <button
              type="button"
              class="ghost-btn"
              onclick={() => {
                searchQuery = '';
                runSearch();
              }}
            >Clear</button>
          {/if}
        </form>
        <div class="topbar-meta">
          <button
            type="button"
            class="ghost-btn"
            onclick={() => { shortcutsOpen = true; }}
            title="Keyboard shortcuts (?)"
            aria-label="Keyboard shortcuts"
          >?</button>
          {#if shownCount !== null}<span class="pill">{shownCount} shown</span>{/if}
        </div>
      </header>

      <div class="banners">
        {#if errorMsg}
          <div class="banner error" role="alert">
            <span>{errorMsg}</span>
            <button type="button" class="banner-close" onclick={() => { errorMsg = null; }} aria-label="Dismiss">✕</button>
          </div>
        {/if}
        {#if statusBanner}
          <div class="banner info" role="status">
            <span>{statusBanner}</span>
            <button type="button" class="banner-close" onclick={() => { statusBanner = null; }} aria-label="Dismiss">✕</button>
          </div>
        {/if}
        {#if player.error}
          <div class="banner error" role="alert">
            <span>{player.error}</span>
            <button type="button" class="banner-close" onclick={() => { player.error = null; }} aria-label="Dismiss">✕</button>
          </div>
        {/if}
      </div>

      {#if tab === 'home'}
        <section class="section">
          <h1>Welcome, {currentUser.username}</h1>
          <div class="stat-grid">
            <div class="card">
              <span class="label">Visible Tracks</span>
              <strong class="value ok">{tracks.length}</strong>
            </div>
            <div class="card">
              <span class="label">Libraries</span>
              <strong class="value">{libraries.length}</strong>
            </div>
            <div class="card">
              <span class="label">Playlists</span>
              <strong class="value">{userPlaylists.length}</strong>
            </div>
          </div>

          {#if tracks.length === 0 && !loading}
            {@render emptyLibrary()}
          {:else}
            <h2>Quick Play</h2>
            {@render trackList(tracks.slice(0, 20), withAlbum, false, true)}
          {/if}
        </section>
      {:else if tab === 'songs'}
        <section class="section">
          <div class="section-head">
            <h1>Songs</h1>
            {@render listActions('Play All', false)}
          </div>
          {#if tracks.length > 0}
            {@render trackList(tracks, withAlbum, false, true)}
          {:else if !loading}
            {#if route.query}
              <div class="empty"><p>No matching tracks.</p></div>
            {:else}
              {@render emptyLibrary()}
            {/if}
          {/if}
        </section>
      {:else if tab === 'artists'}
        <section class="section">
          {#if route.artist !== undefined}
            <div class="section-head">
              <div>
                <button class="ghost-btn" onclick={() => openTab('artists')}>← All Artists</button>
                <h1>{route.artist}</h1>
              </div>
              {@render listActions('Play Artist')}
            </div>
            {@render trackList(tracks, (t) => t.album ?? 'Single')}
          {:else}
            <h1>Artists</h1>
            <VirtualList items={artists} key={(a) => a.name} rowHeight={236} gap={16} minColumnWidth={168}>
              {#snippet children(artist)}
                <button class="media-card" onclick={() => navigate({ tab: 'artists', artist: artist.name })}>
                  <div class="cover-box round">
                    {#if artist.cover_track_id}
                      <img src={api.coverUrl(artist.cover_track_id, 256)} alt="" loading="lazy" />
                    {:else}
                      <span>♪</span>
                    {/if}
                  </div>
                  <div class="media-title">{artist.name}</div>
                  <div class="media-sub">{artist.track_count} tracks · {artist.album_count} albums</div>
                </button>
              {/snippet}
            </VirtualList>
          {/if}
        </section>
      {:else if tab === 'albums'}
        <section class="section">
          {#if route.album}
            <div class="section-head">
              <div>
                <button class="ghost-btn" onclick={() => openTab('albums')}>← All Albums</button>
                <h1>{route.album.name ?? 'Singles'}</h1>
              </div>
              {@render listActions('Play Album')}
            </div>
            {@render trackList(tracks, (t) => t.artist, true)}
          {:else}
            <h1>Albums</h1>
            <VirtualList
              items={albums}
              key={(a) => `${a.artist}-${a.name}-${a.is_singles ? 's' : 'a'}`}
              rowHeight={236}
              gap={16}
              minColumnWidth={168}
            >
              {#snippet children(album)}
                <button class="media-card" onclick={() => openAlbum(album)}>
                  <div class="cover-box">
                    {#if album.cover_track_id}
                      <img src={api.coverUrl(album.cover_track_id, 256)} alt="" loading="lazy" />
                    {:else}
                      <span>♪</span>
                    {/if}
                  </div>
                  <div class="media-title">{album.name}</div>
                  <div class="media-sub">
                    {album.artist}{album.year ? ` · ${album.year}` : ''} · {album.track_count} tracks
                  </div>
                </button>
              {/snippet}
            </VirtualList>
          {/if}
        </section>
      {:else if tab === 'folders'}
        <section class="section">
          <div class="section-head">
            <h1>Folders</h1>
            {@render listActions('Play Folder')}
          </div>
          <div class="breadcrumbs">
            {#each folderBreadcrumbs(folderListing.path) as crumb, idx (crumb.path)}
              {#if idx > 0}<span class="sep">/</span>{/if}
              <button class="ghost-btn" onclick={() => navigate({ tab: 'folders', folder: crumb.path || undefined })}>{crumb.label}</button>
            {/each}
          </div>
          <div class="track-list">
            {#each folderListing.folders as dir (dir.path)}
              <button class="track-row" onclick={() => navigate({ tab: 'folders', folder: dir.path })}>
                <div class="thumb">📁</div>
                <div class="track-meta">
                  <div class="track-title">{dir.name}</div>
                  <div class="track-sub">{dir.track_count} tracks</div>
                </div>
              </button>
            {/each}
            {@render trackList(folderListing.tracks, (t) => t.artist)}
          </div>
        </section>
      {:else if tab === 'playlists'}
        <PlaylistsView
          open={route.playlist ?? null}
          onOpen={(id, replace) => navigate({ tab: 'playlists', playlist: id ?? undefined }, replace)}
          onToggleFavorite={toggleFavorite}
        />
      {:else if tab === 'stats'}
        <StatsView onOpenArtist={(artist) => navigate({ tab: 'artists', artist })} />
      {:else if tab === 'import'}
        <ImportView
          {libraries}
          {isAdmin}
          onLibraryUpdated={() => void refreshOverview()}
        />
      {:else if tab === 'libraries'}
        <section class="section">
          <h1>Libraries</h1>
          {#if isAdmin}
            <form class="lib-form card" onsubmit={handleAddLibrary}>
              <h3>Add Library</h3>
              <div class="lib-inputs">
                <input type="text" placeholder="Library name" bind:value={newLibName} required />
                <input type="text" placeholder="Folder path" bind:value={newLibPath} required />
                <button type="submit" class="primary-btn" disabled={addingLib}>Add & Scan</button>
              </div>
              <label class="share-toggle">
                <input type="checkbox" bind:checked={newLibShared} />
                <span>Shared library</span>
              </label>
            </form>
          {/if}

          <div class="lib-list">
            {#each libraries as lib (lib.id)}
              <div class="card lib-row">
                <div class="lib-info">
                  <div class="lib-title-row">
                    <span class="track-title">{lib.name}</span>
                    <span class="badge">{lib.is_shared ? 'Shared' : 'Private'}</span>
                    {#if lib.available === false}<span class="badge unavailable">Unavailable</span>{/if}
                  </div>
                  <div class="track-sub mono">{lib.root_path}</div>
                  <div class="track-sub">{lib.track_count} tracks indexed</div>
                </div>
                {#if lib.can_write || lib.can_manage}
                  <div class="lib-actions">
                    {#if lib.can_manage}
                      <button class="ghost-btn" onclick={() => openLibrarySharing(lib)}>Members</button>
                    {/if}
                    {#if lib.can_write}
                      <button
                        class="ghost-btn"
                        disabled={scanningId !== null}
                        onclick={() => handleRescan(lib.id)}
                      >
                        {scanningId === lib.id ? 'Scanning...' : 'Rescan'}
                      </button>
                    {/if}
                    {#if lib.can_manage}
                      <button class="ghost-btn danger" onclick={() => handleDeleteLibrary(lib)}>Remove</button>
                    {/if}
                  </div>
                {/if}
              </div>
            {/each}
          </div>
        </section>
      {:else if tab === 'settings'}
        <SettingsView user={currentUser} {theme} onThemeChange={applyTheme} onLogout={handleLogout} />
      {/if}
    </main>

    {#if sharingLibrary}
      <div class="modal-backdrop">
        <div
          class="modal card"
          role="dialog"
          aria-modal="true"
          aria-labelledby="sharing-title"
          {@attach dialog(() => { sharingLibrary = null; })}
        >
          <h3 id="sharing-title">Share "{sharingLibrary.name}"</h3>
          {#if shareError}
            <div class="banner error" role="alert">{shareError}</div>
          {/if}
          <form class="modal-list" onsubmit={handleAddLibraryMember}>
            <input type="text" placeholder="Username" bind:value={shareUsername} required />
            <div class="lib-actions">
              <select bind:value={sharePerm} aria-label="Permission">
                {#if !sharingLibrary.is_shared}<option value="read">Read only</option>{/if}
                <option value="write">Read & Write</option>
              </select>
              <button type="submit" class="primary-btn">Grant</button>
            </div>
          </form>
          <div class="modal-list">
            {#each libraryMembers as m (m.user_id)}
              <div class="lib-row">
                <span>{m.username} <span class="badge">{m.permission}</span></span>
                <button class="ghost-btn danger" onclick={() => handleRemoveLibraryMember(m.user_id)}>Revoke</button>
              </div>
            {:else}
              <div class="track-sub">No members.</div>
            {/each}
          </div>
          <button class="ghost-btn" onclick={() => { sharingLibrary = null; }}>Close</button>
        </div>
      </div>
    {/if}

    {#if shortcutsOpen}
      <div class="modal-backdrop">
        <div
          class="modal card"
          role="dialog"
          aria-modal="true"
          aria-labelledby="shortcuts-title"
          {@attach dialog(() => { shortcutsOpen = false; })}
        >
          <h3 id="shortcuts-title">Keyboard Shortcuts</h3>
          <div class="modal-list mono">
            <div>Space - Play / Pause</div>
            <div>← / → - Seek -5s / +5s</div>
            <div>N / P - Next / Previous track</div>
            <div>M - Mute / Unmute</div>
            <div>L - Toggle Queue / Lyrics / EQ drawer</div>
            <div>/ - Focus search</div>
            <div>? - Toggle this menu</div>
          </div>
          <button class="ghost-btn" onclick={() => { shortcutsOpen = false; }}>Close</button>
        </div>
      </div>
    {/if}

    {#if playlistPickerTracks}
      <PlaylistPicker
        tracks={playlistPickerTracks}
        onAdded={(msg) => {
          showStatus(msg);
          playlistPickerTracks = null;
          selected = null;
        }}
        onClose={() => { playlistPickerTracks = null; }}
      />
    {/if}

    {#if editingTrack}
      <TagEditorModal
        track={editingTrack}
        onSaved={(updated) => {
          changeShown((t) => (t.id === updated.id ? updated : t));
          player.updateTrack(updated);
          showStatus(`Saved "${updated.title}"`);
          editingTrack = null;
        }}
        onDeleted={(trackId) => {
          changeShown((t) => (t.id === trackId ? null : t));
          player.removeTrackById(trackId);
          showStatus('Track deleted');
          editingTrack = null;
        }}
        onClose={() => { editingTrack = null; }}
      />
    {/if}

    <AudioDrawer open={drawerOpen} onClose={() => { drawerOpen = false; }} onStatus={(msg) => showStatus(msg)} />

    {#if player.currentTrack}
      <footer class="player-bar">
        <div class="now-info">
          <div class="thumb lg">
            {#if player.currentTrack.has_cover}
              <img src={api.coverUrl(player.currentTrack.id, 128, player.currentTrack.cover_hash)} alt="" />
            {:else}
              <span>♪</span>
            {/if}
          </div>
          <div class="track-meta">
            <div class="track-title">{player.currentTrack.title}</div>
            <div class="track-sub">{player.currentTrack.artist}</div>
          </div>
        </div>

        <div class="controls-center">
          <div class="transport">
            <button
              class={['icon-btn', { on: player.shuffle }]}
              onclick={() => player.toggleShuffle()}
              title="Shuffle"
              aria-label="Shuffle"
              aria-pressed={player.shuffle}
            >⇄</button>
            <button class="icon-btn" onclick={() => player.prev()} title="Previous" aria-label="Previous">⏮</button>
            <button class="play-btn" onclick={() => player.togglePlay()} title="Play / Pause" aria-label="Play / Pause">
              {player.playing ? '⏸' : '▶'}
            </button>
            <button class="icon-btn" onclick={() => player.next()} title="Next" aria-label="Next">⏭</button>
            <button
              class={['icon-btn', { on: player.repeat !== 'off' }]}
              onclick={() => player.cycleRepeat()}
              title="Repeat"
              aria-label={`Repeat: ${player.repeat}`}
            >
              {player.repeat === 'one' ? '↻1' : '↻'}
            </button>
          </div>
          <div class="scrubber">
            <span class="time">{formatSeconds(scrubTime ?? player.currentTime)}</span>
            <WaveformScrubber
              peaks={player.waveformPeaks}
              currentTime={player.currentTime}
              duration={player.duration}
              onSeek={(s) => player.seek(s)}
              onScrub={(s) => { scrubTime = s; }}
            />
            <span class="time">{formatSeconds(player.duration)}</span>
          </div>
        </div>

        <div class="vol-controls">
          <button
            class={['icon-btn', { on: drawerOpen || player.eqEnabled || player.speed !== 1 }]}
            onclick={() => { drawerOpen = !drawerOpen; }}
            title="Queue, EQ, Speed & Sleep Timer"
            aria-label="Queue, EQ, Speed & Sleep Timer"
            aria-expanded={drawerOpen}
          >
            ≡
          </button>
          <button
            class="icon-btn"
            onclick={() => player.toggleMute()}
            title="Mute"
            aria-label="Mute"
            aria-pressed={player.muted}
          >
            {player.muted || player.volume === 0 ? '🔇' : '🔊'}
          </button>
          <input
            type="range"
            min="0"
            max="1"
            step="0.02"
            aria-label="Volume"
            value={player.muted ? 0 : player.volume}
            oninput={(e) => player.setVolume(Number((e.currentTarget as HTMLInputElement).value))}
          />
        </div>
      </footer>
    {/if}
  </div>
{/if}

<style>
  .boot {
    min-height: 100vh;
    display: grid;
    place-items: center;
    color: var(--text-muted);
  }
  .shell {
    display: grid;
    grid-template-columns: 232px 1fr;
    min-height: 100vh;
  }
  .shell.has-player .main {
    padding-bottom: 118px;
  }

  .sidebar {
    background: var(--bg-elevated);
    border-right: 1px solid var(--border);
    padding: 20px 14px;
    display: flex;
    flex-direction: column;
    gap: 20px;
  }
  .brand {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 4px 8px;
  }
  .logo {
    width: 36px;
    height: 36px;
    border-radius: 10px;
  }
  .brand-name {
    font-size: 1.05rem;
    font-weight: 700;
    letter-spacing: -0.02em;
  }
  .brand-sub {
    font-size: 0.75rem;
    color: var(--text-muted);
  }

  .nav {
    display: flex;
    flex-direction: column;
    gap: 4px;
    flex: 1;
  }
  .nav-item {
    all: unset;
    cursor: pointer;
    padding: 10px 12px;
    border-radius: 8px;
    font-size: 0.92rem;
    color: var(--text-muted);
    transition: background 120ms ease, color 120ms ease;
  }
  .nav-item:hover {
    background: var(--bg-hover);
    color: var(--text);
  }
  .nav-item.active {
    background: var(--accent-soft);
    color: var(--accent);
    font-weight: 600;
  }

  .user-foot {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 10px 12px;
    border-radius: 9px;
    background: var(--bg);
    border: 1px solid var(--border);
    font-size: 0.84rem;
  }
  .user-name {
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .role-tag {
    font-family: var(--font-mono);
    font-size: 0.7rem;
    color: var(--accent);
  }

  .main {
    padding: 24px 32px 48px;
    background: radial-gradient(circle at top right, var(--accent-soft), transparent 45%), var(--bg);
    min-width: 0;
  }

  .topbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    margin-bottom: 24px;
  }
  .search-form {
    display: flex;
    align-items: center;
    gap: 8px;
    flex: 1;
    max-width: 440px;
  }
  input[type='search'],
  input[type='text'] {
    width: 100%;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    color: var(--text);
    padding: 9px 13px;
    border-radius: 9px;
    font-size: 0.9rem;
    outline: none;
  }
  input[type='search']:focus,
  input[type='text']:focus {
    border-color: var(--accent);
  }
  .pill {
    font-family: var(--font-mono);
    font-size: 0.78rem;
    padding: 5px 10px;
    border-radius: 999px;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    color: var(--text-muted);
  }

  .boot-error {
    position: fixed;
    top: 16px;
    left: 50%;
    transform: translateX(-50%);
    z-index: 10;
  }

  .banners {
    position: sticky;
    top: 8px;
    z-index: 20;
  }
  .banner {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    padding: 10px 14px;
    border-radius: 9px;
    margin-bottom: 16px;
    font-size: 0.88rem;
  }
  .banner-close {
    all: unset;
    cursor: pointer;
    opacity: 0.7;
    padding: 2px 6px;
    border-radius: 6px;
    font-size: 0.85rem;
    flex-shrink: 0;
  }
  .banner-close:hover {
    opacity: 1;
    background: var(--bg-hover);
  }
  .head-actions {
    display: flex;
    align-items: center;
    justify-content: flex-end;
    flex-wrap: wrap;
    gap: 8px;
  }
  /* Solid underneath, because the list scrolls below the banners. */
  .banner.error {
    background: linear-gradient(var(--danger-bg), var(--danger-bg)), var(--bg);
    border: 1px solid var(--danger-border);
    color: var(--danger);
  }
  .banner.info {
    background: linear-gradient(var(--accent-soft), var(--accent-soft)), var(--bg);
    border: 1px solid var(--border);
    color: var(--text);
  }

  .section h1 {
    overflow-wrap: anywhere;
    margin: 0 0 16px;
    font-size: 1.65rem;
    letter-spacing: -0.03em;
  }
  .section h2 {
    margin: 28px 0 12px;
    font-size: 1.1rem;
    color: var(--text-muted);
  }
  .section-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 14px;
  }

  .stat-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 14px;
  }
  .card {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 16px 18px;
  }
  .label {
    display: block;
    font-size: 0.75rem;
    text-transform: uppercase;
    letter-spacing: 0.06em;
    color: var(--text-muted);
    margin-bottom: 6px;
  }
  .value {
    font-size: 1.25rem;
    font-family: var(--font-mono);
  }
  .value.ok {
    color: var(--accent);
  }

  .track-list {
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .track-row {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 6px 10px;
    border-radius: 10px;
    transition: background 100ms ease;
    border: none;
    background: transparent;
    color: inherit;
    text-align: left;
  }
  .track-row:hover {
    background: var(--bg-hover);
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
  .thumb.lg {
    width: 48px;
    height: 48px;
  }
  .thumb img {
    width: 100%;
    height: 100%;
    object-fit: cover;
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
  .mono {
    font-family: var(--font-mono);
    font-size: 0.78rem;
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

  .media-card {
    all: unset;
    cursor: pointer;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 12px;
    display: flex;
    flex-direction: column;
    gap: 8px;
    transition: background 120ms ease, border-color 120ms ease;
  }
  .media-card:hover {
    background: var(--bg-hover);
    border-color: var(--accent-soft);
  }
  .cover-box {
    width: 100%;
    aspect-ratio: 1;
    border-radius: 9px;
    background: var(--bg);
    display: grid;
    place-items: center;
    overflow: hidden;
    font-size: 2rem;
    color: var(--text-muted);
  }
  .cover-box.round {
    border-radius: 50%;
  }
  .cover-box img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .media-title {
    font-weight: 600;
    font-size: 0.92rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .media-sub {
    font-size: 0.78rem;
    color: var(--text-muted);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .breadcrumbs {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 6px;
    margin-bottom: 14px;
  }
  .sep {
    color: var(--text-muted);
  }

  .lib-form h3 {
    margin: 0 0 12px;
    font-size: 0.98rem;
  }
  .lib-inputs {
    display: grid;
    grid-template-columns: 1fr 1.6fr auto;
    gap: 10px;
  }
  .share-toggle {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-top: 12px;
    font-size: 0.85rem;
    color: var(--text-muted);
  }
  .lib-list {
    margin-top: 16px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .lib-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
  }
  .lib-info {
    min-width: 0;
  }
  .badge.unavailable {
    color: var(--danger);
    border-color: var(--danger-border);
  }
  .lib-title-row {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-bottom: 2px;
  }
  .lib-actions {
    display: flex;
    flex-shrink: 0;
    gap: 8px;
  }

  .primary-btn {
    border: none;
    cursor: pointer;
    background: var(--accent);
    color: #091018;
    font-weight: 700;
    padding: 9px 16px;
    border-radius: 9px;
    font-size: 0.88rem;
  }
  .ghost-btn {
    border: 1px solid var(--border);
    background: transparent;
    color: var(--text);
    cursor: pointer;
    padding: 7px 12px;
    border-radius: 8px;
    font-size: 0.84rem;
    white-space: nowrap;
  }
  .ghost-btn:hover {
    background: var(--bg-hover);
  }
  .ghost-btn:disabled,
  .primary-btn:disabled {
    opacity: 0.55;
    cursor: default;
  }
  .ghost-btn.danger {
    color: var(--danger);
    border-color: var(--danger-border);
  }

  .empty {
    margin-top: 24px;
    padding: 36px;
    border: 1px dashed var(--border);
    border-radius: var(--radius);
    text-align: center;
    color: var(--text-muted);
  }

  .modal-backdrop {
    position: fixed;
    inset: 0;
    background: rgba(0, 0, 0, 0.65);
    display: grid;
    place-items: center;
    z-index: 60;
    padding: 20px;
  }
  .modal {
    width: 100%;
    max-width: 360px;
    max-height: 100%;
    overflow-y: auto;
    outline: none;
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .modal .banner {
    margin: 0;
  }
  .modal h3 {
    margin: 0;
    font-size: 1rem;
  }
  .modal-list {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .player-bar {
    position: fixed;
    left: 0;
    right: 0;
    bottom: 0;
    height: 92px;
    background: var(--player-bg);
    backdrop-filter: blur(18px);
    border-top: 1px solid var(--border);
    display: grid;
    grid-template-columns: minmax(180px, 1fr) minmax(300px, 1.8fr) minmax(160px, 0.85fr);
    align-items: center;
    gap: 20px;
    padding: 0 22px;
    z-index: 40;
  }
  .now-info {
    display: flex;
    align-items: center;
    gap: 12px;
    min-width: 0;
  }
  .controls-center {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 4px;
  }
  .transport {
    display: flex;
    align-items: center;
    gap: 12px;
  }
  .icon-btn {
    all: unset;
    cursor: pointer;
    color: var(--text-muted);
    font-size: 0.95rem;
    padding: 4px 7px;
    border-radius: 6px;
  }
  .icon-btn:hover,
  .icon-btn.on {
    color: var(--accent);
  }
  .play-btn {
    all: unset;
    cursor: pointer;
    width: 34px;
    height: 34px;
    border-radius: 50%;
    background: var(--accent);
    color: #091018;
    display: grid;
    place-items: center;
    font-weight: 700;
  }
  .scrubber {
    width: 100%;
    display: flex;
    align-items: center;
    gap: 10px;
  }
  .vol-controls input[type='range'] {
    accent-color: var(--accent);
    cursor: pointer;
    width: 88px;
  }
  .time {
    font-family: var(--font-mono);
    font-size: 0.72rem;
    color: var(--text-muted);
    width: 36px;
    text-align: center;
    flex-shrink: 0;
  }
  .topbar-meta {
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .vol-controls {
    display: flex;
    align-items: center;
    justify-content: flex-end;
    gap: 6px;
  }

  @media (max-width: 780px) {
    .shell {
      grid-template-columns: minmax(0, 1fr);
      grid-template-rows: auto 1fr;
    }
    .banners {
      top: 121px;
    }
    .section-head {
      flex-wrap: wrap;
    }
    .section-head h1 {
      margin: 4px 0 0;
    }
    .head-actions {
      justify-content: flex-start;
    }
    .sidebar {
      position: sticky;
      top: 0;
      z-index: 30;
      border-right: none;
      border-bottom: 1px solid var(--border);
      padding: 10px 12px;
      gap: 10px;
    }
    .nav {
      flex-direction: row;
      overflow-x: auto;
      scrollbar-width: none;
    }
    .nav-item {
      white-space: nowrap;
      padding: 7px 11px;
      font-size: 0.85rem;
    }
    .user-foot {
      display: none;
    }
    .main {
      padding: 16px 14px 144px;
    }
    .shell.has-player .main {
      padding-bottom: calc(161px + env(safe-area-inset-bottom));
    }
    .lib-inputs {
      grid-template-columns: 1fr;
    }
    .player-bar {
      grid-template-columns: 1fr auto;
      gap: 8px 12px;
      height: auto;
      padding: 10px 14px calc(10px + env(safe-area-inset-bottom));
    }
    .controls-center {
      grid-column: 1 / -1;
      order: 3;
    }
    .vol-controls input[type='range'] {
      display: none;
    }
  }
</style>
