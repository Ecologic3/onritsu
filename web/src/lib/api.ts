import errors from './errors.json';
import { formatSeconds } from './format';

export interface UploadFailure {
  name: string;
  error: string;
}

interface ErrorBody {
  error?: string;
  retry_after_secs?: number;
  failed?: string[];
  failed_details?: UploadFailure[];
}

export class ApiError extends Error {
  status: number;
  code: string;
  retryAfterSecs: number | null;
  failedDetails: UploadFailure[];
  constructor(status: number, code: string, body: ErrorBody | null = null) {
    const retryAfterSecs = body?.retry_after_secs ?? null;
    super(
      retryAfterSecs !== null && retryAfterSecs > 0
        ? `${errorLabel(code)}. Try again in ${formatSeconds(retryAfterSecs)}`
        : errorLabel(code),
    );
    this.status = status;
    this.code = code;
    this.retryAfterSecs = retryAfterSecs;
    this.failedDetails = body ? uploadFailures(body) : [];
  }
}

/** Shared with the Android app. */
const ERROR_LABELS: Record<string, string> = errors;

const STATUS_CODES: Record<number, string> = {
  401: 'unauthorized',
  403: 'forbidden',
  404: 'not_found',
  413: 'payload_too_large',
  429: 'too_many_attempts',
};

/** Turns an API error code into text; messages that are already text pass through. */
export function errorLabel(code: string): string {
  const known = ERROR_LABELS[code];
  if (known) return known;
  const text = /^[a-z0-9_]+$/.test(code) ? code.replaceAll('_', ' ') : code;
  return text.charAt(0).toUpperCase() + text.slice(1);
}

export function uploadFailures(body: {
  failed?: string[];
  failed_details?: UploadFailure[];
}): UploadFailure[] {
  return body.failed_details ?? (body.failed ?? []).map((name) => ({ name, error: 'failed' }));
}

export interface HealthResponse {
  status: string;
  name: string;
  version: string;
  setup_required: boolean;
}

export interface ServerStatus {
  version: string;
  /** Where phones in the same network reach the server. */
  address?: string | null;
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

export type ApiKeyScope = 'full' | 'now_playing' | 'subsonic';

export interface ApiKeyInfo {
  id: string;
  label: string;
  scope?: ApiKeyScope;
  created_at: number;
  last_used_at: number;
}

export interface InviteInfo {
  id: string;
  role: 'admin' | 'member';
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
  can_write: boolean;
  can_manage: boolean;
  available: boolean;
}

export interface ScanReport {
  library_id: string;
  added: number;
  updated: number;
  removed: number;
  skipped: number;
  errors: number;
  moved: number;
  restored: number;
}

export interface UploadResponse {
  uploaded: string[];
  duplicates?: string[];
  failed?: string[];
  failed_details?: UploadFailure[];
  scan: ScanReport | null;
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
  /** Only there when it is more than one. */
  artists?: string[];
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

export interface TrackListParams {
  q?: string;
  library_id?: string;
  artist?: string;
  album?: string;
  album_artist?: string;
  no_album?: boolean;
  folder?: string;
  favorites?: boolean;
  limit?: number;
  offset?: number;
}

export interface ArtistSummary {
  name: string;
  track_count: number;
  album_count: number;
  cover_track_id: string | null;
  cover_hash: string | null;
}

export interface AlbumSummary {
  name: string;
  artist: string;
  year: number | null;
  track_count: number;
  total_duration_ms: number;
  cover_track_id: string | null;
  cover_hash: string | null;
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

export interface ImporterItem {
  id: string;
  title: string;
  artist?: string | null;
  album?: string | null;
  duration_ms?: number | null;
  has_cover?: boolean;
}

export interface ImporterJob {
  id: string;
  /** queued, running, done or error */
  status: string;
  title?: string | null;
  artist?: string | null;
  error?: string | null;
  /** The song of a finished job. */
  track_id?: string;
}

/** What another service knew. Everything names a song by its place in `songs`. */
export interface LibraryImport {
  songs: Array<[title: string, artist: string, album: string | null]>;
  playlists: Array<{ name: string; songs: number[] }>;
  /** The newest first. */
  favorites: number[];
  /** `end` is 1 for a song that was played to its end, 2 for a skipped one and 0 if nobody knows. */
  plays: Array<[song: number, endedAt: number, listenedMs: number, end: 0 | 1 | 2]>;
}

interface Matched {
  matched: number;
  total: number;
}

export interface ImportReport {
  playlists: number;
  songs: Matched;
  plays: Matched;
}

/** A song of an import that is not in the library yet. */
export interface WantedSong {
  id: string;
  title: string;
  artist: string;
  album: string | null;
  is_favorite: boolean;
  plays: number;
}

export type ClearableTrackField =
  | 'album'
  | 'album_artist'
  | 'genre'
  | 'year'
  | 'track_number'
  | 'disc_number';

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
  clear_fields?: ClearableTrackField[];
}

export type StreamQuality = 'original' | 'high' | 'medium' | 'low';

export type StatsRange = 'week' | 'month' | 'year' | 'all';

export interface StatsResponse {
  range: string;
  total_plays: number;
  total_listened_ms: number;
  completed_plays: number;
  skipped_plays: number;
  /** All that were played, the most played first. */
  tracks: Array<{
    track_id: string;
    title: string;
    artist: string;
    album: string | null;
    cover_hash: string | null;
    plays: number;
    listened_ms: number;
  }>;
  /** With the places of their songs in `tracks`. */
  artists: Array<{
    artist: string;
    plays: number;
    listened_ms: number;
    tracks: number[];
  }>;
  /** Days with a play. */
  days: Array<{
    day: string;
    tracks: Array<[place: number, plays: number, listenedMs: number]>;
  }>;
}

const TRACK_PAGE_SIZE = 5000;

let onUnauthorized: (() => void) | null = null;
let sessionActive = false;
let sessionSeq = 0;

export function setUnauthorizedHandler(handler: (() => void) | null) {
  onUnauthorized = handler;
}

function startSession<T>(res: T): T {
  if (!sessionActive) {
    sessionActive = true;
    sessionSeq += 1;
  }
  return res;
}

function responseError(status: number, body: ErrorBody | null, seq: number): ApiError {
  const code = body?.error || STATUS_CODES[status] || `HTTP ${status}`;
  // Only the first 401 of the current session signs out. Wrong passwords and late
  // answers to requests from an earlier session do not count.
  if (
    status === 401 &&
    sessionActive &&
    seq === sessionSeq &&
    code !== 'invalid_credentials' &&
    code !== 'invalid_current_password'
  ) {
    sessionActive = false;
    onUnauthorized?.();
  }
  return new ApiError(status, code, body);
}

/** After that a list comes from this device, if it can. */
const ANSWER_MS = 5_000;
/** How long nobody waits for a server that did not answer. */
const AWAY_MS = 30_000;

/** Knows the lists without the server. */
let offline: ((url: string) => Promise<unknown>) | null = null;
/** Hears of every change the server took. */
let onChange: ((url: string) => void) | null = null;
let awayUntil = 0;
let offlineAnswers = 0;

export function setOffline(answers: typeof offline, changed: typeof onChange = null) {
  offline = answers;
  onChange = changed;
  if (!answers) awayUntil = 0;
}

/** Runs requests. Null when one of them was answered without the server. */
export async function fromServer<T>(run: () => Promise<T>): Promise<T | null> {
  const before = offlineAnswers;
  const res = await run();
  return offlineAnswers === before ? res : null;
}

/** A proxy answers for a server that is off. */
export function isUnreachable(err: unknown): boolean {
  return err instanceof ApiError && [0, 502, 503, 504].includes(err.status);
}

async function apiJson<T>(url: string, init?: RequestInit): Promise<T> {
  if (init?.method) {
    const res = await request<T>(url, init);
    awayUntil = 0;
    onChange?.(url);
    return res;
  }
  if (!offline) return request<T>(url, init);
  if (Date.now() < awayUntil) {
    const known = await offline(url);
    if (known !== undefined) {
      offlineAnswers += 1;
      return known as T;
    }
  }
  const late = new AbortController();
  const timer = setTimeout(() => late.abort(), ANSWER_MS);
  // AbortSignal.any() is missing in Safari before 17.4.
  const stop = () => late.abort();
  if (init?.signal?.aborted) stop();
  init?.signal?.addEventListener('abort', stop);
  try {
    const res = await request<T>(url, { ...init, signal: late.signal }, () => clearTimeout(timer));
    awayUntil = 0;
    return res;
  } catch (err) {
    if (init?.signal?.aborted || !(late.signal.aborted || isUnreachable(err))) throw err;
    const known = await offline?.(url);
    if (known === undefined) throw late.signal.aborted ? new ApiError(0, 'network_error') : err;
    awayUntil = Date.now() + AWAY_MS;
    offlineAnswers += 1;
    return known as T;
  } finally {
    clearTimeout(timer);
    init?.signal?.removeEventListener('abort', stop);
  }
}

async function send(url: string, init?: RequestInit, onAnswer?: () => void): Promise<Response> {
  const seq = sessionSeq;
  let res: Response;
  try {
    res = await fetch(url, {
      credentials: 'same-origin',
      ...init,
    });
  } catch (err) {
    if (init?.signal?.aborted) throw err;
    throw new ApiError(0, 'network_error');
  }
  onAnswer?.();
  if (!res.ok) {
    const body = (await res.json().catch(() => null)) as ErrorBody | null;
    throw responseError(res.status, body, seq);
  }
  return res;
}

async function request<T>(url: string, init?: RequestInit, onAnswer?: () => void): Promise<T> {
  const res = await send(url, init, onAnswer);
  if (res.status === 204) return undefined as T;
  try {
    return (await res.json()) as T;
  } catch (err) {
    if (init?.signal?.aborted) throw err;
    throw new ApiError(res.status, 'bad_response');
  }
}

let uploads = 0;

export function isUploading(): boolean {
  return uploads > 0;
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
    }).then(startSession),
  login: (username: string, password: string) =>
    apiJson<{ user: UserInfo }>('/api/v1/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password, mode: 'cookie' }),
    }).then(startSession),
  logout: () => {
    sessionActive = false;
    return apiJson<void>('/api/v1/auth/logout', { method: 'POST' });
  },
  me: () => apiJson<{ user: UserInfo }>('/api/v1/auth/me').then(startSession),
  changePassword: (current_password: string, new_password: string, revoke_other_sessions = true) =>
    apiJson<{ revoked_api_keys: number }>('/api/v1/auth/change-password', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ current_password, new_password, revoke_other_sessions }),
    }),
  register: (invite_code: string, username: string, password: string) =>
    apiJson<{ user: UserInfo }>('/api/v1/auth/register', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ invite_code, username, password, mode: 'cookie' }),
    }).then(startSession),
  listApiKeys: () => apiJson<{ api_keys: ApiKeyInfo[] }>('/api/v1/auth/api-keys'),
  createApiKey: (label: string, scope: ApiKeyScope = 'full') =>
    apiJson<{ id: string; label: string; token: string }>('/api/v1/auth/api-keys', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ label, scope }),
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
  tracks: (params?: TrackListParams, signal?: AbortSignal) => {
    const qs = new URLSearchParams();
    if (params?.q) qs.set('q', params.q);
    if (params?.library_id) qs.set('library_id', params.library_id);
    if (params?.artist) qs.set('artist', params.artist);
    if (params?.album) qs.set('album', params.album);
    if (params?.album_artist) qs.set('album_artist', params.album_artist);
    if (params?.no_album) qs.set('no_album', 'true');
    if (params?.folder) qs.set('folder', params.folder);
    if (params?.favorites) qs.set('favorites', 'true');
    if (params?.limit) qs.set('limit', String(params.limit));
    if (params?.offset) qs.set('offset', String(params.offset));
    const suffix = qs.toString() ? `?${qs.toString()}` : '';
    return apiJson<{ tracks: Track[]; count: number }>(`/api/v1/tracks${suffix}`, { signal });
  },
  /** Loads every page. `onPage` gets all tracks loaded so far after each page. */
  allTracks: async (
    params?: Omit<TrackListParams, 'limit' | 'offset'>,
    onPage?: (loaded: Track[]) => void,
    signal?: AbortSignal,
  ): Promise<Track[]> => {
    const loaded = new Map<string, Track>();
    for (let offset = 0; ; offset += TRACK_PAGE_SIZE) {
      const { tracks } = await api.tracks({ ...params, limit: TRACK_PAGE_SIZE, offset }, signal);
      const known = loaded.size;
      for (const track of tracks) loaded.set(track.id, track);
      onPage?.([...loaded.values()]);
      if (tracks.length < TRACK_PAGE_SIZE || loaded.size === known) {
        return [...loaded.values()];
      }
    }
  },
  track: (trackId: string) =>
    apiJson<Track>(`/api/v1/tracks/${encodeURIComponent(trackId)}`),
  artists: () => apiJson<{ artists: ArtistSummary[] }>('/api/v1/artists'),
  albums: () => apiJson<{ albums: AlbumSummary[] }>('/api/v1/albums'),
  folders: (path = '') => {
    const qs = path ? `?path=${encodeURIComponent(path)}` : '';
    return apiJson<FolderListing>(`/api/v1/folders${qs}`);
  },
  /** A file of the server as it is. */
  download: (url: string, signal: AbortSignal) => send(url, { signal }),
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
    apiJson<{ added: number; skipped?: string[] }>(`/api/v1/playlists/${encodeURIComponent(id)}/tracks`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track_ids }),
    }),
  replacePlaylistTracks: (id: string, track_ids: string[]) =>
    apiJson<{ skipped?: string[] } | undefined>(`/api/v1/playlists/${encodeURIComponent(id)}/tracks`, {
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
    apiJson<{
      playlist_id: string;
      name: string;
      matched: number;
      unmatched: number;
      unmatched_entries?: string[];
    }>('/api/v1/playlists/import-m3u8', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, content }),
    }),

  importLibrary: (data: LibraryImport) =>
    apiJson<ImportReport>('/api/v1/import', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(data),
    }),
  /** Those of one playlist in its order, or all of them, the most played first. */
  wantedSongs: (playlist?: string) =>
    apiJson<{ songs?: WantedSong[] }>(
      `/api/v1/wanted-songs${playlist ? `?playlist=${encodeURIComponent(playlist)}` : ''}`,
    ).then(({ songs }) => songs ?? []),
  takeForWanted: (id: string, track_id: string) =>
    apiJson<void>(`/api/v1/wanted-songs/${encodeURIComponent(id)}/track`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ track_id }),
    }),
  removeWanted: (id: string) =>
    apiJson<void>(`/api/v1/wanted-songs/${encodeURIComponent(id)}`, { method: 'DELETE' }),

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
  stats: (range: StatsRange = 'month') =>
    apiJson<StatsResponse>(
      `/api/v1/stats?range=${range}&tz_offset_minutes=${-new Date().getTimezoneOffset()}`,
    ),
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
  coverUrl: (trackId: string, size = 256, coverHash?: string | null) =>
    `/api/v1/tracks/${encodeURIComponent(trackId)}/cover?size=${size}` +
    (coverHash ? `&v=${encodeURIComponent(coverHash)}` : ''),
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
  upload: (libraryId: string, file: File, subfolder: string, onProgress: (fraction: number) => void) => {
    const fd = new FormData();
    if (subfolder.trim()) fd.append('subfolder', subfolder.trim());
    fd.append('file', file, file.name);
    const seq = sessionSeq;
    uploads += 1;
    // fetch() does not report upload progress.
    return new Promise<UploadResponse>((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', `/api/v1/libraries/${encodeURIComponent(libraryId)}/upload`);
      xhr.upload.onprogress = (e) => {
        if (e.lengthComputable) onProgress(e.loaded / e.total);
      };
      xhr.onload = () => {
        let body: unknown = null;
        try {
          body = JSON.parse(xhr.responseText);
        } catch {
          // ignore parse errors
        }
        if (xhr.status < 200 || xhr.status >= 300) {
          reject(responseError(xhr.status, body as ErrorBody | null, seq));
        } else if (body === null) {
          reject(new ApiError(xhr.status, 'bad_response'));
        } else {
          resolve(body as UploadResponse);
        }
      };
      xhr.onerror = () => reject(new ApiError(0, 'network_error'));
      xhr.send(fd);
    }).finally(() => {
      uploads -= 1;
    });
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
    apiJson<{ items?: ImporterItem[] }>(
      `/api/v1/importers/${encodeURIComponent(id)}/search?q=${encodeURIComponent(q)}`,
    ),
  importerCoverUrl: (id: string, itemId: string) =>
    `/api/v1/importers/${encodeURIComponent(id)}/cover?id=${encodeURIComponent(itemId)}`,
  importerTrigger: (id: string, body: { id?: string; url?: string; library_id: string }) =>
    apiJson<{ job_id?: string }>(`/api/v1/importers/${encodeURIComponent(id)}/import`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }),
  importerCapabilities: (id: string) =>
    apiJson<{ supports_library?: boolean }>(`/api/v1/importers/${encodeURIComponent(id)}/capabilities`),
  /** Lets the importer read what its service gives its users, like `importLibrary`. */
  importExport: (id: string, file: File) =>
    apiJson<ImportReport>(`/api/v1/importers/${encodeURIComponent(id)}/library`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: file,
    }),
  importerJobs: (id: string) =>
    apiJson<{ jobs?: ImporterJob[] }>(
      `/api/v1/importers/${encodeURIComponent(id)}/jobs`,
    ),
};
