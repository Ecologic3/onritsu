import { ApiError, api, isUnreachable } from './api';
import { readKey, writeKey } from './storage';

const KEY = 'onritsu.signed-out';

/**
 * Signs out, also without the server. Scripts cannot remove the cookie, so then a mark stays, and
 * the session ends before anything else happens with the server.
 */
export async function signOut() {
  try {
    await api.logout();
  } catch (err) {
    if (isUnreachable(err)) {
      writeKey(KEY, '1');
      // Without the mark the next visit would be signed in again.
      if (readKey(KEY)) return;
    }
    if (!(err instanceof ApiError && err.status === 401)) throw err;
  }
  writeKey(KEY, null);
}

/** Ends the session of an earlier sign-out. Fails while the server cannot be reached. */
export async function finishSignOut() {
  if (!readKey(KEY)) return;
  try {
    await api.logout();
  } catch (err) {
    if (!(err instanceof ApiError && err.status === 401)) throw err;
  }
  writeKey(KEY, null);
}
