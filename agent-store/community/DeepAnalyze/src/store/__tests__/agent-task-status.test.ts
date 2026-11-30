import { describe, it, expect, vi } from 'vitest';
import { PgAgentTaskRepo } from '../repos/agent-task.js';

describe('agent task terminal compare-and-set', () => {
  it('rebinds a resumed remote task only from the expected previous identity', async () => {
    const query = vi.fn().mockResolvedValue({ rowCount: 1 });
    await new PgAgentTaskRepo({ query } as any).rebindEngineTaskId('task', 'java-old', 'java-new');
    expect(query.mock.calls[0][0]).toContain('engine_task_id = $2 OR engine_task_id = $3');
    expect(query.mock.calls[0][1]).toEqual(['task', 'java-old', 'java-new']);
  });

  it('rejects a conflicting remote identity instead of overwriting it', async () => {
    const query = vi.fn().mockResolvedValue({ rowCount: 0 });
    await expect(new PgAgentTaskRepo({ query } as any)
      .rebindEngineTaskId('task', 'java-old', 'java-new'))
      .rejects.toThrow('Task missing or remote task identity changed');
  });

  it.each(['completed', 'failed', 'cancelled'])('makes %s first-wins including repeated terminal output', async status => {
    const query = vi.fn().mockResolvedValue({ rowCount: 0 });
    await new PgAgentTaskRepo({ query } as any).updateStatus('task', status, 'late output', 'late error');
    const sql = query.mock.calls[0][0];
    expect(sql).toContain("AND status NOT IN ('completed', 'failed', 'cancelled')");
    expect(sql).not.toContain('OR status =');
  });
  it('permits awaiting_answer to resume while fencing terminal states', async () => {
    const query = vi.fn().mockResolvedValue({ rowCount: 1 });
    await new PgAgentTaskRepo({ query } as any).updateStatus('task', 'running');
    expect(query.mock.calls[0][0]).toContain("AND status NOT IN ('completed', 'failed', 'cancelled')");
    expect(query.mock.calls[0][1]).toEqual(['running', 'task']);
  });
});
