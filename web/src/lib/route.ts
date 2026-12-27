export const TABS = [
  'songs',
  'playlists',
  'queue',
  'artists',
  'albums',
  'folders',
  'stats',
  'add',
  'settings',
] as const;

export type Tab = (typeof TABS)[number];

export const SETTINGS_PAGES = ['libraries', 'status', 'users', 'invites', 'keys'] as const;

export type SettingsPage = (typeof SETTINGS_PAGES)[number];

export interface AlbumRef {
  artist: string;
  /** null for songs without an album. */
  name: string | null;
}

export interface Route {
  tab: Tab;
  /** Filter of the shown list. */
  query?: string;
  artist?: string;
  album?: AlbumRef;
  folder?: string;
  /** Id of a playlist or kind of a smart playlist. */
  playlist?: string;
  settings?: SettingsPage;
  /** The songs of an import that are not there yet. */
  missing?: true;
}

function decode(part: string): string {
  try {
    return decodeURIComponent(part);
  } catch {
    return part;
  }
}

/** The address without the filter. */
export function pageOf(route: Route): string {
  const parts: string[] = [route.tab];
  if (route.artist !== undefined) parts.push(route.artist);
  if (route.album) {
    parts.push(route.album.artist);
    if (route.album.name !== null) parts.push(route.album.name);
  }
  if (route.folder) parts.push(...route.folder.split('/').filter(Boolean));
  if (route.playlist) parts.push(route.playlist);
  if (route.settings) parts.push(route.settings);
  if (route.missing) parts.push('missing');
  return `#/${parts.map(encodeURIComponent).join('/')}`;
}

/** `#/songs?q=x`, `#/artists/Name`, `#/albums/Artist/Name`, `#/folders/a/b`, `#/playlists/id` */
export function formatRoute(route: Route): string {
  return pageOf(route) + (route.query ? `?q=${encodeURIComponent(route.query)}` : '');
}

function parsePage(path: string): Route {
  const [name, ...rest] = path.split('/').map(decode);
  const tab = TABS.find((t) => t === name) ?? 'songs';
  if (rest.length > 0) {
    if (tab === 'artists') return { tab, artist: rest[0] };
    if (tab === 'albums') return { tab, album: { artist: rest[0], name: rest[1] ?? null } };
    if (tab === 'folders') return { tab, folder: rest.join('/') };
    if (tab === 'playlists') return { tab, playlist: rest[0] };
    if (tab === 'add' && rest[0] === 'missing') return { tab, missing: true };
    const settings = SETTINGS_PAGES.find((p) => p === rest[0]);
    if (tab === 'settings' && settings) return { tab, settings };
  }
  return { tab: tab === 'playlists' ? 'songs' : tab };
}

export function parseRoute(hash: string): Route {
  const [path, search = ''] = hash.replace(/^#\/?/, '').split('?', 2);
  const route = parsePage(path);
  const query = new URLSearchParams(search).get('q');
  return query ? { ...route, query } : route;
}
