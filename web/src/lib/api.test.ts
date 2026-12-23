import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, api, errorLabel, setUnauthorizedHandler, uploadFailures } from './api';

const user = { id: 'u1', username: 'adam', role: 'owner' };
const fetchMock = vi.fn<typeof fetch>();
const onUnauthorized = vi.fn();

function reply(status: number, body?: unknown) {
  return new Response(body === undefined ? null : JSON.stringify(body), { status });
}

async function signIn() {
  fetchMock.mockResolvedValueOnce(reply(200, { user }));
  await api.login('adam', 'secret');
}

function lastUrl() {
  return String(fetchMock.mock.lastCall![0]);
}

beforeEach(() => {
  fetchMock.mockReset();
  onUnauthorized.mockReset();
  vi.stubGlobal('fetch', fetchMock);
  setUnauthorizedHandler(onUnauthorized);
});

afterEach(async () => {
  fetchMock.mockResolvedValueOnce(reply(204));
  await api.logout();
  setUnauthorizedHandler(null);
  vi.unstubAllGlobals();
});

describe('lost session', () => {
  it('fires once for many 401 answers', async () => {
    await signIn();
    fetchMock.mockImplementation(async () => reply(401, { error: 'unauthorized' }));
    await Promise.allSettled([api.playlists(), api.libraries(), api.stats()]);
    await expect(api.playlists()).rejects.toMatchObject({ status: 401 });
    expect(onUnauthorized).toHaveBeenCalledTimes(1);
  });

  it('fires again after a new sign-in', async () => {
    for (let i = 0; i < 2; i += 1) {
      await signIn();
      fetchMock.mockResolvedValueOnce(reply(401, { error: 'unauthorized' }));
      await expect(api.playlists()).rejects.toBeInstanceOf(ApiError);
    }
    expect(onUnauthorized).toHaveBeenCalledTimes(2);
  });

  it('ignores 401 without a session, from login and after signing out', async () => {
    fetchMock.mockResolvedValueOnce(reply(401, { error: 'unauthorized' }));
    await expect(api.me()).rejects.toMatchObject({ status: 401 });

    await signIn();
    fetchMock.mockResolvedValueOnce(reply(401, { error: 'invalid_credentials' }));
    await expect(api.login('adam', 'wrong')).rejects.toThrow('Wrong username or password');

    fetchMock.mockResolvedValueOnce(reply(401));
    await expect(api.logout()).rejects.toMatchObject({ status: 401 });
    expect(onUnauthorized).not.toHaveBeenCalled();
  });

  it('ignores a late 401 that belongs to an earlier session', async () => {
    await signIn();
    let answer!: (res: Response) => void;
    fetchMock.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)));
    const late = api.playlists();
    fetchMock.mockResolvedValueOnce(reply(204));
    await api.logout();
    await signIn();
    answer(reply(401, { error: 'unauthorized' }));
    await expect(late).rejects.toMatchObject({ status: 401 });
    expect(onUnauthorized).not.toHaveBeenCalled();
  });

  it('keeps the session on a wrong current password and other 403 answers', async () => {
    await signIn();
    fetchMock.mockResolvedValueOnce(reply(403, { error: 'invalid_current_password' }));
    await expect(api.changePassword('wrong', 'newpassword')).rejects.toThrow(
      'Current password is wrong',
    );
    fetchMock.mockResolvedValueOnce(reply(403, { error: 'insufficient_scope' }));
    await expect(api.playlists()).rejects.toThrow('Not allowed for this API key');
    expect(onUnauthorized).not.toHaveBeenCalled();
  });
});

describe('errors', () => {
  it('has readable text for known and unknown codes', () => {
    expect(errorLabel('library_unavailable')).toBe('Library folder is unavailable');
    expect(errorLabel('payload_too_large')).toBe('File is too large');
    expect(errorLabel('unreadable_audio')).toBe('Unreadable audio');
    expect(errorLabel('playlist name required')).toBe('Playlist name required');
  });

  it('shows the remaining lockout time', async () => {
    fetchMock.mockResolvedValueOnce(
      reply(429, { error: 'too_many_attempts', retry_after_secs: 872 }),
    );
    await expect(api.login('adam', 'x')).rejects.toMatchObject({
      message: 'Too many attempts. Try again in 14:32',
      retryAfterSecs: 872,
    });
  });

  it('covers answers without a JSON body and a dead server', async () => {
    fetchMock.mockResolvedValueOnce(new Response('<html>', { status: 413 }));
    await expect(api.playlists()).rejects.toThrow('File is too large');
    fetchMock.mockResolvedValueOnce(new Response('<html>', { status: 502 }));
    await expect(api.playlists()).rejects.toThrow('HTTP 502');
    fetchMock.mockResolvedValueOnce(new Response('<html>', { status: 200 }));
    await expect(api.playlists()).rejects.toThrow('Unexpected server response');
    fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    await expect(api.playlists()).rejects.toMatchObject({
      status: 0,
      message: 'Server unreachable',
    });
  });

  it('reads failed uploads with and without details', () => {
    const details = [{ name: 'a.mp3', error: 'unreadable_audio' }];
    expect(uploadFailures({ failed: ['a.mp3'], failed_details: details })).toEqual(details);
    expect(uploadFailures({ failed: ['a.mp3'] })).toEqual([{ name: 'a.mp3', error: 'failed' }]);
    expect(uploadFailures({})).toEqual([]);
  });
});

describe('requests', () => {
  it('puts the cover hash in cover URLs', () => {
    expect(api.coverUrl('t1', 128, 'abc')).toBe('/api/v1/tracks/t1/cover?size=128&v=abc');
    expect(api.coverUrl('t1', 128, null)).toBe('/api/v1/tracks/t1/cover?size=128');
  });

  it('sends the UTC offset with stats', async () => {
    vi.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(-120);
    fetchMock.mockResolvedValueOnce(reply(200, {}));
    await api.stats('week');
    expect(lastUrl()).toBe('/api/v1/stats?range=week&tz_offset_minutes=120');
    vi.restoreAllMocks();
  });

  it('loads every page once', async () => {
    const all = Array.from({ length: 11_000 }, (_, i) => ({ id: `t${i}` }));
    fetchMock.mockImplementation(async (url) => {
      const qs = new URL(String(url), 'http://x').searchParams;
      const offset = Number(qs.get('offset') ?? 0);
      // One track shifts onto the next page, as after a scan between two requests.
      const from = Math.max(0, offset - 1);
      const tracks = all.slice(from, from + Number(qs.get('limit')));
      return reply(200, { tracks, count: tracks.length });
    });
    const sizes: number[] = [];
    const loaded = await api.allTracks({ q: 'x' }, (tracks) => sizes.push(tracks.length));
    expect(loaded).toHaveLength(all.length);
    expect(new Set(loaded.map((t) => t.id)).size).toBe(all.length);
    expect(sizes).toEqual([5000, 9999, 11_000]);
    expect(lastUrl()).toBe('/api/v1/tracks?q=x&limit=5000&offset=10000');
  });
});
