import { randomUUID } from "node:crypto";
import { getPool } from "../../store/pg.js";
import type { PlatformCronJob, PlatformCronResult } from "./platform-pull.js";
import { boundPlatformCronResult } from "./limits.js";

export interface CronExecution {
  occurrence_id: string; job_id: string; tenant_id: string; claim_token: string;
  claim_expires_at: Date; job: PlatformCronJob; stage: string; session_id: string | null;
  task_id: string | null; engine_task_id: string | null; result: PlatformCronResult | null; worker_token: string;
}
/** All writes are fenced by a durable worker lease, not the process activeJobs set. */
export class CronExecutionJournal {
  async message(row: CronExecution, role: "user" | "assistant", content: string, metadata: Record<string,unknown>): Promise<void> {
    const clean = content.replace(/\u0000/g,"").replace(/[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/g,"\ufffd");
    const result = await (await getPool()).query("WITH owned AS (" +
      "SELECT s.id FROM cron_execution_journal j JOIN sessions s ON s.id=j.session_id AND s.tenant_id=j.tenant_id " +
      "WHERE j.occurrence_id=$1 AND j.tenant_id=$2 AND j.worker_token=$3 AND j.worker_until > now() FOR UPDATE OF j,s), " +
      "inserted AS (INSERT INTO messages(id,session_id,role,content,metadata) SELECT $4,id,$5,$6,$7::jsonb FROM owned " +
      "ON CONFLICT(id) DO NOTHING RETURNING session_id), touched AS (UPDATE sessions SET updated_at=now() WHERE id IN(SELECT session_id FROM inserted)) " +
      "SELECT (SELECT count(*) FROM owned)::int AS owned, EXISTS(SELECT 1 FROM inserted) OR EXISTS(" +
      "SELECT 1 FROM messages m JOIN owned o ON o.id=m.session_id WHERE m.id=$4 AND m.role=$5) AS matched",
      [row.occurrence_id,row.tenant_id,row.worker_token,"cron-"+row.occurrence_id+":"+role,role,clean,JSON.stringify({...metadata,cronOccurrenceId:row.occurrence_id})]);
    if (result.rows[0]?.owned !== 1 || !result.rows[0]?.matched) { throw new Error("Cron session deleted, message identity conflicts, or execution lease lost"); }
  }
  async acquire(job: PlatformCronJob, tenantId: string): Promise<CronExecution | null> {
    const db = await getPool(); const worker = randomUUID();
    // A deferred result is safe to retry as execution only if no submission ever
    // occurred AND the platform issued a new fence. An executing/mapped task is
    // always reconciled instead, even if a malformed old row says pending.
    const resetDeferred = "stage='completed' AND result->>'state'='pending' AND task_id IS NULL AND engine_task_id IS NULL AND claim_token IS DISTINCT FROM $4";
    await db.query("INSERT INTO cron_execution_journal(occurrence_id,job_id,tenant_id,claim_token,claim_expires_at,job) " +
      "VALUES($1,$2,$3,$4,$5,$6::jsonb) ON CONFLICT(occurrence_id) DO NOTHING",
      [job.occurrenceId, job.id, tenantId, job.claimToken, job.expiresAt, JSON.stringify(job)]);
    const rows = await db.query("UPDATE cron_execution_journal SET claim_token=$4,claim_expires_at=$5,worker_token=$6,worker_until=now()+interval '90 seconds',updated_at=now()," +
      "stage=CASE WHEN " + resetDeferred + " THEN 'prepared' ELSE stage END," +
      "deferred_history=CASE WHEN " + resetDeferred + " THEN " +
      "(CASE WHEN jsonb_array_length(deferred_history)>=20 THEN deferred_history-0 ELSE deferred_history END) || " +
      "jsonb_build_array(jsonb_build_object('state','pending','code','deferred_not_submitted','at',updated_at,'nonce',$6::text)) ELSE deferred_history END," +
      "result=CASE WHEN " + resetDeferred + " THEN NULL ELSE result END,report_state='pending' " +
      "WHERE occurrence_id=$1 AND job_id=$2 AND tenant_id=$3 AND (worker_until IS NULL OR worker_until < now()) RETURNING *",
      [job.occurrenceId, job.id, tenantId, job.claimToken, job.expiresAt, worker]);
    return rows.rows[0] ?? null;
  }
  async update(row: CronExecution, fields: {stage?: string; sessionId?: string; taskId?: string; result?: PlatformCronResult; error?: string; reported?: boolean; deferred?: boolean}): Promise<void> {
    const values: unknown[] = [row.occurrence_id, row.tenant_id, row.worker_token];
    const sets = ["updated_at=now()"];
    const result = fields.result === undefined ? undefined : boundPlatformCronResult(fields.result);
    for (const [key, column] of Object.entries({stage:"stage",sessionId:"session_id",taskId:"task_id",result:"result",error:"last_error"})) {
      const value = key === "result" ? result : fields[key as keyof typeof fields];
      if (value !== undefined) { values.push(key === "result" ? JSON.stringify(value) : value); sets.push(column + "=$" + values.length + (key === "result" ? "::jsonb" : "")); }
    }
    if (fields.taskId) {
      const position = values.indexOf(fields.taskId) + 1;
      sets.push("engine_task_id=(SELECT engine_task_id FROM agent_tasks WHERE id=$" + position + " AND tenant_id=$2)");
    }
    if (fields.reported) { sets.push("report_state=" + (fields.deferred ? "'waiting'" : "'acknowledged'")); }
    const updated = await (await getPool()).query("UPDATE cron_execution_journal SET " + sets.join(",") +
      " WHERE occurrence_id=$1 AND tenant_id=$2 AND worker_token=$3 AND worker_until > now() RETURNING occurrence_id", values);
    if (!updated.rows.length) { throw new Error("Cron execution journal worker lease lost"); }
    if (fields.stage) { row.stage = fields.stage; }
    if (fields.sessionId) { row.session_id = fields.sessionId; }
    if (fields.taskId) { row.task_id = fields.taskId; }
    if (result) { row.result = result; }
  }
  async heartbeat(row: CronExecution): Promise<void> {
    const result = await (await getPool()).query("UPDATE cron_execution_journal SET worker_until=now()+interval '90 seconds' " +
      "WHERE occurrence_id=$1 AND tenant_id=$2 AND worker_token=$3 AND worker_until > now() RETURNING occurrence_id",
      [row.occurrence_id, row.tenant_id, row.worker_token]);
    if (!result.rows.length) { throw new Error("Cron execution lease lost"); }
  }
  async release(row: CronExecution): Promise<void> {
    await (await getPool()).query("UPDATE cron_execution_journal SET worker_until=NULL WHERE occurrence_id=$1 AND tenant_id=$2 AND worker_token=$3",
      [row.occurrence_id, row.tenant_id, row.worker_token]);
  }
  async pending(tenantId: string): Promise<PlatformCronJob[]> {
    const rows = await (await getPool()).query("SELECT * FROM cron_execution_journal WHERE tenant_id=$1 AND report_state='pending' " +
      "AND (worker_until IS NULL OR worker_until < now()) ORDER BY created_at LIMIT 20", [tenantId]);
    return rows.rows.map((row) => ({...row.job, occurrenceId: row.occurrence_id, claimToken: row.claim_token, expiresAt: new Date(row.claim_expires_at).toISOString()}));
  }
  async list(tenantId: string): Promise<unknown[]> {
    return (await (await getPool()).query("SELECT occurrence_id,job_id,stage,report_state,session_id,task_id,engine_task_id,last_error,updated_at " +
      "FROM cron_execution_journal WHERE tenant_id=$1 ORDER BY updated_at DESC LIMIT 100", [tenantId])).rows;
  }
}
