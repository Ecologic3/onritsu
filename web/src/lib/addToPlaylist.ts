import { api, type Track } from './api';

const CHUNK = 2000;

/** Appends the tracks and returns how many were not in the playlist yet. */
export async function addToPlaylist(playlistId: string, tracks: Track[]): Promise<number> {
  const ids = [...new Set(tracks.map((t) => t.id))];
  let added = 0;
  for (let i = 0; i < ids.length; i += CHUNK) {
    added += (await api.appendPlaylistTracks(playlistId, ids.slice(i, i + CHUNK))).added;
  }
  return added;
}
