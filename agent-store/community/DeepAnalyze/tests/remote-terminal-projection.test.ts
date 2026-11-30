import { beforeEach, expect, it, vi } from 'vitest';
import { projectRemoteTerminal } from '../src/services/agent/engine/remote-terminal-projection.js';
import { taskEventBuffer } from '../src/services/agent/task-event-buffer.js';

beforeEach(() => taskEventBuffer.destroy());
function database(live = true, fail = false) {
 const query = vi.fn(async (sql: string, params?: unknown[]) => {
  if (sql === 'COMMIT' && fail) { throw new Error('commit failed'); }
  if (sql.includes('SELECT a.*')) { return { rows: [{ id: 'task', session_id: 'session', status: 'cancelled', output: null, error: 'stopped' }] }; }
  if (sql.includes('SELECT id FROM sessions')) { return { rows: live ? [{ id: 'session' }] : [] }; }
  return { rows: [] };
 });
 return { query, pool: { connect: async () => ({ query, release: vi.fn() }) } as any };
}
const stale = { id: 'task', status: 'completed', output: 'stale' };
it('replays canonical cancellation once after commit without inventing output', async () => {
 const { pool, query } = database();
 await projectRemoteTerminal(pool, stale, 'tenant');
 await projectRemoteTerminal(pool, stale, 'tenant');
 expect(taskEventBuffer.getEvents('task').map(e => e.data)).toEqual([{ taskId: 'task', status: 'cancelled', recovered: true, error: 'stopped' }]);
 expect(taskEventBuffer.isCompleted('task')).toBe(true);
 expect(query.mock.calls.find(([sql]) => sql.includes('SELECT a.*'))?.[1]).toEqual(['task', 'tenant']);
 const update = query.mock.calls.find(([sql]) => sql.includes('UPDATE messages'))!;
 expect(update[0]).toContain("role='assistant' AND metadata->>'taskId'=$2");
 expect(update[0]).toContain("THEN item || '{\"status\":\"unavailable\"}'");
 expect(update[0]).toContain("ELSE item END");
 expect(update[1]).toEqual(['session', 'task', null, 'cancelled', 'stopped']);
});
it('does not recreate deleted sessions or emit replay', async () => {
 const { pool, query } = database(false);
 await projectRemoteTerminal(pool, stale, 'tenant');
 expect(query.mock.calls.some(([sql]) => sql.includes('UPDATE messages'))).toBe(false);
 expect(taskEventBuffer.getEvents('task')).toEqual([]);
});
it('does not publish when the transaction fails', async () => {
 const { pool, query } = database(true, true);
 await expect(projectRemoteTerminal(pool, stale, 'tenant')).rejects.toThrow('commit failed');
 expect(query).toHaveBeenCalledWith('ROLLBACK');
 expect(taskEventBuffer.getEvents('task')).toEqual([]);
});
