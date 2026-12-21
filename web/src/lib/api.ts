export interface HealthResponse {
  status: string;
  name: string;
  version: string;
  setup_required: boolean;
  track_count: number;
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
  const res = await fetch(url, init);
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const data = (await res.json()) as { error?: string };
      if (data.error) msg = data.error;
    } catch {
      // ignore parse errors
    }
    throw new Error(msg);
  }
  if (res.status === 204) return undefined as T;
  return (await res.json()) as T;
}

export const api = {
  health: () => apiJson<HealthResponse>('/api/v1/health'),
  libraries: () => apiJson<{ libraries: LibraryRecord[] }>('/api/v1/libraries'),
  createLibrary: (name: string, root_path: string) =>
    apiJson<{ library: LibraryRecord; scan: ScanReport }>('/api/v1/libraries', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, root_path, is_shared: true }),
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
