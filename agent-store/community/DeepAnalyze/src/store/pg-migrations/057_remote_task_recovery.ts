import type { PGMigration } from '../pg.js';
export const migration: PGMigration = {
 version: 57, name: 'remote_task_recovery', sql: `
CREATE TABLE remote_task_recovery (
 task_id TEXT PRIMARY KEY REFERENCES agent_tasks(id) ON DELETE CASCADE,
 tenant_id TEXT NOT NULL,
 session_id TEXT REFERENCES sessions(id) ON DELETE CASCADE,
 reason TEXT NOT NULL,
 attempts INTEGER NOT NULL DEFAULT 0 CHECK(attempts >= 0),
 next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 lease_owner TEXT, lease_until TIMESTAMPTZ,
 updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX remote_task_recovery_due ON remote_task_recovery(next_attempt_at);
ALTER TABLE remote_task_recovery ENABLE ROW LEVEL SECURITY;
ALTER TABLE remote_task_recovery FORCE ROW LEVEL SECURITY;
CREATE POLICY recovery_scope ON remote_task_recovery FOR ALL
 USING(tenant_id=current_setting('app.current_org',true) OR current_setting('app.current_org',true)='*')
 WITH CHECK(tenant_id=current_setting('app.current_org',true) OR current_setting('app.current_org',true)='*');
` };
