import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { randomUUID } from "node:crypto";
import pg from "pg";
import { migration } from "../../../store/pg-migrations/055_session_deletion_barrier.js";
import { deleteSessionOwnedData } from "../session-data-deletion.js";

// Synthetic disposable database only: never consult business PG_* credentials.
describe.skipIf(!process.env.SESSION_DELETE_PG_PORT)("session deletion PostgreSQL fence", () => {
  let pool: pg.Pool;
  const suffix = randomUUID().replaceAll("-", "");
  const schema = `synthetic_${suffix}`;
  const appRole = `synthetic_app_${suffix}`;
  const ownerRole = `synthetic_owner_${suffix}`;
  beforeAll(async () => {
    if (!process.env.SESSION_DELETE_PG_PASSWORD) { throw new Error("Synthetic database credential required"); }
    pool = new pg.Pool({ host: "127.0.0.1", port: Number(process.env.SESSION_DELETE_PG_PORT),
      user: "postgres", password: process.env.SESSION_DELETE_PG_PASSWORD, database: "session_delete_test",
      options: `-c search_path=${schema} -c app.current_org=*`, max: 8 });
    expect((await pool.query("SELECT current_database() AS db")).rows[0].db).toBe("session_delete_test");
    await pool.query(`CREATE SCHEMA ${schema};
      CREATE ROLE ${appRole} NOLOGIN NOSUPERUSER NOBYPASSRLS;
      CREATE ROLE ${ownerRole} NOLOGIN NOSUPERUSER NOBYPASSRLS;
      SET search_path TO ${schema};
      CREATE TABLE sessions(id TEXT PRIMARY KEY,tenant_id TEXT NOT NULL);
      CREATE TABLE messages(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,content TEXT);
      CREATE TABLE agent_tasks(id TEXT PRIMARY KEY,session_id TEXT,tenant_id TEXT,engine_task_id TEXT,status TEXT);
      CREATE TABLE workflows(id TEXT PRIMARY KEY,session_id TEXT NOT NULL);
      CREATE TABLE workflow_logs(id TEXT PRIMARY KEY,workflow_id TEXT NOT NULL);
      CREATE TABLE session_memory(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,content TEXT);
      CREATE TABLE reports(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,tenant_id TEXT);
      CREATE TABLE report_references(id TEXT PRIMARY KEY,report_id TEXT REFERENCES reports(id) ON DELETE CASCADE);
      CREATE TABLE agent_todos(k TEXT PRIMARY KEY,v TEXT);
      INSERT INTO sessions VALUES('before-migration','tenant-a');`);
    await pool.query(migration.sql);
    await pool.query(`GRANT USAGE ON SCHEMA ${schema} TO ${appRole},${ownerRole};
      GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA ${schema} TO ${appRole},${ownerRole};
      ALTER TABLE sessions ENABLE ROW LEVEL SECURITY;
      ALTER TABLE sessions FORCE ROW LEVEL SECURITY;
      CREATE POLICY session_tenant ON sessions FOR ALL
        USING(tenant_id=current_setting('app.current_org',true) OR current_setting('app.current_org',true)='*')
        WITH CHECK(tenant_id=current_setting('app.current_org',true) OR current_setting('app.current_org',true)='*');
      ALTER TABLE session_deletion_tombstones OWNER TO ${ownerRole};
      ALTER TABLE session_write_serializers OWNER TO ${ownerRole};
      ALTER TABLE session_todo_bindings OWNER TO ${ownerRole};
      ALTER TABLE session_child_bindings OWNER TO ${ownerRole};
      ALTER FUNCTION session_deletion_check(TEXT) OWNER TO ${ownerRole};
      ALTER FUNCTION session_deletion_bind(TEXT,TEXT) OWNER TO ${ownerRole};
      ALTER FUNCTION capture_session_deletion() OWNER TO ${ownerRole};
      ALTER FUNCTION guard_session_write() OWNER TO ${ownerRole};
      ALTER FUNCTION guard_session_child_write() OWNER TO ${ownerRole};`);
    await pool.query(`ALTER FUNCTION guard_ambiguous_todo_delete() OWNER TO ${ownerRole};`);
  });
  afterAll(async () => {
    if (!pool) { return; }
    try { await pool.query(`DROP SCHEMA ${schema} CASCADE; DROP ROLE ${appRole}; DROP ROLE ${ownerRole};`); }
    finally { await pool.end(); }
  });

  async function remove(id: string, tenant = "tenant-a") {
    const client = await pool.connect();
    try {
      await client.query("BEGIN");
      const result = await deleteSessionOwnedData(client, id, tenant);
      await client.query("COMMIT");
      return result;
    } catch (error) { await client.query("ROLLBACK"); throw error; }
    finally { client.release(); }
  }
  const deleted = { code: "23514", constraint: "session_deleted" };

  it("fences every late writer after explicit cleanup, including logs/refs whose parent was deleted", async () => {
    await pool.query(`INSERT INTO sessions VALUES('family','tenant-a');
      INSERT INTO messages VALUES('m-family','family','synthetic');
      INSERT INTO agent_tasks VALUES('task-family','family','tenant-a','engine-family','running');
      INSERT INTO workflows VALUES('wf-family','family');
      INSERT INTO workflow_logs VALUES('log-family','wf-family');
      INSERT INTO session_memory VALUES('memory-family','family','synthetic');
      INSERT INTO reports VALUES('report-family','family','tenant-a');
      INSERT INTO report_references VALUES('ref-family','report-family');
      INSERT INTO agent_todos VALUES('tenant-a:family:todo','synthetic'),('family:todo','synthetic');`);
    expect(await remove("family")).toBe(true);
    const writes = [
      "INSERT INTO messages VALUES('m-late','family','late')",
      "INSERT INTO agent_tasks VALUES('task-late','family','tenant-a','late','running')",
      "INSERT INTO workflows VALUES('wf-late','family')",
      "INSERT INTO workflow_logs VALUES('log-late','wf-family')",
      "INSERT INTO session_memory VALUES('memory-late','family','late')",
      "INSERT INTO reports VALUES('report-late','family','tenant-a')",
      "INSERT INTO report_references VALUES('ref-late','report-family')",
      "INSERT INTO agent_todos VALUES('tenant-a:family:todo','late') ON CONFLICT(k) DO UPDATE SET v=excluded.v",
      "INSERT INTO agent_todos VALUES('family:todo','late')",
      "INSERT INTO sessions VALUES('family','tenant-a')",
      "INSERT INTO sessions VALUES('family','tenant-b')",
    ];
    for (const sql of writes) { await expect(pool.query(sql)).rejects.toMatchObject(deleted); }
    for (const table of ["messages", "agent_tasks", "workflows", "workflow_logs", "session_memory", "reports", "report_references", "agent_todos"]) {
      expect((await pool.query(`SELECT count(*)::int AS n FROM ${table}`)).rows[0].n).toBe(0);
    }
  });

  it("serializes an in-flight write before delete and rejects a queued write after the delete commit", async () => {
    await pool.query("INSERT INTO sessions VALUES('race','tenant-a')");
    const before = await pool.connect(); const after = await pool.connect();
    try {
      await before.query("BEGIN");
      await before.query("INSERT INTO session_memory VALUES('before-race','race','synthetic')");
      let finished = false;
      const deletion = remove("race").then(result => { finished = true; return result; });
      await new Promise(resolve => setTimeout(resolve, 100));
      expect(finished).toBe(false);
      await before.query("COMMIT");
      expect(await deletion).toBe(true);
      await expect(after.query("INSERT INTO session_memory VALUES('after-race','race','late')")).rejects.toMatchObject(deleted);
      expect((await pool.query("SELECT id FROM session_memory WHERE session_id='race'")).rows).toEqual([]);
    } finally { await before.query("ROLLBACK"); before.release(); after.release(); }

    await pool.query("INSERT INTO sessions VALUES('locked-delete','tenant-a')");
    const deleting = await pool.connect();
    try {
      await deleting.query("BEGIN");
      expect(await deleteSessionOwnedData(deleting, "locked-delete", "tenant-a")).toBe(true);
      const late = pool.query("INSERT INTO workflows VALUES('after-delete','locked-delete')");
      // Attach the rejection handler before releasing the deleting transaction.
      const rejection = expect(late).rejects.toMatchObject(deleted);
      await deleting.query("COMMIT");
      await rejection;
    } finally { await deleting.query("ROLLBACK"); deleting.release(); }
  });

  it("rolls back fences and cleanup together, refuses foreign deletion, and leaves unrelated standalone rows valid", async () => {
    await pool.query("INSERT INTO sessions VALUES('rollback','tenant-a'),('foreign','tenant-b')");
    const client = await pool.connect();
    try {
      await client.query("BEGIN");
      expect(await deleteSessionOwnedData(client, "rollback", "tenant-a")).toBe(true);
      await client.query("ROLLBACK");
    } finally { client.release(); }
    await expect(pool.query("INSERT INTO session_memory VALUES('rollback-memory','rollback','still live')")).resolves.toBeDefined();
    expect(await remove("foreign", "tenant-a")).toBe(false);
    expect((await pool.query("SELECT session_id FROM session_deletion_tombstones WHERE session_id IN ('foreign','rollback')")).rows).toEqual([]);
    // Decoupled engine histories without a UI session are not retroactively forbidden.
    await pool.query("INSERT INTO workflows VALUES('standalone-wf','standalone-engine'); INSERT INTO workflow_logs VALUES('standalone-log','standalone-wf')");
    await expect(pool.query("INSERT INTO workflow_logs VALUES('unknown-log','unknown-wf')")).rejects.toMatchObject({ code: "23514", constraint: "workflow_parent_missing" });
  });

  it("keeps all live writer families writable and leaves another session unchanged", async () => {
    await pool.query(`INSERT INTO sessions VALUES('live-a','tenant-a'),('live-b','tenant-b');
      INSERT INTO agent_tasks VALUES('live-task','live-a','tenant-a','live-engine','running');
      INSERT INTO messages VALUES('live-message','live-a','before');
      INSERT INTO workflows VALUES('live-workflow','live-a');
      INSERT INTO workflow_logs VALUES('live-log','live-workflow');
      INSERT INTO session_memory VALUES('live-memory','live-a','before'),('other-memory','live-b','unchanged');
      INSERT INTO reports VALUES('live-report','live-a','tenant-a');
      INSERT INTO report_references VALUES('live-ref','live-report');
      INSERT INTO agent_todos VALUES('tenant-a:live-a:todo','before');
      UPDATE sessions SET tenant_id=tenant_id WHERE id='live-a';
      UPDATE agent_tasks SET status='completed' WHERE id='live-task';
      UPDATE messages SET content='after' WHERE id='live-message';
      UPDATE workflows SET id=id WHERE id='live-workflow';
      UPDATE workflow_logs SET id=id WHERE id='live-log';
      UPDATE session_memory SET content='after' WHERE id='live-memory';
      UPDATE reports SET tenant_id=tenant_id WHERE id='live-report';
      UPDATE report_references SET id=id WHERE id='live-ref';
      UPDATE agent_todos SET v='after' WHERE k='tenant-a:live-a:todo';`);
    expect((await pool.query("SELECT content FROM session_memory WHERE id='live-memory'")).rows[0].content).toBe("after");
    await expect(pool.query("INSERT INTO reports VALUES('wrong-owner-report','live-b','tenant-a')"))
      .rejects.toMatchObject({ code: "23514", constraint: "session_tenant_mismatch" });
    await expect(pool.query("INSERT INTO agent_tasks VALUES('wrong-owner-task','live-b','tenant-a','wrong-owner-engine','running')"))
      .rejects.toMatchObject({ code: "23514", constraint: "session_tenant_mismatch" });
    expect(await remove("live-a")).toBe(true);
    expect((await pool.query("SELECT content FROM session_memory WHERE id='other-memory'")).rows[0].content).toBe("unchanged");
  });

  it("serializes an old REPEATABLE READ snapshot rather than permitting a late orphan", async () => {
    await pool.query("INSERT INTO sessions VALUES('old-snapshot','tenant-a')");
    const client = await pool.connect();
    try {
      await client.query("BEGIN ISOLATION LEVEL REPEATABLE READ");
      expect((await client.query("SELECT id FROM sessions WHERE id='old-snapshot'")).rows).toHaveLength(1);
      expect(await remove("old-snapshot")).toBe(true);
      await expect(client.query("INSERT INTO session_memory VALUES('old-snapshot-late','old-snapshot','late')"))
        .rejects.toMatchObject({ code: "40001" });
      await client.query("ROLLBACK");
      await expect(client.query("INSERT INTO session_memory VALUES('old-snapshot-late','old-snapshot','late')"))
        .rejects.toMatchObject(deleted);
    } finally { await client.query("ROLLBACK"); client.release(); }
  });

  it("preserves ambiguous legacy todo contents without permitting resurrection or assuming UUID session IDs", async () => {
    await pool.query(`INSERT INTO sessions VALUES('foo','tenant-a'),('tenant-a:foo','tenant-b');
      INSERT INTO agent_todos VALUES('tenant-a:foo:todo','belongs-to-live-session');`);
    expect(await remove("tenant-a:foo", "tenant-b")).toBe(true);
    expect((await pool.query("SELECT v FROM agent_todos WHERE k='tenant-a:foo:todo'")).rows[0].v).toBe("belongs-to-live-session");
    await expect(pool.query("UPDATE agent_todos SET v='late' WHERE k='tenant-a:foo:todo'")).rejects.toMatchObject(deleted);
    expect((await pool.query("SELECT id FROM sessions WHERE id='foo'")).rows).toHaveLength(1);
    await pool.query("INSERT INTO sessions VALUES('','tenant-a')");
    expect(await remove("")).toBe(true);
    await expect(pool.query("INSERT INTO sessions VALUES('','tenant-a')")).rejects.toMatchObject(deleted);
    await pool.query(`INSERT INTO sessions VALUES('scoped','tenant-a'),('tenant-a:scoped','tenant-b');
      INSERT INTO agent_todos VALUES('tenant-a:scoped:todo','other-live-owner');`);
    const tenantClient=await pool.connect();
    try {
      await tenantClient.query(`BEGIN; SET ROLE ${appRole}; SELECT set_config('app.current_org','tenant-b',true)`);
      expect(await deleteSessionOwnedData(tenantClient,'tenant-a:scoped','tenant-b')).toBe(true);
      await tenantClient.query('COMMIT');
    } finally { await tenantClient.query('ROLLBACK; RESET ROLE'); tenantClient.release(); }
    expect((await pool.query("SELECT v FROM agent_todos WHERE k='tenant-a:scoped:todo'")).rows[0].v).toBe('other-live-owner');
  });

  it("rejects missing or cross-namespace ambiguous workflow parents without removing existing history", async () => {
    await pool.query(`INSERT INTO sessions VALUES('retention-live','tenant-a'),('namespace-other','tenant-b');
      INSERT INTO workflows VALUES('retention-parent','retention-live');
      INSERT INTO workflow_logs VALUES('retained-history','retention-parent');
      DELETE FROM workflows WHERE id='retention-parent';`);
    await expect(pool.query("INSERT INTO workflow_logs VALUES('orphan-after-retention','retention-parent')"))
      .rejects.toMatchObject({ code: "23514", constraint: "workflow_parent_missing" });
    expect((await pool.query("SELECT id FROM workflow_logs WHERE id='retained-history'")).rows).toHaveLength(1);
    await pool.query(`INSERT INTO workflows VALUES('namespace-collision','retention-live');
      INSERT INTO agent_tasks VALUES('namespace-collision','namespace-other','tenant-b','other-engine','running');`);
    await expect(pool.query("INSERT INTO workflow_logs VALUES('ambiguous-log','namespace-collision')"))
      .rejects.toMatchObject({ code: "23514", constraint: "workflow_parent_ambiguous" });
  });

  it("deletes owned retained-parent logs using durable bindings and preserves foreign or unproven history", async () => {
    await pool.query(`INSERT INTO sessions VALUES('retained-delete-own','tenant-a'),('retained-delete-foreign','tenant-b');
      INSERT INTO workflows VALUES('retained-delete-parent','retained-delete-own'),('retained-foreign-parent','retained-delete-foreign');
      INSERT INTO workflow_logs VALUES('retained-delete-log','retained-delete-parent'),('retained-foreign-log','retained-foreign-parent');
      INSERT INTO reports VALUES('retained-delete-report','retained-delete-own','tenant-a');
      INSERT INTO report_references VALUES('retained-delete-ref','retained-delete-report');
      DELETE FROM workflows WHERE id IN ('retained-delete-parent','retained-foreign-parent');
      DELETE FROM reports WHERE id='retained-delete-report';`);
    expect((await pool.query("SELECT child_id FROM session_child_bindings WHERE child_id='retained-delete-parent' AND session_id='retained-delete-own' AND tenant_id='tenant-a' AND kind='workflows'")).rows).toHaveLength(1);
    // report_references retain the owned FK CASCADE contract: retention already
    // removed these refs, so there is no need for a broad orphan-ref deletion.
    expect((await pool.query("SELECT id FROM report_references WHERE id='retained-delete-ref'")).rows).toEqual([]);
    // Simulate a pre-055 orphan in this disposable schema only. There is no
    // binding from which a session/tenant ownership claim could be established.
    await pool.query('ALTER TABLE workflow_logs DISABLE TRIGGER session_child_write_fence');
    try { await pool.query("INSERT INTO workflow_logs VALUES('unproven-historical-log','unproven-historical-parent')"); }
    finally { await pool.query('ALTER TABLE workflow_logs ENABLE TRIGGER session_child_write_fence'); }
    expect(await remove('retained-delete-own')).toBe(true);
    expect((await pool.query("SELECT id FROM workflow_logs WHERE id='retained-delete-log'")).rows).toEqual([]);
    expect((await pool.query("SELECT id FROM workflow_logs WHERE id IN ('retained-foreign-log','unproven-historical-log') ORDER BY id")).rows)
      .toEqual([{id:'retained-foreign-log'},{id:'unproven-historical-log'}]);
  });

  it("blocks raw tenant tombstone/binding forgery and resolves canonical keys exactly, with definer owner not superuser", async () => {
    const client = await pool.connect();
    try {
      await client.query(`SET ROLE ${appRole}`);
      await client.query("SELECT set_config('app.current_org','tenant /a',false)");
      await client.query("INSERT INTO sessions VALUES('case:Session','tenant /a')");
      await client.query("INSERT INTO agent_todos VALUES('tenant_a:case:Session:todo','synthetic')");
      expect((await client.query("SELECT rolsuper,rolbypassrls FROM pg_roles WHERE rolname=$1", [ownerRole])).rows[0])
        .toEqual({ rolsuper: false, rolbypassrls: false });
      await expect(client.query("INSERT INTO session_deletion_tombstones(session_id,tenant_id) VALUES('foreign','tenant /a')")).rejects.toMatchObject({ code: "42501" });
      await expect(client.query("UPDATE session_todo_bindings SET session_id='forged' WHERE session_id='case:Session'")).resolves.toMatchObject({ rowCount: 0 });
      await expect(client.query("INSERT INTO session_child_bindings VALUES('workflows','forged','foreign','tenant /a')")).rejects.toMatchObject({ code: "42501" });
      await expect(client.query("UPDATE session_write_serializers SET deleted=false WHERE session_id='family'")).resolves.toMatchObject({ rowCount: 0 });
      await expect(client.query("INSERT INTO session_write_serializers VALUES('forged',false)")).rejects.toMatchObject({ code: "42501" });
      await expect(client.query("SELECT session_deletion_bind('forged','tenant /a')")).rejects.toMatchObject({ code: "42501" });
      await client.query("DELETE FROM sessions WHERE id='case:Session'");
      await expect(client.query("INSERT INTO agent_todos VALUES('tenant_a:case:Session:todo','late') ON CONFLICT(k) DO UPDATE SET v=excluded.v")).rejects.toMatchObject(deleted);
      await expect(client.query("INSERT INTO agent_todos VALUES('tenant-other:case:Session:todo','unrelated standalone key')")).resolves.toBeDefined();
      // Own read is permitted; another tenant cannot inspect deletion metadata.
      expect((await client.query("SELECT session_id FROM session_deletion_tombstones WHERE session_id='case:Session'")).rows).toHaveLength(1);
      await client.query("SELECT set_config('app.current_org','tenant-b',false)");
      expect((await client.query("SELECT session_id FROM session_deletion_tombstones WHERE session_id='case:Session'")).rows).toEqual([]);
    } finally { await client.query("RESET ROLE; SELECT set_config('app.current_org','*',false)"); client.release(); }
  });
});
