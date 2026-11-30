-- =============================================================================
-- FEAT-069 agent 属主面 schema 演进（启动期幂等执行，见 DaAgentSchemaInitializer）
-- 纪律：变更先改 FEAT-069 需求文档矩阵，再改本脚本（§3.8 变更纪律）。
-- =============================================================================

-- 1) agent_todos 建表（D1 生效条件：DRB D1 定案选 A 且 todo-storage=da_own_pg）
--    键 {租户}{sessionId}:todo（core KvTodoStorage.buildKey 口径），值待办清单 JSON；
--    expires_at 为 TTL 条件承载（ExpirableKVStore 路径，未启用 TTL 时恒 NULL）
CREATE TABLE IF NOT EXISTS agent_todos (
  k          TEXT PRIMARY KEY,
  v          TEXT,
  expires_at TIMESTAMPTZ
);

-- 2) workflows 加列 a2a_task_id（推论 1：与上游 agent_tasks 按 A2A taskId 关联）
--    既有行该列为空属正常
ALTER TABLE workflows ADD COLUMN IF NOT EXISTS a2a_task_id TEXT;
CREATE INDEX IF NOT EXISTS idx_workflows_a2a_task_id ON workflows(a2a_task_id);

-- 3) FK 拆除（推论 5：自有表不被上游 sessions 主键钉死，级联清理由上游显式删除承载）
--    约束名为 DA(TS) 迁移事实：001 内联 PG 自动命名 / 026 显式命名；
--    report_references → reports 的 FK 为自有表之间 FK，保留不拆
ALTER TABLE session_memory DROP CONSTRAINT IF EXISTS session_memory_session_id_fkey;
ALTER TABLE reports DROP CONSTRAINT IF EXISTS reports_session_id_fkey;
