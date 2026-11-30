import type pg from 'pg';
import { rlsQuery } from './rls-query.js';
export interface RecoveryClaim { task_id: string; tenant_id: string; session_id: string | null; attempts: number; lease_owner: string }
/** Durable queue only: never submits, cancels, or infers a remote terminal state. */
export class RemoteTaskRecoveryRepo {
 constructor(private pool: pg.Pool) {}
 async bootstrap(): Promise<void> {
  await this.pool.query(`INSERT INTO remote_task_recovery(task_id,tenant_id,session_id,reason)
   SELECT a.id,a.tenant_id,a.session_id,'process_restart' FROM agent_tasks a
   WHERE a.engine_task_id IS NOT NULL AND a.status NOT IN ('completed','failed','cancelled')
   AND (a.session_id IS NULL OR EXISTS(SELECT 1 FROM sessions s WHERE s.id=a.session_id AND s.tenant_id=a.tenant_id))
   AND NOT EXISTS(SELECT 1 FROM session_deletion_tombstones d WHERE d.session_id=a.session_id)
   ON CONFLICT(task_id) DO NOTHING`);
 }
 async discoverTenants(limit = 10): Promise<string[]> {
  const result = await this.pool.query<{tenant_id: string}>(`SELECT tenant_id FROM remote_task_recovery WHERE next_attempt_at<=now() AND (lease_until IS NULL OR lease_until<=now()) GROUP BY tenant_id ORDER BY min(next_attempt_at) LIMIT $1`, [Math.max(1,Math.min(50,limit))]);
  return result.rows.map(row => row.tenant_id);
 }
 async enqueue(taskId: string, tenantId: string, reason: string): Promise<void> {
  await rlsQuery(this.pool, tenantId, `INSERT INTO remote_task_recovery(task_id,tenant_id,session_id,reason)
   SELECT a.id,a.tenant_id,a.session_id,$3 FROM agent_tasks a
   WHERE a.id=$1 AND a.tenant_id=$2 AND a.engine_task_id IS NOT NULL
   AND a.status NOT IN ('completed','failed','cancelled')
   AND (a.session_id IS NULL OR EXISTS(SELECT 1 FROM sessions s WHERE s.id=a.session_id AND s.tenant_id=a.tenant_id))
   AND NOT EXISTS(SELECT 1 FROM session_deletion_tombstones d WHERE d.session_id=a.session_id)
   ON CONFLICT(task_id) DO UPDATE SET reason=excluded.reason,updated_at=now()`, [taskId,tenantId,reason]);
 }
 async claim(tenantId: string, owner: string, limit = 10): Promise<RecoveryClaim[]> {
  const result = await rlsQuery<RecoveryClaim>(this.pool, tenantId, `WITH due AS (
   SELECT r.task_id FROM remote_task_recovery r JOIN agent_tasks a ON a.id=r.task_id AND a.tenant_id=r.tenant_id
   WHERE r.tenant_id=$1 AND r.next_attempt_at<=now() AND (r.lease_until IS NULL OR r.lease_until<=now())
   AND (r.session_id IS NULL OR EXISTS(SELECT 1 FROM sessions s WHERE s.id=r.session_id AND s.tenant_id=r.tenant_id))
   AND NOT EXISTS(SELECT 1 FROM session_deletion_tombstones d WHERE d.session_id=r.session_id)
   ORDER BY r.next_attempt_at LIMIT $3 FOR UPDATE OF r SKIP LOCKED)
   UPDATE remote_task_recovery r SET lease_owner=$2,lease_until=now()+interval '60 seconds',attempts=attempts+1,updated_at=now()
   FROM due WHERE r.task_id=due.task_id RETURNING r.*`, [tenantId,owner,Math.max(1,Math.min(50,limit))]);
  return result.rows;
 }
 async withOwned(claim: RecoveryClaim, action: (client: pg.PoolClient) => Promise<void>): Promise<boolean> {
 const client=await this.pool.connect();
 try {
 await client.query('BEGIN');
 await client.query("SELECT set_config('app.current_org', $1, true)",[claim.tenant_id]);
 const identity=await client.query('SELECT session_id FROM agent_tasks WHERE id=$1 AND tenant_id=$2',[claim.task_id,claim.tenant_id]);
 if (!identity.rowCount) { await client.query('ROLLBACK'); return false; }
 const sessionId=identity.rows[0].session_id;
 if (sessionId) {
 await client.query("SELECT pg_advisory_xact_lock(hashtextextended('da.session:' || $1,0))",[sessionId]);
 const live=await client.query('SELECT id FROM sessions WHERE id=$1 AND tenant_id=$2 AND NOT EXISTS(SELECT 1 FROM session_deletion_tombstones WHERE session_id=$1)',[sessionId,claim.tenant_id]);
 if(!live.rowCount){await client.query('ROLLBACK');return false;}
 }
 const r=await client.query('SELECT task_id FROM remote_task_recovery WHERE task_id=$1 AND tenant_id=$2 AND lease_owner=$3 AND attempts=$4 AND lease_until>clock_timestamp() FOR UPDATE',[claim.task_id,claim.tenant_id,claim.lease_owner,claim.attempts]);
 if(!r.rowCount){await client.query('ROLLBACK');return false;}
 await action(client);
 await client.query("UPDATE remote_task_recovery SET lease_until=clock_timestamp()+interval '60 seconds' WHERE task_id=$1",[claim.task_id]);
 await client.query('COMMIT');return true;
 }catch(e){await client.query('ROLLBACK').catch(()=>{});throw e;}finally{client.release();}
 }
 async defer(claim: RecoveryClaim, reason: string): Promise<boolean> {
  const result = await rlsQuery(this.pool, claim.tenant_id, `UPDATE remote_task_recovery SET reason=$5,
   next_attempt_at=now()+make_interval(secs=>LEAST(300, power(2, LEAST(attempts,8))::integer)),
   lease_owner=NULL,lease_until=NULL,updated_at=now()
   WHERE task_id=$1 AND tenant_id=$2 AND lease_owner=$3 AND attempts=$4 AND lease_until>now()`,
   [claim.task_id,claim.tenant_id,claim.lease_owner,claim.attempts,reason]);
  return result.rowCount===1;
 }
 async complete(claim: RecoveryClaim): Promise<boolean> {
  const result=await rlsQuery(this.pool,claim.tenant_id,`DELETE FROM remote_task_recovery
   WHERE task_id=$1 AND tenant_id=$2 AND lease_owner=$3 AND attempts=$4 AND lease_until>now()`,
   [claim.task_id,claim.tenant_id,claim.lease_owner,claim.attempts]);
  return result.rowCount===1;
 }
}
