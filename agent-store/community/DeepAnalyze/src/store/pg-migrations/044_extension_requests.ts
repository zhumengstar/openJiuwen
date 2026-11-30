import type { PGMigration } from '../pg';

/**
 * 044_extension_requests
 *
 * R5（Task 7）：扩展申请-审批流。hub 模式下非 admin 用户对 stdio MCP 服务器
 * 与围栏外插件没有自助路径——通过本表提交申请，管理员批准（批准即执行安装）
 * 或拒绝，全程审计。repo 直查（无 RLS——管理员跨租户读，用户侧 WHERE tenant_id）。
 */
export const migration: PGMigration = {
  version: 44,
  name: 'extension_requests',
  sql: `
CREATE TABLE IF NOT EXISTS extension_requests (
  id TEXT PRIMARY KEY, kind TEXT NOT NULL CHECK (kind IN ('mcp_stdio','plugin')),
  payload JSONB NOT NULL, status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','approved','denied')),
  tenant_id TEXT NOT NULL, requested_by TEXT NOT NULL, requested_by_name TEXT,
  decided_by TEXT, decided_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL DEFAULT now());
CREATE INDEX IF NOT EXISTS idx_extension_requests_status ON extension_requests (status, created_at DESC);
`,
};
