import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { agentFailureDisposition } from '../src/server/routes/agent-failure-disposition.js';

describe('route failure reconciliation', () => {
  it.each(['completed', 'cancelled', 'failed'])('honors canonical %s despite stream failure', async status => {
    expect(await agentFailureDisposition(null, async () => ({ status, engineTaskId: 'remote' })))
      .toEqual({ kind: 'terminal', canonical: { status, engineTaskId: 'remote' } });
  });
  it('keeps bound nonterminal runs recovering', async () => {
    expect((await agentFailureDisposition(null, async () => ({ status: 'running', engineTaskId: 'remote' }))).kind).toBe('recovering');
  });
  it('treats unavailable database evidence as unknown', async () => {
    expect((await agentFailureDisposition(null, async () => { throw new Error('offline'); })).kind).toBe('recovering');
  });
  it('retains normal unbound failure', async () => {
    expect((await agentFailureDisposition(null, async () => undefined)).kind).toBe('failed');
  });
  it('waits for a late draft write before reading canonical state', async () => {
    let release!: () => void;
    let read = false;
    const pending = agentFailureDisposition(new Promise<void>(resolve => { release = resolve; }), async () => {
      read = true;
      return { status: 'cancelled' };
    });
    await Promise.resolve();
    expect(read).toBe(false);
    release();
    expect((await pending).kind).toBe('terminal');
    expect(read).toBe(true);
  });
  it('wires reconciliation, preserves persisted evidence and closes only the SSE segment', () => {
    const route = readFileSync(new URL('../src/server/routes/agents.ts', import.meta.url), 'utf8');
    const branch = route.slice(route.indexOf('const disposition = await agentFailureDisposition'), route.indexOf('taskEventBuffer.markCompleted(taskId);', route.indexOf('const disposition = await agentFailureDisposition')));
    expect(branch).toContain('agentFailureDisposition(draftWrites.tail, () => repos.agentTask.get(taskId))');
    expect(branch).toContain('await publishCanonicalTerminal(canonical)');
    expect(branch).toContain('...meta, draft: true, taskId');
    expect(branch).toContain("fullContent || existing.content || ''");
    expect(branch).toContain('status: "recovering"');
    expect(branch).not.toContain('finalizeIncompleteToolCalls');
    expect(route).toContain("if (event === 'done') { segmentEnded = true; }");
    expect(route).toContain('aborted || segmentEnded || taskEventBuffer.isCompleted(taskId)');
  });
});
