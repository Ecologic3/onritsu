<script lang="ts">
  import { onMount } from 'svelte';
  import AudioDrawer from './components/AudioDrawer.svelte';
  import AuthView from './components/AuthView.svelte';
  import ImportView from './components/ImportView.svelte';
  import PlaylistsView from './components/PlaylistsView.svelte';
  import SettingsView from './components/SettingsView.svelte';
  import StatsView from './components/StatsView.svelte';
  import TagEditorModal from './components/TagEditorModal.svelte';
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
  import { formatDurationMs, formatSeconds } from './lib/format';
  import { player } from './lib/player.svelte';

  type Tab =
    | 'home'
    | 'songs'
    | 'artists'
    | 'albums'
    | 'folders'
    | 'playlists'
    | 'stats'
    | 'import'
    | 'libraries'
    | 'settings';

  let authReady = $state(false);
  let setupRequired = $state(false);
  let defaultMusicDir = $state<string | null>(null);
  let setupLibraryCount = $state(0);
  let currentUser = $state<UserInfo | null>(null);

  let tab = $state<Tab>('songs');
  let health = $state<HealthResponse | null>(null);
  let libraries = $state<LibraryRecord[]>([]);
  let tracks = $state<Track[]>([]);
  let artists = $state<ArtistSummary[]>([]);
  let albums = $state<AlbumSummary[]>([]);
  let folderListing = $state<FolderListing>({ path: '', folders: [], tracks: [] });
  let userPlaylists = $state<PlaylistSummary[]>([]);

  let searchQuery = $state('');
  let selectedArtist = $state<string | null>(null);
  let selectedAlbum = $state<string | null>(null);
  let statusBanner = $state<string | null>(null);
  let statusTimer: ReturnType<typeof setTimeout> | null = null;
  let searchDebounce: ReturnType<typeof setTimeout> | null = null;
  let errorMsg = $state<string | null>(null);

  function showStatus(msg: string, autoClearMs = 4200) {
    statusBanner = msg;
    if (statusTimer) clearTimeout(statusTimer);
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

  // Add-to-playlist quick modal, tag editor, & private library member modal
  let playlistPickerTrack = $state<Track | null>(null);
  let editingTrack = $state<Track | null>(null);
  let sharingLibrary = $state<LibraryRecord | null>(null);
  let libraryMembers = $state<LibraryMember[]>([]);
  let shareUsername = $state('');
  let sharePerm = $state<'read' | 'write'>('read');

  function applyTheme(next: 'dark' | 'light') {
    theme = next;
    document.documentElement.dataset.theme = next;
    try {
      localStorage.setItem('onritsu.theme', next);
    } catch {
      // ignore
    }
  }

  async function openLibrarySharing(lib: LibraryRecord) {
    sharingLibrary = lib;
    shareUsername = '';
    sharePerm = 'read';
    try {
      const res = await api.listLibraryMembers(lib.id);
      libraryMembers = res.members;
    } catch (err) {
      handleError(err, 'Failed loading library members');
    }
  }

  async function handleAddLibraryMember(e: Event) {
    e.preventDefault();
    if (!sharingLibrary || !shareUsername.trim()) return;
    errorMsg = null;
    try {
      await api.upsertLibraryMember(sharingLibrary.id, shareUsername.trim(), sharePerm);
      shareUsername = '';
      const res = await api.listLibraryMembers(sharingLibrary.id);
      libraryMembers = res.members;
      showStatus('Updated library member permissions');
    } catch (err) {
      handleError(err, 'Failed adding library member');
    }
  }

  async function handleRemoveLibraryMember(userId: string) {
    if (!sharingLibrary) return;
    try {
      await api.removeLibraryMember(sharingLibrary.id, userId);
      libraryMembers = libraryMembers.filter((m) => m.user_id !== userId);
    } catch (err) {
      handleError(err, 'Failed removing library member');
    }
  }

  // Add library form state
  let newLibName = $state('');
  let newLibPath = $state('');
  let newLibShared = $state(false);
  let scanningId = $state<string | null>(null);

  const isAdmin = $derived(currentUser?.role === 'owner' || currentUser?.role === 'admin');
  const manageableLibraries = $derived(
    libraries.filter((lib) => isAdmin || lib.owner_user_id === currentUser?.id),
  );

  function canManageTrack(track: Track): boolean {
    if (isAdmin) return true;
    const lib = libraries.find((l) => l.id === track.library_id);
    return Boolean(lib && lib.owner_user_id === currentUser?.id);
  }

  function resetClientState() {
    player.clearSession();
    currentUser = null;
    tracks = [];
    libraries = [];
    artists = [];
    albums = [];
    userPlaylists = [];
    folderListing = { path: '', folders: [], tracks: [] };
    playlistPickerTrack = null;
    editingTrack = null;
    drawerOpen = false;
    statusBanner = null;
  }

  function handleError(err: unknown, fallback: string) {
    if (err instanceof ApiError && err.status === 401) {
      resetClientState();
      return;
    }
    errorMsg = err instanceof Error ? err.message : fallback;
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
          currentUser = me.user;
          newLibShared = me.user.role === 'owner' || me.user.role === 'admin';
          await refreshOverview();
        } catch (err) {
          if (!(err instanceof ApiError && err.status === 401)) {
            errorMsg = err instanceof Error ? err.message : 'Unable to check session';
          }
        }
      }
    } catch (err) {
      errorMsg = err instanceof Error ? err.message : 'Unable to reach Onritsu server';
    } finally {
      authReady = true;
    }
  }

  async function onAuthenticated(user: UserInfo) {
    currentUser = user;
    setupRequired = false;
    newLibShared = user.role === 'owner' || user.role === 'admin';
    await refreshOverview();
  }

  async function handleLogout() {
    resetClientState();
    try {
      await api.logout();
    } catch {
      // ignore network error on logout
    }
  }

  async function refreshOverview() {
    loading = true;
    errorMsg = null;
    try {
      const [h, libs, tr, pls] = await Promise.all([
        api.health(),
        api.libraries(),
        api.tracks(),
        api.playlists(),
      ]);
      health = h;
      libraries = libs.libraries;
      tracks = tr.tracks;
      userPlaylists = pls.playlists;
    } catch (err) {
      handleError(err, 'Failed loading Onritsu data');
    } finally {
      loading = false;
    }
  }

  async function loadTab(next: Tab) {
    tab = next;
    selectedArtist = null;
    selectedAlbum = null;
    errorMsg = null;
    try {
      if (next === 'songs' || next === 'home') {
        const res = await api.tracks({ q: searchQuery || undefined });
        tracks = res.tracks;
      } else if (next === 'artists') {
        const res = await api.artists();
        artists = res.artists;
      } else if (next === 'albums') {
        const res = await api.albums();
        albums = res.albums;
      } else if (next === 'folders') {
        folderListing = await api.folders('');
      } else if (next === 'libraries') {
        const res = await api.libraries();
        libraries = res.libraries;
      }
    } catch (err) {
      handleError(err, 'Request failed');
    }
  }

  async function runSearch() {
    if (searchDebounce) {
      clearTimeout(searchDebounce);
      searchDebounce = null;
    }
    tab = 'songs';
    selectedArtist = null;
    selectedAlbum = null;
    try {
      const res = await api.tracks({ q: searchQuery || undefined });
      tracks = res.tracks;
    } catch (err) {
      handleError(err, 'Search failed');
    }
  }

  function onSearchInput() {
    if (searchDebounce) clearTimeout(searchDebounce);
    searchDebounce = setTimeout(() => {
      searchDebounce = null;
      void runSearch();
    }, 200);
  }

  async function openArtist(name: string) {
    selectedArtist = name;
    selectedAlbum = null;
    try {
      const res = await api.tracks({ artist: name });
      tracks = res.tracks;
    } catch (err) {
      handleError(err, 'Failed loading artist');
    }
  }

  async function openAlbum(album: AlbumSummary) {
    selectedAlbum = album.name;
    selectedArtist = null;
    try {
      const res = await api.tracks({
        album: album.is_singles ? undefined : album.name,
        no_album: album.is_singles,
        album_artist: album.artist,
      });
      tracks = res.tracks;
    } catch (err) {
      handleError(err, 'Failed loading album');
    }
  }

  async function openFolder(path: string) {
    try {
      folderListing = await api.folders(path);
    } catch (err) {
      handleError(err, 'Failed loading folder');
    }
  }

  async function toggleFavorite(track: Track) {
    const nextFav = !track.is_favorite;
    track.is_favorite = nextFav;
    try {
      if (nextFav) {
        await api.addFavorite(track.id);
      } else {
        await api.removeFavorite(track.id);
      }
    } catch (err) {
      track.is_favorite = !nextFav;
      handleError(err, 'Failed updating favorite');
    }
  }

  async function openPlaylistPicker(track: Track) {
    playlistPickerTrack = track;
    try {
      const res = await api.playlists();
      userPlaylists = res.playlists;
    } catch {
      // ignore
    }
  }

  async function addTrackToPlaylist(playlistId: string) {
    if (!playlistPickerTrack) return;
    try {
      await api.appendPlaylistTracks(playlistId, [playlistPickerTrack.id]);
      showStatus(`Added "${playlistPickerTrack.title}" to playlist`);
      playlistPickerTrack = null;
    } catch (err) {
      handleError(err, 'Failed adding track to playlist');
    }
  }

  async function handleAddLibrary(e: Event) {
    e.preventDefault();
    if (!newLibName.trim() || !newLibPath.trim()) return;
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
    }
  }

  async function handleRescan(id: string) {
    scanningId = id;
    errorMsg = null;
    try {
      const rep = await api.scanLibrary(id);
      showStatus(`Scan done: +${rep.added} added, ${rep.updated} updated, ${rep.removed} removed, ${rep.skipped} unchanged`);
      await refreshOverview();
    } catch (err) {
      handleError(err, 'Scan failed');
    } finally {
      scanningId = null;
    }
  }

  async function handleDeleteLibrary(id: string) {
    errorMsg = null;
    try {
      await api.deleteLibrary(id);
      showStatus('Library removed from index (audio files on disk untouched)');
      await refreshOverview();
    } catch (err) {
      handleError(err, 'Failed to remove library');
    }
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
    if (!currentUser || e.repeat) return;
    const tag = (e.target as HTMLElement | null)?.tagName;
    if (e.key === 'Escape') {
      shortcutsOpen = false;
      playlistPickerTrack = null;
      sharingLibrary = null;
      return;
    }
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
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
      shortcutsOpen = !shortcutsOpen;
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

  onMount(() => {
    try {
      const saved = localStorage.getItem('onritsu.theme');
      if (saved === 'light' || saved === 'dark') {
        applyTheme(saved);
      }
    } catch {
      // ignore
    }
    setUnauthorizedHandler(() => resetClientState());
    void bootstrap();
    window.addEventListener('keydown', handleKeydown);
    return () => {
      if (statusTimer) clearTimeout(statusTimer);
      if (searchDebounce) clearTimeout(searchDebounce);
      setUnauthorizedHandler(null);
      window.removeEventListener('keydown', handleKeydown);
    };
  });
</script>

{#if !authReady}
  <div class="boot">Connecting to Onritsu...</div>
{:else if !currentUser}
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
        <button class={['nav-item', { active: tab === 'home' }]} onclick={() => loadTab('home')}>Home</button>
        <button class={['nav-item', { active: tab === 'songs' }]} onclick={() => loadTab('songs')}>Songs</button>
        <button class={['nav-item', { active: tab === 'artists' }]} onclick={() => loadTab('artists')}>Artists</button>
        <button class={['nav-item', { active: tab === 'albums' }]} onclick={() => loadTab('albums')}>Albums</button>
        <button class={['nav-item', { active: tab === 'folders' }]} onclick={() => loadTab('folders')}>Folders</button>
        <button class={['nav-item', { active: tab === 'playlists' }]} onclick={() => loadTab('playlists')}>Playlists</button>
        <button class={['nav-item', { active: tab === 'stats' }]} onclick={() => loadTab('stats')}>Stats</button>
        <button class={['nav-item', { active: tab === 'import' }]} onclick={() => loadTab('import')}>Upload & Import</button>
        <button class={['nav-item', { active: tab === 'libraries' }]} onclick={() => loadTab('libraries')}>Libraries</button>
        <button class={['nav-item', { active: tab === 'settings' }]} onclick={() => loadTab('settings')}>Settings</button>
      </nav>

      <div class="user-foot">
        <span class="user-name">{currentUser.username}</span>
        <span class="role-tag">{currentUser.role}</span>
      </div>
    </aside>

    <main class="main">
      <header class="topbar">
        <form class="search-form" onsubmit={(e) => { e.preventDefault(); void runSearch(); }}>
          <input
            bind:this={searchInputEl}
            type="search"
            placeholder="Search songs, artists, albums... (press /)"
            bind:value={searchQuery}
            oninput={onSearchInput}
          />
          {#if searchQuery}
            <button
              type="button"
              class="ghost-btn"
              onclick={() => {
                searchQuery = '';
                void runSearch();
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
          >?</button>
          <span class="pill">{tracks.length} shown</span>
        </div>
      </header>

      {#if errorMsg}
        <div class="banner error">
          <span>{errorMsg}</span>
          <button type="button" class="banner-close" onclick={() => { errorMsg = null; }} aria-label="Dismiss">✕</button>
        </div>
      {/if}
      {#if statusBanner}
        <div class="banner info">
          <span>{statusBanner}</span>
          <button type="button" class="banner-close" onclick={() => { statusBanner = null; }} aria-label="Dismiss">✕</button>
        </div>
      {/if}
      {#if player.error}
        <div class="banner error">
          <span>{player.error}</span>
          <button type="button" class="banner-close" onclick={() => { player.error = null; }} aria-label="Dismiss">✕</button>
        </div>
      {/if}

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
            <div class="empty">
              <p>No music indexed yet. Point Onritsu at a local folder in <strong>Libraries</strong> to start playing.</p>
              <button class="primary-btn" onclick={() => loadTab('libraries')}>Add Music Folder</button>
            </div>
          {:else}
            <h2>Quick Play</h2>
            <div class="track-list">
              {#each tracks.slice(0, 20) as track, i (track.id)}
                <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
                  <button class="track-main" onclick={() => player.playList(tracks, i)}>
                    <div class="thumb">
                      {#if track.has_cover}
                        <img src={api.coverUrl(track.id, 128)} alt="" loading="lazy" />
                      {:else}
                        <span>♪</span>
                      {/if}
                    </div>
                    <div class="track-meta">
                      <div class="track-title">{track.title}</div>
                      <div class="track-sub">{track.artist}{track.album ? ` · ${track.album}` : ''}</div>
                    </div>
                    <span class="badge">{track.format}</span>
                    <span class="dur">{formatDurationMs(track.duration_ms)}</span>
                  </button>
                  <div class="row-actions">
                    <button
                      class={['icon-btn', { fav: track.is_favorite }]}
                      onclick={() => toggleFavorite(track)}
                      title="Favorite"
                    >{track.is_favorite ? '♥' : '♡'}</button>
                    <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next">↳</button>
                    <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue">+Q</button>
                    <button class="icon-btn" onclick={() => openPlaylistPicker(track)} title="Add to playlist">+</button>
                    {#if canManageTrack(track)}
                      <button class="icon-btn" onclick={() => { editingTrack = track; }} title="Edit tags">✎</button>
                    {/if}
                  </div>
                </div>
              {/each}
            </div>
          {/if}
        </section>
      {:else if tab === 'songs'}
        <section class="section">
          <div class="section-head">
            <h1>Songs</h1>
            {#if tracks.length > 0}
              <div class="head-actions">
                <button class="ghost-btn" onclick={() => player.playShuffled(tracks)}>Shuffle</button>
                <button class="primary-btn" onclick={() => player.playList(tracks, 0)}>Play All</button>
              </div>
            {/if}
          </div>
          {#if tracks.length === 0 && !loading}
            <div class="empty">
              <p>{searchQuery ? 'No tracks match your search.' : 'No tracks indexed yet.'}</p>
              {#if !searchQuery}
                <button class="primary-btn" onclick={() => loadTab('libraries')}>Add Music Folder</button>
              {/if}
            </div>
          {:else}
            <div class="track-list">
              {#each tracks as track, i (track.id)}
                <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
                  <button class="track-main" onclick={() => player.playList(tracks, i)}>
                    <div class="thumb">
                      {#if track.has_cover}
                        <img src={api.coverUrl(track.id, 128)} alt="" loading="lazy" />
                      {:else}
                        <span>♪</span>
                      {/if}
                    </div>
                    <div class="track-meta">
                      <div class="track-title">{track.title}</div>
                      <div class="track-sub">{track.artist}{track.album ? ` · ${track.album}` : ''}</div>
                    </div>
                    <span class="badge">{track.format}</span>
                    <span class="dur">{formatDurationMs(track.duration_ms)}</span>
                  </button>
                  <div class="row-actions">
                    <button
                      class={['icon-btn', { fav: track.is_favorite }]}
                      onclick={() => toggleFavorite(track)}
                      title="Favorite"
                    >{track.is_favorite ? '♥' : '♡'}</button>
                    <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next">↳</button>
                    <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue">+Q</button>
                    <button class="icon-btn" onclick={() => openPlaylistPicker(track)} title="Add to playlist">+</button>
                    {#if canManageTrack(track)}
                      <button class="icon-btn" onclick={() => { editingTrack = track; }} title="Edit tags">✎</button>
                    {/if}
                  </div>
                </div>
              {/each}
            </div>
          {/if}
        </section>
      {:else if tab === 'artists'}
        <section class="section">
          {#if selectedArtist}
            <div class="section-head">
              <div>
                <button class="ghost-btn" onclick={() => { selectedArtist = null; }}>← All Artists</button>
                <h1>{selectedArtist}</h1>
              </div>
              {#if tracks.length > 0}
                <div class="head-actions">
                  <button class="ghost-btn" onclick={() => player.playShuffled(tracks)}>Shuffle</button>
                  <button class="primary-btn" onclick={() => player.playList(tracks, 0)}>Play Artist</button>
                </div>
              {/if}
            </div>
            <div class="track-list">
              {#each tracks as track, i (track.id)}
                <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
                  <button class="track-main" onclick={() => player.playList(tracks, i)}>
                    <div class="thumb">
                      {#if track.has_cover}
                        <img src={api.coverUrl(track.id, 128)} alt="" loading="lazy" />
                      {:else}
                        <span>♪</span>
                      {/if}
                    </div>
                    <div class="track-meta">
                      <div class="track-title">{track.title}</div>
                      <div class="track-sub">{track.album ?? 'Single'}</div>
                    </div>
                    <span class="dur">{formatDurationMs(track.duration_ms)}</span>
                  </button>
                  <div class="row-actions">
                    <button class={['icon-btn', { fav: track.is_favorite }]} onclick={() => toggleFavorite(track)} title="Favorite">
                      {track.is_favorite ? '♥' : '♡'}
                    </button>
                    <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next">↳</button>
                    <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue">+Q</button>
                    <button class="icon-btn" onclick={() => openPlaylistPicker(track)} title="Add to playlist">+</button>
                    {#if canManageTrack(track)}
                      <button class="icon-btn" onclick={() => { editingTrack = track; }} title="Edit tags">✎</button>
                    {/if}
                  </div>
                </div>
              {/each}
            </div>
          {:else}
            <h1>Artists</h1>
            <div class="media-grid">
              {#each artists as artist (artist.name)}
                <button class="media-card" onclick={() => openArtist(artist.name)}>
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
              {/each}
            </div>
          {/if}
        </section>
      {:else if tab === 'albums'}
        <section class="section">
          {#if selectedAlbum}
            <div class="section-head">
              <div>
                <button class="ghost-btn" onclick={() => { selectedAlbum = null; }}>← All Albums</button>
                <h1>{selectedAlbum}</h1>
              </div>
              {#if tracks.length > 0}
                <div class="head-actions">
                  <button class="ghost-btn" onclick={() => player.playShuffled(tracks)}>Shuffle</button>
                  <button class="primary-btn" onclick={() => player.playList(tracks, 0)}>Play Album</button>
                </div>
              {/if}
            </div>
            <div class="track-list">
              {#each tracks as track, i (track.id)}
                <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
                  <button class="track-main" onclick={() => player.playList(tracks, i)}>
                    <span class="track-num">{track.track_number ?? i + 1}</span>
                    <div class="track-meta">
                      <div class="track-title">{track.title}</div>
                      <div class="track-sub">{track.artist}</div>
                    </div>
                    <span class="dur">{formatDurationMs(track.duration_ms)}</span>
                  </button>
                  <div class="row-actions">
                    <button class={['icon-btn', { fav: track.is_favorite }]} onclick={() => toggleFavorite(track)} title="Favorite">
                      {track.is_favorite ? '♥' : '♡'}
                    </button>
                    <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next">↳</button>
                    <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue">+Q</button>
                    <button class="icon-btn" onclick={() => openPlaylistPicker(track)} title="Add to playlist">+</button>
                    {#if canManageTrack(track)}
                      <button class="icon-btn" onclick={() => { editingTrack = track; }} title="Edit tags">✎</button>
                    {/if}
                  </div>
                </div>
              {/each}
            </div>
          {:else}
            <h1>Albums</h1>
            <div class="media-grid">
              {#each albums as album (`${album.artist}-${album.name}-${album.is_singles ? 's' : 'a'}`)}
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
              {/each}
            </div>
          {/if}
        </section>
      {:else if tab === 'folders'}
        <section class="section">
          <div class="section-head">
            <h1>Folders</h1>
            {#if folderListing.tracks.length > 0}
              <div class="head-actions">
                <button class="ghost-btn" onclick={() => player.playShuffled(folderListing.tracks)}>Shuffle</button>
                <button class="primary-btn" onclick={() => player.playList(folderListing.tracks, 0)}>Play Folder</button>
              </div>
            {/if}
          </div>
          <div class="breadcrumbs">
            {#each folderBreadcrumbs(folderListing.path) as crumb, idx (crumb.path)}
              {#if idx > 0}<span class="sep">/</span>{/if}
              <button class="ghost-btn" onclick={() => openFolder(crumb.path)}>{crumb.label}</button>
            {/each}
          </div>
          <div class="track-list">
            {#each folderListing.folders as dir (dir.path)}
              <button class="track-row" onclick={() => openFolder(dir.path)}>
                <div class="thumb">📁</div>
                <div class="track-meta">
                  <div class="track-title">{dir.name}</div>
                  <div class="track-sub">{dir.track_count} tracks</div>
                </div>
              </button>
            {/each}
            {#each folderListing.tracks as track, i (track.id)}
              <div class={['track-row', { playing: player.currentTrack?.id === track.id }]}>
                <button class="track-main" onclick={() => player.playList(folderListing.tracks, i)}>
                  <div class="thumb">
                    {#if track.has_cover}
                      <img src={api.coverUrl(track.id, 128)} alt="" loading="lazy" />
                    {:else}
                      <span>♪</span>
                    {/if}
                  </div>
                  <div class="track-meta">
                    <div class="track-title">{track.title}</div>
                    <div class="track-sub">{track.artist}</div>
                  </div>
                  <span class="dur">{formatDurationMs(track.duration_ms)}</span>
                </button>
                <div class="row-actions">
                  <button class={['icon-btn', { fav: track.is_favorite }]} onclick={() => toggleFavorite(track)} title="Favorite">
                    {track.is_favorite ? '♥' : '♡'}
                  </button>
                  <button class="icon-btn" onclick={() => player.playNext(track)} title="Play next">↳</button>
                  <button class="icon-btn" onclick={() => player.enqueue(track)} title="Add to queue">+Q</button>
                  <button class="icon-btn" onclick={() => openPlaylistPicker(track)} title="Add to playlist">+</button>
                  {#if canManageTrack(track)}
                    <button class="icon-btn" onclick={() => { editingTrack = track; }} title="Edit tags">✎</button>
                  {/if}
                </div>
              </div>
            {/each}
          </div>
        </section>
      {:else if tab === 'playlists'}
        <PlaylistsView onToggleFavorite={toggleFavorite} />
      {:else if tab === 'stats'}
        <StatsView
          onOpenArtist={(artist) => {
            tab = 'artists';
            void openArtist(artist);
          }}
        />
      {:else if tab === 'import'}
        <ImportView
          libraries={manageableLibraries}
          {isAdmin}
          onLibraryUpdated={() => void refreshOverview()}
        />
      {:else if tab === 'libraries'}
        <section class="section">
          <h1>Libraries</h1>
          {#if isAdmin}
            <form class="lib-form card" onsubmit={handleAddLibrary}>
              <h3>Add Music Folder</h3>
              <div class="lib-inputs">
                <input type="text" placeholder="Library name (e.g. Main Music)" bind:value={newLibName} required />
                <input type="text" placeholder="Absolute folder path (e.g. /srv/media/music)" bind:value={newLibPath} required />
                <button type="submit" class="primary-btn">Add & Scan</button>
              </div>
              <label class="share-toggle">
                <input type="checkbox" bind:checked={newLibShared} />
                <span>Shared library (visible to all users on this server)</span>
              </label>
            </form>
          {:else}
            <div class="banner info">Only an admin can add or manage server libraries.</div>
          {/if}

          <div class="lib-list">
            {#each libraries as lib (lib.id)}
              <div class="card lib-row">
                <div>
                  <div class="lib-title-row">
                    <span class="track-title">{lib.name}</span>
                    <span class="badge">{lib.is_shared ? 'Shared' : 'Private'}</span>
                  </div>
                  <div class="track-sub mono">{lib.root_path}</div>
                  <div class="track-sub">{lib.track_count} tracks indexed</div>
                </div>
                {#if isAdmin || lib.owner_user_id === currentUser.id}
                  <div class="lib-actions">
                    {#if !lib.is_shared}
                      <button class="ghost-btn" onclick={() => openLibrarySharing(lib)}>Members</button>
                    {/if}
                    <button
                      class="ghost-btn"
                      disabled={scanningId === lib.id}
                      onclick={() => handleRescan(lib.id)}
                    >
                      {scanningId === lib.id ? 'Scanning...' : 'Rescan'}
                    </button>
                    <button class="ghost-btn danger" onclick={() => handleDeleteLibrary(lib.id)}>Remove</button>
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
        <div class="modal card">
          <h3>Share "{sharingLibrary.name}"</h3>
          <form class="modal-list" onsubmit={handleAddLibraryMember}>
            <input type="text" placeholder="Username" bind:value={shareUsername} required />
            <div class="lib-actions">
              <select bind:value={sharePerm}>
                <option value="read">Read only</option>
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
              <div class="track-sub">No individual members added yet.</div>
            {/each}
          </div>
          <button class="ghost-btn" onclick={() => { sharingLibrary = null; }}>Close</button>
        </div>
      </div>
    {/if}

    {#if shortcutsOpen}
      <div class="modal-backdrop">
        <div class="modal card">
          <h3>Keyboard Shortcuts</h3>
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

    {#if playlistPickerTrack}
      <div class="modal-backdrop">
        <div class="modal card">
          <h3>Add "{playlistPickerTrack.title}" to playlist</h3>
          <div class="modal-list">
            {#each userPlaylists as pl (pl.id)}
              <button class="ghost-btn" onclick={() => addTrackToPlaylist(pl.id)}>
                {pl.name} ({pl.track_count})
              </button>
            {:else}
              <div class="track-sub">Create a playlist in the Playlists tab first.</div>
            {/each}
          </div>
          <button class="ghost-btn" onclick={() => { playlistPickerTrack = null; }}>Cancel</button>
        </div>
      </div>
    {/if}

    {#if editingTrack}
      <TagEditorModal
        track={editingTrack}
        onSaved={(updated) => {
          tracks = tracks.map((t) => (t.id === updated.id ? updated : t));
          folderListing = {
            ...folderListing,
            tracks: folderListing.tracks.map((t) => (t.id === updated.id ? updated : t)),
          };
          player.updateTrack(updated);
          showStatus(`Saved tags directly into "${updated.title}"`);
          editingTrack = null;
        }}
        onDeleted={(trackId) => {
          tracks = tracks.filter((t) => t.id !== trackId);
          folderListing = {
            ...folderListing,
            tracks: folderListing.tracks.filter((t) => t.id !== trackId),
          };
          player.removeTrackById(trackId);
          showStatus('Deleted track from disk and library');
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
              <img src={api.coverUrl(player.currentTrack.id, 128)} alt="" />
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
            <button class={['icon-btn', { on: player.shuffle }]} onclick={() => player.toggleShuffle()} title="Shuffle">⇄</button>
            <button class="icon-btn" onclick={() => player.prev()} title="Previous">⏮</button>
            <button class="play-btn" onclick={() => player.togglePlay()} title="Play / Pause">
              {player.playing ? '⏸' : '▶'}
            </button>
            <button class="icon-btn" onclick={() => player.next()} title="Next">⏭</button>
            <button class={['icon-btn', { on: player.repeat !== 'off' }]} onclick={() => player.cycleRepeat()} title="Repeat">
              {player.repeat === 'one' ? '↻1' : '↻'}
            </button>
          </div>
          <div class="scrubber">
            <span class="time">{formatSeconds(player.currentTime)}</span>
            <WaveformScrubber
              peaks={player.waveformPeaks}
              currentTime={player.currentTime}
              duration={player.duration}
              onSeek={(s) => player.seek(s)}
            />
            <span class="time">{formatSeconds(player.duration)}</span>
          </div>
        </div>

        <div class="vol-controls">
          <button
            class={['icon-btn', { on: drawerOpen || player.eqEnabled || player.speed !== 1 }]}
            onclick={() => { drawerOpen = !drawerOpen; }}
            title="Queue, EQ, Speed & Sleep Timer"
          >
            ≡
          </button>
          <button class="icon-btn" onclick={() => player.toggleMute()} title="Mute">
            {player.muted || player.volume === 0 ? '🔇' : '🔊'}
          </button>
          <input
            type="range"
            min="0"
            max="1"
            step="0.02"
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
    gap: 8px;
  }
  .banner.error {
    background: var(--danger-bg);
    border: 1px solid var(--danger-border);
    color: var(--danger);
  }
  .banner.info {
    background: var(--accent-soft);
    border: 1px solid var(--border);
    color: var(--text);
  }

  .section h1 {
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
  .dur {
    font-family: var(--font-mono);
    font-size: 0.82rem;
    color: var(--text-muted);
    flex-shrink: 0;
  }

  .media-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(168px, 1fr));
    gap: 16px;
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
  .lib-title-row {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-bottom: 2px;
  }
  .lib-actions {
    display: flex;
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
  }
  .ghost-btn:hover {
    background: var(--bg-hover);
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
    display: flex;
    flex-direction: column;
    gap: 12px;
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
  .icon-btn.fav {
    color: #fb7185;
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
      grid-template-columns: 1fr;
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
