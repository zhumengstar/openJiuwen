import type { PGMigration } from '../pg';

/**
 * 039_tenant_id_columns
 *
 * SEC-003 M1：核心表补租户列。tenant_id = orgId（来自 Hub JWT）。
 * 全部 NOT NULL DEFAULT 'default-user'：存量数据自动归属单租户，
 * 单用户部署（none/local）租户键恒为默认值，行为零变化。
 * M2 在此之上做 repo 工厂 forTenant() 强制过滤；M3 做 RLS 纵深防御。
 */
export const migration: PGMigration = {
  version: 39,
  name: 'tenant_id_columns',
  sql: `
ALTER TABLE sessions        ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'default-user';
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'default-user';
ALTER TABLE agent_skills    ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'default-user';
ALTER TABLE reports         ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'default-user';
ALTER TABLE cron_jobs       ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'default-user';
ALTER TABLE agent_tasks     ADD COLUMN IF NOT EXISTS tenant_id TEXT NOT NULL DEFAULT 'default-user';
`,
};
