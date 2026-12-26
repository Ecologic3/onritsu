import { beforeEach, expect, it, vi } from 'vitest';
import { ApiError, api } from './api';
import { finishSignOut, signOut } from './signOut';

const logout = vi.spyOn(api, 'logout');

beforeEach(() => {
  const stored = new Map<string, string>();
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => stored.get(key) ?? null,
    setItem: (key: string, value: string) => void stored.set(key, value),
    removeItem: (key: string) => void stored.delete(key),
  });
  logout.mockReset().mockResolvedValue(undefined as never);
});

it('signs out once while the server is there', async () => {
  await signOut();
  await finishSignOut();
  expect(logout).toHaveBeenCalledTimes(1);
});

it('ends the session later when the server is out of reach', async () => {
  logout.mockRejectedValue(new ApiError(0, 'network_error'));
  await signOut();
  await expect(finishSignOut()).rejects.toThrow();
  logout.mockResolvedValue(undefined as never);
  await finishSignOut();
  await finishSignOut();
  expect(logout).toHaveBeenCalledTimes(3);
});

it('takes a session that is over for a sign-out, and reports other errors', async () => {
  logout.mockRejectedValue(new ApiError(401, 'unauthorized'));
  await signOut();
  logout.mockRejectedValue(new ApiError(500, 'internal'));
  await expect(signOut()).rejects.toThrow();
  await finishSignOut();
  expect(logout).toHaveBeenCalledTimes(2);
});
