import { expect, it } from 'vitest';
import { formatRoute, pageOf, parseRoute, type Route } from './route';

it('round-trips every kind of page', () => {
  const routes: Route[] = [
    { tab: 'songs' },
    { tab: 'songs', query: 'a+b & c/d?#é' },
    { tab: 'queue' },
    { tab: 'artists' },
    { tab: 'artists', artist: 'AC/DC? 50% #1' },
    { tab: 'artists', artist: 'Aoi', query: 'sun' },
    { tab: 'albums', album: { artist: 'Aoi', name: 'Sun/rise' } },
    { tab: 'albums', album: { artist: 'Aoi', name: null } },
    { tab: 'folders', folder: 'Rock & Pop/100%/Live' },
    { tab: 'playlists', playlist: 'most-played' },
    { tab: 'add' },
    { tab: 'add', missing: true },
    { tab: 'add', missing: true, query: 'sun' },
    { tab: 'settings' },
    { tab: 'settings', settings: 'libraries' },
  ];
  for (const route of routes) expect(parseRoute(formatRoute(route))).toEqual(route);
});

it('falls back to songs', () => {
  for (const hash of ['', '#', '#/', '#/nope', '#/playlists', '#/songs?q=']) {
    expect(parseRoute(hash)).toEqual({ tab: 'songs' });
  }
  expect(parseRoute('#/settings/nope')).toEqual({ tab: 'settings' });
  expect(parseRoute('#/artists/%E0%A4%A')).toEqual({ tab: 'artists', artist: '%E0%A4%A' });
});

it('names a page without its filter', () => {
  expect(pageOf({ tab: 'artists', artist: 'Aoi', query: 'sun' })).toBe('#/artists/Aoi');
});
