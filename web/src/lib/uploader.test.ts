import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { api, ApiError, type UploadResponse } from './api';
import { library } from './library.svelte';
import { ui } from './ui.svelte';
import { uploader } from './uploader.svelte';

interface Sent {
  name: string;
  progress: (fraction: number) => void;
  answer: (res: Partial<UploadResponse>) => void;
  refuse: (err: ApiError) => void;
}

let sent: Sent[];
let said: string[];

const file = (name: string, size = 100) => ({ name, size }) as File;
const states = () => uploader.rows.map((row) => row.state);
const flush = () => new Promise((resolve) => setTimeout(resolve));

beforeEach(() => {
  sent = [];
  said = [];
  vi.spyOn(ui, 'say').mockImplementation((text) => void said.push(text));
  vi.spyOn(ui, 'fail').mockImplementation((_, what) => void said.push(`Error: ${what}`));
  vi.spyOn(library, 'loadLibraries').mockResolvedValue();
  vi.spyOn(api, 'upload').mockImplementation(
    (_library, { name }, _subfolder, progress) =>
      new Promise((resolve, refuse) => {
        const answer = (res: Partial<UploadResponse>) => resolve({ uploaded: [], scan: null, ...res });
        sent.push({ name, progress, answer, refuse });
      }),
  );
  library.reset({ id: 'u1', username: 'me', role: 'owner' });
});

afterEach(() => {
  uploader.reset();
  library.reset(null);
  vi.restoreAllMocks();
});

it('sends every file on its own, two at a time', async () => {
  const done = uploader.send('l', ['a', 'b', 'c', 'd'].map((name) => file(name)), '');
  expect(states()).toEqual(['Uploading', 'Uploading', 'Waiting', 'Waiting']);
  sent[0].progress(0.5);
  expect([uploader.percent, states()[0]]).toEqual([12, 'Uploading']);
  sent[0].progress(1);
  expect([uploader.percent, states()[0]]).toEqual([25, 'Processing']);
  sent[0].answer({ uploaded: ['a'] });
  await flush();
  expect(states()).toEqual(['Added', 'Uploading', 'Uploading', 'Waiting']);

  // What fails is only that file.
  sent[1].refuse(new ApiError(0, 'network_error'));
  sent[2].answer({ duplicates: ['x/c'] });
  await flush();
  sent[3].refuse(
    new ApiError(422, 'no_valid_audio', { failed_details: [{ name: 'd', error: 'unreadable_audio' }] }),
  );
  await done;
  expect(states()).toEqual(['Added', 'Server unreachable', 'Already in library', 'Not readable as audio']);
  expect(uploader.rows.map((row) => Boolean(row.failed))).toEqual([false, true, false, true]);
  expect(uploader.percent).toBeNull();
  expect(said).toEqual(['Error: 1 song added, 1 already in library, 2 failed']);
  expect(library.loadLibraries).toHaveBeenCalledTimes(1);
});

it('does not send a file that is too large', async () => {
  const done = uploader.send('l', [file('big', 256 * 1024 * 1024), file('small')], '');
  expect(states()).toEqual(['Too large', 'Uploading']);
  sent[0].progress(1);
  expect(uploader.percent).toBe(100);
  sent[0].answer({ uploaded: ['small'] });
  await done;
  expect(sent.map(({ name }) => name)).toEqual(['small']);
  expect(states()).toEqual(['Too large', 'Added']);
});

it('ends with the session', async () => {
  const done = uploader.send('l', ['a', 'b', 'c'].map((name) => file(name)), '');
  library.reset(null);
  uploader.reset();
  sent[0].refuse(new ApiError(401, 'unauthorized'));
  sent[1].refuse(new ApiError(401, 'unauthorized'));
  await done;
  expect(sent).toHaveLength(2);
  expect([uploader.rows, uploader.percent, said]).toEqual([[], null, []]);
});
