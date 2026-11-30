import { afterEach, expect, it, vi } from 'vitest';
import { readFileSync } from 'node:fs';
import { createAgentDraftWrites } from '../src/server/routes/agent-draft-writes.js';

function deferred() {
  let resolve!: () => void;
  let reject!: (error: Error) => void;
  const promise = new Promise<void>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}
afterEach(() => { vi.useRealTimers(); });

it('captures route content and flat pushed-content records before enqueue', () => {
  const route = readFileSync(new URL('../src/server/routes/agents.ts', import.meta.url), 'utf8');
  const flush = route.slice(route.indexOf('const flushDraftUpdate ='), route.indexOf('const scheduleDraftUpdate ='));
  expect(flush).toContain('const contentSnapshot = clean || fullContent || "";');
  expect(flush).toContain('meta.pushedContents = pushedContents.map((item) => ({ ...item }))');
  expect(flush).toContain('draftWrites.enqueue(() => repos.message.updateContent(draftMsg.id, contentSnapshot, meta))');
});

it.each(['final', 'catch'])('%s terminal save waits for every queued draft', async (terminal) => {
  const queue = createAgentDraftWrites(vi.fn());
  const a = deferred();
  const b = deferred();
  const started: string[] = [];
  let stored = '';
  queue.enqueue(async () => { started.push('A'); await a.promise; stored = 'A'; });
  await Promise.resolve();
  queue.enqueue(async () => { started.push('B'); await b.promise; stored = 'B'; });
  b.resolve(); // B's underlying work is faster than A.
  const terminalSave = (async () => { await queue.tail; stored = terminal; })();
  await Promise.resolve();
  expect(started).toEqual(['A']);
  expect(stored).toBe('');
  a.resolve();
  await terminalSave;
  expect(started).toEqual(['A', 'B']);
  expect(stored).toBe(terminal);
  await queue.tail;
  expect(stored).toBe(terminal);
});

it('continues writing after a failed draft', async () => {
  const onError = vi.fn();
  const queue = createAgentDraftWrites(onError);
  const a = deferred();
  const writeB = vi.fn(async () => {});
  queue.enqueue(() => a.promise);
  queue.enqueue(writeB);
  const error = new Error('write failed');
  a.reject(error);
  await queue.tail;
  expect(onError).toHaveBeenCalledWith(error);
  expect(writeB).toHaveBeenCalledOnce();
});

it('debounces and cancels pending timer on terminal close while draining writes', async () => {
  vi.useFakeTimers();
  const queue = createAgentDraftWrites(vi.fn());
  const pending = deferred();
  queue.enqueue(() => pending.promise);
  const flush = vi.fn();
  queue.schedule(flush, 5000);
  queue.schedule(flush, 5000);
  await vi.advanceTimersByTimeAsync(5000);
  expect(flush).toHaveBeenCalledOnce();
  queue.schedule(flush, 5000);
  queue.cancelTimer();
  pending.resolve();
  await queue.tail;
  await vi.advanceTimersByTimeAsync(10000);
  expect(flush).toHaveBeenCalledOnce();
});
