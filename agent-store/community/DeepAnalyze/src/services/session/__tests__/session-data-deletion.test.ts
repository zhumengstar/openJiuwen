// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it } from "vitest";
import type pg from "pg";
import { cancelDeletedSessionExecutions, deleteSessionOwnedData, retrySessionDeletion } from "../session-data-deletion.js";

interface RecordedQuery {
  sql: string;
  params: unknown[];
}

function createClient(sessionExists: boolean, hasTodos = true): {
  client: pg.PoolClient;
  queries: RecordedQuery[];
} {
  const queries: RecordedQuery[] = [];
  const client = {
    query: async (sql: string, params?: unknown[]) => {
      queries.push({ sql, params: params ?? [] });
      if (sql.startsWith("SELECT id FROM sessions")) {
        return {
          rows: sessionExists ? [{ id: params?.[0] }] : [],
          rowCount: sessionExists ? 1 : 0,
        };
      }
      if (sql.includes("to_regclass")) { return {rows:[{present:hasTodos}],rowCount:1}; }
      if (sql.startsWith("DELETE FROM sessions")) {
        return { rows: [], rowCount: sessionExists ? 1 : 0 };
      }
      return { rows: [], rowCount: 0 };
    },
  } as unknown as pg.PoolClient;

  return { client, queries };
}

describe("deleteSessionOwnedData", () => {
  it('keeps old Java schema without agent_todos deletable without DDL or transaction errors', async()=>{
    const {client,queries}=createClient(true,false);
    await expect(deleteSessionOwnedData(client,'legacy-session','tenant-a')).resolves.toBe(true);
    expect(queries.some(query=>query.sql.startsWith('DELETE FROM agent_todos'))).toBe(false);
    expect(queries.some(query=>/^(CREATE|ALTER|DROP)/.test(query.sql))).toBe(false);
  });
  it('keeps each session and tenant bound in a batch deletion sequence',async()=>{
    const ownA=createClient(true),ownB=createClient(true),foreign=createClient(false);
    const results=await Promise.all([deleteSessionOwnedData(ownA.client,'own-a','tenant-a'),deleteSessionOwnedData(ownB.client,'own-b','tenant-a'),deleteSessionOwnedData(foreign.client,'foreign','tenant-a')]);
    expect(results).toEqual([true,true,false]);expect(foreign.queries).toHaveLength(2);
    for(const [record,id]of [[ownA,'own-a'],[ownB,'own-b']] as const){expect(record.queries.at(-1)?.params).toEqual([id,'tenant-a']);}
  });
  it("deletes child rows before parent rows in tenant scope", async () => {
    const { client, queries } = createClient(true);
    const result = await deleteSessionOwnedData(client, "session-1", "tenant-1");

    expect(result).toBe(true);
    expect(queries.map((query) => query.sql)).toEqual([
      "SELECT pg_advisory_xact_lock(hashtextextended('da.session:' || $1, 0))",
      "SELECT id FROM sessions WHERE id = $1 AND tenant_id = $2 FOR UPDATE",
      "DELETE FROM report_references WHERE report_id IN (SELECT id FROM reports WHERE session_id = $1 AND tenant_id = $2)",
      "DELETE FROM reports WHERE session_id = $1 AND tenant_id = $2",
      "DELETE FROM workflow_logs WHERE workflow_id IN (SELECT id FROM workflows WHERE session_id = $1) OR workflow_id IN (SELECT id FROM agent_tasks WHERE session_id = $1 AND tenant_id = $2) OR workflow_id IN (SELECT child_id FROM session_child_bindings WHERE session_id = $1 AND tenant_id = $2 AND kind IN ('workflows','agent_tasks'))",
      "DELETE FROM workflows WHERE session_id = $1",
      "DELETE FROM session_memory WHERE session_id = $1",
      "SELECT to_regclass('agent_todos') IS NOT NULL AS present",
      "DELETE FROM agent_todos WHERE k = ANY($1::text[]) AND NOT EXISTS (SELECT 1 FROM session_todo_bindings b WHERE b.todo_key = agent_todos.k AND b.session_id <> $2)",
      "DELETE FROM agent_tasks WHERE session_id = $1 AND tenant_id = $2",
      "DELETE FROM messages WHERE session_id = $1",
      "DELETE FROM sessions WHERE id = $1 AND tenant_id = $2",
    ]);
    expect(queries[8].params).toEqual([["tenant-1:session-1:todo", "session-1:todo"], "session-1"]);
  });

  it("deletes canonical and pre-tenant stored keys without touching other tenants or sessions", async () => {
    // Literal persisted Java keys, independent of helper key construction.
    const stored = new Set([
      "tenant_acme:session-1:todo", "session-1:todo",
      "tenant-other:session-1:todo", "tenant_acme:session-2:todo",
      "tenant_acmesession-1:todo",
    ]);
    const { client } = createClient(true);
    const query = client.query.bind(client) as any;
    (client as any).query = async (sql: string, params?: any[]) => {
      if (sql.startsWith("DELETE FROM agent_todos")) {
        expect(sql).toContain("NOT EXISTS (SELECT 1 FROM session_todo_bindings");
        for (const key of params![0]) { stored.delete(key); }
      }
      return query(sql, params);
    };
    await deleteSessionOwnedData(client, "session-1", "tenant /acme");
    expect([...stored]).toEqual([
      "tenant-other:session-1:todo", "tenant_acme:session-2:todo",
      "tenant_acmesession-1:todo",
    ]);
  });

  it("does not delete child rows when the tenant gate fails", async () => {
    const { client, queries } = createClient(false);
    const result = await deleteSessionOwnedData(client, "session-1", "tenant-2");

    expect(result).toBe(false);
    expect(queries).toHaveLength(2);
    expect(queries[1].params).toEqual(["session-1", "tenant-2"]);
  });

  it("cancels captured engine IDs with the owned tenant after mappings are gone, with bounded concurrency", async () => {
    let active = 0; let peak = 0;
    const seen: string[] = [];
    await cancelDeletedSessionExecutions(Array.from({ length: 9 }, (_, i) => ({
      engineTaskId: `engine-${i}`, sessionId: "owned-session", tenantId: "tenant-a",
    })), async execution => {
      expect(execution.tenantId).toBe("tenant-a");
      expect(execution.sessionId).toBe("owned-session");
      peak = Math.max(peak, ++active);
      await new Promise(resolve => setTimeout(resolve, 1));
      seen.push(execution.engineTaskId); active--;
    });
    expect(seen).toHaveLength(9); expect(peak).toBeLessThanOrEqual(4);
  });

  it("settles every best-effort cancellation even when one remote request fails", async () => {
    const seen: string[] = [];
    await expect(cancelDeletedSessionExecutions([
      {engineTaskId:"failed",sessionId:"owned",tenantId:"tenant-a"},
      {engineTaskId:"settled",sessionId:"owned",tenantId:"tenant-a"},
    ], async execution => { seen.push(execution.engineTaskId); if (execution.engineTaskId === "failed") { throw new Error("synthetic offline"); } }))
      .rejects.toThrow("Remote cancellation failed for 1");
    expect(seen).toEqual(["failed", "settled"]);
  });

  it("retries complete deletion transactions only for bounded concurrency conflicts", async () => {
    let attempts=0;
    expect(await retrySessionDeletion(async()=>{
      attempts++;
      if(attempts<3){throw Object.assign(new Error('synthetic conflict'),{code:attempts===1?'40P01':'40001'});}
      return true;
    })).toBe(true);
    expect(attempts).toBe(3);
    attempts=0;
    await expect(retrySessionDeletion(async()=>{attempts++;throw Object.assign(new Error('permanent'),{code:'23514'});})).rejects.toThrow('permanent');
    expect(attempts).toBe(1);
    attempts=0;
    await expect(retrySessionDeletion(async()=>{attempts++;throw Object.assign(new Error('persistent conflict'),{code:'40P01'});})).rejects.toThrow('persistent conflict');
    expect(attempts).toBe(3);
  });
});
