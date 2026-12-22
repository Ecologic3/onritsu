export class ApiError extends Error {
  status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

export interface HealthResponse {
  status: string;
  name: string;
  version: string;
  setup_required: boolean;
  track_count: number;
}

export interface ServerStatus {
  version: string;
  schema_version: number;
  total_tracks: number;
  analyzed_loudness: number;
  analyzed_waveform: number;
  library_count: number;
  user_count: number;
  transcode_cache_bytes: number;
  transcode_cache_max_bytes: number;
}

export interface LibraryMember {
  user_id: string;
  username: string;
  permission: 'read' | 'write';
}

export interface SetupStatus {
  setup_required: boolean;
  default_music_dir: string | null;
  library_count?: number;
}

export interface UserInfo {
  id: string;
  username: string;
  role: 'owner' | 'admin' | 'member';
}

export interface UserSummary extends UserInfo {
  created_at: number;
  disabled: boolean;
}

export interface ApiKeyInfo {
  id: string;
  label: string;
  created_at: number;
  last_used_at: number;
}

export interface InviteInfo {
  id: string;
  role: string;
  max_uses: number;
  uses: number;
  expires_at: number | null;
  created_at: number;
}

export interface LibraryRecord {
  id: string;
  name: string;
  root_path: string;
  owner_user_id: string | null;
  is_shared: boolean;
  track_count: number;
  created_at: number;
}

export interface ScanReport {
  library_id: string;
  added: number;
  updated: number;
  removed: number;
  skipped: number;
  errors: number;
}

export interface Track {
  id: string;
  library_id: string;
  rel_path: string;
  file_size: number;
  format: string;
  duration_ms: number;
  bitrate_kbps: number | null;
  sample_rate: number | null;
  channels: number | null;
  title: string;
  artist: string;
  album_artist: string | null;
  album: string | null;
  track_number: number | null;
  disc_number: number | null;
  year: number | null;
  genre: string | null;
  has_cover: boolean;
  cover_hash: string | null;
  replay_gain_db: number | null;
  created_at: number;
  is_favorite: boolean;
  play_count: number;
}

export interface ArtistSummary {
  name: string;
  track_count: number;
  album_count: number;
  cover_track_id: string | null;
}

export interface AlbumSummary {
  name: string;
  artist: string;
  year: number | null;
  track_count: number;
  total_duration_ms: number;
  cover_track_id: string | null;
  is_singles: boolean;
}

export interface FolderEntry {
  name: string;
  path: string;
  track_count: number;
}

export interface FolderListing {
  path: string;
  folders: FolderEntry[];
  tracks: Track[];
}

export interface PlaylistSummary {
  id: string;
  name: string;
  sort_order: number;
  track_count: number;
  cover_track_id: string | null;
  created_at: number;
  updated_at: number;
}

export interface SmartPlaylistSummary {
  kind: string;
  name: string;
  description: string;
  track_count: number;
}

export interface SyncedLine {
  t: number;
  text: string;
}

export interface LyricsResponse {
  found: boolean;
  source: string;
  instrumental: boolean;
  synced: SyncedLine[];
  plain: string | null;
}

export interface ImporterSummary {
  id: string;
  name: string;
  base_url: string;
  enabled: boolean;
  has_secret: boolean;
  created_at: number;
}

export interface TrackPatchInput {
  title?: string;
  artist?: string;
  album_artist?: string;
  album?: string;
  track_number?: number;
  disc_number?: number;
  year?: number;
  genre?: string;
  cover_base64?: string;
  cover_mime?: string;
  clear_cover?: boolean;
}

export type StreamQuality = 'original' | 'high' | 'medium' | 'low';

export interface StatsResponse {
  range: string;
  total_plays: number;
  total_listened_ms: number;
  completed_plays: number;
  top_tracks: Array<{
    track_id: string;
    title: string;
    artist: string;
    album: string | null;
    has_cover: boolean;
    plays: number;
    listened_ms: number;
  }>;
  top_artists: Array<{
    artist: string;
    plays: number;
    listened_ms: number;
  }>;
  daily: Array<{
    day: string;
    plays: number;
    listened_ms: number;
  }>;
}

let onUnauthorized: (() => void) | null = null;

export function setUnauthorizedHandler(handler: (() => void) | null) {
  onUnauthorized = handler;
}

async function apiJson<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, {
    credentials: 'same-origin',
    ...init,
  });
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const data = (await res.json()) as { error?: string };
      if (data.error) msg = data.error;
    } catch {
      // ignore parse errors
    }
    if (
      res.status === 401 &&
      !url.endsWith('/auth/login') &&
      !url.endsWith('/auth/register') &&
      !url.endsWith('/setup')
    ) {
      onUnauthorized?.();
    }
    throw new ApiError(res.status, msg);
  }
  if (res.status === 204) return undefined as T;
  return (await res.json()) as T;
}

export const api = {
  health: () => apiJson<HealthResponse>('/api/v1/health'),
  status: () => apiJson<ServerStatus>('/api/v1/status'),
  setupStatus: () => apiJson<SetupStatus>('/api/v1/setup/status'),
  setup: (body: {
    username: string;
    password: string;
    library_name?: string;
    library_path?: string;
  }) =>
    apiJson<{ user: UserInfo }>('/api/v1/setup', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ...body, mode: 'cookie' }),
    }),
  login: (username: string, password: string) =>
    apiJson<{ user: UserInfo }>('/api/v1/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password, mode: 'cookie' }),
    }),
  logout: () => apiJson<void>('/api/v1/auth/logout', { method: 'POST' }),
  me: () => apiJson<{ user: UserInfo }>('/api/v1/auth/me'),
  changePassword: (current_password: string, new_password: string, revoke_other_sessions = true) =>
    apiJson<void>('/api/v1/auth/change-password', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ current_password, new_password, revoke_other_sessions }),
    }),
  register: (invite_code: string, username: string, password: string) =>
    apiJson<{ user: UserInfo }>('/api/v1/auth/register', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ invite_code, username, password, mode: 'cookie' }),
    }),
  listApiKeys: () => apiJson<{ api_keys: ApiKeyInfo[] }>('/api/v1/auth/api-keys'),
  createApiKey: (label: string) =>
    apiJson<{ id: string; label: string; token: string }>('/api/v1/auth/api-keys', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ label }),
    }),
  revokeApiKey: (id: string) =>
    apiJson<void>(`/api/v1/auth/api-keys/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  listInvites: () => apiJson<{ invites: InviteInfo[] }>('/api/v1/admin/invites'),
  createInvite: (role: 'member' | 'admin', max_uses: number, expires_in_hours?: number) =>
    apiJson<{ id: string; code: string; role: string; max_uses: number; expires_at: number | null }>(
      '/api/v1/admin/invites',
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ role, max_uses, expires_in_hours }),
      },
    ),
  deleteInvite: (id: string) =>
    apiJson<void>(`/api/v1/admin/invites/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  listUsers: () => apiJson<{ users: UserSummary[] }>('/api/v1/admin/users'),
  patchAdminUser: (id: string, body: { role?: 'member' | 'admin'; disabled?: boolean }) =>
    apiJson<{ user: UserSummary }>(`/api/v1/admin/users/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }),
  deleteAdminUser: (id: string) =>
    apiJson<void>(`/api/v1/admin/users/${encodeURIComponent(id)}`, { method: 'DELETE' }),

  libraries: () => apiJson<{ libraries: LibraryRecord[] }>('/api/v1/libraries'),
  listLibraryMembers: (id: string) =>
    apiJson<{ members: LibraryMember[] }>(`/api/v1/libraries/${encodeURIComponent(id)}/members`),
  upsertLibraryMember: (id: string, username: string, permission: 'read' | 'write') =>
    apiJson<{ member: LibraryMember }>(`/api/v1/libraries/${encodeURIComponent(id)}/members`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, permission }),
    }),
  removeLibraryMember: (id: string, userId: string) =>
    apiJson<void>(
      `/api/v1/libraries/${encodeURIComponent(id)}/members/${encodeURIComponent(userId)}`,
      { method: 'DELETE' },
    ),
  createLibrary: (name: string, root_path: string, is_shared: boolean) =>
    apiJson<{ library: LibraryRecord; scan: ScanReport }>('/api/v1/libraries', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, root_path, is_shared }),
    }),
  scanLibrary: (id: string) =>
    apiJson<ScanReport>(`/api/v1/libraries/${encodeURIComponent(id)}/scan`, {
      method: 'POST',
    }),
  deleteLibrary: (id: string) =>
    apiJson<void>(`/api/v1/libraries/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),
  tracks: (params?: {
    q?: string;
    artist?: string;
    album?: string;
    album_artist?: string;
    no_album?: boolean;
    folder?: string;
    favorites?: boolean;
  }) => {
    const qs = new URLSearchParams();
    if (params?.q) qs.set('q', params.q);
    if (params?.artist) qs.set('artist', params.artist);
    if (params?.album) qs.set('album', params.album);
    if (params?.album_artist) qs.set('album_artist', params.album_artist);
    if (params?.no_album) qs.set('no_album', 'true');
    if (params?.folder) qs.set('folder', params.folder);
    if (params?.favorites) qs.set('favorites', 'true');
    const suffix = qs.toString() ? `?${qs.toString()}` : '';
    return apiJson<{ tracks: Track[]; count: number }>(`/api/v1/tracks${suffix}`);
  },
  track: (trackId: string) =>
    apiJson<Track>(`/api/v1/tracks/${encodeURIComponent(trackId)}`),
  artists: () => apiJson<{ artists: ArtistSummary[] }>('/api/v1/artists'),
  albums: () => apiJson<{ albums: AlbumSummary[] }>('/api/v1/albums'),
  folders: (path = '') => {
    const qs = path ? `?path=${encodeURIComponent(path)}` : '';
    return apiJson<FolderListing>(`/api/v1/folders${qs}`);
  },
  waveform: (trackId: string) =>
    apiJson<{ peaks: number[] }>(`/api/v1/tracks/${encodeURIComponent(trackId)}/waveform`),

  playlists: () => apiJson<{ playlists: PlaylistSummary[] }>('/api/v1/playlists'),
  createPlaylist: (name: string) =>
    apiJson<{ playlist: PlaylistSummary }>('/api/v1/playlists', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name }),
    }),
  getPlaylist: (id: string) =>
    apiJson<{ playlist: PlaylistSummary; tracks: Track[] }>(
      `/api/v1/playlists/${encodeURIComponent(id)}`,
    ),
  renamePlaylist: (id: string, name: string) =>
    apiJson<void>(`/api/v1/playlists/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name }),
    }),
  deletePlaylist: (id: string) =>
    apiJson<void>(`/api/v1/playlists/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  reorderPlaylists: (ids: string[]) =>
    apiJson<void>('/api/v1/playlists/order', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ids }),
    }),
  appendPlaylistTracks: (id: string, track_ids: string[]) =>
    apiJson<{ added: number }>(`/api/v1/playlists/${encodeURIComponent(id)}/tracks`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track_ids }),
    }),
  replacePlaylistTracks: (id: string, track_ids: string[]) =>
    apiJson<void>(`/api/v1/playlists/${encodeURIComponent(id)}/tracks`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track_ids }),
    }),
  removePlaylistTracks: (id: string, track_ids: string[]) =>
    apiJson<void>(`/api/v1/playlists/${encodeURIComponent(id)}/tracks`, {
      method: 'DELETE',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track_ids }),
    }),
  importM3u8: (name: string, content: string) =>
    apiJson<{ playlist_id: string; name: string; matched: number; unmatched: number }>(
      '/api/v1/playlists/import-m3u8',
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name, content }),
      },
    ),

  smartPlaylists: () => apiJson<{ smart_playlists: SmartPlaylistSummary[] }>('/api/v1/smart-playlists'),
  getSmartPlaylist: (kind: string) =>
    apiJson<{ kind: string; name: string; tracks: Track[] }>(
      `/api/v1/smart-playlists/${encodeURIComponent(kind)}`,
    ),
  addFavorite: (trackId: string) =>
    apiJson<void>(`/api/v1/favorites/${encodeURIComponent(trackId)}`, { method: 'POST' }),
  removeFavorite: (trackId: string) =>
    apiJson<void>(`/api/v1/favorites/${encodeURIComponent(trackId)}`, { method: 'DELETE' }),

  recordPlays: (
    plays: Array<{
      id?: string;
      track_id: string;
      started_at: number;
      listened_ms: number;
      duration_ms: number;
      completed: boolean;
      skipped: boolean;
      source?: string;
    }>,
  ) =>
    apiJson<{ recorded: number }>('/api/v1/plays', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ plays }),
    }),
  stats: (range: 'week' | 'month' | 'year' | 'all' = 'month') =>
    apiJson<StatsResponse>(`/api/v1/stats?range=${range}`),
  postNowPlaying: (body: {
    track_id: string | null;
    position_ms: number;
    speed: number;
    playing: boolean;
    source?: string;
  }) =>
    apiJson<void>('/api/v1/now-playing', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ...body, source: body.source ?? 'web' }),
    }),

  streamUrl: (trackId: string, quality: StreamQuality = 'original') =>
    quality === 'original'
      ? `/api/v1/tracks/${encodeURIComponent(trackId)}/stream`
      : `/api/v1/tracks/${encodeURIComponent(trackId)}/stream?quality=${quality}`,
  coverUrl: (trackId: string, size = 256) =>
    `/api/v1/tracks/${encodeURIComponent(trackId)}/cover?size=${size}`,
  lyrics: (trackId: string, allowLrclib: boolean) =>
    apiJson<LyricsResponse>(
      `/api/v1/tracks/${encodeURIComponent(trackId)}/lyrics?allow_lrclib=${allowLrclib ? 'true' : 'false'}`,
    ),
  patchTrack: (trackId: string, body: TrackPatchInput) =>
    apiJson<Track>(`/api/v1/tracks/${encodeURIComponent(trackId)}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }),
  deleteTrack: (trackId: string) =>
    apiJson<void>(`/api/v1/tracks/${encodeURIComponent(trackId)}`, { method: 'DELETE' }),
  uploadToLibrary: async (libraryId: string, files: FileList | File[], subfolder = '') => {
    const fd = new FormData();
    if (subfolder.trim()) fd.append('subfolder', subfolder.trim());
    for (const f of Array.from(files)) {
      fd.append('file', f, f.name);
    }
    const res = await fetch(`/api/v1/libraries/${encodeURIComponent(libraryId)}/upload`, {
      method: 'POST',
      credentials: 'same-origin',
      body: fd,
    });
    if (!res.ok) {
      let msg = `HTTP ${res.status}`;
      try {
        const d = (await res.json()) as { error?: string };
        if (d.error) msg = d.error;
      } catch {
        // ignore
      }
      throw new ApiError(res.status, msg);
    }
    return (await res.json()) as { uploaded: string[]; failed?: string[]; scan: ScanReport | null };
  },
  importers: () => apiJson<{ importers: ImporterSummary[] }>('/api/v1/importers'),
  createImporter: (name: string, base_url: string, shared_secret?: string) =>
    apiJson<{ importer: ImporterSummary }>('/api/v1/importers', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, base_url, shared_secret, enabled: true }),
    }),
  deleteImporter: (id: string) =>
    apiJson<void>(`/api/v1/importers/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  importerSearch: (id: string, q: string) =>
    apiJson<{ items?: Array<{ id: string; title: string; artist?: string; duration_ms?: number }> }>(
      `/api/v1/importers/${encodeURIComponent(id)}/search?q=${encodeURIComponent(q)}`,
    ),
  importerTrigger: (id: string, body: { id?: string; url?: string; library_id: string }) =>
    apiJson<{ job_id?: string }>(`/api/v1/importers/${encodeURIComponent(id)}/import`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }),
  importerJobs: (id: string) =>
    apiJson<{ jobs?: Array<{ id: string; status: string; title?: string; error?: string }> }>(
      `/api/v1/importers/${encodeURIComponent(id)}/jobs`,
    ),
};
