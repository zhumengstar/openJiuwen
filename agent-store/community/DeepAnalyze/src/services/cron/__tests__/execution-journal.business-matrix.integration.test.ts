import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import pg from "pg";
import { migration } from "../../../store/pg-migrations/054_cron_execution_journal.js";

const state = vi.hoisted(() => ({ pool: null as unknown as pg.Pool }));
vi.mock("../../../store/pg.js", () => ({ getPool: async () => state.pool }));

import { CronExecutionJournal } from "../execution-journal.js";
import { CRON_RESULT_MAX_CHARS } from "../limits.js";

const enabled = process.env.BUSINESS_MATRIX_CRON_PG === "1";
const schema = `business_matrix_cron_${process.pid}_${Date.now()}`;
let adminPool: pg.Pool | undefined;

describe.skipIf(!enabled)("isolated durable cron journal business matrix", () => {
  const journal = new CronExecutionJournal();
  const job = () => ({
    id: "job-a",
    tenantId: "tenant-a",
    occurrenceId: "occ-a",
    claimToken: "claim-a",
    expiresAt: new Date(Date.now() + 120000).toISOString(),
  } as any);

  beforeAll(async () => {
    expect(process.env.DA_TEST_DB).toBe("1");
    expect(process.env.PG_DATABASE).toBe(process.env.BUSINESS_MATRIX_CRON_EXPECT_DATABASE);
    expect(process.env.PG_DATABASE).toMatch(/test|e2e/i);
    const config: pg.PoolConfig = {
      host: process.env.PG_HOST,
      port: Number(process.env.PG_PORT),
      database: process.env.PG_DATABASE,
      user: process.env.PG_USER,
      password: process.env.PG_PASSWORD,
    };
    adminPool = new pg.Pool(config);
    await adminPool.query(`CREATE SCHEMA ${schema}`);
    state.pool = new pg.Pool({ ...config, options: `-c search_path=${schema}` });
    expect((await state.pool.query("SELECT current_schema() AS schema")).rows[0].schema).toBe(schema);
    await state.pool.query(migration.sql);
    await state.pool.query("CREATE TABLE agent_tasks(id text PRIMARY KEY,tenant_id text,engine_task_id text)");
    await state.pool.query("CREATE TABLE sessions(id text PRIMARY KEY,tenant_id text,updated_at timestamptz DEFAULT now())");
    await state.pool.query("CREATE TABLE messages(id text PRIMARY KEY,session_id text,role text,content text,metadata jsonb)");
  });

  beforeEach(async () => {
    await state.pool.query("TRUNCATE cron_execution_journal,agent_tasks,messages,sessions");
  });

  afterAll(async () => {
    if (state.pool) await state.pool.end();
    if (adminPool) {
      await adminPool.query(`DROP SCHEMA IF EXISTS ${schema} CASCADE`);
      await adminPool.end();
    }
  });

  it("concurrent workers cannot acquire the same occurrence", async () => {
    const rows = await Promise.all([journal.acquire(job(), "tenant-a"), journal.acquire(job(), "tenant-a")]);
    expect(rows.filter(Boolean)).toHaveLength(1);
  });

  it("crash after submission intent preserves unknown outcome and task identity", async () => {
    const first = (await journal.acquire(job(), "tenant-a"))!;
    await journal.update(first, { stage: "submitting", sessionId: "session-a", taskId: "task-a" });
    await state.pool.query("UPDATE cron_execution_journal SET worker_until=now()-interval '1 second'");
    const second = (await journal.acquire({ ...job(), claimToken: "claim-b" }, "tenant-a"))!;
    expect(second.stage).toBe("submitting");
    expect(second.task_id).toBe("task-a");
    expect(second.claim_token).toBe("claim-b");
    await expect(journal.update(first, { stage: "completed" })).rejects.toThrow("lease lost");
    await journal.update(second, { stage: "unknown", error: "Manual reconciliation required" });
    expect((await journal.list("tenant-a"))[0]).toMatchObject({ stage: "unknown" });
    expect(await journal.list("tenant-b")).toEqual([]);
  });

  it("result outbox and Java mapping survive worker restart", async () => {
    await state.pool.query("INSERT INTO agent_tasks(id,tenant_id,engine_task_id) VALUES('task-a','tenant-a','java-a')");
    const first = (await journal.acquire(job(), "tenant-a"))!;
    await journal.update(first, { stage: "running", sessionId: "session-a", taskId: "task-a" });
    await journal.update(first, { stage: "completed", result: { state: "succeeded", output: "synthetic" } });
    await journal.release(first);
    const second = (await journal.acquire(job(), "tenant-a"))!;
    expect(second.engine_task_id).toBe("java-a");
    expect(second.result).toEqual({ state: "succeeded", output: "synthetic" });
    await journal.update(second, { reported: true });
    await journal.release(second);
    expect(await journal.pending("tenant-a")).toEqual([]);
  });

  it("stores the bounded result outbox used for retries", async () => {
    const first = (await journal.acquire(job(), "tenant-a"))!;
    const error = "错误".repeat(Math.ceil((CRON_RESULT_MAX_CHARS + 10) / 2));
    await journal.update(first, { stage: "completed", result: { state: "failed", error } });
    const stored = (await state.pool.query("SELECT result FROM cron_execution_journal")).rows[0].result;
    expect(stored).toEqual({ state: "failed", error: expect.any(String) });
    expect(stored.error.length).toBe(CRON_RESULT_MAX_CHARS);
    expect(stored.error.endsWith("...[truncated at 1000000 chars]")).toBe(true);
  });

  it("deferred claims reset to prepared only after platform reclaims", async () => {
    const first = (await journal.acquire(job(), "tenant-a"))!;
    await journal.update(first, { stage: "completed", result: { state: "pending", reason: "busy" } });
    await journal.update(first, { reported: true, deferred: true });
    await journal.release(first);
    expect(await journal.pending("tenant-a")).toEqual([]);
    const second = (await journal.acquire({ ...job(), claimToken: "claim-b" }, "tenant-a"))!;
    expect(second.stage).toBe("prepared");
    expect(second.result).toBeNull();
  });

  it("new fence recovers unacknowledged deferral only when Java was never submitted", async () => {
    const first = (await journal.acquire(job(), "tenant-a"))!;
    await journal.update(first, { stage: "completed", result: { state: "pending", reason: "busy" } });
    await journal.release(first);
    const next = (await journal.acquire({ ...job(), claimToken: "claim-b" }, "tenant-a"))!;
    expect(next.stage).toBe("prepared");
    expect(next.result).toBeNull();
    const history = (await state.pool.query("SELECT deferred_history FROM cron_execution_journal")).rows[0].deferred_history;
    expect(history).toHaveLength(1);
    expect(history[0]).toMatchObject({ state: "pending", code: "deferred_not_submitted" });
    expect(history[0]).not.toHaveProperty("result");
    expect(history[0]).not.toHaveProperty("claimToken");
  });

  it("a pending row with a Java/TS task mapping is never reset or re-executed", async () => {
    await state.pool.query("INSERT INTO agent_tasks(id,tenant_id,engine_task_id) VALUES('task-a','tenant-a','java-a')");
    const first = (await journal.acquire(job(), "tenant-a"))!;
    await journal.update(first, {
      stage: "completed",
      taskId: "task-a",
      sessionId: "session-a",
      result: { state: "pending", reason: "executing" },
    });
    await journal.release(first);
    const next = (await journal.acquire({ ...job(), claimToken: "claim-b" }, "tenant-a"))!;
    expect(next.stage).toBe("completed");
    expect(next.task_id).toBe("task-a");
    expect(next.engine_task_id).toBe("java-a");
    expect(next.result).toEqual({ state: "pending", reason: "executing" });
  });

  it("recovered UI messages use one stable identity and reject deleted/foreign sessions", async () => {
    await state.pool.query("INSERT INTO sessions(id,tenant_id) VALUES('session-a','tenant-a'),('session-b','tenant-b')");
    const row = (await journal.acquire(job(), "tenant-a"))!;
    await journal.update(row, { stage: "submitting", sessionId: "session-a", taskId: "task-a" });
    await journal.message(row, "assistant", "synthetic", { status: "completed" });
    await journal.message(row, "assistant", "synthetic", { status: "completed" });
    expect((await state.pool.query("SELECT count(*)::int AS count FROM messages")).rows[0].count).toBe(1);
    await state.pool.query("UPDATE messages SET session_id='session-b'");
    await expect(journal.message(row, "assistant", "synthetic", { status: "completed" })).rejects.toThrow("identity conflicts");
    await state.pool.query("DELETE FROM sessions WHERE id='session-a'");
    await expect(journal.message(row, "user", "synthetic", {})).rejects.toThrow("session deleted");
  });
});
