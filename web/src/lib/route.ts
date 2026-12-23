export const TABS = [
  'home',
  'songs',
  'artists',
  'albums',
  'folders',
  'playlists',
  'stats',
  'import',
  'libraries',
  'settings',
] as const;

export type Tab = (typeof TABS)[number];

export interface AlbumRef {
  artist: string;
  /** null for songs without an album. */
  name: string | null;
}

export interface Route {
  tab: Tab;
  query?: string;
  artist?: string;
  album?: AlbumRef;
  folder?: string;
}

function decode(part: string): string {
  try {
    return decodeURIComponent(part);
  } catch {
    return part;
  }
}

/** `#/songs?q=x`, `#/artists/Name`, `#/albums/Artist/Name`, `#/folders/a/b` */
export function formatRoute(route: Route): string {
  const parts: string[] = [route.tab];
  if (route.artist !== undefined) parts.push(route.artist);
  if (route.album) {
    parts.push(route.album.artist);
    if (route.album.name !== null) parts.push(route.album.name);
  }
  if (route.folder) parts.push(...route.folder.split('/').filter(Boolean));
  const query = route.query ? `?q=${encodeURIComponent(route.query)}` : '';
  return `#/${parts.map(encodeURIComponent).join('/')}${query}`;
}

export function parseRoute(hash: string): Route {
  const [path, search = ''] = hash.replace(/^#\/?/, '').split('?', 2);
  const [name, ...rest] = path.split('/').map(decode);
  const tab = TABS.find((t) => t === name) ?? 'songs';
  if (tab === 'songs') {
    const query = new URLSearchParams(search).get('q');
    return query ? { tab, query } : { tab };
  }
  if (tab === 'artists' && rest.length > 0) return { tab, artist: rest[0] };
  if (tab === 'albums' && rest.length > 0) {
    return { tab, album: { artist: rest[0], name: rest[1] ?? null } };
  }
  if (tab === 'folders' && rest.length > 0) return { tab, folder: rest.join('/') };
  return { tab };
}
