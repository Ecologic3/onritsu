import { expect, it } from 'vitest';
import { formatRoute, parseRoute, type Route } from './route';

it('round-trips every kind of view', () => {
  const routes: Route[] = [
    { tab: 'home' },
    { tab: 'songs' },
    { tab: 'songs', query: 'a+b & c/d?#é' },
    { tab: 'artists' },
    { tab: 'artists', artist: 'AC/DC? 50% #1' },
    { tab: 'albums', album: { artist: 'Aoi', name: 'Sun/rise' } },
    { tab: 'albums', album: { artist: 'Aoi', name: null } },
    { tab: 'folders', folder: 'Rock & Pop/100%/Live' },
    { tab: 'playlists' },
    { tab: 'playlists', playlist: 'most-played' },
    { tab: 'settings' },
  ];
  for (const route of routes) expect(parseRoute(formatRoute(route))).toEqual(route);
});

it('falls back to songs', () => {
  for (const hash of ['', '#', '#/', '#/nope', '#/songs?q=']) {
    expect(parseRoute(hash)).toEqual({ tab: 'songs' });
  }
  expect(parseRoute('#/artists/%E0%A4%A')).toEqual({ tab: 'artists', artist: '%E0%A4%A' });
});
