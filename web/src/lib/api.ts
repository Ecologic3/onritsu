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

export interface SetupStatus {
  setup_required: boolean;
  default_music_dir: string | null;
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
    throw new ApiError(res.status, msg);
  }
  if (res.status === 204) return undefined as T;
  return (await res.json()) as T;
}

export const api = {
  health: () => apiJson<HealthResponse>('/api/v1/health'),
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

  libraries: () => apiJson<{ libraries: LibraryRecord[] }>('/api/v1/libraries'),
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
  tracks: (params?: { q?: string; artist?: string; album?: string; folder?: string }) => {
    const qs = new URLSearchParams();
    if (params?.q) qs.set('q', params.q);
    if (params?.artist) qs.set('artist', params.artist);
    if (params?.album) qs.set('album', params.album);
    if (params?.folder) qs.set('folder', params.folder);
    const suffix = qs.toString() ? `?${qs.toString()}` : '';
    return apiJson<{ tracks: Track[]; count: number }>(`/api/v1/tracks${suffix}`);
  },
  artists: () => apiJson<{ artists: ArtistSummary[] }>('/api/v1/artists'),
  albums: () => apiJson<{ albums: AlbumSummary[] }>('/api/v1/albums'),
  folders: (path = '') => {
    const qs = path ? `?path=${encodeURIComponent(path)}` : '';
    return apiJson<FolderListing>(`/api/v1/folders${qs}`);
  },
  streamUrl: (trackId: string) => `/api/v1/tracks/${encodeURIComponent(trackId)}/stream`,
  coverUrl: (trackId: string, size = 256) =>
    `/api/v1/tracks/${encodeURIComponent(trackId)}/cover?size=${size}`,
};
