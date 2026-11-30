import type pg from 'pg';
import { taskEventBuffer } from '../task-event-buffer.js';
import type { RecoveryTask } from './remote-task-recovery-worker.js';
/** Finalize only the exact existing draft. Never recreate deleted conversations. */
export async function projectRemoteTerminal(pool: pg.Pool, task: RecoveryTask, tenant: string, transactionClient?: pg.PoolClient): Promise<void | (() => void)> {
 const client = transactionClient ?? await pool.connect();
 let replay: Record<string, unknown> | undefined;
 try {
  if (!transactionClient) { await client.query('BEGIN'); }
  await client.query("SELECT set_config('app.current_org', $1, true)", [tenant]);
  if (task.sessionId && !transactionClient) {
   await client.query("SELECT pg_advisory_xact_lock(hashtextextended('da.session:' || $1,0))", [task.sessionId]);
  }
  const canonical = await client.query(`SELECT a.* FROM agent_tasks a WHERE a.id=$1 AND a.tenant_id=$2
   AND a.status IN ('completed','failed','cancelled') FOR UPDATE`, [task.id,tenant]);
  const row = canonical.rows[0];
  if (!row) { throw new Error('Canonical terminal task unavailable'); }
  const live = await client.query(`SELECT id FROM sessions WHERE id=$1 AND tenant_id=$2
   AND NOT EXISTS(SELECT 1 FROM session_deletion_tombstones WHERE session_id=$1) FOR UPDATE`, [row.session_id,tenant]);
  if (live.rows.length) {
   const output = typeof row.output === 'string' ? row.output : row.output?.output;
   // Unknown tools stay unknown. Existing persisted cards/events are real evidence;
   // status reconciliation cannot manufacture their missing result bodies.
   await client.query(`UPDATE messages SET content=CASE WHEN $3::text IS NOT NULL AND $3<>'' THEN $3 ELSE content END,
    metadata=coalesce(metadata,'{}'::jsonb) || jsonb_build_object('draft',false,'taskId',$2::text,
      'taskStatus',$4::text,'recovery',jsonb_build_object('state','reconciled','toolResults','unavailable')) ||
      jsonb_build_object('error',$5::text) ||
      (SELECT coalesce(jsonb_object_agg(key,
        (SELECT coalesce(jsonb_agg(CASE WHEN item->>'status' IN ('pending','running','streaming','started','calling','executing')
          THEN item || '{"status":"unavailable"}'::jsonb ELSE item END), '[]'::jsonb)
         FROM jsonb_array_elements(value) item)), '{}'::jsonb)
       FROM jsonb_each(coalesce(metadata,'{}'::jsonb))
       WHERE key IN ('toolCalls','events') AND jsonb_typeof(value)='array')
    WHERE session_id=$1 AND role='assistant' AND metadata->>'taskId'=$2`,
    [row.session_id,row.id,typeof output === 'string' ? output : null,row.status,row.error]);
   await client.query('UPDATE sessions SET updated_at=now() WHERE id=$1 AND tenant_id=$2',[row.session_id,tenant]);
   replay = { taskId: row.id, status: row.status, recovered: true,
    ...(typeof output === 'string' ? { output } : {}), ...(row.error ? { error: row.error } : {}) };
  }
  if (!transactionClient) { await client.query('COMMIT'); }
  const publish = () => { if (replay) {
   if (!taskEventBuffer.getEvents(task.id).some(event => event.event === 'done' &&
    (event.data as { recovered?: boolean; status?: string })?.recovered === true &&
    (event.data as { status?: string }).status === replay.status)) {
    taskEventBuffer.push(task.id, 'done', replay);
   }
   taskEventBuffer.markCompleted(task.id);
  }
  };
  if (transactionClient) { return publish; }
  publish();
 } catch (error) { if (!transactionClient) { await client.query('ROLLBACK'); } throw error; }
 finally { if (!transactionClient) { client.release(); } }
}
