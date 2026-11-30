import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { sessionRoutes } from '../sessions.js';
import { DEEPANALYZE_CONFIG } from '../../../core/config.js';

const fixture = vi.hoisted(() => ({
  sessionGet: vi.fn(),
  messageList: vi.fn(),
  repairReplayMetadata: vi.fn(),
}));

vi.mock('../../../store/repos/index.js', () => ({
  getRepos: async () => ({
    forTenant: () => ({ session: { get: fixture.sessionGet } }),
    message: {
      list: fixture.messageList,
      repairReplayMetadata: fixture.repairReplayMetadata,
    },
  }),
}));

function legacyReplayMetadata() {
  return {
    taskId: 'task-1',
    toolCalls: [{
      id: 'write-call', toolName: 'write_file', status: 'running', input: { path: 'report.md' },
    }],
    events: [{
      id: 'stale-streaming', type: 'tool_call', status: 'streaming',
      meta: { toolCallId: 'write-call', toolName: 'write_file' },
    }],
    remoteReplayFrames: [
      { id: 'java:engine-task-10', event: 'tool_result', timestamp: 10, data: { toolCallId: 'write-call', toolName: 'write_file', result: 'report saved' } },
      { id: 'java:engine-task-20', event: 'done', timestamp: 20, data: { status: 'completed', output: 'final report', toolCalls: [] } },
      { id: 'java:engine-task-1', event: 'tool_call', timestamp: 1, data: { toolCallId: 'write-call', toolName: 'write_file', input: { path: 'report.md' } } },
      { id: 'java:engine-task-2', event: 'ask_user', timestamp: 2, data: { toolCallId: 'write-call', toolName: 'write_file', question: 'Allow write?' } },
    ],
  };
}

describe('session message replay repair', () => {
  let testRoot: string;
  let sequence = 0;
  let sessionId: string;
  let message: Record<string, unknown>;

  beforeEach(() => {
    vi.clearAllMocks();
    testRoot = mkdtempSync(join(tmpdir(), 'da-session-replay-repair-'));
    vi.spyOn(DEEPANALYZE_CONFIG, 'dataDir', 'get').mockReturnValue(testRoot);
    sessionId = `replay-repair-${Date.now()}-${sequence++}`;
    message = {
      id: 'assistant-1', sessionId, role: 'assistant', content: 'final report',
      createdAt: '2026-11-16T00:00:01.000Z', metadata: JSON.stringify(legacyReplayMetadata()),
    };
    fixture.sessionGet.mockResolvedValue({ id: sessionId, updatedAt: '2026-11-16T00:00:02.000Z' });
    fixture.messageList.mockResolvedValue([message]);
    fixture.repairReplayMetadata.mockResolvedValue(undefined);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    rmSync(testRoot, { recursive: true, force: true });
  });

  it('repairs and persists a legacy replay before enriching the response', async () => {
    const response = await sessionRoutes.request(`/${sessionId}/messages`);

    expect(response.status).toBe(200);
    const [result] = await response.json();
    const metadata = JSON.parse(result.metadata);
    expect(result.content).toBe('final report');
    expect(result.toolCalls).toEqual([
      expect.objectContaining({ id: 'write-call', status: 'completed', output: 'report saved' }),
    ]);
    expect(metadata.remoteReplayOrderVersion).toBe(1);
    expect(metadata.remoteReplayFrames.map((frame: { id: string }) => frame.id)).toEqual([
      'java:engine-task-1', 'java:engine-task-2', 'java:engine-task-10', 'java:engine-task-20',
    ]);
    expect(metadata.events.filter((event: { status?: string }) => event.status === 'streaming')).toEqual([]);
    expect(fixture.repairReplayMetadata).toHaveBeenCalledWith(
      'assistant-1', expect.objectContaining({ remoteReplayOrderVersion: 1 }), 1,
    );
  });

  it('does not repair metadata already marked with the current order version', async () => {
    fixture.messageList.mockResolvedValue([{
      ...message,
      metadata: JSON.stringify({ ...legacyReplayMetadata(), remoteReplayOrderVersion: 1 }),
    }]);

    const response = await sessionRoutes.request(`/${sessionId}/messages`);

    expect(response.status).toBe(200);
    expect(fixture.repairReplayMetadata).not.toHaveBeenCalled();
  });

  it('returns the repaired timeline even when persistence fails', async () => {
    fixture.repairReplayMetadata.mockRejectedValue(new Error('database unavailable'));

    const response = await sessionRoutes.request(`/${sessionId}/messages`);

    expect(response.status).toBe(200);
    const [result] = await response.json();
    expect(result.toolCalls).toEqual([
      expect.objectContaining({ id: 'write-call', status: 'completed' }),
    ]);
    expect(JSON.parse(result.metadata).remoteReplayFrames.at(-1)).toEqual(
      expect.objectContaining({ id: 'java:engine-task-20', event: 'done' }),
    );
  });
});
