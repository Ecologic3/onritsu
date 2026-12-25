import { afterEach, expect, it, vi } from 'vitest';
import { PlayOutbox, type PlayEvent } from './playOutbox';

afterEach(() => vi.unstubAllGlobals());

const event = (id: string) => ({ id }) as PlayEvent;

it('keeps what does not fit into the storage', async () => {
  const store = new Map<string, string>();
  let isFull = false;
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => store.get(key) ?? null,
    setItem: (key: string, value: string) => {
      if (isFull) throw new DOMException('full', 'QuotaExceededError');
      store.set(key, value);
    },
    removeItem: (key: string) => store.delete(key),
  });
  const sent: string[][] = [];
  vi.stubGlobal('fetch', async (_url: string, init: RequestInit) => {
    sent.push((JSON.parse(String(init.body)) as { plays: PlayEvent[] }).plays.map((play) => play.id));
    return new Response('{}');
  });
  const outbox = new PlayOutbox('u1');
  const ids = () => outbox.pending().map((play) => play.id);
  outbox.add(event('a'));
  isFull = true;
  outbox.add(event('b'));
  outbox.add(event('c'));
  expect(ids()).toEqual(['a', 'b', 'c']);

  isFull = false;
  outbox.add(event('d'));
  expect(new PlayOutbox('u1').pending()).toHaveLength(4);
  await outbox.send();
  expect([sent, ids(), store.size]).toEqual([[['a', 'b', 'c', 'd']], [], 0]);
});
