import { expect, it } from 'vitest';
import { readSpotify } from './spotify';
import expected from './spotify.sample.json';
import sample from './spotify.sample.zip?inline';

const json = (name: string, content: unknown) => new File([JSON.stringify(content)], name);

/** The Android app reads the same file in SpotifyDataTest.kt. */
async function sampleZip(): Promise<File> {
  return new File([await (await fetch(sample)).blob()], 'my_spotify_data.zip');
}

it('reads playlists, liked songs and plays like the Android app', async () => {
  const data = await readSpotify([await sampleZip()]);
  expect(data).toEqual(expected);
  // Nothing else of the person leaves the browser.
  expect(JSON.stringify(data)).not.toMatch(/192\.0\.2\.1|example\.com|XX/);
});

it('reads files that the browser has unzipped', async () => {
  const play = { endTime: '2024-05-02 10:15', artistName: 'Vela', trackName: 'Glass', msPlayed: 40_000 };
  const files = [
    json('StreamingHistory0.json', [play, { ...play, endTime: 'never' }, { ...play, trackName: '' }]),
    json('Userdata.json', { tracks: [{ track: 'Not', artist: 'Read' }] }),
    new File([`\uFEFF${JSON.stringify({ tracks: [{ artist: 'Vela', track: 'Glass' }] })}`], 'YourLibrary.json'),
  ];
  expect(await readSpotify(files)).toEqual({
    songs: [['Glass', 'Vela', null]],
    playlists: [],
    favorites: [0],
    plays: [[0, Date.UTC(2024, 4, 2, 10, 15) / 1000, 40_000, 0]],
  });
});

it('says when there is nothing to import', async () => {
  await expect(readSpotify([json('Userdata.json', {})])).rejects.toThrow('No Spotify data');
  await expect(readSpotify([json('Playlist1.json', { playlists: 5, tracks: [null, 1] })])).rejects.toThrow('No Spotify data');
  await expect(readSpotify([new File(['nope'], 'photo.zip')])).rejects.toThrow('Unsupported format');
  await expect(readSpotify([new File(['{'], 'Playlist1.json')])).rejects.toThrow('Unsupported format');
});
