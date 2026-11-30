import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { randomUUID } from "node:crypto";
import pg from "pg";
import { migration } from "../../../store/pg-migrations/053_skill_tenant_sync.js";
import { PgAgentSkillRepo } from "../../../store/repos/agent-skill.js";
import { RemoteSkillSyncWorker } from "../remote-skill-sync.js";

// Opt-in, dedicated disposable database only. Never accepts PG_* business settings.
describe.skipIf(!process.env.SKILL_SYNC_PG_PORT)("skill sync isolated PostgreSQL", () => {
  let pool: pg.Pool;
  const suffix = randomUUID().replaceAll("-", "");
  const schema = `synthetic_${suffix}`;
  const role = `synthetic_role_${suffix}`;
  const ownerRole = `synthetic_owner_${suffix}`;
  beforeAll(async () => {
    if (!process.env.SKILL_SYNC_PG_PASSWORD) { throw new Error("isolated synthetic database password required"); }
    pool = new pg.Pool({ host: "127.0.0.1", port: Number(process.env.SKILL_SYNC_PG_PORT),
      user: "postgres", password: process.env.SKILL_SYNC_PG_PASSWORD, database: "skill_sync_test", max: 1,
      options: `-c search_path=${schema}` });
    expect((await pool.query("SELECT current_database() AS db")).rows[0].db).toBe("skill_sync_test");
    await pool.query(`CREATE SCHEMA ${schema}; SET search_path TO ${schema};
      CREATE ROLE ${role} NOLOGIN;
      CREATE ROLE ${ownerRole} NOLOGIN NOSUPERUSER NOBYPASSRLS;
      CREATE TABLE sessions(id TEXT PRIMARY KEY, tenant_id TEXT);
      CREATE TABLE agent_skills(id TEXT PRIMARY KEY, name TEXT NOT NULL, source TEXT NOT NULL DEFAULT 'manual',
        tenant_id TEXT DEFAULT 'default-user', description TEXT, prompt TEXT, tools TEXT[], model_role TEXT,
        is_active BOOLEAN NOT NULL DEFAULT true, anti_hallucination_level TEXT, test_scenarios JSONB,
        plugin_id TEXT, hub_slug TEXT, hub_url TEXT, triggers TEXT[], requires JSONB, tags TEXT[], install JSONB,
        homepage TEXT, version TEXT, author TEXT, emoji TEXT, package_dir TEXT, package_file_count INTEGER,
        created_at TIMESTAMPTZ DEFAULT now(), updated_at TIMESTAMPTZ DEFAULT now(),
        CONSTRAINT agent_skills_name_source_unique UNIQUE(name, source));
      INSERT INTO agent_skills(id,name,source,tenant_id) VALUES
        ('legacy-null-private','legacy-null-private','hub',NULL),
        ('legacy-builtin','legacy-builtin','builtin','tenant-a');`);
    await pool.query(migration.sql);
    await pool.query(`GRANT USAGE ON SCHEMA ${schema} TO ${role};
      GRANT USAGE ON SCHEMA ${schema} TO ${ownerRole};
      GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA ${schema} TO ${role};
      ALTER TABLE agent_skills OWNER TO ${ownerRole};
      ALTER TABLE skill_sync_state OWNER TO ${ownerRole};
      ALTER FUNCTION enqueue_skill_sync(TEXT,JSONB) OWNER TO ${ownerRole};
      ALTER FUNCTION capture_skill_sync() OWNER TO ${ownerRole};`);
  });

  afterAll(async () => {
    if (!pool) { return; }
    try { await pool.query(`RESET ROLE; DROP SCHEMA ${schema} CASCADE; DROP ROLE ${role}; DROP ROLE ${ownerRole};`); }
    finally { await pool.end(); }
  });

  it("allows two private tenants' same name but keeps each source unique", async () => {
    await pool.query(`INSERT INTO agent_skills(id,name,source,tenant_id) VALUES
      ('a-same','same','manual','tenant-a'), ('b-same','same','manual','tenant-b');`);
    await expect(pool.query(`INSERT INTO agent_skills(id,name,source,tenant_id)
      VALUES('a-duplicate','same','manual','tenant-a')`)).rejects.toMatchObject({ code: "23505" });
    await pool.query(`INSERT INTO agent_skills(id,name,source,tenant_id)
      VALUES('shared-same','same','builtin',NULL)`);
    await expect(pool.query(`INSERT INTO agent_skills(id,name,source,tenant_id)
      VALUES('shared-duplicate','same','builtin',NULL)`)).rejects.toMatchObject({ code: "23505" });
    await expect(pool.query(`INSERT INTO agent_skills(id,name,source,tenant_id)
      VALUES('new-null-private','new-null-private','manual',NULL)`)).rejects.toMatchObject({ code: "23514" });
  });

  it("enforces real non-superuser RLS and private shadowing including inactive rows", async () => {
    await pool.query(`INSERT INTO agent_skills(id,name,source,tenant_id,is_active) VALUES
      ('shared-visible','shared-visible','builtin',NULL,true),
      ('shared-shadow','shadow','builtin',NULL,true),
      ('private-shadow','shadow','manual','tenant-a',false); SET ROLE ${role};`);
    try {
      const a = new PgAgentSkillRepo(pool, "tenant-a");
      const b = new PgAgentSkillRepo(pool, "tenant-b");
      expect((await a.list()).map((r) => r.id)).not.toContain("b-same");
      expect((await b.list()).map((r) => r.id)).not.toContain("legacy-builtin");
      expect((await b.list()).map((r) => r.id)).not.toContain("legacy-null-private");
      expect((await a.list()).map((r) => r.id)).toContain("shared-visible");
      expect((await a.getByName("shadow"))?.id).toBe("private-shadow");
      expect((await a.listActive()).map((r) => r.id)).not.toContain("shared-shadow");
      expect(await a.update("shared-visible", { prompt: "must not overwrite shared" })).toBeUndefined();
      expect(await a.delete("shared-visible")).toBe(false);
      expect(await a.update("b-same", { prompt: "must not overwrite foreign" })).toBeUndefined();
      expect((await a.update("private-shadow", { description: "synthetic own-tenant edit" }))?.id).toBe("private-shadow");
      const created = await a.create({ name: "forced-owner", prompt: "synthetic", tenantId: "tenant-b" });
      expect(created.tenantId).toBe("tenant-a");
      // A raw query, bypassing repository predicates, still cannot read tenant-b.
      const client = await pool.connect();
      try {
        await client.query("BEGIN");
        await client.query("SELECT set_config('app.current_org', 'tenant-a', true)");
        expect((await client.query("SELECT rolsuper,rolbypassrls FROM pg_roles WHERE rolname=current_user")).rows[0])
          .toEqual({ rolsuper: false, rolbypassrls: false });
        expect((await client.query("SELECT id FROM agent_skills WHERE id='b-same'")).rows).toEqual([]);
        expect((await client.query("SELECT tenant_id FROM skill_sync_state WHERE tenant_id='tenant-b'")).rows).toEqual([]);
        expect((await client.query("UPDATE skill_sync_state SET applied_generation=desired_generation WHERE tenant_id='tenant-b'")).rowCount).toBe(0);
        // Repository predicates are intentionally bypassed for these attacks.
        expect((await client.query("DELETE FROM agent_skills WHERE id='shared-visible'")).rowCount).toBe(0);
        expect((await client.query("UPDATE agent_skills SET tenant_id='tenant-a' WHERE id='shared-visible'")).rowCount).toBe(0);
        expect((await client.query("UPDATE agent_skills SET prompt='forged shared prompt' WHERE id='shared-visible'")).rowCount).toBe(0);
        expect((await client.query("UPDATE skill_sync_state SET applied_generation=desired_generation,applied_revision=$1 WHERE tenant_id='tenant-a'", ["f".repeat(64)])).rowCount).toBe(0);
        expect((await client.query("UPDATE skill_sync_state SET lease_token='forged',lease_until=now()+interval '1 day' WHERE tenant_id='tenant-a'")).rowCount).toBe(0);
        expect((await client.query("DELETE FROM skill_sync_state WHERE tenant_id='tenant-a'")).rowCount).toBe(0);
        await client.query("SAVEPOINT synthetic_forgery");
        await expect(client.query("INSERT INTO skill_sync_state(tenant_id,applied_generation,applied_revision) VALUES('tenant-forged',1,$1)", ["f".repeat(64)]))
          .rejects.toMatchObject({ code: '42501' });
        await client.query("ROLLBACK TO SAVEPOINT synthetic_forgery");
        const beforeOwnEdit = (await client.query("SELECT desired_generation FROM skill_sync_state WHERE tenant_id='tenant-a'")).rows[0].desired_generation;
        expect((await client.query("UPDATE agent_skills SET description='legitimate tenant edit' WHERE id='private-shadow'")).rowCount).toBe(1);
        expect(BigInt((await client.query("SELECT desired_generation FROM skill_sync_state WHERE tenant_id='tenant-a'")).rows[0].desired_generation))
          .toBeGreaterThan(BigInt(beforeOwnEdit));
        expect((await client.query("SELECT current_setting('app.current_org') AS org")).rows[0].org).toBe('tenant-a');
        expect((await client.query("SELECT tenant_id FROM agent_skills WHERE id='shared-visible'")).rows[0].tenant_id).toBeNull();
      } finally { await client.query("ROLLBACK"); client.release(); }
      await expect(pool.query("SELECT enqueue_skill_sync('tenant-b')")).rejects.toMatchObject({ code: '42501' });
    } finally { await pool.query("RESET ROLE"); }
  });

  it("records edits/deletion tombstones in the mutation transaction and rolls back both", async () => {
    const before = (await pool.query("SELECT desired_generation FROM skill_sync_state WHERE tenant_id='tenant-a'")).rows[0];
    await pool.query("BEGIN; UPDATE agent_skills SET name='rolled-back' WHERE id='a-same'; ROLLBACK");
    expect((await pool.query("SELECT desired_generation FROM skill_sync_state WHERE tenant_id='tenant-a'")).rows[0]).toEqual(before);
    await pool.query("DELETE FROM agent_skills WHERE id='a-same'");
    const pending = (await pool.query("SELECT * FROM skill_sync_state WHERE tenant_id='tenant-a'")).rows[0];
    expect(BigInt(pending.desired_generation)).toBeGreaterThan(BigInt(before.desired_generation));
    expect(pending.tombstones).toContainEqual({ id: "a-same", name: "same", source: "manual" });
  });

  it("does not promote legacy skill_sync_state when compatibility reconcile succeeds", async () => {
    const stateQuery = "SELECT desired_generation, applied_generation, tombstones FROM skill_sync_state WHERE tenant_id='tenant-a'";
    const before = (await pool.query(stateQuery)).rows[0];
    const worker = new RemoteSkillSyncWorker({ query: (sql, params) => pool.query(sql, params),
      reconcile: async (tenantId) => ({ status: "ok", tenantId }) });
    try {
      await expect(worker.reconcileTenant("tenant-a", ["synthetic"])).resolves.toMatchObject({
        status: "ok",
        executionVerified: false,
      });
      expect((await pool.query(stateQuery)).rows[0]).toEqual(before);
    } finally { /* no persistent acknowledgement is written */ }
  });
});
