import type { PGMigration } from '../pg';

/**
 * 038_audit_log_actor_org
 *
 * SEC-002 M1：审计日志补 actor_name / org_id 两列。
 * audit_log 表在 001_init 已创建（id/user_id/action/resource/details/created_at）
 * 但从未被读写。本迁移只补缺：actor_name 便于审计页直接展示操作者；
 * org_id 衔接 SEC-003 租户模型（hub 模式下按组织检索审计记录）。
 */
export const migration: PGMigration = {
  version: 38,
  name: 'audit_log_actor_org',
  sql: `
ALTER TABLE audit_log
  ADD COLUMN IF NOT EXISTS actor_name TEXT,
  ADD COLUMN IF NOT EXISTS org_id TEXT;
`,
};
