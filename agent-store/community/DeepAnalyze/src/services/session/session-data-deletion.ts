// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type pg from "pg";

export interface DeletedSessionExecution {
  engineTaskId: string;
  sessionId: string;
  tenantId: string;
}

/** Row triggers cannot precede PostgreSQL's tuple locks on UPDATE. A deleted
 * session stays safe when PostgreSQL aborts a deadlock victim; retry the entire
 * deletion transaction (never an individual destructive statement) a bounded
 * number of times for that conflict or an old-snapshot serialization failure. */
export async function retrySessionDeletion<T>(operation: () => Promise<T>): Promise<T> {
  for (let attempt = 0; ; attempt++) {
    try { return await operation(); }
    catch (error) {
      const code = (error as { code?: string } | null)?.code;
      if (attempt >= 2 || (code !== "40P01" && code !== "40001")) { throw error; }
      await new Promise(resolve => setTimeout(resolve, 20 * (attempt + 1)));
    }
  }
}

/**
 * Delete all session-owned database rows in one caller-managed transaction.
 *
 * The caller starts the transaction. This helper performs the tenant gate and
 * explicit child-table deletion so the result does not depend on FK CASCADE
 * behavior or indirect joins.
 */
export async function deleteSessionOwnedData(
  client: pg.PoolClient,
  sessionId: string,
  tenantId: string,
  executions?: DeletedSessionExecution[],
): Promise<boolean> {
  // Writers acquire this lock before their tombstone check. Take it BEFORE the
  // session row lock, so a writer waiting on the row cannot invert lock order.
  await client.query("SELECT pg_advisory_xact_lock(hashtextextended('da.session:' || $1, 0))", [sessionId]);
  const gate = await client.query(
    "SELECT id FROM sessions WHERE id = $1 AND tenant_id = $2 FOR UPDATE",
    [sessionId, tenantId],
  );
  if ((gate.rowCount ?? 0) === 0) {
    return false;
  }

  if (executions) {
    const active = await client.query(
      "SELECT DISTINCT engine_task_id FROM agent_tasks WHERE session_id=$1 AND tenant_id=$2 AND engine_task_id IS NOT NULL AND status NOT IN ('completed','failed','cancelled')",
      [sessionId, tenantId],
    );
    for (const row of active.rows) {
      executions.push({ engineTaskId: row.engine_task_id, sessionId, tenantId });
    }
  }

  await client.query(
    "DELETE FROM report_references WHERE report_id IN (SELECT id FROM reports WHERE session_id = $1 AND tenant_id = $2)",
    [sessionId, tenantId],
  );
  await client.query(
    "DELETE FROM reports WHERE session_id = $1 AND tenant_id = $2",
    [sessionId, tenantId],
  );
  await client.query(
    // Retention may already have removed the parent row. The durable binding
    // still proves session AND tenant ownership; unrelated historical orphans
    // without that evidence must remain untouched.
    "DELETE FROM workflow_logs WHERE workflow_id IN (SELECT id FROM workflows WHERE session_id = $1) OR workflow_id IN (SELECT id FROM agent_tasks WHERE session_id = $1 AND tenant_id = $2) OR workflow_id IN (SELECT child_id FROM session_child_bindings WHERE session_id = $1 AND tenant_id = $2 AND kind IN ('workflows','agent_tasks'))",
    [sessionId, tenantId],
  );
  await client.query("DELETE FROM workflows WHERE session_id = $1", [sessionId]);
  await client.query("DELETE FROM session_memory WHERE session_id = $1", [sessionId]);
  // Older Java deployments do not create this table. Probe before executing SQL,
  // rather than catching undefined_table after PostgreSQL has aborted the transaction.
  const todoTable = await client.query("SELECT to_regclass('agent_todos') IS NOT NULL AS present");
  if (todoTable.rows[0]?.present === true) {
    // Mirror Java TenantContext.safeTenantId / KV_STORE_DEFAULT exactly.
    const normalizedTenant = tenantId.replace(/[^a-zA-Z0-9_\-]+/g, "_");
    const safeTenant = normalizedTenant && !/^_+$/.test(normalizedTenant) ? normalizedTenant : "null";
    const legacyKey = sessionId + ":todo";
    const canonicalKey = tenantId ? safeTenant + ":" + legacyKey : legacyKey;
    // The ownership lock above authorizes these exact canonical and pre-tenant
    // Java keys. Never use prefix matching across tenants or sessions.
    // A legacy key can equal another session's canonical key when a legacy
    // session ID contains ':'. Preserve that ambiguous row instead of deleting
    // another session's data. The DB fence quarantines later writes to it.
    await client.query("DELETE FROM agent_todos WHERE k = ANY($1::text[]) AND NOT EXISTS (SELECT 1 FROM session_todo_bindings b WHERE b.todo_key = agent_todos.k AND b.session_id <> $2)", [[canonicalKey, legacyKey], sessionId]);
  }
  await client.query(
    "DELETE FROM agent_tasks WHERE session_id = $1 AND tenant_id = $2",
    [sessionId, tenantId],
  );
  await client.query("DELETE FROM messages WHERE session_id = $1", [sessionId]);
  const deleted = await client.query(
    "DELETE FROM sessions WHERE id = $1 AND tenant_id = $2",
    [sessionId, tenantId],
  );

  return (deleted.rowCount ?? 0) > 0;
}

/** Cancellation is best effort AFTER commit; the persistent database fence is authoritative. */
export async function cancelDeletedSessionExecutions(
  executions: DeletedSessionExecution[],
  cancel?: (execution: DeletedSessionExecution) => Promise<unknown>,
): Promise<void> {
  if (!executions.length) { return; }
  const client = cancel ? undefined : new (await import("../agent/engine/agent-engine-client.js")).AgentEngineClient(undefined, 2000);
  const send = cancel ?? ((execution: DeletedSessionExecution) => client!.cancel(execution.engineTaskId, execution.sessionId, execution.tenantId));
  let next = 0;
  const failures: unknown[] = [];
  await Promise.all(Array.from({ length: Math.min(4, executions.length) }, async () => {
    while (next < executions.length) {
      const execution = executions[next++];
      try { await send(execution); } catch (error) { failures.push(error); }
    }
  }));
  if (failures.length) { throw new Error(`Remote cancellation failed for ${failures.length} deleted-session execution(s)`); }
}
